package com.paos.agent.core

import com.paos.protocol.SideEffect

/**
 * User-selectable Hybrid Model Routing modes (Phase 3.7 Section 8).
 * Default for upgrading users is [CLOUD] to preserve existing behavior.
 */
enum class ModelRoutingMode {
    CLOUD,
    LOCAL,
    AUTO,
    LOCAL_FIRST
}

enum class ExecutionRouteTarget {
    LOCAL_RULE,
    LOCAL_LLM,
    CLOUD_LLM,
    BLOCKED
}

enum class TaskComplexity {
    SIMPLE_CHAT,
    SUMMARIZE_OR_TRANSLATE,
    SIMPLE_READ_TOOL,
    MULTI_APP_READ,
    COMPLEX_PLANNING_OR_WRITE,
    MULTI_APP_COLLABORATION,
    AMBIGUOUS_OR_ELLIPTICAL
}

/**
 * Privacy-safe capability summary of an authorized registered tool passed into [HybridModelRouter].
 */
data class ToolCapabilityHint(
    val appId: String,
    val aapToolName: String,
    val sideEffect: SideEffect
)

/**
 * Structured, explainable task features extracted from the user request, registered tools,
 * and bounded session context (Phase 3.7.1 Section 6).
 */
data class TaskClassificationFeatures(
    val referencedDomains: Set<String>,
    val hasDestructiveOrDeleteIntent: Boolean,
    val hasMutatingWriteIntent: Boolean,
    val hasAnalyticalOrPlanningIntent: Boolean,
    val hasReadQueryIntent: Boolean,
    val hasTextTransformIntent: Boolean,
    val isEllipticalFollowUp: Boolean,
    val requiresWriteOrDestructiveCapability: Boolean,
    val exceedsLocalContextBudget: Boolean
)

data class RoutingContext(
    val userMessage: String,
    val mode: ModelRoutingMode,
    val allowCloudFallbackInLocalFirst: Boolean = false,
    val hasDeterministicRule: Boolean = false,
    val deterministicRuleId: String? = null,
    val localModelInstalled: Boolean = false,
    val localModelState: ModelAvailabilityState = ModelAvailabilityState.NOT_INSTALLED,
    val localModelName: String? = null,
    val localModelSupportsTools: Boolean = true,
    val localModelSupportsWriteTools: Boolean = false,
    val localModelMaxContextChars: Int = 8_000,
    val cloudConfigured: Boolean = false,
    val cloudModelName: String? = null,
    val networkAvailable: Boolean = true,
    val estimatedContextChars: Int = userMessage.length,
    val privacyRequiresLocalOnly: Boolean = false,
    val lowMemoryWarning: Boolean = false,
    val availableTools: List<ToolCapabilityHint> = emptyList(),
    val recentUserMessages: List<String> = emptyList(),
    val recentToolNames: List<String> = emptyList()
)

/**
 * Privacy-safe structured routing audit record (NEVER contains full user message, API keys, or private args).
 */
data class RoutingDecision(
    val requestedMode: ModelRoutingMode,
    val target: ExecutionRouteTarget,
    val selectedProviderLabel: String, // LOCAL_RULE, LOCAL_LLM, CLOUD_LLM, NONE
    val actualModelName: String,
    val complexity: TaskComplexity,
    val reasonCode: String,
    val didFallback: Boolean = false,
    val fallbackReasonCode: String? = null,
    val networkAvailable: Boolean = true,
    val localModelState: ModelAvailabilityState = ModelAvailabilityState.NOT_INSTALLED,
    val cloudConfigured: Boolean = false
)

data class FallbackEvaluation(
    val allowCloudFallback: Boolean,
    val reasonCode: String
)

