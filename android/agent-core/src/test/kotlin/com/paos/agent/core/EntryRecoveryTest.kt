package com.paos.agent.core

import com.paos.agent.core.autonomous.*
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EntryRecoveryTest {
    private val ledger = InMemoryAutonomousOperationLedger()
    private val hash = "a".repeat(64)
    private val logical = LogicalIdempotencyKeyGenerator.logicalOperationId("task",1)
    private val key = LogicalIdempotencyKeyGenerator.derive(TrustedCallerPrincipal.localAgent().callerNamespace,"task",logical,"scope","expense.create",hash)
    private val summary = PersistedPendingWriteSummary("op","paos.expense","Expense","expense.create",
        listOf("amount"), key,"OUTCOME_UNKNOWN",deviceId="local",callerNamespace=TrustedCallerPrincipal.localAgent().callerNamespace, entryHash=hash, entryScope="scope", entryGeneration="gen")
    private val record = AutonomousOperationRecord("task",logical,"book",1,"scope","paos.expense","Expense",
        "gen","expense.create", SideEffect.WRITE,hash,key,AutonomousOperationState.PREPARED)
    private val journal = InMemoryPendingWriteJournal()
    private fun restart() = SecureToolExecutor(object : AgentToolExecutor {
        override suspend fun listAuthorizedTools() = emptyList<AgentCallableTool>()
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen"
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = error("replayed")
    },object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("no approval")
    },journal, autonomousOperationLedger=ledger)

    private suspend fun lost() {
        check(ledger.recordPrepared(record))
        check(journal.save(summary))
        check(ledger.markDispatched("task",logical))
        check(ledger.markOutcomeUnknown("task",logical,"TIMEOUT"))
    }
    private suspend fun row() = (ledger.findByIdempotencyKey(key) as LedgerReadResult.Success).value!!

    private val proof = EntryLookup("expected","expected",1) { true }
    private suspend fun confirm(s: PersistedPendingWriteSummary, p: EntryLookup) =
        EntryRecovery.confirm(ledger,s,p) != null

    @Test fun oldDismissCannotSplitState() = runBlocking {
        lost()
        assertFalse(restart().dismissUnresolvedWrite(summary.operationId))
        assertEquals(summary,journal.load())
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN,row().state)
    }

    @Test fun wrongMissingEditedDeletedAndWrongInstance() = runBlocking {
        lost()
        for (lookup in listOf(null,EntryLookup("expected","other",1){ true },
                EntryLookup("expected","expected",2){ true })) {
            assertFalse(restart().reconcileEntry(summary,{ lookup },::confirm))
        }
        for (s in listOf(summary.copy(entryHash="b"),summary.copy(entryGeneration="other"),
                summary.copy(entryScope="other"),summary.copy(callerNamespace="other"),summary.copy(idempotencyKey="wrong"))) {
            journal.save(s)
            assertFalse(restart().reconcileEntry(s,{ proof },::confirm))
            assertEquals(s,journal.load())
        }
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN,row().state)
    }

    @Test fun noRecordOrConflictingLedger() = runBlocking {
        journal.save(summary)
        suspend fun blocked() = assertFalse(restart().reconcileEntry(summary,{ proof },::confirm))
        blocked()
        assertTrue(ledger.recordPrepared(record))
        blocked()
        assertTrue(ledger.markDefinitelyFailed("task",logical,"FAILED"))
        blocked()
        assertEquals(summary,journal.load())
    }

    @Test fun revokedAndRegrantedCannotRestoreOldProof() = runBlocking {
        lost()
        var epoch = 0
        var granted = true
        val old = EntryLookup("expected","expected",1) { granted && epoch == 0 }
        granted = false
        epoch++
        assertFalse(restart().reconcileEntry(summary,{ old },::confirm))
        granted = true
        assertFalse(restart().reconcileEntry(summary,{ old },::confirm))
        assertEquals(summary,journal.load())
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN,row().state)
        assertTrue(restart().reconcileEntry(summary,{ proof },::confirm))
    }

    @Test fun failedSaveThenDeathAfterCommitThenDuplicateClick() = runBlocking {
        lost()
        ledger.failOnMarkConfirmed = true
        assertFalse(restart().reconcileEntry(summary,{ proof },::confirm))
        assertEquals(summary,journal.load())
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN,row().state)
        ledger.failOnMarkConfirmed = false
        val stop = runCatching {
            restart().reconcileEntry(summary,{ proof }) { s,p ->
                check(confirm(s,p))
                error("synthetic exit before clear")
            }
        }
        assertTrue(stop.isFailure)
        val saved = row()
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS,saved.state)
        assertEquals(summary,journal.load())
        val restarted = restart()
        assertTrue(restarted.reconcileEntry(summary,{ proof },::confirm))
        assertFalse(restarted.reconcileEntry(summary,{ proof },::confirm))
        assertNull(journal.load())
        assertEquals(saved,row())
    }

    @Test fun resumeKeepsIndependentStepAndOneConfirmedIdentity() = runBlocking {
        lost()
        val evidence = TaskEvidenceRef("book","call","paos.expense","Expense","expense.create",SideEffect.WRITE,
            "OUTCOME_UNKNOWN",key,outcomeUncertain=true,logicalOperationId=logical)
        val next = PlanStep("next","remaining task",dependencies=listOf("book"))
        val cp = AutonomousTaskCheckpoint("task","chat","run","goal",TaskExecutionPath.SLOW,
            TaskPlan("plan",goal="goal",steps=listOf(PlanStep("book","entry",suggestedTools=listOf("expense.create"),
                status=PlanStepStatus.BLOCKED,errorCode="OUTCOME_UNKNOWN",evidenceRefs=listOf(evidence)),next)),
            GoalVerificationStatus.WAITING_USER,listOf(evidence),budgetUsage=BudgetUsageSnapshot(4,1,4,1,4,0,1,1,5000),
            hasUncertainWrite=true,checkpointSchemaVersion=AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION)
        val op = checkNotNull(EntryRecovery.confirm(ledger,summary,proof))
        val repaired = EntryRecovery.repair(cp,op)
        assertTrue(repaired.isResumable)
        assertEquals(next,repaired.plan!!.steps.last())
        assertEquals(2,repaired.nextOperationSequence)
        assertTrue(repaired.evidenceRefs.single().let { !it.outcomeUncertain && it.writeCommitted &&
            it.idempotencyKey==key && it.businessObjectId=="expected" && it.cloudEgressBlocked })
        for (step in listOf("fast-prior","direct")) {
            val direct = EntryRecovery.repair(cp.copy(plan=null,evidenceRefs=emptyList()),op.copy(stepId=step))
            assertFalse(direct.isResumable || direct.hasUncertainWrite)
        }
        assertTrue(runCatching { EntryRecovery.repair(cp.copy(taskId="other"),op) }.isFailure)
    }
}
