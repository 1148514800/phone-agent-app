package com.paos.phoneagent.session.storage

import android.app.Application
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.agent.core.autonomous.*
import com.paos.expense.EntryReview
import com.paos.gateway.TrustedAppIdentity
import com.paos.protocol.CanonicalJson
import com.paos.protocol.SideEffect
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Synthetic file-backed Room. The host uses an ephemeral JCE key, never AndroidKeyStore or user data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EntryRecoveryHostTest {
    private class HostCipher : ChatContentCipher {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var onCheckpoint: () -> Unit = {}
        override fun encrypt(plaintext: String, aad: String): String {
            if (aad.startsWith("cp:")) onCheckpoint()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            c.updateAAD(aad.toByteArray())
            return Base64.getEncoder().encodeToString(c.iv + c.doFinal(plaintext.toByteArray()))
        }
        override fun decrypt(ciphertext: String, aad: String): String {
            val raw = Base64.getDecoder().decode(ciphertext)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
            c.updateAAD(aad.toByteArray())
            return c.doFinal(raw, 12, raw.size - 12).decodeToString()
        }
    }

    private val file = "entry-" + UUID.randomUUID() + ".db"
    private val cipher = HostCipher()
    private val task = "task-synthetic"
    private val logical = LogicalIdempotencyKeyGenerator.logicalOperationId(task, 2)
    private val identity = TrustedAppIdentity(transportKind = TrustedAppIdentity.TRANSPORT_ANDROID_BINDER,
        principalId = "synthetic", appId = "paos.expense")
    private val caller = TrustedCallerPrincipal.localAgent().callerNamespace
    private val hash = CanonicalJson.sha256Hex(buildJsonObject { put("amount", "48.00") })
    private val key = LogicalIdempotencyKeyGenerator.derive(caller, task, logical, identity.grantScopeKey, "expense.create", hash)
    private val id = EntryReview.entryId(key, hash)
    private val summary = PersistedPendingWriteSummary("wop-test", identity.appId, "Expense", "expense.create",
        listOf("amount"), key, "OUTCOME_UNKNOWN", deviceId = identity.deviceId, callerNamespace = caller,
        entryHash = hash, entryScope = identity.grantScopeKey, entryGeneration = "synthetic-generation")
    private val proof = EntryLookup(id, id, 1) { true }

    private suspend fun reopen(block: suspend SessionRepository.() -> Unit) {
        val database = SessionDatabase.create(RuntimeEnvironment.getApplication(), file)
        try { block(SessionRepository(database, cipher)) } finally { database.close() }
    }

    private suspend fun SessionRepository.operation() =
        (createOperationLedger().listForTask(task) as LedgerReadResult.Success).value.single()

    private suspend fun SessionRepository.seed(step: String = "fast-prior", checkpoint: Boolean = true) {
        val ledger = createOperationLedger()
        check(ledger.recordPrepared(AutonomousOperationRecord(task, logical, step, 2, identity.grantScopeKey,
            identity.appId, summary.appName, summary.entryGeneration, summary.aapToolName, SideEffect.WRITE, hash, key,
            AutonomousOperationState.PREPARED)))
        check(ledger.markDispatched(task, logical))
        check(ledger.markOutcomeUnknown(task, logical))
        if (!checkpoint) return
        val ref = TaskEvidenceRef(step, "call", identity.appId, summary.appName, summary.aapToolName, SideEffect.WRITE,
            "OUTCOME_UNKNOWN", key, outcomeUncertain = true, logicalOperationId = logical,
            targetGrantScopeKey = identity.grantScopeKey, appInstanceGeneration = summary.entryGeneration)
        val plan = if (step == "fast-prior") null else TaskPlan("plan", goal = "synthetic", steps = listOf(
            PlanStep(step, "first", suggestedTools = listOf(summary.aapToolName), status = PlanStepStatus.BLOCKED,
                errorCode = "OUTCOME_UNKNOWN", evidenceRefs = listOf(ref)),
            PlanStep("remaining", "independent")
        ))
        check(saveAutonomousCheckpoint(AutonomousTaskCheckpoint(task, "conversation", "run", "",
            if (plan == null) TaskExecutionPath.FAST else TaskExecutionPath.SLOW, plan, GoalVerificationStatus.WAITING_USER,
            evidenceRefs = listOf(ref), budgetUsage = BudgetUsageSnapshot(4, 2, 6, 2, 6, 0, 1, 1, 5000),
            hasUncertainWrite = true, lastErrorCode = "OUTCOME_UNKNOWN",
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION)))
    }

    private suspend fun SessionRepository.assertUnknown() {
        check(operation().state == AutonomousOperationState.OUTCOME_UNKNOWN)
        val cp = checkNotNull(loadCheckpoint(task))
        check(cp.hasUncertainWrite && cp.evidenceRefs.single().outcomeUncertain)
    }

    private suspend fun SessionRepository.refuse(s: PersistedPendingWriteSummary = summary, p: EntryLookup = proof) {
        check(!runCatching { confirmEntry(s, p) }.getOrDefault(false))
    }

    @Test fun reopenedRoomRepairsSameOperationEvenAfterCommitBeforeJournalRemoval() = runBlocking {
        reopen { seed() }
        repeat(2) {
            reopen { check(confirmEntry(summary, proof)) }
            reopen {
                val op = operation()
                check(op.logicalOperationId == logical && op.idempotencyKey == key && op.canonicalArgsHash == hash)
                check(op.businessObjectId == id && op.businessRevision == 1 && op.state == AutonomousOperationState.CONFIRMED_SUCCESS)
                val cp = checkNotNull(loadCheckpoint(task))
                val ref = cp.evidenceRefs.single()
                check(!cp.hasUncertainWrite && !cp.isResumable && cp.nextOperationSequence == 3)
                check(ref.writeCommitted && !ref.outcomeUncertain && ref.businessObjectId == id && ref.cloudEgressBlocked)
            }
        }
    }

    @Test fun rollbackOnCheckpointEncryptionFailureAndLateRevocation() = runBlocking {
        reopen { seed("expense-step") }
        var attempts = 0
        cipher.onCheckpoint = { attempts++; error("Injected checkpoint encryption failure") }
        reopen { refuse() }
        check(attempts == 1)
        var epoch = 0
        val stale = EntryLookup(id, id, 1) { epoch == 0 }
        cipher.onCheckpoint = { epoch++ }
        reopen { assertUnknown(); refuse(p = stale) }
        check(epoch == 1)
        cipher.onCheckpoint = {}
        reopen { assertUnknown(); refuse(p = stale); check(confirmEntry(summary, proof)) }
        reopen {
            val cp = checkNotNull(loadCheckpoint(task))
            check(cp.isResumable && !cp.hasUncertainWrite)
            val steps = checkNotNull(cp.plan).steps
            check(steps.first().evidenceRefs.single().writeCommitted && steps.last().status == PlanStepStatus.PENDING)
        }
    }

    @Test fun rejectWrongKeyIdRevisionGenerationMissingOrFailedOperation() = runBlocking {
        reopen {
            refuse()
            seed()
            refuse(p = EntryLookup("wrong", "wrong", 1) { true })
            refuse(p = EntryLookup(id, "other", 1) { true })
            refuse(p = EntryLookup(id, id, 2) { true })
            refuse(summary.copy(entryGeneration = "other"))
            refuse(summary.copy(idempotencyKey = "wrong"))
            refuse(summary.copy(entryHash = "wrong"))
            assertUnknown()
            check(createOperationLedger().markDefinitelyFailed(task, logical, "FAILED"))
            refuse()
        }
        reopen {
            check(operation().state == AutonomousOperationState.DEFINITELY_FAILED)
            check(loadCheckpoint(task)?.hasUncertainWrite == true)
        }
    }

    @Test fun directCallWithoutPlanRecoversOnlyTheOriginalOperation() = runBlocking {
        reopen { seed("direct", checkpoint = false) }
        reopen { check(confirmEntry(summary, proof)) }
        reopen { check(operation().businessObjectId == id && loadCheckpoint(task) == null) }
    }
}
