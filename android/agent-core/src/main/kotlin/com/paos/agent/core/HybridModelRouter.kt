package com.paos.agent.core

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
    COMPLEX_PLANNING_OR_WRITE,
    MULTI_APP_COLLABORATION
}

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
    val localModelMaxContextChars: Int = 8_000,
    val cloudConfigured: Boolean = false,
    val cloudModelName: String? = null,
    val networkAvailable: Boolean = true,
    val estimatedContextChars: Int = userMessage.length,
    val privacyRequiresLocalOnly: Boolean = false,
    val lowMemoryWarning: Boolean = false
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
 * Deterministic, explainable, pure-JVM Hybrid Model Router (Phase 3.7 Section 8 & Section 9.1).
 *
 * Security & Behavioral Guarantees:
 * - Zero cloud calls needed to decide routing.
 * - [ModelRoutingMode.CLOUD]: preserves existing cloud-first behavior.
 * - [ModelRoutingMode.LOCAL]: strictly local (Rule or Local LLM ONLY); NEVER silently falls back to Cloud!
 * - [ModelRoutingMode.AUTO]: uses deterministic rules -> on-device LLM for simple chat/summarize/translate/
 *   simple single-APP read queries -> Cloud LLM for complex planning, writes, multi-APP collaboration,
 *   oversized context, or when local model is unavailable (subject to privacy & cloud readiness).
 * - [ModelRoutingMode.LOCAL_FIRST]: prefers Rule/Local LLM; falls back to Cloud ONLY when
 *   `allowCloudFallbackInLocalFirst == true`, `!privacyRequiresLocalOnly`, `cloudConfigured`, and `networkAvailable`.
 * - [evaluateFallbackAfterLocalFailure]: strictly forbids automatic Cloud fallback whenever ANY tool
 *   with side effects was dispatched or outcome is uncertain (`hadSideEffects || hasUncertainWrite`).
 */
class HybridModelRouter {

    fun classifyTaskComplexity(
        userMessage: String,
        estimatedContextChars: Int = userMessage.length,
        localModelMaxContextChars: Int = 8_000
    ): TaskComplexity {
        val text = userMessage.trim()
        val lower = text.lowercase()

        // Explicit pure text summarize / translate / paraphrase requests without multi-app write cues
        val startsWithTextTransform = listOf(
            "帮我总结", "请总结", "总结一下", "总结这段", "概括这段", "翻译", "帮我翻译", "请翻译", "将这段", "把这段",
            "summarize this", "summarize the following", "translate this", "translate the following", "paraphrase"
        ).any { lower.startsWith(it) || lower.contains("这段文字") && (lower.contains("总结") || lower.contains("翻译")) }

        // Count distinct business APP domains referenced in the request
        val mentionsNotes = listOf("笔记", "备忘", "note", "notes").any { lower.contains(it) }
        val mentionsTodo = listOf("待办", "todo", "todos", "to-do").any { lower.contains(it) }
        val mentionsCalendar = listOf("日程", "日历", "行程", "会议", "calendar", "schedule", "event", "meeting").any { lower.contains(it) }
        val domainCount = listOf(mentionsNotes, mentionsTodo, mentionsCalendar).count { it }

        if (startsWithTextTransform && domainCount == 0 && estimatedContextChars <= localModelMaxContextChars) {
            return TaskComplexity.SUMMARIZE_OR_TRANSLATE
        }

        val requestsWriteAction = listOf(
            "创建", "新建", "添加", "写入", "保存笔记", "保存一条", "记一条", "帮我安排", "安排一个", "预约",
            "修改日程", "更新日程", "修改笔记", "完成待办", "标记完成", "标记为已完成", "标记已完成", "加入日历",
            "create ", "add a ", "add to ", "new note", "new todo", "new event", "save a note",
            "schedule ", "book ", "update event", "edit event", "complete todo", "mark todo", "mark as completed"
        ).any { lower.contains(it) }

        val requestsComplexPlanning = listOf(
            "制定", "规划", "工作计划", "周计划", "联合", "综合分析", "对比分析", "架构设计",
            "plan my", "weekly plan", "work plan", "comprehensive", "compare and analyze"
        ).any { lower.contains(it) }

        if (domainCount >= 2 && (requestsComplexPlanning || requestsWriteAction)) {
            return TaskComplexity.MULTI_APP_COLLABORATION
        }
        if (requestsWriteAction || requestsComplexPlanning || estimatedContextChars > localModelMaxContextChars) {
            return TaskComplexity.COMPLEX_PLANNING_OR_WRITE
        }
        if (domainCount == 1) {
            val isReadQuery = listOf(
                "查询", "查看", "搜索", "查找", "列出", "有哪些", "今天", "明天", "总结",
                "list", "show", "find", "search", "get", "what", "today", "tomorrow", "check", "summarize"
            ).any { lower.contains(it) }
            if (isReadQuery) {
                return TaskComplexity.SIMPLE_READ_TOOL
            }
        }
        val isSummarizeOrTranslate = listOf(
            "总结", "摘要", "概括", "翻译", "译成", "译为", "润色",
            "summarize", "summary", "translate", "translation", "paraphrase"
        ).any { lower.contains(it) }
        if (isSummarizeOrTranslate) {
            return TaskComplexity.SUMMARIZE_OR_TRANSLATE
        }
        return TaskComplexity.SIMPLE_CHAT
    }

