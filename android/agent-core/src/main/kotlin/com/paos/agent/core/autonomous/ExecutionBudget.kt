package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.TokenUsage

/**
 * Execution governance & budget configuration for complex autonomous tasks (Phase 3.9 Section 9).
 *
 * Security & termination invariants:
 * - Strictly monotonic: budgets NEVER expand dynamically during execution or replanning.
 * - Active duration excludes human approval / cloud-egress wait time.
 * - Detects repeated identical failures, consecutive failed steps, and no-progress loops.
 */
data class AutonomousExecutionBudgetConfig(
    val maxPlanSteps: Int = 20,
    val maxModelCalls: Int = 30,
    val maxToolCalls: Int = 50,
    val maxReplans: Int = 3,
    val maxActiveDurationMs: Long = 300_000L, // 5 minutes active time
    val maxConsecutiveFailedSteps: Int = 3,
    val maxRepeatedIdenticalFailures: Int = 2,
    val maxNoProgressSteps: Int = 3,
    val maxPlanRepairAttempts: Int = 1
) {
    init {
        require(maxPlanSteps in 1..50) { "maxPlanSteps must be in 1..50" }
        require(maxModelCalls >= 1) { "maxModelCalls must be >= 1" }
        require(maxToolCalls >= 0) { "maxToolCalls must be >= 0" }
        require(maxReplans >= 0) { "maxReplans must be >= 0" }
        require(maxActiveDurationMs >= 1_000L) { "maxActiveDurationMs must be >= 1000ms" }
    }

    /**
     * Phase 3.9.1 P2-03: Explicit user-approved budget extension on budget-exhausted resume ONLY.
     * Never invoked automatically during execution or replanning!
     */
    fun withExplicitUserExtension(extension: BudgetExtension): AutonomousExecutionBudgetConfig = copy(
        maxModelCalls = maxModelCalls + extension.extraModelCalls.coerceIn(0, 30),
        maxToolCalls = maxToolCalls + extension.extraToolCalls.coerceIn(0, 50),
        maxReplans = maxReplans + extension.extraReplans.coerceIn(0, 3),
        maxActiveDurationMs = maxActiveDurationMs + extension.extraActiveDurationMs.coerceIn(0L, 300_000L)
    )
}

/**
 * Explicit user-approved extra budget granted strictly on manual resume after budget exhaustion.
 */
data class BudgetExtension(
    val extraModelCalls: Int = 0,
    val extraToolCalls: Int = 0,
    val extraReplans: Int = 0,
    val extraActiveDurationMs: Long = 0L
)

sealed interface BudgetCheckResult {
    data object Allowed : BudgetCheckResult
    data class Exhausted(
        val budgetKind: String,
        val used: Long,
        val limit: Long,
        val message: String
    ) : BudgetCheckResult
}

/**
 * Mutable per-task execution governance tracker shared across planning, step execution,
 * replanning, and goal verification so a single logical task obeys one unified budget.
 */
