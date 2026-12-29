package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.ModelRoutingMode
import kotlinx.coroutines.CancellationException

/**
 * Live security & authorization context required to validate an explicit checkpoint resume
 * (Phase 3.9.1 P1-02 & P1-04).
 */
data class RecoveryValidationContext(
    val currentRoutingMode: ModelRoutingMode = ModelRoutingMode.CLOUD,
    val currentProviderFingerprint: String? = null,
    val currentCredentialRevision: Long? = null,
    val isCloudProvider: Boolean = true,
    val livePolicyRecheck: (() -> String?)? = null,
    val isEgressGrantAllowed: (String) -> Boolean = { true },
    val areMemoryTokensValid: (Set<String>) -> Boolean = { true },
    val liveCatalog: CapabilityCatalog,
    val queryAppInstanceGeneration: suspend (AgentAppTrustRef) -> String?,
    val hasUnresolvedWrite: Boolean = false,
    val persistedLedgerRecords: List<AutonomousOperationRecord> = emptyList(),
    /** Phase 3.9.2 P1-01: Non-null if reading/decrypting the operation ledger failed -> MUST fail closed! */
    val ledgerReadError: String? = null
)

sealed interface CheckpointRecoveryValidation {
    data class Allowed(
        val normalizedPlan: TaskPlan,
        val validArtifacts: List<StepArtifact>,
        val preservedEgressGrantKeys: Set<String>,
        val preservedMemoryTokens: Set<String>,
        val nextOperationSequence: Int
    ) : CheckpointRecoveryValidation

    data class Blocked(
        val reasonCode: String,
        val message: String,
        val verificationStatus: GoalVerificationStatus
    ) : CheckpointRecoveryValidation
}

/**
 * Pure-JVM, fail-closed validator for explicit [AutonomousTaskCheckpoint] recovery (Phase 3.9.1 P1-02 & P1-04).
 *
 * Enforces:
 * 1. Rejects legacy v1/v4 checkpoints lacking v2 operation-ledger schema guarantees.
 * 2. Blocks resume if ANY unresolved write exists in PendingWriteJournal OR operation ledger.
 * 3. Re-checks live authorization policy, providerFingerprint, credentialRevision, persistent cloud
 *    egress grants, and long-term memory provenance revisions.
 * 4. Prohibits re-sending derived checkpoint data created under expired one-time cloud/memory consents.
 * 5. Requires verifiable non-null live APP `instanceGeneration` matching the recorded generation
 *    keyed by FULL `targetGrantScopeKey` for EVERY committed write (fails closed on null/missing/mismatch!).
 */
object CheckpointRecoveryValidator {

