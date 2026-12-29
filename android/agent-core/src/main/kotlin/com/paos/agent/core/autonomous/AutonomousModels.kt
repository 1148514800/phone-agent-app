package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.RunState
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolExecutionRecord
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
enum class TaskExecutionPath {
    FAST,
    SLOW,
    FAST_ESCALATED_TO_SLOW
}

@Serializable
enum class PlanStepStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    FAILED,
    SKIPPED,
    BLOCKED,
    CANCELLED,
    WAITING_HANDOFF,
    WAITING_CLARIFICATION
}

@Serializable
enum class GoalVerificationStatus {
    COMPLETED,
    PARTIALLY_COMPLETED,
    FAILED,
    CANCELLED,
    INTERRUPTED,
    WAITING_USER,
    WAITING_HANDOFF,
    UNVERIFIED
}

/**
 * Privacy-safe reference to a foreground APP handoff awaiting user action (Phase 0.8).
 * Never stores raw sensitive outputs.
 */
@Serializable
data class PendingHandoffRef(
    val appId: String,
    val appName: String,
    val targetGrantScopeKey: String,
    val handoffTaskId: String,
    val resultTool: String,
    val prepareTool: String,
    val stepId: String,
    val expiresAtMs: Long? = null,
    val cloudEgressBlocked: Boolean = false,
    val createdAtEpochMs: Long = System.currentTimeMillis()
)

/**
 * Privacy-safe per-item structural evidence metadata extracted from multi-item / multi-photo vision results
 * (Gallery 0.4 Section 7). Strictly stores structural codes & ISO fragments — NEVER raw prose!
 * Ensures uncertainties, conflicts, and confirmations stay isolated per business object / photo item!
 */
@Serializable
data class VisionEvidenceItemRef(
    val itemKey: String,
    val sourcePhotoToken: String? = null,
    val hasCompleteDate: Boolean = false,
    val hasIncompleteDate: Boolean = false,
    val hasCompleteDateTime: Boolean = false,
    val hasConflict: Boolean = false,
    val missingFieldCodes: Set<String> = emptySet(),
    val partialMonthDay: String? = null,
    val knownDate: String? = null,
    val knownTime: String? = null,
    val knownEndTime: String? = null,
    val knownZone: String? = null,
    /** Gallery 0.5 Section 2: Explicit vision item ID & privacy-safe title hash (zero raw prose) for exact object binding! */
    val visionItemId: String = itemKey,
    val itemTitleHash: String? = null,
    val sourcePhotoIndex: Int? = null
)

/**
 * Privacy-safe metadata reference to a completed vision/external capture source bound to a task (Phase 0.8 & 0.8.1 & Gallery 0.4).
 * Strictly stores IDs/versions/timestamps and structural uncertainty flags — NEVER raw sensitive vision text!
 */
@Serializable
data class VisionSourceRef(
    val handoffTaskId: String,
    val sourceId: String,
    val version: Int = 1,
    val appId: String,
    val targetGrantScopeKey: String,
    val resultTool: String,
    val stepId: String,
    val expiresAtMs: Long? = null,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
    val needsConfirmation: Boolean = false,
    /** Phase 0.8.1: Privacy-safe structural uncertainty metadata persisted across steps, replans, and restarts. */
    val hasGeneralUncertainty: Boolean = false,
    val injectionDetected: Boolean = false,
    val hasStructuredFields: Boolean = false,
    val hasCompleteDate: Boolean = false,
    val hasIncompleteDate: Boolean = false,
    val hasCompleteDateTime: Boolean = false,
    val missingFieldCodes: Set<String> = emptySet(),
    /** Optional structural month-day fragment (e.g. "12-28") when a date lacks a year — zero raw prose. */
    val partialMonthDay: String? = null,
    /** Generic capability flag: when true, downstream autonomous business writes from this visual evidence are disabled. */
    val readOnlyEvidenceOnly: Boolean = false,
    /** Gallery 0.4 Section 7: Per-item structural uncertainty & cross-photo conflict flags (zero raw prose). */
    val itemEvidence: List<VisionEvidenceItemRef> = emptyList(),
    val hasConflicts: Boolean = false,
    val subSourceVersions: Map<String, String> = emptyMap(),
    /** Gallery 0.5 Section 2: Distinguishes read-only discovery tools (search/similar/categories/duplicates) from read-only vision results. */
    val isDiscoveryOnly: Boolean = false
) {
    val versionToken: String
        get() = "$sourceId#v$version"
}