    fun route(ctx: RoutingContext): RoutingDecision {
        val complexity = classifyTaskComplexity(
            userMessage = ctx.userMessage,
            estimatedContextChars = ctx.estimatedContextChars,
            localModelMaxContextChars = ctx.localModelMaxContextChars
        )
        val localReady = ctx.localModelInstalled &&
            ctx.localModelState == ModelAvailabilityState.READY &&
            !ctx.lowMemoryWarning
        val cloudUsable = ctx.cloudConfigured && ctx.networkAvailable && !ctx.privacyRequiresLocalOnly
        val localName = ctx.localModelName?.ifBlank { "Local LLM" } ?: "Local LLM"
        val cloudName = ctx.cloudModelName?.ifBlank { "Cloud LLM" } ?: "Cloud LLM"

        // Deterministic local rules (e.g., local memory listing, explicit local-only commands) always run free & fast
        // in LOCAL, LOCAL_FIRST, and AUTO modes!
        if (ctx.hasDeterministicRule && ctx.mode != ModelRoutingMode.CLOUD) {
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

        return when (ctx.mode) {
            ModelRoutingMode.CLOUD -> {
                if (ctx.hasDeterministicRule) {
                    RoutingDecision(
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
                if (!ctx.localModelInstalled) {
                    blocked(ctx, complexity, "LOCAL_MODEL_NOT_INSTALLED")
                } else if (ctx.localModelState != ModelAvailabilityState.READY) {
                    blocked(ctx, complexity, "LOCAL_MODEL_NOT_READY:${ctx.localModelState.name}")
                } else if (ctx.lowMemoryWarning) {
                    blocked(ctx, complexity, "LOCAL_LOW_MEMORY")
                } else if (ctx.estimatedContextChars > ctx.localModelMaxContextChars) {
                    blocked(ctx, complexity, "LOCAL_CONTEXT_LIMIT_EXCEEDED")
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
                    TaskComplexity.SUMMARIZE_OR_TRANSLATE -> ctx.estimatedContextChars <= ctx.localModelMaxContextChars
                    TaskComplexity.SIMPLE_READ_TOOL ->
                        ctx.localModelSupportsTools && ctx.estimatedContextChars <= ctx.localModelMaxContextChars
                    TaskComplexity.COMPLEX_PLANNING_OR_WRITE,
                    TaskComplexity.MULTI_APP_COLLABORATION -> false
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
                } else if (localReady && ctx.estimatedContextChars <= ctx.localModelMaxContextChars) {
                    // Cloud offline/unconfigured/privacy-restricted, but local model is ready -> serve locally!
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
                        ctx.privacyRequiresLocalOnly -> "PRIVACY_BLOCKS_CLOUD_AND_LOCAL_UNAVAILABLE"
                        !ctx.cloudConfigured && !ctx.localModelInstalled -> "NO_LOCAL_OR_CLOUD_MODEL_READY"
                        !ctx.networkAvailable -> "CLOUD_OFFLINE_AND_LOCAL_UNAVAILABLE"
                        else -> "NO_SUITABLE_MODEL_AVAILABLE"
                    }
                    blocked(ctx, complexity, blockReason)
                }
            }

            ModelRoutingMode.LOCAL_FIRST -> {
                val canRunLocally = localReady && ctx.estimatedContextChars <= ctx.localModelMaxContextChars &&
                    (complexity != TaskComplexity.SIMPLE_READ_TOOL || ctx.localModelSupportsTools)
                val needsCloudBecauseWriteOrComplex =
                    complexity == TaskComplexity.MULTI_APP_COLLABORATION ||
                        complexity == TaskComplexity.COMPLEX_PLANNING_OR_WRITE

                if (canRunLocally && !needsCloudBecauseWriteOrComplex) {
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
                        ctx.estimatedContextChars > ctx.localModelMaxContextChars -> "LOCAL_CONTEXT_EXCEEDED"
                        needsCloudBecauseWriteOrComplex -> "LOCAL_CAPABILITY_EXCEEDED"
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
                    // User did NOT authorize cloud fallback (or offline/privacy-restricted); run best-effort on-device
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
                        !ctx.allowCloudFallbackInLocalFirst -> "CLOUD_FALLBACK_NOT_AUTHORIZED"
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
     * Phase 3.7 Section 9.1: Safe post-failure Cloud fallback gate.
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
}