/**
 * Deterministic, explainable, pure-JVM Hybrid Model Router (Phase 3.7 & Phase 3.7.1 Section 6).
 *
 * Architectural role:
 * - Decides WHICH target is best suited given structured task features, registered tools,
 *   model capabilities, and bounded multi-turn context.
 * - Works alongside [ModelRoutingPolicy] (which enforces whether Cloud is permitted) and NEVER
 *   substitutes for [SecureToolExecutor]'s permission/schema/approval checks.
 * - Conservative on ambiguous or high-risk write/delete requests: in strict [ModelRoutingMode.LOCAL]
 *   (or unauthorized [ModelRoutingMode.LOCAL_FIRST]), unsupported write/destructive tasks are explicitly
 *   blocked (`LOCAL_WRITE_UNSUPPORTED`) rather than letting an on-device model hallucinate success.
 */
class HybridModelRouter {

    fun extractFeatures(
        userMessage: String,
        estimatedContextChars: Int = userMessage.length,
        localModelMaxContextChars: Int = 8_000,
        availableTools: List<ToolCapabilityHint> = emptyList(),
        recentUserMessages: List<String> = emptyList(),
        recentToolNames: List<String> = emptyList()
    ): TaskClassificationFeatures {
        val text = userMessage.trim()
        val lower = text.lowercase()

        val currentDomains = detectDomains(lower, availableTools)
        val hasPronounOrEllipsis = ELLIPTICAL_CUES.any { lower.contains(it) }
        val isShortElliptical = (text.length <= 24 && hasPronounOrEllipsis) ||
            (recentUserMessages.isNotEmpty() && hasPronounOrEllipsis && currentDomains.isEmpty())

        val inheritedDomains = if (isShortElliptical && currentDomains.isEmpty()) {
            val fromTools = detectDomainsFromToolNames(recentToolNames)
            if (fromTools.isNotEmpty()) {
                fromTools
            } else {
                recentUserMessages.lastOrNull()?.let { detectDomains(it.lowercase(), availableTools) }.orEmpty()
            }
        } else {
            emptySet()
        }
        val effectiveDomains = currentDomains + inheritedDomains

        val hasDelete = DESTRUCTIVE_DELETE_PATTERNS.any { it.containsMatchIn(lower) }
        val hasMutatingWrite = MUTATING_WRITE_PATTERNS.any { it.containsMatchIn(lower) }
        val hasAnalysisOrPlanning = ANALYTICAL_PLANNING_PATTERNS.any { it.containsMatchIn(lower) }
        val hasReadQuery = READ_QUERY_PATTERNS.any { it.containsMatchIn(lower) }
        val hasTextTransform = TEXT_TRANSFORM_PATTERNS.any { it.containsMatchIn(lower) }

        val requiresWrite = hasDelete || hasMutatingWrite

        return TaskClassificationFeatures(
            referencedDomains = effectiveDomains,
            hasDestructiveOrDeleteIntent = hasDelete,
            hasMutatingWriteIntent = hasMutatingWrite,
            hasAnalyticalOrPlanningIntent = hasAnalysisOrPlanning,
            hasReadQueryIntent = hasReadQuery,
            hasTextTransformIntent = hasTextTransform,
            isEllipticalFollowUp = isShortElliptical && (recentUserMessages.isNotEmpty() || recentToolNames.isNotEmpty()),
            requiresWriteOrDestructiveCapability = requiresWrite,
            exceedsLocalContextBudget = estimatedContextChars > localModelMaxContextChars
        )
    }

    fun classifyTaskComplexity(
        userMessage: String,
        estimatedContextChars: Int = userMessage.length,
        localModelMaxContextChars: Int = 8_000,
        availableTools: List<ToolCapabilityHint> = emptyList(),
        recentUserMessages: List<String> = emptyList(),
        recentToolNames: List<String> = emptyList()
    ): TaskComplexity {
        val features = extractFeatures(
            userMessage = userMessage,
            estimatedContextChars = estimatedContextChars,
            localModelMaxContextChars = localModelMaxContextChars,
            availableTools = availableTools,
            recentUserMessages = recentUserMessages,
            recentToolNames = recentToolNames
        )
        return classifyFromFeatures(userMessage, features)
    }