/**
 * Structured, privacy-safe field values explicitly extracted from user clarification replies (Phase 0.8.1 & Gallery 0.4).
 * Model guesses MUST NEVER be written here.
 */
@Serializable
data class ConfirmedFieldValues(
    val date: String? = null,
    val year: Int? = null,
    val startTime: String? = null,
    val endTime: String? = null,
    val timeZone: String? = null,
    val contentConfirmed: Boolean = false,
    val injectionConfirmed: Boolean = false,
    val versionDriftConfirmed: Boolean = false,
    val conflictResolved: Boolean = false,
    /** Gallery 0.5 Section 2: Concrete user-chosen conflict resolution value/photo index (generic "yes" alone is rejected!). */
    val resolvedConflictSourceIndex: Int? = null,
    val resolvedConflictValue: String? = null
)

/**
 * Structured pause descriptor when missing or ambiguous fields require explicit user clarification
 * before executing downstream writes (Phase 0.8 & 0.8.1 & Gallery 0.4).
 * Privacy invariant: [question] MUST be built from canonical field codes only — NEVER raw sensitive vision prose!
 */
@Serializable
data class PendingClarificationRef(
    val stepId: String,
    val question: String,
    val missingFields: List<String> = emptyList(),
    val relatedHandoffTaskIds: List<String> = emptyList(),
    val reasonCode: String = "CLARIFICATION_REQUIRED",
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val taskId: String = "",
    val boundSourceVersions: Map<String, String> = emptyMap(),
    val targetToolName: String? = null,
    val targetObjectId: String? = null,
    /** Gallery 0.4 Section 7: Optional per-item / per-object key isolating confirmations across multiple photos/events. */
    val targetItemKey: String? = null
)

/**
 * Explicit user-confirmed clarification bound to a specific task, step, vision source, result version,
 * optional item key, and confirmed field subset (Phase 0.8 & 0.8.1 & Gallery 0.4).
 * Model guesses MUST NEVER be recorded here.
 */
@Serializable
data class UserClarificationEntry(
    val clarificationId: String,
    val stepId: String,
    val userConfirmedText: String,
    val confirmedAtEpochMs: Long = System.currentTimeMillis(),
    val boundHandoffTaskIds: List<String> = emptyList(),
    val boundSourceIds: List<String> = emptyList(),
    val taskId: String = "",
    val boundSourceVersions: Map<String, String> = emptyMap(),
    val confirmedFields: Set<String> = emptySet(),
    val confirmedValues: ConfirmedFieldValues = ConfirmedFieldValues(),
    val supersededByVersionChange: Boolean = false,
    val targetItemKey: String? = null
)

/**
 * Privacy-safe record binding a committed business write to the exact vision source version(s)
 * active when it was committed (Phase 0.8.1 version isolation).
 */
@Serializable
data class CommittedVisionWriteRef(
    val logicalOperationId: String,
    val stepId: String,
    val appId: String,
    val aapToolName: String,
    val actionKind: BusinessActionKind,
    val businessObjectId: String? = null,
    val sourceVersions: Map<String, String> = emptyMap()
)

@Serializable
data class PlanStep(
    val stepId: String,
    val stepGoal: String,
    val dependencies: List<String> = emptyList(),
    val expectedOutcome: String = "",
    val successCriteria: String = "",
    /** Advisory tool aliases/names suggested by the planner; NEVER grants permissions. */
    val suggestedTools: List<String> = emptyList(),
    /** Optional advisory precondition for conditional branches (e.g. "only if tomorrow has a morning meeting"). */
    val condition: String? = null,
    val status: PlanStepStatus = PlanStepStatus.PENDING,
    /** Privacy-safe concise execution summary (never raw private tool outputs if cloud egress denied). */
    val summary: String? = null,
    val errorCode: String? = null,
    val evidenceRefs: List<TaskEvidenceRef> = emptyList(),
    val durationMs: Long = 0L
) {
    val isTerminalSuccess: Boolean
        get() = status == PlanStepStatus.COMPLETED || status == PlanStepStatus.SKIPPED
}

/**
 * Optional structured intent parsed directly from the existing Planner JSON output (Phase 3.10 Section 4).
 * Advisory ONLY — NEVER grants permissions, widens user scope, or weakens immutable user requirements.
 */
@Serializable
data class PlanIntentSummary(
    val primaryGoal: String = "",
    val requiredActions: List<String> = emptyList(),
    val targetObjects: List<String> = emptyList(),
    val keyFieldConstraints: Map<String, String> = emptyMap(),
    val quantityConstraints: Map<String, Int> = emptyMap(),
    val explicitConstraints: List<String> = emptyList(),
    val flexibleAspects: List<String> = emptyList(),
    val missingRequiredInfo: List<String> = emptyList(),
    val needsClarification: Boolean = false,
    val clarificationQuestion: String? = null,
    val adviceOnly: Boolean = false
)

