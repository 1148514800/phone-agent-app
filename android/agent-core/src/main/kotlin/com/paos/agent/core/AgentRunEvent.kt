package com.paos.agent.core

import com.paos.protocol.SideEffect

/**
 * Lightweight, privacy-safe real-time Agent execution event stream (Phase 3.4 Section 4).
 *
 * Security & honesty invariants:
 * - Every event maps 1-to-1 to an actual runtime lifecycle step (never simulated timers or fake plans).
 * - Never embeds API keys, full private tool arguments, raw tool outputs, or hidden reasoning_content.
 * - Consumers MUST filter by active `runId` / session generation so stale events never pollute UI state.
 */
sealed interface AgentRunEvent {
    val runId: String
    val timestampMs: Long
    val sequence: Long

    data class RunStarted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long
    ) : AgentRunEvent

    data class ModelStarted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val turn: Int,
        val streaming: Boolean
    ) : AgentRunEvent

    /**
     * Incremental assistant text chunk for live UI rendering ONLY.
     * MUST NOT be written to Logcat or diagnostics logs.
     */
    data class ModelTextDelta(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val turn: Int,
        val delta: String
    ) : AgentRunEvent

    data class ModelCompleted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val turn: Int,
        val toolCallCount: Int,
        val finishReason: String?
    ) : AgentRunEvent

    data class ToolCallPrepared(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String,
        val sideEffect: SideEffect
    ) : AgentRunEvent

    data class ToolApprovalRequired(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String,
        val sideEffect: SideEffect
    ) : AgentRunEvent

    data class ToolExecutionStarted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String
    ) : AgentRunEvent

    data class ToolExecutionCompleted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String,
        val status: String,
        val durationMs: Long,
        val outcomeUncertain: Boolean = false,
        val cloudEgressBlocked: Boolean = false
    ) : AgentRunEvent

    data class ToolBusinessRejected(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String,
        val reasonCode: String?,
        val durationMs: Long,
        val detailsEgressBlocked: Boolean = false
    ) : AgentRunEvent

    data class DataEgressRequired(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val toolCallId: String,
        val appId: String,
        val appName: String,
        val aapToolName: String,
        val dataScope: CloudEgressDataScope
    ) : AgentRunEvent

    data class RunCompleted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val totalModelTurns: Int,
        val totalToolCalls: Int,
        val hasUncertainWrite: Boolean
    ) : AgentRunEvent

    data class RunFailed(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val errorCode: String?,
        val hasUncertainWrite: Boolean
    ) : AgentRunEvent

    data class RunCancelled(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val hasUncertainWrite: Boolean
    ) : AgentRunEvent

    /** Phase 0.8: Generic foreground APP handoff pause (task is NOT completed; awaits user return & resume). */
    data class RunWaitingHandoff(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String?,
        val appId: String,
        val appName: String,
        val handoffTaskId: String,
        val resultTool: String,
        val stepId: String? = null
    ) : AgentRunEvent

    /** Phase 0.8: Autonomous plan step paused awaiting foreground handoff or user clarification. */
    data class PlanStepPaused(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val stepId: String,
        val stepIndex: Int,
        val totalSteps: Int,
        val status: String,
        val reasonCode: String? = null
    ) : AgentRunEvent

    // Phase 3.9 Autonomous Planning & Execution lifecycle events (privacy-safe, 1-to-1 with real execution).

    data class TaskRouted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val path: String, // FAST, SLOW
        val reasonCode: String
    ) : AgentRunEvent

    data class TaskEscalatedToSlowPath(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val reasonCode: String,
        val preservedToolCount: Int
    ) : AgentRunEvent

    data class PlanCreated(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val planRevision: Int,
        val goalSummary: String,
        val stepCount: Int,
        val stepIds: List<String>,
        val stepTitles: List<String>
    ) : AgentRunEvent

    data class PlanValidated(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val planRevision: Int,
        val valid: Boolean,
        val errorCode: String? = null
    ) : AgentRunEvent

    data class PlanStepStarted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val stepId: String,
        val stepIndex: Int,
        val totalSteps: Int,
        val stepTitle: String
    ) : AgentRunEvent

    data class PlanStepCompleted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val stepId: String,
        val stepIndex: Int,
        val totalSteps: Int,
        val status: String,
        val durationMs: Long
    ) : AgentRunEvent

    data class PlanStepFailed(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val stepId: String,
        val stepIndex: Int,
        val totalSteps: Int,
        val reasonCode: String?
    ) : AgentRunEvent

    data class PlanReplanned(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val newPlanRevision: Int,
        val replanCount: Int,
        val reasonCode: String,
        val stepCount: Int,
        val stepIds: List<String>,
        val stepTitles: List<String>
    ) : AgentRunEvent

    data class GoalVerificationStarted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val planRevision: Int
    ) : AgentRunEvent

    data class GoalVerified(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val verificationStatus: String,
        val evidenceCount: Int,
        val unverifiedReason: String? = null
    ) : AgentRunEvent

    data class TaskCheckpointSaved(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val planId: String,
        val planRevision: Int,
        val completedStepCount: Int,
        val totalStepCount: Int,
        val checkpointStatus: String
    ) : AgentRunEvent

    data class BudgetExhausted(
        override val runId: String,
        override val timestampMs: Long,
        override val sequence: Long,
        val taskId: String,
        val budgetKind: String,
        val used: Long,
        val limit: Long
    ) : AgentRunEvent
}
