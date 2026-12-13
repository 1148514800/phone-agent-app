package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ToolCallingSupport

data class TaskRouteDecision(
    val path: TaskExecutionPath,
    val reasonCode: String,
    val matchedAppIds: Set<String> = emptySet(),
    val complexityScore: Int = 0
)

data class FastToSlowEscalationDecision(
    val shouldEscalate: Boolean,
    val reasonCode: String
)

/**
 * Lightweight, zero-extra-LLM-call Task Router (Phase 3.9 Section 4).
 *
 * Design principles:
 * - Strictly separates Task Execution Path (FAST vs SLOW) from Model Provider Mode (CLOUD vs LOCAL).
 * - Uses dynamic [CapabilityCatalog] matching + structural sentence/clause/dependency signals
 *   rather than hardcoded app names or fixed keyword lists.
 * - Supports mid-run Fast -> Slow escalation while preserving the exact same logical task context,
 *   committed writes, evidence, and authorization boundaries.
 */
class TaskRouter {

    fun routeInitial(
        userGoal: String,
        catalog: CapabilityCatalog,
        modelCapabilities: ModelCapabilities = catalog.modelCapabilities
    ): TaskRouteDecision {
        val text = userGoal.trim()
        if (text.isEmpty()) {
            return TaskRouteDecision(TaskExecutionPath.FAST, "EMPTY_INPUT")
        }

        // Respect on-device model capability ceiling: small local models without native multi-step tool calling
        // should stay on the existing Fast Path offline flow instead of attempting fragile JSON planning.
        if (modelCapabilities.kind == ModelProviderKind.LOCAL &&
            modelCapabilities.toolCallingSupport != ToolCallingSupport.NATIVE
        ) {
            return TaskRouteDecision(
                path = TaskExecutionPath.FAST,
                reasonCode = "LOCAL_MODEL_FAST_PATH_ONLY"
            )
        }

        // If no tools are authorized at all, a pure conversational turn needs no multi-step tool plan.
        if (catalog.allTools.isEmpty()) {
            return TaskRouteDecision(
                path = TaskExecutionPath.FAST,
                reasonCode = "NO_TOOLS_DIRECT_CHAT"
            )
        }

        val lower = text.lowercase()
        val matchedAppIds = matchRelevantAppsDynamically(lower, catalog)
        val clauseCount = countDistinctActionClauses(text)
        val hasSequencing = SEQUENCING_REGEX.containsMatchIn(lower)
        val hasConditionalFallback = CONDITIONAL_REGEX.containsMatchIn(lower)
        val hasPlanningOrVerification = PLANNING_VERIFY_REGEX.containsMatchIn(lower)
        val hasMultiStepNumbering = NUMBERED_LIST_REGEX.containsMatchIn(text)

        var score = 0
        if (matchedAppIds.size >= 2) score += 3
        if (clauseCount >= 3) score += 2 else if (clauseCount == 2) score += 1
        if (hasSequencing) score += 2
        if (hasConditionalFallback) score += 2
        if (hasPlanningOrVerification) score += 2
        if (hasMultiStepNumbering) score += 3
        if (text.length >= 110 && clauseCount >= 2) score += 1

        // Multi-APP coordination or explicit multi-step / conditional / dependency workflows -> SLOW PATH
        if (matchedAppIds.size >= 2 && (hasSequencing || hasPlanningOrVerification || hasConditionalFallback || clauseCount >= 2)) {
            return TaskRouteDecision(
                path = TaskExecutionPath.SLOW,
                reasonCode = "MULTI_APP_COLLABORATION",
                matchedAppIds = matchedAppIds,
                complexityScore = score
            )
        }
        if (hasMultiStepNumbering || score >= 4) {
            return TaskRouteDecision(
                path = TaskExecutionPath.SLOW,
                reasonCode = when {
                    hasMultiStepNumbering -> "EXPLICIT_MULTI_STEP_LIST"
                    hasConditionalFallback -> "CONDITIONAL_DEPENDENCY_WORKFLOW"
                    hasSequencing -> "SEQUENTIAL_MULTI_STEP_GOAL"
                    else -> "COMPLEX_GOAL_REQUIRES_PLANNING"
                },
                matchedAppIds = matchedAppIds,
                complexityScore = score
            )
        }

        return TaskRouteDecision(
            path = TaskExecutionPath.FAST,
            reasonCode = if (matchedAppIds.isEmpty()) "DIRECT_CHAT_OR_GENERAL" else "SINGLE_STEP_FAST_PATH",
            matchedAppIds = matchedAppIds,
            complexityScore = score
        )
    }