@Serializable
data class TaskPlan(
    val planId: String,
    val planRevision: Int = 1,
    val goal: String,
    val steps: List<PlanStep>,
    val successCriteria: List<String> = emptyList(),
    val createdAtIso: String = Instant.now().toString(),
    val replanReason: String? = null,
    val intent: PlanIntentSummary? = null,
    /** Advisory unconnected local appIds requested by the planner for bounded discovery (NEVER grants permissions). */
    val requestedDiscoveryAppIds: List<String> = emptyList()
) {
    val completedStepCount: Int
        get() = steps.count { it.status == PlanStepStatus.COMPLETED || it.status == PlanStepStatus.SKIPPED }

    val failedStepCount: Int
        get() = steps.count { it.status == PlanStepStatus.FAILED || it.status == PlanStepStatus.BLOCKED }
}

@Serializable
enum class BusinessActionKind {
    READ,
    CREATE,
    UPDATE,
    DELETE,
    ANY_MUTATION
}

/**
 * Structured, immutable requirement captured from the user's original goal and/or initial plan
 * so dynamic replanning cannot drop requirements to fabricate completion (Phase 3.9.1 / 3.9.2 P1-04).
 */
@Serializable
data class GoalRequirement(
    val requirementId: String,
    val description: String,
    val expectedSideEffect: SideEffect? = null,
    val expectedToolHint: String? = null,
    val expectedMinCount: Int = 1,
    val expectedTargetObjectId: String? = null,
    val immutableFromUserGoal: Boolean = true,
    val expectedActionKind: BusinessActionKind? = null,
    val expectedAppIdHint: String? = null,
    /** Phase 3.10 Section 8: Optional deterministic business-content expectations (backward-compatible defaults). */
    val expectedTitle: String? = null,
    val expectedContentKeywords: List<String> = emptyList(),
    val expectedStatus: String? = null,
    val expectedDateOrTime: String? = null,
    val expectedDurationMinutes: Int? = null,
    val expectedMaxCount: Int? = null,
    /** True when the clause is explicitly conditional ("if ... then ... / otherwise ..."). */
    val isConditional: Boolean = false,
    /** Number of earlier, named user goals whose commits must precede this operation. */
    val requiredPriorCount: Int = 0
)

/**
 * Privacy-safe, structured execution evidence bound to a real tool invocation.
 * NEVER stores private note bodies, raw tool arguments, or API keys.
 */
