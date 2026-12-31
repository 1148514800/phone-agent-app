package com.paos.agent.core.autonomous

import com.paos.agent.core.suppliesFact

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

        val lower = text.lowercase().replace("笔记录","笔 记录")
        val matchedAppIds = matchRelevantAppsDynamically(lower, catalog)
        val clauseCount = countDistinctActionClauses(lower)
        val hasSequencing = SEQUENCING_REGEX.containsMatchIn(lower)
        val hasConditionalFallback = CONDITIONAL_REGEX.containsMatchIn(lower)
        val hasPlanningOrVerification = PLANNING_VERIFY_REGEX.containsMatchIn(lower)
        val hasMultiStepNumbering = NUMBERED_LIST_REGEX.containsMatchIn(text)

        var score = 0
        // A signed structured source plus one bounded lookup or destination needs no plan.
        val structured = catalog.registry.registeredTools.any { it.tool.trustRef.appId in matchedAppIds &&
            it.tool.sideEffect == com.paos.protocol.SideEffect.READ_ONLY && it.tool.suppliesFact() }
        val complex = hasConditionalFallback || hasMultiStepNumbering || hasSequencing ||
            com.paos.agent.core.ConditionEvidence.applies(userGoal) || clauseCount >= 3 ||
            riskyOrExtended.containsMatchIn(lower) || mutations.findAll(lower).take(2).count() > 1 ||
            (GoalRequirementExtractor.extractExplicitCount(lower) ?: 1) > 1
        if (structured && matchedAppIds.size <= 2 && !complex &&
            GoalRequirementExtractor.extract(userGoal, catalog = catalog).size <= 1) {
            return TaskRouteDecision(TaskExecutionPath.FAST, "BOUNDED_STRUCTURED_TASK", matchedAppIds, clauseCount)
        }
        if (complex && matchedAppIds.isNotEmpty() && structured &&
            !hasMultiStepNumbering) score += 4
        if (clauseCount >= 3) score += 2 else if (clauseCount == 2) score += 1
        if (hasSequencing) score += 2
        if (hasConditionalFallback) score += 2
        if (hasPlanningOrVerification) score += 2
        if (hasMultiStepNumbering) score += 3
        if (text.length >= 110 && clauseCount >= 2) score += 1

        // Source-dependent requests often have just one verb and no conjunction.
        if (matchedAppIds.size >= 2 && SOURCE_RELATION.containsMatchIn(lower)) {
            return TaskRouteDecision(TaskExecutionPath.SLOW, "MULTI_APP_COLLABORATION", matchedAppIds, score)
        }
        // Multi-APP coordination or explicit multi-step / conditional / dependency workflows -> SLOW PATH
        if (matchedAppIds.size >= 3 && clauseCount > 1 ||
            (matchedAppIds.size >= 2 && (hasSequencing || hasPlanningOrVerification || hasConditionalFallback || clauseCount >= 2 || MULTI_APP_CONJUNCTION_REGEX.containsMatchIn(lower)))
        ) {
            return TaskRouteDecision(
                path = TaskExecutionPath.SLOW,
                reasonCode = "MULTI_APP_COLLABORATION",
                matchedAppIds = matchedAppIds,
                complexityScore = score
            )
        }
        if (hasMultiStepNumbering || score >= 4 || (hasConditionalFallback && matchedAppIds.isNotEmpty())) {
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
        if (fastResult.finalState == com.paos.agent.core.RunState.CANCELLED)
            return FastToSlowEscalationDecision(false, "CANCELLED")
        if (fastResult.hasUncertainWrite || fastResult.finalState == com.paos.agent.core.RunState.WAITING_HANDOFF) {
            return FastToSlowEscalationDecision(false, "BLOCKED_BY_UNCERTAIN_WRITE_OR_HANDOFF")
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
        if (fastResult.toolRecords.any { it.aapToolName == "expense.create" })
            return FastToSlowEscalationDecision(false,"INTERACTIVE_ENTRY_FINISHED")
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
     * - Triggers when Fast Path unexpectedly mutates >= 2 distinct APPs, hits a BUSINESS_REJECTED
     *   conflict needing replanning, or spans multiple chained tool turns (`modelTurns >= 4 && toolRecords.size >= 5`).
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

        if (toolRecords.any { it.aapToolName == "expense.create" }) return null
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
            if (group.appId !in matched && matchesGroup(group, lowerGoal)) matched.add(group.appId)
        }
        return matched
    }

    private fun matchesGroup(group: AppCapabilityGroup, goal: String): Boolean {
        fun matches(token: String, minLength: Int) =
            token.length >= minLength && token !in STOP_TOKENS && token in goal

        if (group.appId.lowercase().split('.', '-', '_', ' ').any { matches(it, 3) }) return true
        if (group.appName.lowercase().split(APP_NAME_SPLIT_REGEX).any { matches(it, 2) }) return true
        // Bilingual synonyms are enabled only by the corresponding live tool namespace.
        val namespaces = mutableSetOf<String>()
        for (tool in group.tools) {
            val name = tool.aapToolName.lowercase()
            val namespace = name.substringBefore('.')
            if (namespaces.add(namespace) && DYNAMIC_BILINGUAL_STEMS[namespace]?.any { it in goal } == true) return true
            if (name.split('.', '_', '-').any { it !in GENERIC_VERB_TOKENS && matches(it, 3) }) return true
            if (CJK_CHUNK_REGEX.findAll(tool.description).any { it.value !in CJK_STOP_WORDS && it.value in goal }) return true
        }
        if (knownAppId(group.appId)) return false
        val terms = mutableSetOf<String>()
        addTerms(group.appName, terms)
        for (tool in group.tools) {
            if (terms.size >= 64) break
            addTerms(tool.description, terms)
        }
        return terms.any { termMatches(it, goal) }
    }

    private fun countDistinctActionClauses(text: String): Int =
        CLAUSE_SPLIT_REGEX.splitToSequence(text).count { it.trim().length >= 4 }.coerceAtLeast(1)

    companion object {
        private val riskyOrExtended = Regex("""删除|批量|持续|每隔|定期|不可撤销|逐一|分别创建|如果|否则|不确定|择优|再决定|\b(?:delete|remove|every|periodically|unless|if|otherwise|batch)\b""")
        private val mutations = Regex("""创建|新建|设置|写入|保存到|添加|修改|安排|整理成|\b(?:create|save|add|write|schedule|update)\b""")
        private val words = Regex("[a-z0-9_-]+")
        internal fun knownAppId(id: String) = id.startsWith("paos.") && id.removePrefix("paos.") in DYNAMIC_BILINGUAL_STEMS

        internal fun compoundGoal(lower: String): Boolean = SOURCE_DEPENDENCY.containsMatchIn(lower)

        private val SOURCE_DEPENDENCY = Regex("""根据|结合|按照|参考|写入|写到|写进|加进|放进|保存到|记到|顺便|，把|，再|并|然后|同时|\b(?:and|based on|using|according to|into|from)\b""")
        private val metadataTerms = Regex("""[a-z][a-z0-9]{2,31}|[\u4e00-\u9fff]{2,}""")
        private val genericMetadata = setOf("this", "that", "all", "your", "with", "show", "using", "from",
            "only", "new", "can", "current", "available", "latest", "today", "我的", "时间", "相关", "最近")

        /** Only words from declared metadata. No input, result, schema, identity or grant. */
        internal fun addTerms(value: String, into: MutableSet<String>) {
            if (into.size >= 64) return
            for (m in metadataTerms.findAll(value.take(128).lowercase())) {
                val word = m.value
                if (word.first() in 'a'..'z') {
                    if (word !in STOP_TOKENS && word !in GENERIC_VERB_TOKENS && word !in genericMetadata) {
                        into.add(if (word.length >= 5 && !word.endsWith("ss")) word.removeSuffix("s") else word)
                    }
                } else for (i in 1 until word.length) {
                    val pair = word.substring(i - 1, i + 1)
                    if (pair !in CJK_STOP_WORDS && pair !in genericMetadata) into.add(pair)
                    if (into.size >= 64) return
                }
                if (into.size >= 64) return
            }
        }

        internal fun termMatches(token: String, lower: String): Boolean {
            if (token.first() !in 'a'..'z') return token in lower
            val base = if (token.length >= 6 && token.endsWith("ed")) token.removeSuffix("ed") else token
            return base in lower && words.findAll(lower).any { w ->
                val v = w.value
                v == token || v == "${token}s" || v == base || v == "${base}s" || v == "${base}ed" || v == "${base}ing"
            }
        }

        /** Hints are advisory. Task routing still matches the actual authorized catalog. */
        internal fun namespaceHints(lower: String): Set<String> {
            val tokens = words.findAll(lower).map { it.value }.toHashSet()
            val result = linkedSetOf<String>()
            for ((name, stems) in DYNAMIC_BILINGUAL_STEMS) {
                if (stems.any { stem ->
                        if (stem == "read") return@any false
                        if (stem.all { it in 'a'..'z' || it == '-' }) stem in tokens || "${stem}s" in tokens
                        else if (stem == "笔记") stem in lower.replace("笔记录","笔 记录")
                        else stem in lower
                    }) result += name
            }
            if (com.paos.agent.core.AlarmEvidence.ambiguousReminder(lower)) result += listOf("calendar", "todo", "alarm")
            return result
        }

        private val SOURCE_RELATION = Regex("""根据|按照|从|结合|如果|提前|之前|第一个|最早|每个|分别|拍摄|识别|起床|\b(?:based on|according to|from|if|before|earliest|first|each|using)\b""")
        private val STOP_TOKENS = setOf("paos", "app", "com", "org", "android", "local", "tool", "tools", "the", "and", "for")
        private val GENERIC_VERB_TOKENS = setOf("list", "get", "create", "update", "delete", "read", "write", "search", "query", "add", "set", "run", "check")
        private val CJK_STOP_WORDS = setOf("用于", "可以", "支持", "执行", "查看", "获取", "创建", "更新", "删除", "查询", "列表", "详情", "信息", "内容", "一个", "所有", "指定")
        private val CJK_CHUNK_REGEX = Regex("[\\u4e00-\\u9fff]{2,4}")
        private val APP_NAME_SPLIT_REGEX = Regex("[\\s/()（）\\-_:]+")
        private val CLAUSE_SPLIT_REGEX = Regex("[。；;！!\\n]|，然后|，再|，并|，同时|,\\s*then\\b|,\\s*and then\\b|\\band then\\b|\\bafter that\\b|\\bfinally\\b")
        private val MULTI_APP_CONJUNCTION_REGEX = Regex("(并|并且|然后|同时|再|，|,|\\band\\b)")
        private val SEQUENCING_REGEX = Regex("(先.{1,40}(再|然后|接着|最后)|然后.{1,30}(并|再|最后)|依次|分步|步骤|first\\b.{1,50}\\bthen\\b|\\bafter that\\b|\\bfollowed by\\b|\\bstep by step\\b)")
        private val CONDITIONAL_REGEX = Regex(
            "(?:(?:如果|假如|要是|若).{1,45}(?:就|则|那么|改|调整|换|提醒|设置|创建|添加)|否则|不然|" +
                "\\bif\\b.{1,50}\\b(?:then|set|create|add|schedule|reschedule|move|remind|adjust|conflict|fail|busy|unavailable|already)\\b|" +
                "\\botherwise\\b|\\bfallback\\b)"
        )
        private val PLANNING_VERIFY_REGEX = Regex("(规划|计划|安排.{1,25}(?:并|同时|然后|工作|行程)|整理.{1,25}(?:并|生成|创建|写入|出发|行程)|综合.{1,25}(?:安排|规划|整理|生成)|汇总.{1,25}(?:并|写入|创建|记录)|对比.{1,25}(?:并|生成)|核对|确认完成|验证结果|\\bplan\\b|\\bcoordinate\\b|\\borganize and\\b|\\bsummarize and (?:create|save|schedule)\\b|\\bverify\\b)")
        // A decimal or version such as "1.0 vs 2.0" is not an explicit list of actions.
        private val NUMBERED_LIST_REGEX = Regex("(?ms)(^|\\s)[1１](?:\\.(?![0-9０-９])|[、)）]).{2,100}[2２](?:\\.(?![0-9０-９])|[、)）])")

        // Lightweight bilingual stem lookup triggered ONLY if the live catalog actually contains that tool namespace.
        // Never hardcodes multi-app workflows; new APPs with arbitrary namespaces (e.g. "tracker") work automatically via appId/appName/description!
        private val DYNAMIC_BILINGUAL_STEMS = mapOf(
            "notes" to setOf("笔记", "便签", "备忘", "note", "notes", "memo"),
            "todo" to setOf("待办", "任务", "清单", "todo", "todos", "to-do", "task", "tasks"),
            "alarm" to setOf("闹钟", "闹铃", "叫我", "叫醒", "起床", "贪睡", "alarm", "wake me", "wake up", "snooze"),
            "calendar" to setOf("日程", "日历", "行程", "什么安排", "哪些安排", "会议", "约会", "排期", "calendar", "event", "schedule", "meeting"),
            "camera" to setOf("相机", "拍照", "拍摄", "识别", "阅读", "扫描", "拍下", "图片", "照片", "文档", "白板", "纸质", "camera", "photo", "picture", "scan", "read", "whiteboard", "document"),
            "gallery" to setOf("相册", "图库", "照片", "图片", "历史照片", "gallery", "album", "photo", "photos", "picture", "pictures")
        )
    }
}
