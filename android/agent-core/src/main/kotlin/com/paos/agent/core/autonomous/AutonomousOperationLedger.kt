package com.paos.agent.core.autonomous

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Durable operation-level lifecycle state for write/destructive operations inside autonomous tasks
 * (Phase 3.9.1 P1-01 & Phase 3.9.2 P1-01).
 */
@Serializable
enum class AutonomousOperationState {
    PREPARED,
    DISPATCHED,
    CONFIRMED_SUCCESS,
    DEFINITELY_FAILED,
    OUTCOME_UNKNOWN
}

/**
 * Explicit error taxonomy distinguishing normal empty reads from I/O or decryption failures
 * (Phase 3.9.2 P1-01).
 */
enum class LedgerErrorKind {
    READ_ERROR,
    DECRYPTION_OR_CORRUPTION,
    INVALID_STATE_TRANSITION
}

/**
 * Explicit fail-closed result for all [AutonomousOperationLedger] reads.
 * Callers MUST NEVER convert [Failure] into an empty list or null record.
 */
sealed interface LedgerReadResult<out T> {
    data class Success<T>(val value: T) : LedgerReadResult<T>
    data class Failure(val kind: LedgerErrorKind, val message: String) : LedgerReadResult<Nothing>
}

/**
 * Privacy-safe, operation-level durable ledger record.
 *
 * Security invariants:
 * - Never stores raw private arguments, note bodies, or API keys — only `canonicalArgsHash`
 *   and minimal receipt metadata (`businessObjectId`, `businessRevision`, `statusCode`).
 * - Persisted BEFORE IPC dispatch (`PREPARED` -> `DISPATCHED`) and updated to `CONFIRMED_SUCCESS`
 *   BEFORE clearing [com.paos.agent.core.PendingWriteJournal].
 * - `CONFIRMED_SUCCESS` is terminal and CANNOT be downgraded to FAILED/UNKNOWN/PREPARED/DISPATCHED.
 * - Tracks `dataClassification`, `cloudEgressApproved`, `egressGrantKeys`, and `usedOneTimeEgress`
 *   so crash windows between write commit and egress approval default fail-closed (`cloudEgressApproved = false`).
 */
@Serializable
data class AutonomousOperationRecord(
    val taskId: String,
    val logicalOperationId: String,
    val stepId: String,
    val operationSequence: Int,
    val targetGrantScopeKey: String,
    val targetAppId: String,
    val targetAppName: String,
    val appInstanceGeneration: String? = null,
    val aapToolName: String,
    val sideEffect: SideEffect,
    val canonicalArgsHash: String,
    val idempotencyKey: String,
    val state: AutonomousOperationState,
    val businessObjectId: String? = null,
    val businessRevision: Int? = null,
    val statusCode: String? = null,
    val cloudEgressBlocked: Boolean = false,
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
    // Phase 3.9.2 P1-02 & P1-03 additions (with backward-compatible defaults)
    val planRevision: Int = 1,
    val dataClassification: DataClassification? = null,
    val cloudEgressApproved: Boolean = false,
    val egressGrantKeys: Set<String> = emptySet(),
    val usedOneTimeEgress: Boolean = false
)

data class BusinessReceiptMetadata(
    val businessObjectId: String? = null,
    val businessRevision: Int? = null
)

/**
 * Context passed into [com.paos.agent.core.SecureToolExecutionRequest] when an operation executes
 * as part of an autonomous task, binding monotonic operation sequence, logical idempotency key,
 * plan revision / recovery state, and durable operation-ledger commit ordering.
 */