@Serializable
data class TaskEvidenceRef(
    val stepId: String,
    val toolCallId: String,
    val appId: String,
    val appName: String,
    val aapToolName: String,
    val sideEffect: SideEffect,
    val status: String,
    val idempotencyKey: String? = null,
    val writeCommitted: Boolean = false,
    val outcomeUncertain: Boolean = false,
    val cloudEgressBlocked: Boolean = false,
    val businessRejected: Boolean = false,
    val permissionDenied: Boolean = false,
    val appInstanceGeneration: String? = null,
    val timestampIso: String = Instant.now().toString(),
    /** Phase 3.9.1 P1-01 / P1-03 / P1-04 business-evidence & full-trust-scope bindings. */
    val targetGrantScopeKey: String? = null,
    val logicalOperationId: String? = null,
    val businessObjectId: String? = null,
    val businessRevision: Int? = null,
    val targetObjectIdArg: String? = null,
    /** Phase 3.9.2 P1-02: Per-evidence cloud egress provenance for strict privacy projection. */
    val dataClassification: DataClassification? = null,
    val cloudEgressApproved: Boolean = false,
    val egressGrantKeys: Set<String> = emptySet(),
    val usedOneTimeEgress: Boolean = false,
    /**
     * Phase 3.10 Section 8: In-memory-only structured business fields (title/status/time/content excerpt)
     * strictly for local deterministic [GoalVerifier] checks. Marked @Transient so private content is
     * NEVER serialized into encrypted checkpoints or cloud prompts!
     */
    @kotlinx.serialization.Transient
    val localVerifiedFields: Map<String, String> = emptyMap(),
    val businessOutcome: BusinessOutcome? = null
) {
    companion object {
        fun fromToolRecord(
            stepId: String,
            record: ToolExecutionRecord,
            appInstanceGeneration: String? = null,
            targetGrantScopeKey: String? = record.targetGrantScopeKey
        ): TaskEvidenceRef {
            val isWrite = record.sideEffect == SideEffect.WRITE || record.sideEffect == SideEffect.DESTRUCTIVE
            val committed = isWrite && (
                record.status == "SUCCESS" ||
                    record.status == "REPLAYED" ||
                    record.status == "SUCCESS_EGRESS_DENIED"
                )
            val businessRejected = record.status == "BUSINESS_REJECTED"
            val permissionDenied = record.status == "DENIED_PERMISSION" ||
                record.status == "USER_REJECTED" ||
                record.status == "DENIED_UNREGISTERED" ||
                record.status == "DENIED_DESTRUCTIVE_POLICY"
            val egressBlocked = record.cloudEgressBlocked ||
                record.status == "SUCCESS_EGRESS_DENIED" ||
                record.status == "CLOUD_EGRESS_DENIED"
            val egressApproved = !egressBlocked && (
                record.dataClassification == DataClassification.PUBLIC ||
                    record.cloudEgressApproved
                )
            return TaskEvidenceRef(
                stepId = stepId,
                toolCallId = record.toolCallId,
                appId = record.appId,
                appName = record.appName,
                aapToolName = record.aapToolName,
                sideEffect = record.sideEffect,
                status = record.status,
                idempotencyKey = record.idempotencyKey,
                writeCommitted = committed,
                outcomeUncertain = record.outcomeUncertain || record.status == "OUTCOME_UNKNOWN" || record.status == "TIMEOUT_OUTCOME_UNKNOWN",
                cloudEgressBlocked = egressBlocked,
                businessRejected = businessRejected,
                permissionDenied = permissionDenied,
                appInstanceGeneration = appInstanceGeneration,
                timestampIso = record.timestampIso,
                targetGrantScopeKey = targetGrantScopeKey,
                logicalOperationId = record.logicalOperationId,
                businessObjectId = record.businessObjectId,
                businessRevision = record.businessRevision,
                targetObjectIdArg = record.targetObjectIdArg,
                dataClassification = record.dataClassification,
                cloudEgressApproved = egressApproved,
                egressGrantKeys = record.egressGrantKeys,
                usedOneTimeEgress = record.usedOneTimeEgress,
                localVerifiedFields = record.verifiedBusinessFields,
                businessOutcome = record.businessOutcome
            )
        }
    }
}

@Serializable
data class GoalVerificationReport(
    val status: GoalVerificationStatus,
    val summary: String,
    val verifiedEvidenceCount: Int = 0,
    val writeCommittedCount: Int = 0,
    val writeCommittedButUnverified: Boolean = false,
    val unverifiedReasonCode: String? = null,
    val semanticCheckPerformed: Boolean = false
)

@Serializable
data class BudgetUsageSnapshot(
    val maxPlanSteps: Int,
    val modelCallsUsed: Int,
    val maxModelCalls: Int,
    val toolCallsUsed: Int,
    val maxToolCalls: Int,
    val replansUsed: Int,
    val maxReplans: Int,
    val activeElapsedMs: Long,
    val maxActiveDurationMs: Long,
    /** Phase 3.10 Section 9: Detailed execution efficiency telemetry (backward-compatible defaults). */
    val planningDurationMs: Long = 0L,
    val promptTokensUsed: Int = 0,
    val completionTokensUsed: Int = 0,
    val userConfirmationsCount: Int = 0
)

/**
 * Serializable, privacy-safe checkpoint persisted encrypted in Room (`paos_sessions.db`).
 *
 * Security invariants:
 * - Never stores API keys, raw private tool arguments, or full private tool outputs.
 * - Never auto-resumes on cold restart; requires explicit user resume + live re-verification
 *   of permissions, provider fingerprint, PendingWriteJournal, and APP `instanceGeneration`.
 */