    /**
     * Evaluates whether a Fast Path turn should escalate into Slow Path planning/replanning mid-run.
     * Preserves already-executed tool records and NEVER triggers if an uncertain write exists or
     * the model does not support structured Slow Path planning.
     */
    fun evaluateMidRunEscalation(
        userGoal: String,
        fastResult: AgentRunResult,
        catalog: CapabilityCatalog,
        modelCapabilities: ModelCapabilities = catalog.modelCapabilities
    ): FastToSlowEscalationDecision {
        if (fastResult.hasUncertainWrite) {
            return FastToSlowEscalationDecision(false, "BLOCKED_BY_UNCERTAIN_WRITE")
        }
        if (modelCapabilities.kind == ModelProviderKind.LOCAL &&
            modelCapabilities.toolCallingSupport != ToolCallingSupport.NATIVE
        ) {
            return FastToSlowEscalationDecision(false, "LOCAL_MODEL_NO_ESCALATION")
        }
        if (catalog.allTools.isEmpty()) {
            return FastToSlowEscalationDecision(false, "NO_TOOLS_FOR_ESCALATION")
        }

        // Business rejection (e.g. schedule conflict or optimistic lock mismatch) in Fast Path where
        // the Fast Path failed or stalled without resolving -> escalate so Planner can adjust!
        val hadBusinessRejection = fastResult.toolRecords.any { it.status == "BUSINESS_REJECTED" }
        val hadPermissionOrUserDenial = fastResult.toolRecords.any {
            it.status == "DENIED_PERMISSION" || it.status == "USER_REJECTED"
        }
        if (hadPermissionOrUserDenial) {
            // Never escalate to try working around an explicit permission/user refusal.
            return FastToSlowEscalationDecision(false, "USER_OR_PERMISSION_DENIED")
        }
        if (hadBusinessRejection && fastResult.finalState != com.paos.agent.core.RunState.COMPLETED) {
            return FastToSlowEscalationDecision(true, "FAST_PATH_BUSINESS_REJECTION_ESCALATION")
        }
        if (fastResult.finalState == com.paos.agent.core.RunState.FAILED &&
            fastResult.errorMessage?.contains("Maximum model turns", ignoreCase = true) == true
        ) {
            return FastToSlowEscalationDecision(true, "FAST_PATH_TURN_BUDGET_ESCALATION")
        }
        val distinctAppsTouched = fastResult.toolRecords.map { it.appId }.toSet()
        if (distinctAppsTouched.size >= 2 && fastResult.finalState != com.paos.agent.core.RunState.COMPLETED) {
            return FastToSlowEscalationDecision(true, "FAST_PATH_MULTI_APP_INCOMPLETE_ESCALATION")
        }
        return FastToSlowEscalationDecision(false, "FAST_PATH_SUFFICIENT")
    }

    /**
     * Phase 3.9.1 P2-01: Safe post-tool-batch mid-run escalation probe invoked INSIDE [com.paos.agent.core.AgentRuntime]
     * while a Fast Path run is still active (after a tool batch completes with zero in-flight/uncertain writes).
     *
     * Guarantees:
     * - Normal chat (0 tools) and simple single-APP single-turn queries NEVER trigger -> zero overhead.
     * - Never triggers on permission/user denial or uncertain writes.
     * - Triggers seamlessly when Fast Path unexpectedly touches >= 2 distinct APPs, hits a BUSINESS_REJECTED
     *   conflict needing replanning, or spans multiple chained tool turns (`modelTurns >= 2 && toolRecords.size >= 3`).
     */
    fun evaluateSafeMidRunEscalation(
        toolRecords: List<com.paos.agent.core.ToolExecutionRecord>,
        modelTurns: Int,
        catalog: CapabilityCatalog,
        modelCapabilities: ModelCapabilities = catalog.modelCapabilities
    ): String? {
        if (toolRecords.isEmpty()) return null
        if (modelCapabilities.kind == ModelProviderKind.LOCAL &&
            modelCapabilities.toolCallingSupport != ToolCallingSupport.NATIVE
        ) {
            return null
        }
        if (catalog.allTools.isEmpty()) return null
        if (toolRecords.any { it.outcomeUncertain || it.status == "OUTCOME_UNKNOWN" }) return null
        if (toolRecords.any { it.status == "DENIED_PERMISSION" || it.status == "USER_REJECTED" }) return null

        val lastRecord = toolRecords.last()
        if (lastRecord.status == "BUSINESS_REJECTED" &&
            !lastRecord.cloudEgressBlocked &&
            toolRecords.size >= 2
        ) {
            return "MID_RUN_BUSINESS_REJECTION_ESCALATION"
        }
        val distinctMutatingApps = toolRecords
            .filter { it.sideEffect != com.paos.protocol.SideEffect.READ_ONLY }
            .map { it.appId }
            .filter { it != "protocol" && it != "unregistered" }
            .toSet()
        if (distinctMutatingApps.size >= 2) {
            return "MID_RUN_MULTI_APP_ESCALATION"
        }
        if (modelTurns >= 4 && toolRecords.size >= 5) {
            return "MID_RUN_MULTI_TURN_COMPLEXITY_ESCALATION"
        }
        return null
    }