    suspend fun validate(
        checkpoint: AutonomousTaskCheckpoint,
        ctx: RecoveryValidationContext
    ): CheckpointRecoveryValidation {
        if (!ctx.ledgerReadError.isNullOrBlank()) {
            return CheckpointRecoveryValidation.Blocked(
                reasonCode = "OPERATION_LEDGER_UNAVAILABLE",
                message = "Cannot safely resume task: operation ledger could not be read or verified (${ctx.ledgerReadError}). Refusing recovery to prevent duplicate writes.",
                verificationStatus = GoalVerificationStatus.FAILED
            )
        }

        if (checkpoint.checkpointSchemaVersion < AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION) {
            return CheckpointRecoveryValidation.Blocked(
                reasonCode = "LEGACY_CHECKPOINT_UNSUPPORTED",
                message = "Legacy checkpoint (schema v${checkpoint.checkpointSchemaVersion}) lacks operation-level persistence and provenance guarantees; automatic resume is refused. Please start a fresh task.",
                verificationStatus = GoalVerificationStatus.FAILED
            )
        }

        val plan = checkpoint.plan
            ?: return CheckpointRecoveryValidation.Blocked(
                reasonCode = "NO_PLAN_TO_RESUME",
                message = "Checkpoint contains no executable plan.",
                verificationStatus = GoalVerificationStatus.FAILED
            )

        val ledgerHasUnresolved = ctx.persistedLedgerRecords.any {
            it.state == AutonomousOperationState.OUTCOME_UNKNOWN || it.state == AutonomousOperationState.DISPATCHED
        }
        if (ctx.hasUnresolvedWrite || checkpoint.hasUncertainWrite || ledgerHasUnresolved) {
            return CheckpointRecoveryValidation.Blocked(
                reasonCode = "UNRESOLVED_WRITE_BLOCKS_RESUME",
                message = "Cannot resume while an OUTCOME_UNKNOWN or in-flight write is unresolved. Use Safe Retry or verify the target app and Mark Resolved first.",
                verificationStatus = GoalVerificationStatus.WAITING_USER
            )
        }

        ctx.livePolicyRecheck?.invoke()?.let { denial ->
            val specificCode = when {
                denial.contains("MEMORY", ignoreCase = true) -> "MEMORY_AUTH_REVOKED"
                denial.contains("EGRESS", ignoreCase = true) -> "CLOUD_EGRESS_REVOKED"
                else -> "POLICY_REVOKED"
            }
            return CheckpointRecoveryValidation.Blocked(
                reasonCode = specificCode,
                message = "Resume blocked by live authorization policy ($denial).",
                verificationStatus = GoalVerificationStatus.CANCELLED
            )
        }

        // Strict providerFingerprint & credentialRevision isolation (P1-02 #3):
        // NEVER send summaries/plans derived under Cloud Provider A to Cloud Provider B!
        if (ctx.isCloudProvider) {
            if (!checkpoint.providerFingerprint.isNullOrBlank() &&
                checkpoint.providerFingerprint != ctx.currentProviderFingerprint
            ) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "PROVIDER_MISMATCH_BLOCKS_RESUME",
                    message = "Active cloud model provider changed since checkpoint was saved; refusing to forward prior task summaries to a different provider.",
                    verificationStatus = GoalVerificationStatus.CANCELLED
                )
            }
            if (checkpoint.credentialRevision != null &&
                ctx.currentCredentialRevision != null &&
                checkpoint.credentialRevision != ctx.currentCredentialRevision
            ) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "CREDENTIAL_ROTATED_BLOCKS_RESUME",
                    message = "Cloud API credential changed since checkpoint was created; refusing to resume old task under rotated credentials.",
                    verificationStatus = GoalVerificationStatus.CANCELLED
                )
            }
            // P1-02 #6/#7: NEVER restore expired one-time cloud egress or one-time memory consents!
            // Phase 0.8 exception: if the ONLY one-time egress came from scrubbed SENSITIVE vision sources
            // (zero raw prose persisted in checkpoint/artifacts), resume is allowed because the vision result
            // must be re-fetched via resultTool with fresh live permission + fresh one-time consent!
            if (checkpoint.usedOneTimeEgress && !checkpoint.hasOnlyScrubbedSensitiveOneTimeSources) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "ONE_TIME_EGRESS_EXPIRED",
                    message = "Checkpoint contains data derived from a one-time cloud data upload consent that expired upon interruption. Start a new task or re-authorize data access.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
            if (checkpoint.usedOneTimeMemory) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "ONE_TIME_MEMORY_EXPIRED",
                    message = "Checkpoint contains data derived from a one-time long-term memory consent that expired upon interruption.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
            // P1-02 #4: Re-verify ALL persistent cloud egress grants recorded in checkpoint provenance!
            val revokedGrant = checkpoint.egressGrantKeys.firstOrNull { !ctx.isEgressGrantAllowed(it) }
            if (revokedGrant != null) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "CLOUD_EGRESS_REVOKED",
                    message = "Cloud data egress grant ($revokedGrant) required by this checkpoint has been revoked.",
                    verificationStatus = GoalVerificationStatus.CANCELLED
                )
            }
        }

        // P1-02 #4: Re-verify ALL long-term memory revisions recorded in checkpoint provenance!
        if (checkpoint.memoryProvenanceTokens.isNotEmpty() &&
            !ctx.areMemoryTokensValid(checkpoint.memoryProvenanceTokens)
        ) {
            return CheckpointRecoveryValidation.Blocked(
                reasonCode = "MEMORY_AUTH_REVOKED",
                message = "One or more long-term memory entries relied upon by this checkpoint were modified, disabled, deleted, or had cloud authorization revoked.",
                verificationStatus = GoalVerificationStatus.CANCELLED
            )
        }

        // Phase 0.8: Re-verify pending foreground handoff & bound vision sources on resume (expiry + live grants!)
        val nowMs = System.currentTimeMillis()
        checkpoint.pendingHandoff?.let { handoff ->
            if (handoff.expiresAtMs != null && nowMs >= handoff.expiresAtMs) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "HANDOFF_TASK_EXPIRED",
                    message = "Handoff task '${handoff.handoffTaskId}' in '${handoff.appName}' has expired and cannot be resumed.",
                    verificationStatus = GoalVerificationStatus.CANCELLED
                )
            }
            val resultToolLive = ctx.liveCatalog.registry.registeredTools.any {
                it.tool.trustRef.grantScopeKey == handoff.targetGrantScopeKey &&
                    it.tool.aapToolName == handoff.resultTool
            }
            if (!resultToolLive) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "HANDOFF_PERMISSION_REVOKED",
                    message = "Required handoff result capability '${handoff.resultTool}' in '${handoff.appName}' is no longer authorized or connected.",
                    verificationStatus = GoalVerificationStatus.CANCELLED
                )
            }
        }
        if (checkpoint.visionSources.isNotEmpty()) {
            val hasUnfinishedSteps = plan.steps.any { !it.isTerminalSuccess }
            if (hasUnfinishedSteps || checkpoint.pendingClarification != null) {
                for (src in checkpoint.visionSources) {
                    if (!src.readOnlyEvidenceOnly) {
                        if (src.expiresAtMs != null && nowMs >= src.expiresAtMs) {
                            return CheckpointRecoveryValidation.Blocked(
                                reasonCode = "VISION_SOURCE_EXPIRED",
                                message = "Visual capture source '${src.sourceId}' has expired and cannot drive resumed writes.",
                                verificationStatus = GoalVerificationStatus.CANCELLED
                            )
                        }
                        if (src.handoffTaskId.isBlank() ||
                            src.resultTool.isBlank() ||
                            src.targetGrantScopeKey.isBlank() ||
                            src.sourceId.isBlank() ||
                            src.sourceId == "src-unknown" ||
                            src.version < 1
                        ) {
                            return CheckpointRecoveryValidation.Blocked(
                                reasonCode = "VISION_SOURCE_METADATA_MISSING",
                                message = "Persisted visual source lacks verifiable task/version metadata; refusing unsafe resume.",
                                verificationStatus = GoalVerificationStatus.FAILED
                            )
                        }
                    }
                    val liveToolOk = ctx.liveCatalog.registry.registeredTools.any {
                        it.tool.trustRef.grantScopeKey == src.targetGrantScopeKey &&
                            it.tool.aapToolName == src.resultTool
                    }
                    if (!liveToolOk) {
                        return CheckpointRecoveryValidation.Blocked(
                            reasonCode = "VISION_PERMISSION_REVOKED",
                            message = "Required vision capability '${src.resultTool}' is no longer authorized or connected.",
                            verificationStatus = GoalVerificationStatus.CANCELLED
                        )
                    }
                }
                val clar = checkpoint.pendingClarification
                if (clar != null && clar.relatedHandoffTaskIds.isNotEmpty()) {
                    val relatedSources = checkpoint.visionSources.filter { it.handoffTaskId in clar.relatedHandoffTaskIds }
                    if (relatedSources.isNotEmpty() && relatedSources.all { it.expiresAtMs != null && nowMs >= it.expiresAtMs }) {
                        return CheckpointRecoveryValidation.Blocked(
                            reasonCode = "VISION_SOURCE_EXPIRED",
                            message = "The visual capture result associated with this clarification has expired. Please start a new task.",
                            verificationStatus = GoalVerificationStatus.CANCELLED
                        )
                    }
                }
            }
        }

        // P1-04 #2: Strict, fail-closed APP instanceGeneration check keyed by FULL targetGrantScopeKey
        // for EVERY committed write in evidenceRefs AND persistedLedgerRecords!
        val liveToolsByScope = ctx.liveCatalog.registry.registeredTools.groupBy { it.tool.trustRef.grantScopeKey }
        val committedScopeToGen = linkedMapOf<String, String?>()

        // A matching live probe cannot resolve contradictory evidence. Never let the
        // last receipt overwrite a different generation from the same trust scope.
        fun recordGeneration(scope: String, generation: String?): CheckpointRecoveryValidation.Blocked? {
            val prior = committedScopeToGen[scope] ?: checkpoint.observedAppInstanceGenerations[scope]
            if (prior != null && generation != null && prior != generation) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_INSTANCE_GENERATION_CONFLICT",
                    message = "Saved operations refer to different app instances. Check the original writes before resuming.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
            committedScopeToGen[scope] = prior ?: generation
            return null
        }

        for (rec in ctx.persistedLedgerRecords) {
            if (rec.state != AutonomousOperationState.CONFIRMED_SUCCESS) continue
            recordGeneration(rec.targetGrantScopeKey, rec.appInstanceGeneration)?.let { return it }
        }
        for (ev in checkpoint.evidenceRefs) {
            if (!ev.writeCommitted) continue
            val scopeKey = ev.targetGrantScopeKey
                ?: checkpoint.observedAppInstanceGenerations.keys.singleOrNull { it.endsWith("|${ev.appId}") }
                ?: return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_TRUST_SCOPE_MISSING",
                    message = "Committed write in app '${ev.appName}' lacks full trusted scope binding; refusing unsafe resume.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            recordGeneration(scopeKey, ev.appInstanceGeneration)?.let { return it }
        }

        for ((scopeKey, recordedGen) in committedScopeToGen) {
            if (recordedGen.isNullOrBlank()) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_INSTANCE_GENERATION_MISSING",
                    message = "Committed write for scope '$scopeKey' has no verifiable APP instance generation; refusing automatic resume.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
            val matchingTool = liveToolsByScope[scopeKey]?.firstOrNull()?.tool
                ?: return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_UNAVAILABLE_ON_RESUME",
                    message = "Target app for committed write ($scopeKey) is no longer connected, trusted, or authorized. Re-verify before resuming.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            val liveGen = try {
                ctx.queryAppInstanceGeneration(matchingTool.trustRef)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            if (liveGen.isNullOrBlank()) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_INSTANCE_GENERATION_UNAVAILABLE",
                    message = "Could not query live instance generation for '${matchingTool.trustRef.appName}'; failing closed to prevent unsafe replay.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
            if (liveGen != recordedGen) {
                return CheckpointRecoveryValidation.Blocked(
                    reasonCode = "APP_INSTANCE_CHANGED",
                    message = "Target app '${matchingTool.trustRef.appName}' data was cleared or reset since interruption (instance generation changed). Refused automatic resume.",
                    verificationStatus = GoalVerificationStatus.WAITING_USER
                )
            }
        }

        // Normalize IN_PROGRESS or resolved-OUTCOME_UNKNOWN BLOCKED steps safely using operation ledger truth:
        // - If a step has a single suggested write tool and that tool ALREADY committed in the ledger,
        //   mark it COMPLETED so it is skipped.
        // - Otherwise reset to PENDING so remaining writes in a multi-write step can finish while
        //   SecureToolExecutor deterministically blocks any duplicate re-dispatch of already-confirmed writes!
        val confirmedByStep = ctx.persistedLedgerRecords
            .filter { it.state == AutonomousOperationState.CONFIRMED_SUCCESS }
            .groupBy { it.stepId }

        val completedSlots = confirmedByStep.values.flatten().mapNotNull { it.goalSlot }.toSet()
        val outstanding = checkpoint.originalRequirements.filter { it.requirementId.startsWith("named-") }
            .filterIndexed { index, _ -> index !in completedSlots }
        val normalizedPlan = plan.copy(
            steps = plan.steps.map { st ->
                val isPausedOrResumable = st.status == PlanStepStatus.IN_PROGRESS ||
                    st.status == PlanStepStatus.WAITING_HANDOFF ||
                    st.status == PlanStepStatus.WAITING_CLARIFICATION ||
                    (st.status == PlanStepStatus.BLOCKED && st.errorCode == "OUTCOME_UNKNOWN")
                if (isPausedOrResumable) {
                    val isExplicitHandoffOrClarification = st.status == PlanStepStatus.WAITING_HANDOFF ||
                        st.status == PlanStepStatus.WAITING_CLARIFICATION
                    val stepConfirmed = confirmedByStep[st.stepId].orEmpty()
                    // A single tool can serve several distinct targets in this same step.
                    val singleWriteDone = !isExplicitHandoffOrClarification && st.suggestedTools.size == 1 &&
                        stepConfirmed.isNotEmpty() && outstanding.none { goal ->
                            stepConfirmed.any { it.aapToolName == goal.expectedToolHint && it.targetAppId == goal.expectedAppIdHint }
                        }
                    if (singleWriteDone) {
                        st.copy(status = PlanStepStatus.COMPLETED, errorCode = null)
                    } else {
                        st.copy(status = PlanStepStatus.PENDING, errorCode = null)
                    }
                } else {
                    st
                }
            }
        )

        val validArtifacts = StepArtifactManager.filterAuthorizedArtifacts(
            artifacts = checkpoint.stepArtifacts,
            isCloudModel = ctx.isCloudProvider,
            isEgressGrantAllowed = ctx.isEgressGrantAllowed,
            allowOneTimeEgress = false
        )
        val maxLedgerSeq = ctx.persistedLedgerRecords.maxOfOrNull { it.operationSequence } ?: 0
        val nextSeq = maxOf(checkpoint.nextOperationSequence, maxLedgerSeq + 1, 1)

        return CheckpointRecoveryValidation.Allowed(
            normalizedPlan = normalizedPlan,
            validArtifacts = validArtifacts,
            preservedEgressGrantKeys = checkpoint.egressGrantKeys,
            preservedMemoryTokens = checkpoint.memoryProvenanceTokens,
            nextOperationSequence = nextSeq
        )
    }
}