class ExecutionBudgetTracker(
    val config: AutonomousExecutionBudgetConfig = AutonomousExecutionBudgetConfig(),
    initialModelCalls: Int = 0,
    initialToolCalls: Int = 0,
    initialReplans: Int = 0,
    initialActiveElapsedMs: Long = 0L,
    trackWallTime: Boolean = false
) {
    private val lock = Any()
    @Volatile var modelCallsUsed: Int = initialModelCalls
        private set
    @Volatile var toolCallsUsed: Int = initialToolCalls
        private set
    @Volatile var replansUsed: Int = initialReplans
        private set
    // Account for discovery, serialization, ledger and verification gaps without
    // adding model/tool durations twice. Replay-only trackers retain explicit billing.
    private val origin = if (trackWallTime) System.nanoTime() else null
    private val carriedMs = initialActiveElapsedMs
    private var excludedNs = 0L
    private var billedMs = initialActiveElapsedMs
    val activeElapsedMs: Long get() = synchronized(lock) {
        origin?.let {
            maxOf(billedMs, carriedMs + (System.nanoTime() - it - excludedNs) / 1_000_000L)
        } ?: billedMs
    }
    @Volatile var planningDurationMs: Long = 0L
        private set
    @Volatile var promptTokensUsed: Int = 0
        private set
    @Volatile var completionTokensUsed: Int = 0
        private set
    @Volatile var userConfirmationsCount: Int = 0
        private set
    @Volatile var consecutiveFailedSteps: Int = 0
        private set
    @Volatile var noProgressSteps: Int = 0
        private set

    private val failureSignatureCounts = mutableMapOf<String, Int>()

    fun remainingModelCalls(): Int = synchronized(lock) { (config.maxModelCalls - modelCallsUsed).coerceAtLeast(0) }
    fun remainingToolCalls(): Int = synchronized(lock) { (config.maxToolCalls - toolCallsUsed).coerceAtLeast(0) }
    fun remainingReplans(): Int = synchronized(lock) { (config.maxReplans - replansUsed).coerceAtLeast(0) }
    fun remainingActiveDurationMs(): Long = (config.maxActiveDurationMs - activeElapsedMs).coerceAtLeast(0L)

    /** A runtime turn can consume the planner's already-billed response without calling the model. */
    internal fun constrain(policy: AgentRunExecutionPolicy, step: Boolean = false): AgentRunExecutionPolicy {
        val prefetched = if (policy.initialPrefetchedModelResult == null) 0 else 1
        val turns = remainingModelCalls().coerceAtMost(Int.MAX_VALUE - prefetched) + prefetched
        return policy.copy(
            onUserWaitNs = { synchronized(lock) { excludedNs += it } },
            maxModelTurnsOverride = minOf(turns, policy.maxModelTurnsOverride ?: Int.MAX_VALUE, if (step) 6 else Int.MAX_VALUE),
            maxToolCallsOverride = minOf(remainingToolCalls(), policy.maxToolCallsOverride ?: Int.MAX_VALUE, if (step) 10 else Int.MAX_VALUE),
            maxRunActiveDurationMsOverride = minOf(remainingActiveDurationMs(), policy.maxRunActiveDurationMsOverride ?: Long.MAX_VALUE)
        )
    }

    internal fun recordRun(result: AgentRunResult) = synchronized(lock) {
        recordModelCalls(result.countedModelTurns)
        recordToolCalls(result.totalToolCalls)
        recordActiveDurationMs(result.activeElapsedMs)
        recordTokenUsage(result.usage?.promptTokens, result.usage?.completionTokens)
        recordUserConfirmations(result.userConfirmationsCount)
    }

    internal fun tokenUsage(): TokenUsage? = synchronized(lock) {
        if (promptTokensUsed == 0 && completionTokensUsed == 0) null
        else TokenUsage(promptTokensUsed, completionTokensUsed, promptTokensUsed + completionTokensUsed)
    }

    fun recordModelCalls(count: Int) = synchronized(lock) {
        if (count > 0) modelCallsUsed += count
    }

    fun recordToolCalls(count: Int) = synchronized(lock) {
        if (count > 0) toolCallsUsed += count
    }

    fun recordReplan() = synchronized(lock) {
        replansUsed += 1
    }

    fun recordActiveDurationMs(durationMs: Long) = synchronized(lock) {
        if (durationMs > 0L) billedMs += durationMs
    }

    fun recordPlanningDurationMs(durationMs: Long) = synchronized(lock) {
        if (durationMs > 0L) planningDurationMs += durationMs
    }

    fun recordTokenUsage(promptTokens: Int?, completionTokens: Int?) = synchronized(lock) {
        if (promptTokens != null && promptTokens > 0) promptTokensUsed += promptTokens
        if (completionTokens != null && completionTokens > 0) completionTokensUsed += completionTokens
    }

    fun recordUserConfirmations(count: Int) = synchronized(lock) {
        if (count > 0) userConfirmationsCount += count
    }

    fun recordStepProgress(madeProgress: Boolean, failed: Boolean, failureSignature: String? = null) = synchronized(lock) {
        if (madeProgress) {
            noProgressSteps = 0
        } else {
            noProgressSteps += 1
        }
        if (failed) {
            consecutiveFailedSteps += 1
            if (!failureSignature.isNullOrBlank()) {
                failureSignatureCounts[failureSignature] = (failureSignatureCounts[failureSignature] ?: 0) + 1
            }
        } else {
            consecutiveFailedSteps = 0
        }
    }

    fun canStartModelCall(): BudgetCheckResult = synchronized(lock) {
        if (modelCallsUsed >= config.maxModelCalls) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "MAX_MODEL_CALLS",
                used = modelCallsUsed.toLong(),
                limit = config.maxModelCalls.toLong(),
                message = "Execution budget exhausted: reached maximum model calls ($modelCallsUsed/${config.maxModelCalls})."
            )
        }
        val elapsed = activeElapsedMs
        if (elapsed >= config.maxActiveDurationMs) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "MAX_ACTIVE_DURATION_MS",
                used = elapsed,
                limit = config.maxActiveDurationMs,
                message = "Execution budget exhausted: reached maximum active duration (${elapsed / 1000}s/${config.maxActiveDurationMs / 1000}s)."
            )
        }
        return BudgetCheckResult.Allowed
    }

    fun canStartNextStep(): BudgetCheckResult = synchronized(lock) {
        val modelCheck = canStartModelCall()
        if (modelCheck is BudgetCheckResult.Exhausted) return modelCheck
        if (toolCallsUsed >= config.maxToolCalls) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "MAX_TOOL_CALLS",
                used = toolCallsUsed.toLong(),
                limit = config.maxToolCalls.toLong(),
                message = "Execution budget exhausted: reached maximum tool calls ($toolCallsUsed/${config.maxToolCalls})."
            )
        }
        if (consecutiveFailedSteps >= config.maxConsecutiveFailedSteps) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "CONSECUTIVE_STEP_FAILURES",
                used = consecutiveFailedSteps.toLong(),
                limit = config.maxConsecutiveFailedSteps.toLong(),
                message = "Stopped to prevent runaway failure loop: $consecutiveFailedSteps consecutive steps failed."
            )
        }
        val repeated = failureSignatureCounts.entries.firstOrNull { it.value >= config.maxRepeatedIdenticalFailures }
        if (repeated != null) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "REPEATED_IDENTICAL_FAILURE",
                used = repeated.value.toLong(),
                limit = config.maxRepeatedIdenticalFailures.toLong(),
                message = "Stopped to prevent infinite retry loop: identical failure '${repeated.key}' repeated ${repeated.value} times."
            )
        }
        if (noProgressSteps >= config.maxNoProgressSteps) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "NO_PROGRESS_DETECTED",
                used = noProgressSteps.toLong(),
                limit = config.maxNoProgressSteps.toLong(),
                message = "Stopped because the last $noProgressSteps steps made no verifiable progress."
            )
        }
        return BudgetCheckResult.Allowed
    }

    fun canReplan(): BudgetCheckResult {
        if (replansUsed >= config.maxReplans) {
            return BudgetCheckResult.Exhausted(
                budgetKind = "MAX_REPLANS",
                used = replansUsed.toLong(),
                limit = config.maxReplans.toLong(),
                message = "Execution budget exhausted: reached maximum replans ($replansUsed/${config.maxReplans})."
            )
        }
        // Replanning does not reset step failures or progress. Don't spend another model
        // call on a plan whose first pending step would immediately hit a stop condition.
        return canStartNextStep()
    }

    fun snapshot(): BudgetUsageSnapshot = BudgetUsageSnapshot(
        maxPlanSteps = config.maxPlanSteps,
        modelCallsUsed = modelCallsUsed,
        maxModelCalls = config.maxModelCalls,
        toolCallsUsed = toolCallsUsed,
        maxToolCalls = config.maxToolCalls,
        replansUsed = replansUsed,
        maxReplans = config.maxReplans,
        activeElapsedMs = activeElapsedMs,
        maxActiveDurationMs = config.maxActiveDurationMs,
        planningDurationMs = planningDurationMs,
        promptTokensUsed = promptTokensUsed,
        completionTokensUsed = completionTokensUsed,
        userConfirmationsCount = userConfirmationsCount
    )
}