    private fun classifyFromFeatures(userMessage: String, f: TaskClassificationFeatures): TaskComplexity {
        val lower = userMessage.trim().lowercase()
        val domainCount = f.referencedDomains.size

        // 1. Explicit pure text transform (no business APP domain referenced, no write/delete intent)
        val startsWithPureTextTransform = PURE_TEXT_TRANSFORM_PREFIXES.any { lower.startsWith(it) } ||
            (lower.contains("这段文字") && f.hasTextTransformIntent)
        if (startsWithPureTextTransform && domainCount == 0 && !f.requiresWriteOrDestructiveCapability && !f.exceedsLocalContextBudget) {
            return TaskComplexity.SUMMARIZE_OR_TRANSLATE
        }

        // 2. Multi-APP collaboration (2+ domains with planning, analysis, or write/delete)
        if (domainCount >= 2 && (f.hasAnalyticalOrPlanningIntent || f.requiresWriteOrDestructiveCapability)) {
            return TaskComplexity.MULTI_APP_COLLABORATION
        }

        // 3. Any write, edit, reschedule, cancel, clear, delete, complex analysis/planning, or oversized context
        if (f.requiresWriteOrDestructiveCapability || f.hasAnalyticalOrPlanningIntent || f.exceedsLocalContextBudget) {
            return TaskComplexity.COMPLEX_PLANNING_OR_WRITE
        }

        // 4. Multi-APP read query (e.g. "列出我的待办和日程")
        if (domainCount >= 2) {
            return TaskComplexity.MULTI_APP_READ
        }

        // 5. Elliptical multi-turn follow-up referencing prior context without explicit clear read-only command
        if (f.isEllipticalFollowUp && !f.hasReadQueryIntent && !f.hasTextTransformIntent) {
            return TaskComplexity.AMBIGUOUS_OR_ELLIPTICAL
        }

        // 6. Single-APP read query (e.g. "今天有哪些日程", "查看未完成待办", "搜索我的笔记")
        if (domainCount == 1 && (f.hasReadQueryIntent || f.hasTextTransformIntent)) {
            return TaskComplexity.SIMPLE_READ_TOOL
        }

        // 7. Single-APP mention without clear read-only verb -> treat conservatively as ambiguous if elliptical or short imperative
        if (domainCount == 1 && f.isEllipticalFollowUp) {
            return TaskComplexity.AMBIGUOUS_OR_ELLIPTICAL
        }

        // 8. General summarization / translation / paraphrase
        if (f.hasTextTransformIntent) {
            return TaskComplexity.SUMMARIZE_OR_TRANSLATE
        }

        // 9. Simple general chat
        return TaskComplexity.SIMPLE_CHAT
    }