data class AutonomousOperationContext(
    val taskId: String,
    val stepId: String,
    val logicalOperationId: String,
    val operationSequence: Int,
    val operationLedger: AutonomousOperationLedger,
    /**
     * Sequence floor at the start of the current step execution attempt.
     */
    val attemptStartOperationSequence: Int = operationSequence,
    /**
     * Plan revision of the current step execution (1 for initial plan, >1 for replans).
     */
    val planRevision: Int = 1,
    /**
     * True when executing a step recovered from an interrupted/failed checkpoint.
     */
    val isRecoveryAttempt: Boolean = false,
    /**
     * Number of identical-args writes explicitly requested by the user goal (fallback when [operationQuotas] is empty; default 1).
     */
    val requestedIdenticalWriteQuota: Int = 1,
    /**
     * Phase 3.10 Section 3: Operation-scoped identical-write quotas keyed by
     * `"$appId|${actionKind.name}"` or `"*|${actionKind.name}"` so a number targeting one APP/action
     * (e.g. "create 3 todos and save 1 note") NEVER expands the duplicate quota of an unrelated APP/tool!
     */
    val operationQuotas: Map<String, Int> = emptyMap(),
    /**
     * Explicit user authorization override allowing an additional identical-args operation.
     */
    val allowDuplicateConfirmedWrite: Boolean = false,
    /**
     * When true and an identical-args write exceeds the explicit quota for this operation (whether in the
     * same step or a different step), pause and ask the user for explicit duplicate confirmation instead of
     * silently dispatching!
     */
    val requireExplicitDuplicateConfirmation: Boolean = true,
    /**
     * Optional deterministic hook invoked AFTER `operationLedger.markConfirmedSuccess` succeeds
     * and BEFORE `PendingWriteJournal` is cleared (used for crash-window verification tests).
     */
    val onAfterLedgerConfirmedBeforeJournalClear: (suspend (AutonomousOperationRecord) -> Unit)? = null
) {
    /**
     * Resolves the maximum number of identical-args confirmed writes explicitly authorized for the
     * specific `(appId, aapToolName, sideEffect)` target (always >= 1).
     */
    fun effectiveQuotaFor(appId: String, aapToolName: String, sideEffect: SideEffect): Int {
        if (operationQuotas.isEmpty()) {
            return requestedIdenticalWriteQuota.coerceAtLeast(1)
        }
        val action = GoalRequirementExtractor.inferToolActionKind(aapToolName, sideEffect).name
        val exactAppTool = operationQuotas["$appId|$aapToolName"]
        val appAction = operationQuotas["$appId|$action"]
        val anyAppAction = operationQuotas["*|$action"]
        return (exactAppTool ?: appAction ?: anyAppAction ?: 1).coerceAtLeast(1)
    }
}

/**
 * Step-level binding injected by [AutonomousTaskOrchestrator] into [com.paos.agent.core.AgentRunExecutionPolicy]
 * so every tool call executed inside a step receives a globally monotonic `operationSequence`,
 * a stable `logicalOperationId`, and durable operation-ledger commit ordering.
 */
data class AutonomousStepExecutionBinding(
    val taskId: String,
    val stepId: String,
    val operationLedger: AutonomousOperationLedger,
    val operationSequenceCounter: AtomicInteger,
    val attemptStartOperationSequence: Int,
    val planRevision: Int = 1,
    val isRecoveryAttempt: Boolean = false,
    val requestedIdenticalWriteQuota: Int = 1,
    val operationQuotas: Map<String, Int> = emptyMap(),
    val allowDuplicateConfirmedWrite: Boolean = false,
    val onAfterLedgerConfirmedBeforeJournalClear: (suspend (AutonomousOperationRecord) -> Unit)? = null
)

/**
 * Durable operation ledger interface implemented by encrypted Room storage on Android and
 * [InMemoryAutonomousOperationLedger] in JVM tests.
 *
 * Security invariants (Phase 3.9.2 P1-01):
 * - All write methods return `Boolean` (`true` ONLY on confirmed durable persistence); `CONFIRMED_SUCCESS`
 *   records can NEVER be downgraded by failed/unknown/prepare/dispatch transitions.
 * - All read methods return [LedgerReadResult] so storage/decryption errors are NEVER silently treated as empty.
 */
interface AutonomousOperationLedger {
    suspend fun recordPrepared(record: AutonomousOperationRecord): Boolean
    suspend fun markDispatched(taskId: String, logicalOperationId: String, updatedAtEpochMs: Long = System.currentTimeMillis()): Boolean
    suspend fun markConfirmedSuccess(
        taskId: String,
        logicalOperationId: String,
        businessObjectId: String? = null,
        businessRevision: Int? = null,
        statusCode: String = "SUCCESS",
        cloudEgressBlocked: Boolean = false,
        dataClassification: DataClassification? = null,
        cloudEgressApproved: Boolean = false,
        egressGrantKeys: Set<String> = emptySet(),
        usedOneTimeEgress: Boolean = false,
        updatedAtEpochMs: Long = System.currentTimeMillis()
    ): Boolean