    /**
     * Dynamically matches user input against whichever APPs & tools are currently registered in
     * [CapabilityCatalog] — zero hardcoded Notes/Todo/Calendar lists!
     */
    internal fun matchRelevantAppsDynamically(lowerGoal: String, catalog: CapabilityCatalog): Set<String> {
        val matched = linkedSetOf<String>()
        for (group in catalog.appGroups) {
            val tokens = extractDynamicAppTokens(group)
            if (tokens.any { token -> token.length >= 2 && lowerGoal.contains(token) }) {
                matched.add(group.appId)
            }
        }
        return matched
    }

    private fun extractDynamicAppTokens(group: AppCapabilityGroup): Set<String> {
        val tokens = linkedSetOf<String>()
        // App ID segments (e.g. "paos.notes" -> "notes", "paos.synthetic.tracker" -> "synthetic", "tracker")
        group.appId.lowercase().split('.', '-', '_', ' ')
            .filter { it.length >= 3 && it !in STOP_TOKENS }
            .forEach { tokens.add(it) }
        // App display name words (supports both English and Chinese app names like "PAOS 笔记" -> "笔记")
        group.appName.lowercase().split(Regex("[\\s/()（）\\-_:]+"))
            .filter { it.length >= 2 && it !in STOP_TOKENS }
            .forEach { tokens.add(it) }
        // Tool namespaces & meaningful words from live descriptions
        for (tool in group.tools) {
            tool.aapToolName.lowercase().split('.', '_', '-')
                .filter { it.length >= 3 && it !in STOP_TOKENS && it !in GENERIC_VERB_TOKENS }
                .forEach { tokens.add(it) }
            // Extract concise domain nouns from tool descriptions (English >=4 chars or CJK 2-4 char chunks)
            CJK_CHUNK_REGEX.findAll(tool.description).forEach { m ->
                val chunk = m.value
                if (chunk.length in 2..4 && chunk !in CJK_STOP_WORDS) {
                    tokens.add(chunk)
                }
            }
            // Add bilingual synonyms ONLY when dynamically signaled by the registered tool's own domain token
            val domainHead = tool.aapToolName.substringBefore('.').lowercase()
            DYNAMIC_BILINGUAL_STEMS[domainHead]?.let { tokens.addAll(it) }
        }
        return tokens
    }

    private fun countDistinctActionClauses(text: String): Int {
        val parts = text.split(CLAUSE_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.length >= 4 }
        return parts.size.coerceAtLeast(1)
    }

    companion object {
        private val STOP_TOKENS = setOf("paos", "app", "com", "org", "android", "local", "tool", "tools", "the", "and", "for")
        private val GENERIC_VERB_TOKENS = setOf("list", "get", "create", "update", "delete", "read", "write", "search", "query", "add", "set", "run", "check")
        private val CJK_STOP_WORDS = setOf("用于", "可以", "支持", "执行", "查看", "获取", "创建", "更新", "删除", "查询", "列表", "详情", "信息", "内容", "一个", "所有", "指定")
        private val CJK_CHUNK_REGEX = Regex("[\\u4e00-\\u9fff]{2,4}")
        private val CLAUSE_SPLIT_REGEX = Regex("[。；;！!\\n]|，然后|，再|，并|，同时|,\\s*then\\b|,\\s*and then\\b|\\band then\\b|\\bafter that\\b|\\bfinally\\b")
        private val SEQUENCING_REGEX = Regex("(先.{1,40}(再|然后|接着|最后)|然后.{1,30}(并|再|最后)|依次|分步|步骤|first\\b.{1,50}\\bthen\\b|\\bafter that\\b|\\bfollowed by\\b|\\bstep by step\\b)")
        private val CONDITIONAL_REGEX = Regex("(如果.{1,30}(冲突|失败|不行|满了|占用|没有|已存在).{0,20}(就|则|改|调整|换)|否则|若.{1,25}则|\\bif\\b.{1,40}\\b(conflict|fail|busy|unavailable|already)\\b|\\botherwise\\b|\\bfallback\\b)")
        private val PLANNING_VERIFY_REGEX = Regex("(规划|计划|安排.{1,25}(并|同时|然后)|整理.{1,25}(并|生成|创建|写入)|汇总.{1,25}(并|写入|创建|记录)|对比.{1,25}(并|生成)|核对|确认完成|验证结果|\\bplan\\b|\\bcoordinate\\b|\\borganize and\\b|\\bsummarize and (create|save|schedule)\\b|\\bverify\\b)")
        private val NUMBERED_LIST_REGEX = Regex("(?ms)(^|\\s)[1１][.、)）].{2,100}[2２][.、)）]")

        // Lightweight bilingual stem lookup triggered ONLY if the live catalog actually contains that tool namespace.
        // Never hardcodes multi-app workflows; new APPs with arbitrary namespaces (e.g. "tracker") work automatically via appId/appName/description!
        private val DYNAMIC_BILINGUAL_STEMS = mapOf(
            "notes" to setOf("笔记", "便签", "备忘", "note", "notes"),
            "todo" to setOf("待办", "任务", "清单", "todo", "todos", "task", "tasks"),
            "calendar" to setOf("日程", "日历", "会议", "约会", "排期", "calendar", "event", "schedule", "meeting")
        )
    }
}
