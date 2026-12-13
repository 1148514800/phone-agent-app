package com.paos.agent.core.autonomous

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
 * (Phase 3.9.1 P1-01).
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
 * Privacy-safe, operation-level durable ledger record.
 *
 * Security invariants:
 * - Never stores raw private arguments, note bodies, or API keys — only `canonicalArgsHash`
 *   and minimal receipt metadata (`businessObjectId`, `businessRevision`, `statusCode`).
 * - Persisted BEFORE IPC dispatch (`PREPARED` -> `DISPATCHED`) and updated to `CONFIRMED_SUCCESS`
 *   BEFORE clearing [com.paos.agent.core.PendingWriteJournal].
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
    val updatedAtEpochMs: Long = System.currentTimeMillis()
)

data class BusinessReceiptMetadata(
    val businessObjectId: String? = null,
    val businessRevision: Int? = null
)

/**
 * Context passed into [com.paos.agent.core.SecureToolExecutionRequest] when an operation executes
 * as part of an autonomous task, binding monotonic operation sequence, logical idempotency key,
 * and durable operation-ledger commit ordering.
 */
data class AutonomousOperationContext(
    val taskId: String,
    val stepId: String,
    val logicalOperationId: String,
    val operationSequence: Int,
    val operationLedger: AutonomousOperationLedger,
    /**
     * Sequence floor at the start of the current step execution attempt. Any CONFIRMED_SUCCESS write
     * with `operationSequence < attemptStartOperationSequence` OR a different `stepId` is treated as
     * a prior committed write across crash recovery or replanning and refused from blind re-dispatch.
     */
    val attemptStartOperationSequence: Int = operationSequence,
    /**
     * False by default: if this task already has a CONFIRMED_SUCCESS write with identical
     * `(targetGrantScopeKey, aapToolName, canonicalArgsHash)` from a prior step or prior recovery attempt,
     * refuse to blindly re-dispatch!
     */
    val allowDuplicateConfirmedWrite: Boolean = false,
    /**
     * Optional deterministic hook invoked AFTER `operationLedger.markConfirmedSuccess` succeeds
     * and BEFORE `PendingWriteJournal` is cleared (used for crash-window verification tests).
     */
    val onAfterLedgerConfirmedBeforeJournalClear: (suspend (AutonomousOperationRecord) -> Unit)? = null
)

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
    val onAfterLedgerConfirmedBeforeJournalClear: (suspend (AutonomousOperationRecord) -> Unit)? = null
)

/**
 * Durable operation ledger interface implemented by encrypted Room storage on Android and
 * [InMemoryAutonomousOperationLedger] in JVM tests.
 *
 * All write methods return `Boolean` (`true` ONLY on confirmed durable persistence); callers MUST
 * treat `false` or exceptions as fail-closed.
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

    suspend fun findByLogicalOperationId(taskId: String, logicalOperationId: String): AutonomousOperationRecord?

    suspend fun findByIdempotencyKey(idempotencyKey: String): AutonomousOperationRecord?

    /**
     * Finds any CONFIRMED_SUCCESS operation in [taskId] matching exact `(targetGrantScopeKey, aapToolName, canonicalArgsHash)`.
     */
    suspend fun findConfirmedDuplicate(
        taskId: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        canonicalArgsHash: String
    ): AutonomousOperationRecord?

    suspend fun listForTask(taskId: String): List<AutonomousOperationRecord>

    suspend fun maxOperationSequence(taskId: String): Int =
        listForTask(taskId).maxOfOrNull { it.operationSequence } ?: 0
}

/**
 * Derives deterministic, collision-resistant, AAP v0.1 length-safe (`<= 64` chars) idempotency keys
 * at the logical-task-operation level (Phase 3.9.1 P1-05).
 *
 * Guarantees:
 * - Independent operations (even with identical tool + arguments in the same task) carry distinct
 *   `logicalOperationId`s and therefore produce distinct idempotency keys.
 * - Retrying the exact same logical operation produces the exact same idempotency key.
 * - Length-prefixed canonical framing prevents delimiter collisions across arbitrary IDs.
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
        // Also inspect a single nested object (`item`, `event`, `note`, `todo`, `record`, `data`) if top-level didn't expose it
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
 * Pure-JVM thread-safe in-memory [AutonomousOperationLedger] with optional fault-injection controls
 * for deterministic reliability & crash-recovery testing.
 */
class InMemoryAutonomousOperationLedger : AutonomousOperationLedger {
    private val mutex = Mutex()
    private val records = linkedMapOf<String, AutonomousOperationRecord>()

    @Volatile var failOnPrepare: Boolean = false
    @Volatile var failOnMarkDispatched: Boolean = false
    @Volatile var failOnMarkConfirmed: Boolean = false
    @Volatile var onAfterPrepare: (suspend (AutonomousOperationRecord) -> Unit)? = null
    @Volatile var onAfterConfirmed: (suspend (AutonomousOperationRecord) -> Unit)? = null

    private fun key(taskId: String, logicalOperationId: String): String = "$taskId|$logicalOperationId"

    override suspend fun recordPrepared(record: AutonomousOperationRecord): Boolean {
        if (failOnPrepare) return false
        mutex.withLock {
            records[key(record.taskId, record.logicalOperationId)] = record
        }
        onAfterPrepare?.invoke(record)
        return true
    }

    override suspend fun markDispatched(taskId: String, logicalOperationId: String, updatedAtEpochMs: Long): Boolean {
        if (failOnMarkDispatched) return false
        return mutex.withLock {
            val k = key(taskId, logicalOperationId)
            val cur = records[k] ?: return@withLock false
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
                updatedAtEpochMs = updatedAtEpochMs
            )
            records[k] = next
            next
        } ?: return false
        onAfterConfirmed?.invoke(updated)
        return true
    }

    override suspend fun markDefinitelyFailed(
        taskId: String,
        logicalOperationId: String,
        statusCode: String,
        updatedAtEpochMs: Long
    ): Boolean = mutex.withLock {
        val k = key(taskId, logicalOperationId)
        val cur = records[k] ?: return@withLock false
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
        records[k] = cur.copy(
            state = AutonomousOperationState.OUTCOME_UNKNOWN,
            statusCode = statusCode,
            updatedAtEpochMs = updatedAtEpochMs
        )
        true
    }

    override suspend fun findByLogicalOperationId(taskId: String, logicalOperationId: String): AutonomousOperationRecord? =
        mutex.withLock { records[key(taskId, logicalOperationId)] }

    override suspend fun findByIdempotencyKey(idempotencyKey: String): AutonomousOperationRecord? =
        mutex.withLock { records.values.firstOrNull { it.idempotencyKey == idempotencyKey } }

    override suspend fun findConfirmedDuplicate(
        taskId: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        canonicalArgsHash: String
    ): AutonomousOperationRecord? = mutex.withLock {
        records.values.firstOrNull {
            it.taskId == taskId &&
                it.state == AutonomousOperationState.CONFIRMED_SUCCESS &&
                it.targetGrantScopeKey == targetGrantScopeKey &&
                it.aapToolName == aapToolName &&
                it.canonicalArgsHash == canonicalArgsHash
        }
    }

    override suspend fun listForTask(taskId: String): List<AutonomousOperationRecord> = mutex.withLock {
        records.values.filter { it.taskId == taskId }.sortedBy { it.operationSequence }
    }
}