@Serializable
data class AutonomousTaskCheckpoint(
    val taskId: String,
    val conversationId: String,
    val logicalRunId: String,
    val userGoal: String,
    val path: TaskExecutionPath,
    val plan: TaskPlan?,
    val status: GoalVerificationStatus,
    val evidenceRefs: List<TaskEvidenceRef> = emptyList(),
    /** Maps `grantScopeKey` -> APP `instanceGeneration` observed when steps executed. */
    val observedAppInstanceGenerations: Map<String, String> = emptyMap(),
    val budgetUsage: BudgetUsageSnapshot,
    val providerFingerprint: String? = null,
    val hasUncertainWrite: Boolean = false,
    val lastErrorCode: String? = null,
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    /** Phase 3.9.1 schema v2 fields (defaults keep legacy v1 deserialization safe so validator detects & refuses legacy resume). */
    val checkpointSchemaVersion: Int = 1,
    val nextOperationSequence: Int = 1,
    val egressGrantKeys: Set<String> = emptySet(),
    val usedOneTimeEgress: Boolean = false,
    val memoryProvenanceTokens: Set<String> = emptySet(),
    val usedOneTimeMemory: Boolean = false,
    val credentialRevision: Long? = null,
    val stepArtifacts: List<StepArtifact> = emptyList(),
    val originalRequirements: List<GoalRequirement> = emptyList(),
    /** Phase 0.8 & 0.8.1: Generic foreground handoff, clarification, multi-capture refs, sticky taint, and version-isolated write bindings. */
    val pendingHandoff: PendingHandoffRef? = null,
    val pendingClarification: PendingClarificationRef? = null,
    val visionSources: List<VisionSourceRef> = emptyList(),
    val userClarifications: List<UserClarificationEntry> = emptyList(),
    val hasUntrustedExternalEvidence: Boolean = false,
    val committedSourceIdsByOp: Map<String, List<String>> = emptyMap(),
    val committedVisionWrites: List<CommittedVisionWriteRef> = emptyList(),
    val versionDriftedHandoffTasks: Set<String> = emptySet()
) {
    val isResumable: Boolean
        get() = checkpointSchemaVersion >= CURRENT_SCHEMA_VERSION &&
            plan != null &&
            !hasUncertainWrite &&
            (status == GoalVerificationStatus.INTERRUPTED ||
                status == GoalVerificationStatus.PARTIALLY_COMPLETED ||
                status == GoalVerificationStatus.WAITING_USER ||
                status == GoalVerificationStatus.WAITING_HANDOFF) &&
            plan.steps.any {
                it.status == PlanStepStatus.PENDING ||
                    it.status == PlanStepStatus.IN_PROGRESS ||
                    it.status == PlanStepStatus.WAITING_HANDOFF ||
                    it.status == PlanStepStatus.WAITING_CLARIFICATION
            }

    /** True when the ONLY one-time egress in this checkpoint came from scrubbed SENSITIVE vision sources (no raw prose stored). */
    val hasOnlyScrubbedSensitiveOneTimeSources: Boolean
        get() = usedOneTimeEgress &&
            (pendingHandoff != null || pendingClarification != null || visionSources.isNotEmpty()) &&
            stepArtifacts.none { it.usedOneTimeEgress && it.dataClassification != DataClassification.SENSITIVE }

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 2
    }
}

/**
 * Callback interface injected by the Android host (or JVM test harness) to persist encrypted checkpoints.
 * Phase 3.9.1 P1-04: MUST return `true` ONLY when durably persisted; `false` or exception triggers fail-closed halt!
 */
fun interface TaskCheckpointSink {
    suspend fun saveCheckpoint(
        checkpoint: AutonomousTaskCheckpoint,
        egressGrantKeys: Set<String>,
        usedOneTimeEgress: Boolean,
        memoryProvenanceTokens: Set<String>
    ): Boolean
}

/**
 * Complete result returned by [AutonomousTaskOrchestrator].
 * Wraps the unified [AgentRunResult] fields cleanly so existing callers remain 100% compatible.
 */
data class AutonomousExecutionResult(
    val taskId: String,
    val logicalRunId: String,
    val executionPath: TaskExecutionPath,
    val routingReasonCode: String,
    val plan: TaskPlan?,
    val verification: GoalVerificationReport,
    val budgetUsage: BudgetUsageSnapshot,
    val evidenceRefs: List<TaskEvidenceRef>,
    val runResult: AgentRunResult,
    val checkpoint: AutonomousTaskCheckpoint? = null
) {
    val finalState: RunState get() = runResult.finalState
    val assistantMessage: String? get() = runResult.assistantMessage
    val toolRecords: List<ToolExecutionRecord> get() = runResult.toolRecords
    val errorMessage: String? get() = runResult.errorMessage
    val hasUncertainWrite: Boolean get() = runResult.hasUncertainWrite
    val pendingWriteRetry: PendingWriteRetry? get() = runResult.pendingWriteRetry
    val egressProvenanceUsed: Set<CloudEgressGrantKey> get() = runResult.egressProvenanceUsed
    val usedOneTimeEgress: Boolean get() = runResult.usedOneTimeEgress
    val memoryProvenanceUsed: Set<String> get() = runResult.memoryProvenanceUsed
    val usedOneTimeMemory: Boolean get() = runResult.usedOneTimeMemory
    val usage: TokenUsage? get() = runResult.usage
}