    /**
     * Records post-write cloud egress decision on an already-confirmed operation without ever
     * downgrading `CONFIRMED_SUCCESS` (Phase 3.9.2 P1-02 #10).
     */
    suspend fun markEgressDecision(
        taskId: String,
        logicalOperationId: String,
        approved: Boolean,
        egressGrantKeys: Set<String> = emptySet(),
        usedOneTimeEgress: Boolean = false,
        updatedAtEpochMs: Long = System.currentTimeMillis()
    ): Boolean

    suspend fun markDefinitelyFailed(
        taskId: String,
        logicalOperationId: String,
        statusCode: String,
        updatedAtEpochMs: Long = System.currentTimeMillis()
    ): Boolean

    suspend fun markOutcomeUnknown(
        taskId: String,
        logicalOperationId: String,
        statusCode: String = "OUTCOME_UNKNOWN",
        updatedAtEpochMs: Long = System.currentTimeMillis()
    ): Boolean

    suspend fun findByLogicalOperationId(taskId: String, logicalOperationId: String): LedgerReadResult<AutonomousOperationRecord?>

    suspend fun findByIdempotencyKey(idempotencyKey: String): LedgerReadResult<AutonomousOperationRecord?>

    /**
     * Returns ALL CONFIRMED_SUCCESS operations in [taskId] matching exact `(targetGrantScopeKey, aapToolName, canonicalArgsHash)`
     * ordered by `operationSequence` ascending. Fails closed on any read or decryption error.
     */
    suspend fun findConfirmedDuplicates(
        taskId: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        canonicalArgsHash: String
    ): LedgerReadResult<List<AutonomousOperationRecord>>

    suspend fun listForTask(taskId: String): LedgerReadResult<List<AutonomousOperationRecord>>

    suspend fun maxOperationSequence(taskId: String): LedgerReadResult<Int> =
        when (val res = listForTask(taskId)) {
            is LedgerReadResult.Success -> LedgerReadResult.Success(res.value.maxOfOrNull { it.operationSequence } ?: 0)
            is LedgerReadResult.Failure -> res
        }
}

/**
 * Derives deterministic, collision-resistant, AAP v0.1 length-safe (`<= 64` chars) idempotency keys
 * at the logical-task-operation level (Phase 3.9.1 P1-05).
 */
object LogicalIdempotencyKeyGenerator {
    const val KEY_PREFIX = "pt2-"
    const val MAX_AAP_KEY_LEN = 64

    fun logicalOperationId(taskId: String, operationSequence: Int): String =
        "$taskId#op-$operationSequence"

