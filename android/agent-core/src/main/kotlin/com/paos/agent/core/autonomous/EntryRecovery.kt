package com.paos.agent.core.autonomous

import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.protocol.SideEffect
import com.paos.agent.core.TrustedCallerPrincipal

/** Local proof only. Never serialize the row or grant a replay from this read. */
class EntryLookup(val requestedId: String, val id: String, val revision: Int, val current: () -> Boolean)

object EntryRecovery {
    private fun matches(s: PersistedPendingWriteSummary, r: AutonomousOperationRecord, proof: EntryLookup): Boolean {
        val hash = s.entryHash ?: return false
        return s.appId == "paos.expense" && s.aapToolName == "expense.create" &&
            s.callerNamespace in setOf("local:agent",TrustedCallerPrincipal.localAgent().callerNamespace) &&
            s.entryScope == r.targetGrantScopeKey && s.entryGeneration != null &&
            s.entryGeneration == r.appInstanceGeneration && s.appId == r.targetAppId &&
            s.aapToolName == r.aapToolName && r.sideEffect == SideEffect.WRITE &&
            r.logicalOperationId == LogicalIdempotencyKeyGenerator.logicalOperationId(r.taskId,r.operationSequence) &&
            s.idempotencyKey == r.idempotencyKey && hash == r.canonicalArgsHash &&
            s.idempotencyKey == LogicalIdempotencyKeyGenerator.derive(s.callerNamespace,r.taskId,
                r.logicalOperationId,r.targetGrantScopeKey,r.aapToolName,hash) &&
            proof.id == proof.requestedId && proof.id.isNotBlank() && proof.revision == 1 &&
            (r.businessObjectId == null || r.businessObjectId == proof.id) &&
            (r.businessRevision == null || r.businessRevision == 1)
    }

    /** Called inside the same Room transaction as checkpoint reconciliation. */
    suspend fun confirm(ledger: AutonomousOperationLedger, s: PersistedPendingWriteSummary,
                        proof: EntryLookup): AutonomousOperationRecord? {
        val op = (ledger.findByIdempotencyKey(s.idempotencyKey) as? LedgerReadResult.Success)?.value ?: return null
        if (!matches(s,op,proof) || !proof.current()) return null
        when (op.state) {
            AutonomousOperationState.OUTCOME_UNKNOWN, AutonomousOperationState.DISPATCHED -> {
                if (!ledger.markConfirmedSuccess(op.taskId,op.logicalOperationId,proof.id,1,
                        cloudEgressBlocked=true)) return null
            }
            AutonomousOperationState.CONFIRMED_SUCCESS -> Unit // prior commit before journal clear
            else -> return null
        }
        return confirmed(ledger,s,proof)
    }

    internal suspend fun confirmed(ledger: AutonomousOperationLedger, s: PersistedPendingWriteSummary,
                                   proof: EntryLookup): AutonomousOperationRecord? =
        (ledger.findByIdempotencyKey(s.idempotencyKey) as? LedgerReadResult.Success)?.value?.takeIf {
            it.state == AutonomousOperationState.CONFIRMED_SUCCESS && it.businessObjectId == proof.id &&
                it.businessRevision == 1 && matches(s,it,proof) && proof.current()
        }

    /** Preserve other steps and provenance. A confirmed entry alone cannot certify a compound goal. */
    fun repair(cp: AutonomousTaskCheckpoint, op: AutonomousOperationRecord): AutonomousTaskCheckpoint {
        require(cp.taskId == op.taskId && op.state == AutonomousOperationState.CONFIRMED_SUCCESS)
        require(cp.observedAppInstanceGenerations[op.targetGrantScopeKey]?.let { it == op.appInstanceGeneration } != false)
        val existing = cp.evidenceRefs.singleOrNull { it.logicalOperationId == op.logicalOperationId }
        if (!cp.hasUncertainWrite && existing?.writeCommitted == true && !existing.outcomeUncertain &&
            existing.idempotencyKey == op.idempotencyKey && existing.businessObjectId == op.businessObjectId &&
            existing.businessRevision == op.businessRevision && existing.targetGrantScopeKey == op.targetGrantScopeKey &&
            existing.appInstanceGeneration == op.appInstanceGeneration && existing.appId == op.targetAppId &&
            existing.aapToolName == op.aapToolName && existing.sideEffect == op.sideEffect &&
            cp.evidenceRefs.none { it.outcomeUncertain }) return cp
        val ref = TaskEvidenceRef(op.stepId,op.logicalOperationId,op.targetAppId,op.targetAppName,op.aapToolName,
            op.sideEffect,"SUCCESS",op.idempotencyKey,writeCommitted=true,cloudEgressBlocked=true,
            appInstanceGeneration=op.appInstanceGeneration,targetGrantScopeKey=op.targetGrantScopeKey,
            logicalOperationId=op.logicalOperationId,businessObjectId=op.businessObjectId,businessRevision=op.businessRevision,
            dataClassification=op.dataClassification)
        fun fix(refs: List<TaskEvidenceRef>): List<TaskEvidenceRef> {
            val (same,others) = refs.partition { it.logicalOperationId == op.logicalOperationId || it.idempotencyKey == op.idempotencyKey }
            require(others.none { it.outcomeUncertain } && same.all {
                it.stepId == op.stepId && it.appId == op.targetAppId && it.aapToolName == op.aapToolName &&
                it.sideEffect == op.sideEffect && !it.businessRejected && !it.permissionDenied &&
                (it.targetGrantScopeKey == null || it.targetGrantScopeKey == op.targetGrantScopeKey) &&
                (it.appInstanceGeneration == null || it.appInstanceGeneration == op.appInstanceGeneration) &&
                (it.logicalOperationId == null || it.logicalOperationId == op.logicalOperationId) &&
                (it.idempotencyKey == null || it.idempotencyKey == op.idempotencyKey) &&
                (it.businessObjectId == null || it.businessObjectId == op.businessObjectId) &&
                (it.businessRevision == null || it.businessRevision == 1)
            })
            return others + ref.copy(toolCallId=same.firstOrNull()?.toolCallId ?: ref.toolCallId)
        }
        val plan = cp.plan
        require(if (plan == null) op.stepId == "fast-prior" || op.stepId == "direct" else
            plan.steps.count { it.stepId == op.stepId } == 1 && op.planRevision == plan.planRevision)
        val repaired = plan?.copy(steps=plan.steps.map { step ->
            if (step.stepId != op.stepId) step else {
                // The normal recovery validator checks remaining slots before completing this step.
                step.copy(status=PlanStepStatus.IN_PROGRESS, errorCode=null, summary=null, evidenceRefs=fix(step.evidenceRefs))
            }
        })
        return cp.copy(plan=repaired,hasUncertainWrite=false,lastErrorCode=null,
            status=if (plan == null) GoalVerificationStatus.UNVERIFIED else GoalVerificationStatus.INTERRUPTED,
            nextOperationSequence=maxOf(cp.nextOperationSequence,op.operationSequence+1),
            evidenceRefs=fix(cp.evidenceRefs),updatedAtEpochMs=System.currentTimeMillis())
    }
}