    fun route(ctx: RoutingContext): RoutingDecision {
        val features = extractFeatures(
            userMessage = ctx.userMessage,
            estimatedContextChars = ctx.estimatedContextChars,
            localModelMaxContextChars = ctx.localModelMaxContextChars,
            availableTools = ctx.availableTools,
            recentUserMessages = ctx.recentUserMessages,
            recentToolNames = ctx.recentToolNames
        )
        val complexity = classifyFromFeatures(ctx.userMessage, features)
        val localReady = ctx.localModelInstalled &&
            ctx.localModelState == ModelAvailabilityState.READY &&
            !ctx.lowMemoryWarning
        val cloudUsable = ctx.cloudConfigured && ctx.networkAvailable && !ctx.privacyRequiresLocalOnly
        val localName = ctx.localModelName?.ifBlank { "Local LLM" } ?: "Local LLM"
        val cloudName = ctx.cloudModelName?.ifBlank { "Cloud LLM" } ?: "Cloud LLM"

        // Deterministic local rules always run free & fast!
        if (ctx.hasDeterministicRule) {
            return RoutingDecision(
                requestedMode = ctx.mode,
                target = ExecutionRouteTarget.LOCAL_RULE,
                selectedProviderLabel = "LOCAL_RULE",
                actualModelName = ctx.deterministicRuleId ?: "local-rule",
                complexity = complexity,
                reasonCode = "DETERMINISTIC_LOCAL_RULE",
                networkAvailable = ctx.networkAvailable,
                localModelState = ctx.localModelState,
                cloudConfigured = ctx.cloudConfigured
            )
        }

        val requiresUnsupportedLocalWrite = features.requiresWriteOrDestructiveCapability && !ctx.localModelSupportsWriteTools

        return when (ctx.mode) {
            ModelRoutingMode.CLOUD -> {
                if (ctx.privacyRequiresLocalOnly) {
                    blocked(ctx, complexity, "PRIVACY_REQUIRES_LOCAL_ONLY")
                } else if (!ctx.cloudConfigured) {
                    blocked(ctx, complexity, "CLOUD_NOT_CONFIGURED")
                } else if (!ctx.networkAvailable) {
                    blocked(ctx, complexity, "CLOUD_OFFLINE")
                } else {
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.CLOUD_LLM,
                        selectedProviderLabel = "CLOUD_LLM",
                        actualModelName = cloudName,
                        complexity = complexity,
                        reasonCode = "CLOUD_MODE_SELECTED",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                }
            }

            ModelRoutingMode.LOCAL -> {
                // STRICT LOCAL MODE: NEVER fall back to Cloud under ANY circumstance!
                // Conservative safety: refuse unsupported write/destructive tasks upfront so a small local LLM
                // cannot hallucinate that a note/todo/event was created, modified, or deleted!
                if (!ctx.localModelInstalled) {
                    blocked(ctx, complexity, "LOCAL_MODEL_NOT_INSTALLED")
                } else if (ctx.localModelState != ModelAvailabilityState.READY) {
                    blocked(ctx, complexity, "LOCAL_MODEL_NOT_READY:${ctx.localModelState.name}")
                } else if (ctx.lowMemoryWarning) {
                    blocked(ctx, complexity, "LOCAL_LOW_MEMORY")
                } else if (features.exceedsLocalContextBudget) {
                    blocked(ctx, complexity, "LOCAL_CONTEXT_LIMIT_EXCEEDED")
                } else if (requiresUnsupportedLocalWrite) {
                    blocked(ctx, complexity, "LOCAL_WRITE_UNSUPPORTED")
                } else {
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.LOCAL_LLM,
                        selectedProviderLabel = "LOCAL_LLM",
                        actualModelName = localName,
                        complexity = complexity,
                        reasonCode = "LOCAL_MODE_STRICT",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                }
            }

            ModelRoutingMode.AUTO -> {
                val fitsLocalCapability = when (complexity) {
                    TaskComplexity.SIMPLE_CHAT,
                    TaskComplexity.SUMMARIZE_OR_TRANSLATE -> !features.exceedsLocalContextBudget
                    TaskComplexity.SIMPLE_READ_TOOL ->
                        ctx.localModelSupportsTools && !features.exceedsLocalContextBudget
                    TaskComplexity.MULTI_APP_READ,
                    TaskComplexity.COMPLEX_PLANNING_OR_WRITE,
                    TaskComplexity.MULTI_APP_COLLABORATION,
                    TaskComplexity.AMBIGUOUS_OR_ELLIPTICAL -> false
                }

                if (fitsLocalCapability && localReady) {
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.LOCAL_LLM,
                        selectedProviderLabel = "LOCAL_LLM",
                        actualModelName = localName,
                        complexity = complexity,
                        reasonCode = "AUTO_ON_DEVICE_SUITABLE",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else if (cloudUsable) {
                    val fallbackFromLocal = fitsLocalCapability && !localReady
                    val reason = when {
                        !fitsLocalCapability -> "AUTO_COMPLEX_OR_WRITE_CLOUD"
                        !ctx.localModelInstalled -> "AUTO_LOCAL_NOT_INSTALLED_CLOUD"
                        else -> "AUTO_LOCAL_UNAVAILABLE_CLOUD"
                    }
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.CLOUD_LLM,
                        selectedProviderLabel = "CLOUD_LLM",
                        actualModelName = cloudName,
                        complexity = complexity,
                        reasonCode = reason,
                        didFallback = fallbackFromLocal,
                        fallbackReasonCode = if (fallbackFromLocal) "LOCAL_MODEL_${ctx.localModelState.name}" else null,
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else if (localReady && !features.exceedsLocalContextBudget && !requiresUnsupportedLocalWrite) {
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.LOCAL_LLM,
                        selectedProviderLabel = "LOCAL_LLM",
                        actualModelName = localName,
                        complexity = complexity,
                        reasonCode = if (ctx.privacyRequiresLocalOnly) "AUTO_PRIVACY_LOCAL_ONLY" else "AUTO_CLOUD_UNAVAILABLE_LOCAL",
                        didFallback = !fitsLocalCapability,
                        fallbackReasonCode = if (!ctx.networkAvailable) "CLOUD_OFFLINE" else if (!ctx.cloudConfigured) "CLOUD_NOT_CONFIGURED" else "PRIVACY_LOCAL_ONLY",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else {
                    val blockReason = when {
                        requiresUnsupportedLocalWrite && (ctx.privacyRequiresLocalOnly || !cloudUsable) -> "LOCAL_WRITE_UNSUPPORTED"
                        ctx.privacyRequiresLocalOnly -> "PRIVACY_BLOCKS_CLOUD_AND_LOCAL_UNAVAILABLE"
                        !ctx.cloudConfigured && !ctx.localModelInstalled -> "NO_LOCAL_OR_CLOUD_MODEL_READY"
                        !ctx.networkAvailable -> "CLOUD_OFFLINE_AND_LOCAL_UNAVAILABLE"
                        else -> "NO_SUITABLE_MODEL_AVAILABLE"
                    }
                    blocked(ctx, complexity, blockReason)
                }
            }

            ModelRoutingMode.LOCAL_FIRST -> {
                val canRunLocally = localReady && !features.exceedsLocalContextBudget &&
                    !requiresUnsupportedLocalWrite &&
                    (complexity != TaskComplexity.SIMPLE_READ_TOOL || ctx.localModelSupportsTools)
                val needsCloudBecauseComplexOrWrite =
                    requiresUnsupportedLocalWrite ||
                        complexity == TaskComplexity.MULTI_APP_COLLABORATION ||
                        complexity == TaskComplexity.COMPLEX_PLANNING_OR_WRITE ||
                        complexity == TaskComplexity.MULTI_APP_READ ||
                        complexity == TaskComplexity.AMBIGUOUS_OR_ELLIPTICAL

                if (canRunLocally && !needsCloudBecauseComplexOrWrite) {
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.LOCAL_LLM,
                        selectedProviderLabel = "LOCAL_LLM",
                        actualModelName = localName,
                        complexity = complexity,
                        reasonCode = "LOCAL_FIRST_ON_DEVICE",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else if (ctx.allowCloudFallbackInLocalFirst && cloudUsable) {
                    val fbReason = when {
                        !ctx.localModelInstalled -> "LOCAL_MODEL_NOT_INSTALLED"
                        ctx.localModelState != ModelAvailabilityState.READY -> "LOCAL_MODEL_${ctx.localModelState.name}"
                        ctx.lowMemoryWarning -> "LOCAL_LOW_MEMORY"
                        features.exceedsLocalContextBudget -> "LOCAL_CONTEXT_EXCEEDED"
                        needsCloudBecauseComplexOrWrite -> "LOCAL_CAPABILITY_EXCEEDED"
                        else -> "LOCAL_UNAVAILABLE"
                    }
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.CLOUD_LLM,
                        selectedProviderLabel = "CLOUD_LLM",
                        actualModelName = cloudName,
                        complexity = complexity,
                        reasonCode = "LOCAL_FIRST_AUTHORIZED_CLOUD_FALLBACK",
                        didFallback = true,
                        fallbackReasonCode = fbReason,
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else if (canRunLocally) {
                    // Read-only or non-write multi-app/analysis task when cloud fallback is unauthorized:
                    // run best-effort on-device with ZERO cloud calls!
                    RoutingDecision(
                        requestedMode = ctx.mode,
                        target = ExecutionRouteTarget.LOCAL_LLM,
                        selectedProviderLabel = "LOCAL_LLM",
                        actualModelName = localName,
                        complexity = complexity,
                        reasonCode = "LOCAL_FIRST_STAY_LOCAL_NO_CLOUD_AUTH",
                        networkAvailable = ctx.networkAvailable,
                        localModelState = ctx.localModelState,
                        cloudConfigured = ctx.cloudConfigured
                    )
                } else {
                    val reason = when {
                        ctx.privacyRequiresLocalOnly -> "PRIVACY_BLOCKS_CLOUD_FALLBACK"
                        !ctx.allowCloudFallbackInLocalFirst && requiresUnsupportedLocalWrite -> "CLOUD_FALLBACK_NOT_AUTHORIZED"
                        !ctx.allowCloudFallbackInLocalFirst -> "CLOUD_FALLBACK_NOT_AUTHORIZED"
                        requiresUnsupportedLocalWrite -> "LOCAL_WRITE_UNSUPPORTED"
                        !ctx.cloudConfigured -> "CLOUD_NOT_CONFIGURED"
                        !ctx.networkAvailable -> "CLOUD_OFFLINE"
                        else -> "LOCAL_MODEL_UNAVAILABLE"
                    }
                    blocked(ctx, complexity, reason)
                }
            }
        }
    }

    /**
     * Phase 3.7 Section 9.1 & Phase 3.7.1 Section 4: Safe post-failure Cloud fallback gate.
     * STRICTLY forbids replaying to Cloud if ANY side-effect tool was triggered, outcome is uncertain,
     * visible output was already streamed, privacy requires local-only, or mode is strict LOCAL!
     */
    fun evaluateFallbackAfterLocalFailure(
        mode: ModelRoutingMode,
        allowCloudFallbackInLocalFirst: Boolean,
        hadSideEffects: Boolean,
        hasUncertainWrite: Boolean,
        producedVisibleOutput: Boolean,
        privacyRequiresLocalOnly: Boolean,
        cloudConfigured: Boolean,
        networkAvailable: Boolean
    ): FallbackEvaluation {
        if (mode == ModelRoutingMode.LOCAL) {
            return FallbackEvaluation(false, "STRICT_LOCAL_MODE_NO_FALLBACK")
        }
        if (hadSideEffects || hasUncertainWrite) {
            return FallbackEvaluation(false, "FALLBACK_BLOCKED_SIDE_EFFECTS_OR_UNCERTAIN")
        }
        if (producedVisibleOutput) {
            return FallbackEvaluation(false, "FALLBACK_BLOCKED_PARTIAL_OUTPUT_ALREADY_EMITTED")
        }
        if (privacyRequiresLocalOnly) {
            return FallbackEvaluation(false, "FALLBACK_BLOCKED_PRIVACY_POLICY")
        }
        if (mode == ModelRoutingMode.LOCAL_FIRST && !allowCloudFallbackInLocalFirst) {
            return FallbackEvaluation(false, "FALLBACK_NOT_AUTHORIZED_BY_USER")
        }
        if (!cloudConfigured) {
            return FallbackEvaluation(false, "CLOUD_NOT_CONFIGURED")
        }
        if (!networkAvailable) {
            return FallbackEvaluation(false, "CLOUD_OFFLINE")
        }
        return FallbackEvaluation(true, "SAFE_PRE_SIDE_EFFECT_CLOUD_FALLBACK")
    }

    private fun detectDomains(lower: String, availableTools: List<ToolCapabilityHint>): Set<String> {
        val out = mutableSetOf<String>()
        if (DOMAIN_NOTES_CUES.any { lower.contains(it) }) out.add("notes")
        if (DOMAIN_TODO_CUES.any { lower.contains(it) }) out.add("todo")
        if (DOMAIN_CALENDAR_CUES.any { lower.contains(it) }) out.add("calendar")
        // Also inspect any registered non-built-in app domains generically by appId suffix
        for (tool in availableTools) {
            val suffix = tool.appId.substringAfterLast('.').lowercase()
            if (suffix.length >= 3 && suffix !in setOf("notes", "todo", "calendar") && lower.contains(suffix)) {
                out.add(suffix)
            }
        }
        return out
    }

    private fun detectDomainsFromToolNames(toolNames: List<String>): Set<String> {
        val out = mutableSetOf<String>()
        for (name in toolNames) {
            val l = name.lowercase()
            if (l.contains("note")) out.add("notes")
            if (l.contains("todo")) out.add("todo")
            if (l.contains("calendar") || l.contains("event")) out.add("calendar")
        }
        return out
    }

    private fun blocked(ctx: RoutingContext, complexity: TaskComplexity, reasonCode: String): RoutingDecision =
        RoutingDecision(
            requestedMode = ctx.mode,
            target = ExecutionRouteTarget.BLOCKED,
            selectedProviderLabel = "NONE",
            actualModelName = "",
            complexity = complexity,
            reasonCode = reasonCode,
            networkAvailable = ctx.networkAvailable,
            localModelState = ctx.localModelState,
            cloudConfigured = ctx.cloudConfigured
        )

    companion object {
        private val DOMAIN_NOTES_CUES = listOf("笔记", "备忘", "备忘录", "note", "notes", "memo")
        private val DOMAIN_TODO_CUES = listOf("待办", "任务", "清单", "todo", "todos", "to-do", "task", "tasks")
        private val DOMAIN_CALENDAR_CUES = listOf(
            "日程", "日历", "行程", "会议", "约会", "什么安排", "哪些安排", "有什么安排", "有哪些安排",
            "calendar", "schedule", "event", "events", "meeting", "meetings", "appointment"
        )

        private val PURE_TEXT_TRANSFORM_PREFIXES = listOf(
            "帮我总结", "请总结", "总结一下", "总结这段", "概括这段",
            "翻译", "帮我翻译", "请翻译", "将这段", "把这段",
            "summarize this", "summarize the following", "translate this", "translate the following", "paraphrase"
        )

        private val DESTRUCTIVE_DELETE_PATTERNS = listOf(
            Regex("(删除|删掉|删了|移除|清空|清除|取消|作废|去掉)"),
            Regex("\\b(delete|remove|clear|cancel|drop|wipe|erase|purge)\\b")
        )

        private val MUTATING_WRITE_PATTERNS = listOf(
            Regex("(创建|新建|添加|新增|写入|保存|记一条|记录一下|(?<!日程|行程|时间|工作|会议|什么|哪些|啥|下午的|上午的|今天的|明天的)安排|预约|加入日历|修改|更改|改成|改到|调整|推迟|提前|挪到|移到|更新|编辑|完成待办|标记完成|标记为已完成|标记已完成|勾选)"),
            Regex("\\b(create|add|new\\s+(note|todo|task|event|meeting)|save|schedule|book|update|edit|modify|reschedule|postpone|move\\s+.*\\s+to|change\\s+.*\\s+to|complete\\s+(todo|task|it|this)|mark\\s+.*(done|completed))\\b")
        )

        private val ANALYTICAL_PLANNING_PATTERNS = listOf(
            Regex("(制定|规划|工作计划|周计划|项目进度|分析|评估|对比|综合|联合作业|联合|方案|建议|策略|排期)"),
            Regex("\\b(plan\\s+my|weekly\\s+plan|work\\s+plan|analyze|analysis|project\\s+progress|evaluate|compare|comprehensive|strategy|prioritize)\\b")
        )

        private val READ_QUERY_PATTERNS = listOf(
            Regex("(查询|查看|搜索|查找|列出|看看|显示|有哪些|有什么|多少|今天|明天|本周|这周|下周|未完成|已完成)"),
            Regex("\\b(list|show|find|search|get|check|view|query|what|today|tomorrow|pending|upcoming|remaining)\\b")
        )

        private val TEXT_TRANSFORM_PATTERNS = listOf(
            Regex("(总结|摘要|概括|翻译|译成|译为|润色|改写)"),
            Regex("\\b(summarize|summary|translate|translation|paraphrase|rewrite)\\b")
        )

        private val ELLIPTICAL_CUES = listOf(
            "这个", "那个", "这条", "那条", "它", "刚才", "上面", "上一个", "继续", "顺便", "同样",
            "this one", "that one", " it", "that event", "that note", "that todo", "also "
        )
    }
}