    fun derive(
        callerNamespace: String,
        taskId: String,
        logicalOperationId: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        canonicalArgsHash: String
    ): String {
        val parts = listOf(
            "v2",
            callerNamespace,
            taskId,
            logicalOperationId,
            targetGrantScopeKey,
            aapToolName,
            canonicalArgsHash
        )
        val framed = parts.joinToString("|") { "${it.length}:$it" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(framed.toByteArray(StandardCharsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        val key = "$KEY_PREFIX${hex.take(40)}"
        check(key.length <= MAX_AAP_KEY_LEN)
        return key
    }

    /**
     * Generically extracts a business object ID and revision from an AAP tool output payload
     * without hardcoding any specific APP name.
     */
    fun extractBusinessReceiptMetadata(output: JsonObject?): BusinessReceiptMetadata {
        if (output == null) return BusinessReceiptMetadata()
        val candidateIdKeys = listOf(
            "id", "eventId", "noteId", "todoId", "itemId", "recordId", "objectId", "taskId", "entityId"
        )
        var foundId: String? = null
        var foundRev: Int? = output["revision"]?.jsonPrimitive?.intOrNull
        for (k in candidateIdKeys) {
            val v = output[k]?.jsonPrimitive?.contentOrNull?.trim()
            if (!v.isNullOrBlank()) {
                foundId = v.take(128)
                break
            }
        }
        if (foundId == null || foundRev == null) {
            val nestedKeys = listOf("item", "record", "entity", "data", "event", "note", "todo")
            for (nk in nestedKeys) {
                val nested = runCatching { output[nk]?.jsonObject }.getOrNull() ?: continue
                if (foundId == null) {
                    for (k in candidateIdKeys) {
                        val v = nested[k]?.jsonPrimitive?.contentOrNull?.trim()
                        if (!v.isNullOrBlank()) {
                            foundId = v.take(128)
                            break
                        }
                    }
                }
                if (foundRev == null) {
                    foundRev = nested["revision"]?.jsonPrimitive?.intOrNull
                }
            }
        }
        return BusinessReceiptMetadata(businessObjectId = foundId, businessRevision = foundRev)
    }
}

/**
 * Pure-JVM thread-safe in-memory [AutonomousOperationLedger] with deterministic fault-injection controls
 * (storage errors, single-record corruption, immutable CONFIRMED_SUCCESS protection).
 */
class InMemoryAutonomousOperationLedger : AutonomousOperationLedger {
    private val mutex = Mutex()
    private val records = linkedMapOf<String, AutonomousOperationRecord>()

    @Volatile var failOnPrepare: Boolean = false
    @Volatile var failOnMarkDispatched: Boolean = false
    @Volatile var failOnMarkConfirmed: Boolean = false
    @Volatile var failOnReadKind: LedgerErrorKind? = null
    val corruptedLogicalOpIds: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    @Volatile var onAfterPrepare: (suspend (AutonomousOperationRecord) -> Unit)? = null
    @Volatile var onAfterConfirmed: (suspend (AutonomousOperationRecord) -> Unit)? = null

    private fun key(taskId: String, logicalOperationId: String): String = "$taskId|$logicalOperationId"

    private fun checkReadFault(recordsToCheck: Collection<AutonomousOperationRecord> = emptyList()): LedgerReadResult.Failure? {
        failOnReadKind?.let { kind ->
            return LedgerReadResult.Failure(kind, "Injected operation ledger failure ($kind)")
        }
        val bad = recordsToCheck.firstOrNull { it.logicalOperationId in corruptedLogicalOpIds }
        if (bad != null) {
            return LedgerReadResult.Failure(
                LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                "Operation ledger record '${bad.logicalOperationId}' failed decryption/integrity check"
            )
        }
        return null
    }

    override suspend fun recordPrepared(record: AutonomousOperationRecord): Boolean {
        if (failOnPrepare) return false
        val ok = mutex.withLock {
            val k = key(record.taskId, record.logicalOperationId)
            val existing = records[k]
            // P1-01 #7: NEVER overwrite or downgrade an already CONFIRMED_SUCCESS record!
            if (existing?.state == AutonomousOperationState.CONFIRMED_SUCCESS) return@withLock false
            records[k] = record
            true
        }
        if (ok) onAfterPrepare?.invoke(record)
        return ok
    }

    override suspend fun markDispatched(taskId: String, logicalOperationId: String, updatedAtEpochMs: Long): Boolean {
        if (failOnMarkDispatched) return false
        return mutex.withLock {
            val k = key(taskId, logicalOperationId)
            val cur = records[k] ?: return@withLock false
            if (cur.state == AutonomousOperationState.CONFIRMED_SUCCESS) return@withLock false
            records[k] = cur.copy(state = AutonomousOperationState.DISPATCHED, updatedAtEpochMs = updatedAtEpochMs)
            true
        }
    }

    override suspend fun markConfirmedSuccess(
        taskId: String,
        logicalOperationId: String,
        businessObjectId: String?,
        businessRevision: Int?,
        statusCode: String,
        cloudEgressBlocked: Boolean,
        dataClassification: DataClassification?,
        cloudEgressApproved: Boolean,
        egressGrantKeys: Set<String>,
        usedOneTimeEgress: Boolean,
        updatedAtEpochMs: Long
    ): Boolean {
        if (failOnMarkConfirmed) return false
        val updated = mutex.withLock {
            val k = key(taskId, logicalOperationId)
            val cur = records[k] ?: return@withLock null
            val next = cur.copy(
                state = AutonomousOperationState.CONFIRMED_SUCCESS,
                businessObjectId = businessObjectId ?: cur.businessObjectId,
                businessRevision = businessRevision ?: cur.businessRevision,
                statusCode = statusCode,
                cloudEgressBlocked = cloudEgressBlocked,
                dataClassification = dataClassification ?: cur.dataClassification,
                cloudEgressApproved = cloudEgressApproved || cur.cloudEgressApproved,
                egressGrantKeys = cur.egressGrantKeys + egressGrantKeys,
                usedOneTimeEgress = cur.usedOneTimeEgress || usedOneTimeEgress,
                updatedAtEpochMs = updatedAtEpochMs
            )
            records[k] = next
            next
        } ?: return false
        onAfterConfirmed?.invoke(updated)
        return true
    }

    override suspend fun markEgressDecision(
        taskId: String,
        logicalOperationId: String,
        approved: Boolean,
        egressGrantKeys: Set<String>,
        usedOneTimeEgress: Boolean,
        updatedAtEpochMs: Long
    ): Boolean = mutex.withLock {
        val k = key(taskId, logicalOperationId)
        val cur = records[k] ?: return@withLock false
        records[k] = cur.copy(
            cloudEgressBlocked = !approved,
            cloudEgressApproved = approved,
            egressGrantKeys = if (approved) cur.egressGrantKeys + egressGrantKeys else emptySet(),
            usedOneTimeEgress = approved && usedOneTimeEgress,
            updatedAtEpochMs = updatedAtEpochMs
        )
        true
    }

    override suspend fun markDefinitelyFailed(
        taskId: String,
        logicalOperationId: String,
        statusCode: String,
        updatedAtEpochMs: Long
    ): Boolean = mutex.withLock {
        val k = key(taskId, logicalOperationId)
        val cur = records[k] ?: return@withLock false
        // P1-01 #7: NEVER downgrade CONFIRMED_SUCCESS to DEFINITELY_FAILED!
        if (cur.state == AutonomousOperationState.CONFIRMED_SUCCESS) return@withLock false
        records[k] = cur.copy(
            state = AutonomousOperationState.DEFINITELY_FAILED,
            statusCode = statusCode,
            updatedAtEpochMs = updatedAtEpochMs
        )
        true
    }

    override suspend fun markOutcomeUnknown(
        taskId: String,
        logicalOperationId: String,
        statusCode: String,
        updatedAtEpochMs: Long
    ): Boolean = mutex.withLock {
        val k = key(taskId, logicalOperationId)
        val cur = records[k] ?: return@withLock false
        // P1-01 #7: NEVER downgrade CONFIRMED_SUCCESS to OUTCOME_UNKNOWN!
        if (cur.state == AutonomousOperationState.CONFIRMED_SUCCESS) return@withLock false
        records[k] = cur.copy(
            state = AutonomousOperationState.OUTCOME_UNKNOWN,
            statusCode = statusCode,
            updatedAtEpochMs = updatedAtEpochMs
        )
        true
    }

    override suspend fun findByLogicalOperationId(taskId: String, logicalOperationId: String): LedgerReadResult<AutonomousOperationRecord?> =
        mutex.withLock {
            checkReadFault()?.let { return@withLock it }
            if (logicalOperationId in corruptedLogicalOpIds) {
                return@withLock LedgerReadResult.Failure(
                    LedgerErrorKind.DECRYPTION_OR_CORRUPTION,
                    "Operation ledger record '$logicalOperationId' failed decryption/integrity check"
                )
            }
            LedgerReadResult.Success(records[key(taskId, logicalOperationId)])
        }

    override suspend fun findByIdempotencyKey(idempotencyKey: String): LedgerReadResult<AutonomousOperationRecord?> =
        mutex.withLock {
            checkReadFault()?.let { return@withLock it }
            val hit = records.values.firstOrNull { it.idempotencyKey == idempotencyKey }
            if (hit != null) {
                checkReadFault(listOf(hit))?.let { return@withLock it }
            }
            LedgerReadResult.Success(hit)
        }

    override suspend fun findConfirmedDuplicates(
        taskId: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        canonicalArgsHash: String
    ): LedgerReadResult<List<AutonomousOperationRecord>> = mutex.withLock {
        val taskRecords = records.values.filter { it.taskId == taskId }
        checkReadFault(taskRecords)?.let { return@withLock it }
        val matches = taskRecords.filter {
            it.state == AutonomousOperationState.CONFIRMED_SUCCESS &&
                it.targetGrantScopeKey == targetGrantScopeKey &&
                it.aapToolName == aapToolName &&
                it.canonicalArgsHash == canonicalArgsHash
        }.sortedBy { it.operationSequence }
        LedgerReadResult.Success(matches)
    }

    override suspend fun listForTask(taskId: String): LedgerReadResult<List<AutonomousOperationRecord>> = mutex.withLock {
        val taskRecords = records.values.filter { it.taskId == taskId }.sortedBy { it.operationSequence }
        checkReadFault(taskRecords)?.let { return@withLock it }
        LedgerReadResult.Success(taskRecords)
    }
}
