package com.paos.agent.core

import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.agent.core.autonomous.AutonomousOperationContext
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.EntryLookup
import com.paos.agent.core.autonomous.EntryRecovery
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.agent.core.autonomous.LogicalIdempotencyKeyGenerator
import com.paos.protocol.AapConstants
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import com.paos.protocol.sha256Utf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class CallSourceKind {
    LOCAL_AGENT,
    MANUAL_DEBUG,
    REMOTE_DEVICE,
    SAFE_RETRY
}

enum class AuthorizationCheckStage {
    PRE_APPROVAL,
    POST_APPROVAL,
    PRE_DISPATCH,
    PRE_RETRY,
    PRE_EGRESS
}

data class RemoteAuthorizationCheckResult(
    val allowed: Boolean,
    val errorCode: String? = null,
    val safeReason: String? = null
) {
    companion object {
        val ALLOWED = RemoteAuthorizationCheckResult(allowed = true)
        fun denied(errorCode: String, reason: String) =
            RemoteAuthorizationCheckResult(allowed = false, errorCode = errorCode, safeReason = reason)
    }
}

/**
 * Live remote device trust & permission verifier invoked directly inside [SecureToolExecutor]
 * at EVERY security checkpoint: pre-approval, post-approval, pre-dispatch, pre-retry, and pre-egress.
 */
fun interface RemoteAuthorizationVerifier {
    fun verify(
        caller: TrustedCallerPrincipal,
        trustRef: AgentAppTrustRef,
        tool: AgentCallableTool,
        stage: AuthorizationCheckStage
    ): RemoteAuthorizationCheckResult
}

/**
 * Privacy-safe persisted metadata record for an approved / executed remote write operation (Phase 3.1 Section 4).
 * NEVER stores private argument plaintext — stores only canonical SHA-256 hash and identity/tool bindings.
 */
@Serializable
data class PersistedRemoteOpRecord(
    val callerNamespace: String,
    val peerDeviceId: String,
    val peerCertSha256: String,
    val targetGrantScopeKey: String,
    val aapToolName: String,
    val idempotencyKey: String,
    val canonicalArgsHash: String,
    val toolDefinitionHash: String,
    val idempotencyRequired: Boolean,
    val state: String, // APPROVED_IN_FLIGHT or CONFIRMED_SUCCESS
    val timestampIso: String = Instant.now().toString(),
    /** Target APP data-lifecycle generation captured at dispatch; changes on APP data clear/reinstall (Phase 3.8 3.2B). */
    val appInstanceGeneration: String? = null
)

interface RemoteOperationLedger {
    fun find(callerNamespace: String, targetGrantScopeKey: String, aapToolName: String, idempotencyKey: String): PersistedRemoteOpRecord?
    /** Returns true ONLY if durably saved; false aborts dispatch (default-deny). */
    fun save(record: PersistedRemoteOpRecord): Boolean
    fun remove(callerNamespace: String, targetGrantScopeKey: String, aapToolName: String, idempotencyKey: String) {}
    fun revokeForDevice(peerDeviceId: String)
}

class InMemoryRemoteOperationLedger(
    initial: List<PersistedRemoteOpRecord> = emptyList()
) : RemoteOperationLedger {
    private val map = LinkedHashMap<String, PersistedRemoteOpRecord>(64, 0.75f, true)

    init {
        initial.forEach { rec -> map[ledgerKey(rec.callerNamespace, rec.targetGrantScopeKey, rec.aapToolName, rec.idempotencyKey)] = rec }
    }

    @Synchronized
    override fun find(
        callerNamespace: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String
    ): PersistedRemoteOpRecord? = map[ledgerKey(callerNamespace, targetGrantScopeKey, aapToolName, idempotencyKey)]

    @Synchronized
    override fun save(record: PersistedRemoteOpRecord): Boolean {
        map[ledgerKey(record.callerNamespace, record.targetGrantScopeKey, record.aapToolName, record.idempotencyKey)] = record
        while (map.size > MAX_ENTRIES) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)
        }
        return true
    }

    @Synchronized
    override fun remove(
        callerNamespace: String,
        targetGrantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String
    ) {
        map.remove(ledgerKey(callerNamespace, targetGrantScopeKey, aapToolName, idempotencyKey))
    }

    @Synchronized
    override fun revokeForDevice(peerDeviceId: String) {
        val toRemove = map.entries.filter { it.value.peerDeviceId == peerDeviceId }.map { it.key }
        toRemove.forEach { map.remove(it) }
    }

    companion object {
        private const val MAX_ENTRIES = 256
        fun ledgerKey(callerNamespace: String, targetGrantScopeKey: String, aapToolName: String, idempotencyKey: String): String =
            "$callerNamespace|$targetGrantScopeKey|$aapToolName|$idempotencyKey"
    }
}

/**
 * Verified caller identity bound strictly by the host/transport (never self-reported by LLM or client payload).
 */
data class TrustedCallerPrincipal(
    val sourceKind: CallSourceKind,
    val deviceId: String,
    val deviceName: String,
    val certSha256: String? = null
) {
    val callerNamespace: String
        get() = when (sourceKind) {
            CallSourceKind.LOCAL_AGENT -> "local:agent:$deviceId"
            CallSourceKind.MANUAL_DEBUG -> "local:debug:$deviceId"
            CallSourceKind.SAFE_RETRY -> "local:retry:$deviceId"
            CallSourceKind.REMOTE_DEVICE -> "remote:dev=$deviceId:fp=${certSha256.orEmpty().lowercase()}"
        }

    val displaySummary: String
        get() = when (sourceKind) {
            CallSourceKind.LOCAL_AGENT -> "Local Phone Agent ($deviceName)"
            CallSourceKind.MANUAL_DEBUG -> "Manual Debug Console ($deviceName)"
            CallSourceKind.SAFE_RETRY -> "Safe Retry ($deviceName)"
            CallSourceKind.REMOTE_DEVICE -> "Remote Device: $deviceName ($deviceId)"
        }

    companion object {
        fun localAgent(deviceId: String = "local-android", deviceName: String = "Android"): TrustedCallerPrincipal =
            TrustedCallerPrincipal(CallSourceKind.LOCAL_AGENT, deviceId, deviceName)

        fun manualDebug(deviceId: String = "local-android", deviceName: String = "Android"): TrustedCallerPrincipal =
            TrustedCallerPrincipal(CallSourceKind.MANUAL_DEBUG, deviceId, deviceName)

        fun remoteDevice(deviceId: String, deviceName: String, certSha256: String): TrustedCallerPrincipal =
            TrustedCallerPrincipal(CallSourceKind.REMOTE_DEVICE, deviceId, deviceName, certSha256.lowercase())
    }
}

data class SecureToolExecutionRequest(
    val caller: TrustedCallerPrincipal,
    val runId: String,
    val trustRef: AgentAppTrustRef,
    val aapToolName: String,
    val modelAlias: String = aapToolName,
    val arguments: JsonObject,
    val expectedToolDefinition: AgentCallableTool? = null,
    val clientOperationId: String? = null,
    val callSequence: Int = 1,
    val timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
    val approvalTimeoutMs: Long = DEFAULT_APPROVAL_TIMEOUT_MS,
    val allowDestructive: Boolean = false,
    /** Live transport liveness probe (returns false immediately if client socket closed or server stopped). */
    val isRequestAlive: () -> Boolean = { true },
    val onStateChanged: ((SecureExecutionPhase, String) -> Unit)? = null,
    /** Phase 3.9.1 P1-01 & P1-05: Optional autonomous task operation-ledger & logical idempotency binding. */
    val autonomousContext: AutonomousOperationContext? = null,
    val requireExplicitApproval: Boolean = false,
    /** Gallery 0.5 Section 2: Optional live pre-dispatch guard invoked BOTH before approval AND immediately after approval before IPC dispatch. */
    val preDispatchGuard: (suspend () -> String?)? = null,
    /** Revalidate the exact read dependencies after approval and on explicit same-key retry. */
    val verifySources: (suspend () -> Boolean)? = null,
    val verificationBudgetMs: Long = 0L,
    /** Original local read epochs only. Retain no task or user data in the retry guard. */
    val sourceGrantDenial: (() -> String?)? = null,
    /** Fast non-blocking live policy check evaluated atomically at the Binder dispatch commit boundary. */
    val preDispatchAuthorize: (() -> String?)? = null
) {
    companion object {
        const val DEFAULT_APPROVAL_TIMEOUT_MS = 60_000L
    }
}

enum class SecureExecutionPhase {
    WAITING_APPROVAL,
    EXECUTING_TOOL
}

data class SecureToolExecutionOutcome(
    val toolResult: AgentToolCallResult,
    val effectiveTool: AgentCallableTool? = null,
    val idempotencyKey: String? = null,
    val pendingWriteRetry: PendingWriteRetry? = null,
    val blockedStatus: String? = null,
    val outcomeUncertain: Boolean = toolResult.isOutcomeUncertain,
    val approvalDurationMs: Long = 0L,
    val executionDurationMs: Long = toolResult.durationMs
) {
    val isSuccess: Boolean get() = blockedStatus == null && toolResult.isSuccess
}

private data class PendingRemoteWaitHandle(
    val handleId: String,
    val peerDeviceId: String,
    val appId: String,
    val toolName: String,
    val job: Job?,
    val dispatched: AtomicBoolean = AtomicBoolean(false),
    @Volatile var cancelReasonCode: String? = null
)

/**
 * Unified, transport-agnostic Secure Tool Execution Layer (PAOS Phase 3 & Phase 3.1).
 *
 * ALL production tool invocations route strictly through this executor:
 * - Phone Agent local LLM calls ([CallSourceKind.LOCAL_AGENT])
 * - Manual Debug Console calls ([CallSourceKind.MANUAL_DEBUG])
 * - Paired remote device HTTPS calls ([CallSourceKind.REMOTE_DEVICE])
 * - User-initiated Safe Retries ([CallSourceKind.SAFE_RETRY])
 *
 * Phase 3.1 Hardening:
 * - Remote device certificate trust & per-tool permission verification runs INSIDE [SecureToolExecutor]
 *   at PRE_APPROVAL, POST_APPROVAL, PRE_DISPATCH, PRE_RETRY, and PRE_EGRESS.
 * - Revoking a device or tool permission immediately cancels matching pending (undispatched) remote approvals
 *   WITHOUT affecting local tool executions or other paired devices.
 * - Client disconnect / expired approval / stopped server NEVER late-executes an undispatched write,
 *   and cleanly distinguishes pre-dispatch cancel (zero side effects, clean journal) from post-dispatch OUTCOME_UNKNOWN.
 * - Collision-free 192-bit SHA-256 remote idempotency key derivation over full canonical identity + full operationId
 *   (no truncation collisions on long operationIds; mandatory valid operationId for all remote writes).
 * - Persistent privacy-safe [RemoteOperationLedger] (zero plaintext private args) verifying cert, tool definition,
 *   and target business idempotency record presence before allowing automatic safe replay.
 */
class SecureToolExecutor(
    private val toolExecutor: AgentToolExecutor,
    private val approvalGate: ApprovalGate,
    private val pendingWriteJournal: PendingWriteJournal = InMemoryPendingWriteJournal(),
    private val defaultToolTimeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
    @Volatile var remoteAuthorizationVerifier: RemoteAuthorizationVerifier? = null,
    private val remoteOperationLedger: RemoteOperationLedger = InMemoryRemoteOperationLedger(),
    @Volatile var autonomousOperationLedger: AutonomousOperationLedger? = null
) {
    val liveToolExecutor: AgentToolExecutor get() = toolExecutor

    private val writeMutex = Mutex()

    private val _unresolvedWrite = MutableStateFlow<PendingWriteRetry?>(null)
    val unresolvedWrite: StateFlow<PendingWriteRetry?> = _unresolvedWrite.asStateFlow()

    private val _unresolvedWriteSummary = MutableStateFlow<PersistedPendingWriteSummary?>(pendingWriteJournal.load())
    val unresolvedWriteSummary: StateFlow<PersistedPendingWriteSummary?> = _unresolvedWriteSummary.asStateFlow()

    /** Active undispatched remote approval waiters indexed by handleId for targeted revocation cancellation. */
    private val pendingRemoteApprovals = ConcurrentHashMap<String, PendingRemoteWaitHandle>()

    internal fun canReviewEntry(args: JsonObject) = approvalGate.canReviewEntry(args)

    internal suspend fun reviewed(run: String, tool: AgentCallableTool, args: JsonObject, deadline: ActiveDeadline): JsonObject? {
        val trust = tool.trustRef
        if (hasUnresolvedWrite() || !trust.isLocalBinderTransport || trust.appId != "paos.expense") return null
        val result = deadline.awaitingUser { approvalGate.reviewEntry(run,tool,args) } ?: return null
        return result.takeIf { approvalGate.acceptsEntry(it) &&
            listOf("ledgerVersion","currency","timeZone").all { k -> it[k] == args[k] } }
    }

    internal fun acceptsEntry(args: JsonObject) = approvalGate.acceptsEntry(args)

    suspend fun listAuthorizedTools(): List<AgentCallableTool> = toolExecutor.listAuthorizedTools()

    suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? =
        toolExecutor.queryAppInstanceGeneration(trustRef)

    fun hasUnresolvedWrite(): Boolean =
        _unresolvedWrite.value != null || _unresolvedWriteSummary.value != null || pendingWriteJournal.load() != null

    /**
     * Cancels all pending (undispatched) remote requests belonging to [peerDeviceId].
     * Never cancels local agent/debug calls or other devices' calls!
     */
    fun cancelPendingRequestsForDevice(peerDeviceId: String, reasonCode: String = "DEVICE_NOT_PAIRED") {
        synchronized(remoteOperationLedger) { remoteOperationLedger.revokeForDevice(peerDeviceId) }
        pendingRemoteApprovals.values.forEach { handle ->
            if (handle.peerDeviceId == peerDeviceId && !handle.dispatched.get()) {
                handle.cancelReasonCode = reasonCode
                handle.job?.cancel(CancellationException("Remote device '$peerDeviceId' revoked ($reasonCode)"))
            }
        }
    }

    /**
     * Cancels all pending (undispatched) remote requests for a specific [peerDeviceId] + [appId] + [toolName].
     * Never cancels local calls or other devices' calls!
     */
    fun cancelPendingRequestsForTool(
        peerDeviceId: String,
        appId: String,
        toolName: String?,
        reasonCode: String = "DEVICE_PERMISSION_DENIED"
    ) {
        pendingRemoteApprovals.values.forEach { handle ->
            val appMatches = appId == "*" || handle.appId == appId
            val toolMatches = toolName == null || handle.toolName == toolName
            if (handle.peerDeviceId == peerDeviceId && appMatches && toolMatches && !handle.dispatched.get()) {
                handle.cancelReasonCode = reasonCode
                handle.job?.cancel(CancellationException("Tool permission revoked for '$peerDeviceId' ($reasonCode)"))
            }
        }
    }

    /**
     * Cancels all pending (undispatched) remote requests (e.g., when Phone Network Server stops).
     * Never cancels local agent/debug executions!
     */
    fun cancelAllPendingRemoteRequests(reasonCode: String = "SERVER_STOPPED") {
        pendingRemoteApprovals.values.forEach { handle ->
            if (!handle.dispatched.get()) {
                handle.cancelReasonCode = reasonCode
                handle.job?.cancel(CancellationException("Network server stopped ($reasonCode)"))
            }
        }
    }

    /**
     * Verifies remote device trust & authorization right before transmitting tool output across the network (PRE_EGRESS).
     */
    fun verifyRemotePreEgress(
        caller: TrustedCallerPrincipal,
        trustRef: AgentAppTrustRef,
        tool: AgentCallableTool
    ): RemoteAuthorizationCheckResult {
        if (caller.sourceKind != CallSourceKind.REMOTE_DEVICE) return RemoteAuthorizationCheckResult.ALLOWED
        val verifier = remoteAuthorizationVerifier ?: return RemoteAuthorizationCheckResult.ALLOWED
        return verifier.verify(caller, trustRef, tool, AuthorizationCheckStage.PRE_EGRESS)
    }

    /** The Room commit precedes journal removal. Re-reading after a crash is safe and never calls create. */
    suspend fun reconcileEntry(
        summary: PersistedPendingWriteSummary,
        lookup: suspend (PersistedPendingWriteSummary) -> EntryLookup?,
        commit: suspend (PersistedPendingWriteSummary, EntryLookup) -> Boolean
    ): Boolean {
        if (!writeMutex.tryLock()) return false
        try {
            val ledger = autonomousOperationLedger ?: return false
            fun owns() = summary == _unresolvedWriteSummary.value && summary == pendingWriteJournal.load()
            if (summary.aapToolName != "expense.create" || !owns()) return false
            val proof = lookup(summary) ?: return false
            if (!proof.current() || !owns() || !commit(summary,proof)) return false
            if (EntryRecovery.confirmed(ledger,summary,proof) == null || !owns() || !proof.current()) return false
            if (!pendingWriteJournal.clearConfirmed(summary)) return false
            _unresolvedWrite.value = null
            _unresolvedWriteSummary.value = null
            return true
        } finally {
            writeMutex.unlock()
        }
    }

    fun dismissUnresolvedWrite(expectedOperationId: String? = null): Boolean {
        if (!writeMutex.tryLock()) return false
        return try {
            if (_unresolvedWriteSummary.value?.aapToolName == "expense.create" ||
                pendingWriteJournal.load()?.aapToolName == "expense.create") return false
            val currentOpId = _unresolvedWrite.value?.operationId
                ?: _unresolvedWriteSummary.value?.operationId
                ?: pendingWriteJournal.load()?.operationId
            if (expectedOperationId != null && currentOpId != null && currentOpId != expectedOperationId) {
                return false
            }
            _unresolvedWrite.value = null
            _unresolvedWriteSummary.value = null
            pendingWriteJournal.clear()
            true
        } finally {
            writeMutex.unlock()
        }
    }

    /**
     * Executes a single tool call through the unified security pipeline.
     */
    suspend fun execute(request: SecureToolExecutionRequest): SecureToolExecutionOutcome {
        currentCoroutineContext().ensureActive()

        if (!request.isRequestAlive()) {
            return blockedOutcome(
                blockedStatus = "CLIENT_DISCONNECTED",
                status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                errorType = "CLIENT_DISCONNECTED",
                message = "Client disconnected before tool execution started; operation was NOT dispatched."
            )
        }

        // 1. Resolve live authorized tool from underlying executor
        val liveToolInitial = findLiveAuthorizedTool(request.trustRef, request.aapToolName,
            restore = request.expectedToolDefinition?.sideEffect == SideEffect.READ_ONLY)
        if (liveToolInitial == null) {
            val expectedIsWrite = request.expectedToolDefinition != null &&
                request.expectedToolDefinition.sideEffect != SideEffect.READ_ONLY
            val existingUnresolved = _unresolvedWrite.value?.toPersistedSummary()
                ?: _unresolvedWriteSummary.value
                ?: pendingWriteJournal.load()
            if (expectedIsWrite && existingUnresolved != null) {
                return blockedOutcome(
                    blockedStatus = "WRITE_PAUSED_PENDING_RESOLUTION",
                    status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                    errorType = "WRITE_PAUSED_PENDING_RESOLUTION",
                    message = "New write blocked: an earlier write '${existingUnresolved.aapToolName}' in '${existingUnresolved.appName}' has ${existingUnresolved.state} (key=${existingUnresolved.idempotencyKey}). Verify the target app and either Safe Retry or explicitly Mark Resolved first.",
                    idempotencyKey = existingUnresolved.idempotencyKey,
                    pendingWriteRetry = _unresolvedWrite.value,
                    outcomeUncertain = true
                )
            }
            return blockedOutcome(
                blockedStatus = "DENIED_PERMISSION",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED",
                message = "Tool '${request.aapToolName}' on '${request.trustRef.appId}' is not authorized or unavailable."
            )
        }

        // 1b. Remote authorization checkpoint #1: PRE_APPROVAL (inside SecureToolExecutor!)
        checkRemoteAuth(request.caller, liveToolInitial, AuthorizationCheckStage.PRE_APPROVAL)?.let { return it }

        // 2. Verify live tool definition matches caller's discovered expectation (if provided)
        if (request.expectedToolDefinition != null && !toolDefinitionMatches(request.expectedToolDefinition, liveToolInitial)) {
            return blockedOutcome(
                blockedStatus = "TOOL_DEFINITION_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "TOOL_DEFINITION_CHANGED",
                message = "Live tool definition for '${request.aapToolName}' changed since discovery; execution blocked."
            )
        }

        // 3. Validate input arguments against live JSON Schema BEFORE approval or IPC
        val schemaViolations = JsonSchemaValidator.validate(liveToolInitial.inputSchema, request.arguments)
        if (schemaViolations.isNotEmpty()) {
            val first = schemaViolations.first()
            return blockedOutcome(
                blockedStatus = "INVALID_ARGUMENTS",
                status = ToolExecutionStatus.INVALID_ARGUMENTS,
                errorType = "INVALID_ARGUMENTS",
                message = "Arguments failed schema validation at ${first.path}: ${first.message}",
                effectiveTool = liveToolInitial
            )
        }

        // 4. Enforce side-effect policy
        if (liveToolInitial.sideEffect == SideEffect.DESTRUCTIVE && !request.allowDestructive) {
            return blockedOutcome(
                blockedStatus = "DENIED_DESTRUCTIVE_POLICY",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "DENIED_DESTRUCTIVE_POLICY",
                message = "Destructive tools are disabled by policy.",
                effectiveTool = liveToolInitial
            )
        }

        val isWriteOp = liveToolInitial.sideEffect != SideEffect.READ_ONLY
        if (!isWriteOp) {
            return executeReadOnlyTool(request, liveToolInitial)
        }

        // 4b. Remote write operations MUST provide a valid, stable clientOperationId (Phase 3.1 Section 4)
        if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE) {
            if (!isValidClientOperationId(request.clientOperationId)) {
                return blockedOutcome(
                    blockedStatus = "INVALID_ARGUMENTS",
                    status = ToolExecutionStatus.INVALID_ARGUMENTS,
                    errorType = "INVALID_ARGUMENTS",
                    message = "Remote write tool '${liveToolInitial.aapToolName}' requires a valid stable operationId matching ^[A-Za-z0-9._:/-]{1,128}$.",
                    effectiveTool = liveToolInitial
                )
            }
        }

        // 5. WRITE tool: serialize ALL writes across Phone Agent, Manual Debug, Remote Devices, and Safe Retry
        var locked = writeMutex.tryLock()
        try {
            if (!locked) withTimeoutOrNull(ActiveDeadline.remaining()) { writeMutex.lock(); locked = true }
            currentCoroutineContext().ensureActive()
            if (!locked || ActiveDeadline.remaining() <= 0) return deadlineExpired(liveToolInitial)
            return executeWriteLocked(request, liveToolInitial)
        } finally {
            if (locked) writeMutex.unlock()
        }
    }

    /**
     * Explicit user-initiated safe retry for an OUTCOME_UNKNOWN write operation.
     */
    suspend fun retryUnresolvedWrite(retry: PendingWriteRetry): AgentToolCallResult {
        return writeMutex.withLock {
            if (retry.aapToolName == "expense.create") return@withLock AgentToolCallResult(
                ToolExecutionStatus.DENIED_PERMISSION, errorType="ENTRY_READBACK_REQUIRED")
            val activeInMemory = _unresolvedWrite.value
            val activeJournal = pendingWriteJournal.load()

            if (activeJournal == null) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "UNRESOLVED_WRITE_EXPIRED",
                    safeErrorMessage = "Safe retry refused: this unresolved write has already been resolved, dismissed, or expired."
                )
            }
            val journalMatches = activeJournal.operationId == retry.operationId &&
                activeJournal.idempotencyKey == retry.idempotencyKey &&
                activeJournal.appId == retry.trustRef.appId &&
                activeJournal.aapToolName == retry.aapToolName
            // A persisted summary alone has neither the approved arguments nor its
            // source verification closures. Never accept reconstructed authorization.
            val inMemoryMatches = activeInMemory == retry &&
                activeInMemory.preDispatchGuard === retry.preDispatchGuard &&
                activeInMemory.verifySources === retry.verifySources &&
                activeInMemory.sourceGrantDenial === retry.sourceGrantDenial &&
                activeJournal.callerNamespace == retry.callerNamespace
            if (!journalMatches || !inMemoryMatches) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "UNRESOLVED_WRITE_MISMATCH",
                    safeErrorMessage = "Safe retry refused: retry request does not match the currently active unresolved write operation."
                )
            }

            val currentHash = CanonicalJson.sha256Hex(retry.arguments)
            if (currentHash != retry.canonicalArgsHash) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT,
                    errorType = "IDEMPOTENCY_CONFLICT",
                    safeErrorMessage = "Retry arguments mutated; refusing to reuse idempotencyKey."
                )
            }

            if (!retry.idempotencyRequired) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    safeErrorMessage = "Safe retry refused: '${retry.aapToolName}' does not guarantee persistent idempotency. Verify '${retry.trustRef.appName}' manually and mark resolved."
                )
            }

            val ledger = autonomousOperationLedger
            val operation = if (retry.taskId == null) null else {
                val row = ledger?.let { originalPendingRecord(it, retry) }
                if (row == null) return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.OUTCOME_UNKNOWN, errorType = "OPERATION_LEDGER_UNAVAILABLE",
                    safeErrorMessage = "Original pending operation could not be verified. No retry was sent."
                )
                row
            }
            val liveTool = findLiveAuthorizedTool(retry.trustRef, retry.aapToolName, restore = true)
                ?: return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = "PERMISSION_DENIED",
                    safeErrorMessage = "Safe retry blocked: '${retry.aapToolName}' on '${retry.trustRef.appId}' is no longer authorized or connected."
                )

            if (!liveTool.idempotencyRequired) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    safeErrorMessage = "Safe retry refused: live tool '${liveTool.aapToolName}' no longer declares persistent idempotency. Verify manually."
                )
            }

            val caller = checkNotNull(retry.approvedCaller)
            checkRemoteAuth(caller, liveTool, AuthorizationCheckStage.PRE_RETRY)?.let { return@withLock it.toolResult }
            if (retry.approvedToolHash == null || retry.approvedToolHash != liveTool.toolDefinitionHash()) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "TOOL_DEFINITION_CHANGED",
                    safeErrorMessage = "Safe retry refused: live tool definition changed since original approval. Verify '${liveTool.trustRef.appName}' manually."
                )
            }

            val schemaViolations = JsonSchemaValidator.validate(liveTool.inputSchema, retry.arguments)
            if (schemaViolations.isNotEmpty()) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.INVALID_ARGUMENTS,
                    errorType = "INVALID_ARGUMENTS",
                    safeErrorMessage = "Safe retry blocked: stored arguments no longer match tool inputSchema (${schemaViolations.first().path})."
                )
            }

            // Phase 3.8.1 P1-01: Refuse safe retry if target APP data was cleared/re-initialized OR live generation unavailable!
            val liveInstanceGen = liveGeneration(liveTool)
            if (retry.appInstanceGeneration != null && (liveInstanceGen == null || liveInstanceGen != retry.appInstanceGeneration)) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "APP_INSTANCE_CHANGED",
                    safeErrorMessage = "Safe retry refused: '${liveTool.trustRef.appName}' data/instance generation changed or unavailable since original write (app data may have been cleared). Verify manually and mark resolved."
                )
            }
            if (!canReplay(retry)) return@withLock AgentToolCallResult(
                status = ToolExecutionStatus.FAILED, errorType = "MANUAL_VERIFICATION_REQUIRED",
                safeErrorMessage = "Cannot establish continuity of the original idempotency record. Check the app."
            )

            if (retry.sourceGrantDenial?.invoke() != null || retry.verifySources?.invoke() == false) return@withLock AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "SOURCE_INVALIDATED",
                safeErrorMessage = "Recheck the source and original operation before retrying."
            )
            // Gallery 0.5.1 Section 2.1: Re-verify bound live vision source BEFORE safe retry dispatch!
            retry.preDispatchGuard?.invoke()?.let { guardReason ->
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = "VISION_SOURCE_INVALIDATED",
                    safeErrorMessage = guardReason
                )
            }

            if (findLiveAuthorizedTool(retry.trustRef, retry.aapToolName) != liveTool) return@withLock AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED",
                safeErrorMessage = "Target no longer authorized after source verification."
            )
            checkRemoteAuth(caller, liveTool, AuthorizationCheckStage.PRE_DISPATCH)?.let { return@withLock it.toolResult }
            val result = toolExecutor.invokeBound(
                liveTool, retry.arguments, retry.idempotencyKey, retry.appInstanceGeneration,
                defaultToolTimeoutMs, retry.approvedToolHash,
                // A user-initiated local retry runs outside the original task. Recheck the live
                // manifest without letting that RPC consume or extend the business deadline.
                verificationBudgetMs = if (caller.sourceKind == CallSourceKind.LOCAL_AGENT &&
                    retry.trustRef.isLocalBinderTransport && toolExecutor.supportsTargetedDiscovery
                ) minOf(defaultToolTimeoutMs, AapConstants.DEFAULT_TIMEOUT_MS) else 0L,
                preDispatchAuthorize = buildDispatchAuthorizer(caller, liveTool, extraPolicyCheck = retry.sourceGrantDenial)
            )
            if (result.isSuccess) {
                if (operation != null && ledger?.confirmReceipt(operation, retry.arguments, result) == null) {
                    return@withLock AgentToolCallResult(
                        status = ToolExecutionStatus.OUTCOME_UNKNOWN, errorType = "OPERATION_EVIDENCE_PERSIST_FAILED",
                        safeErrorMessage = "The app replied but confirmation could not be saved. The pending write is retained."
                    )
                }
                finalizeReceipt(retry, liveTool)?.let { return@withLock it.toolResult }
            } else if (result.isOutcomeUncertain) {
                retainUnknown(retry)
            }
            sanitizeToolResult(result)
        }
    }

    private suspend fun originalPendingRecord(
        ledger: AutonomousOperationLedger, retry: PendingWriteRetry
    ): AutonomousOperationRecord? {
        val lookup = try {
            ledger.findByIdempotencyKey(retry.idempotencyKey)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        val row = (lookup as? LedgerReadResult.Success)?.value ?: return null
        return row.takeIf {
            it.taskId == retry.taskId && it.logicalOperationId == retry.logicalOperationId &&
                (it.state == AutonomousOperationState.OUTCOME_UNKNOWN || it.state == AutonomousOperationState.DISPATCHED) &&
                it.idempotencyKey == retry.idempotencyKey && it.canonicalArgsHash == retry.canonicalArgsHash &&
                it.targetGrantScopeKey == retry.trustRef.grantScopeKey && it.targetAppId == retry.trustRef.appId &&
                it.appInstanceGeneration == retry.appInstanceGeneration && it.aapToolName == retry.aapToolName &&
                it.sideEffect == retry.approvedSideEffect && it.dataClassification == retry.approvedDataClassification
        }
    }

    private suspend fun canReplay(retry: PendingWriteRetry): Boolean {
        if (retry.approvedCaller?.sourceKind == CallSourceKind.REMOTE_DEVICE && remoteRecord(retry) == null) return false
        val presence = boundedProbe {
            toolExecutor.checkIdempotencyRecordPresence(retry.trustRef, retry.aapToolName, retry.idempotencyKey)
        }
        return when (presence) {
            null, IdempotencyRecordPresence.MISSING -> false
            IdempotencyRecordPresence.PRESENT -> true
            IdempotencyRecordPresence.UNKNOWN -> !retry.appInstanceGeneration.isNullOrBlank() ||
                (!retry.trustRef.isLocalBinderTransport && retry.approvedCaller?.sourceKind != CallSourceKind.REMOTE_DEVICE)
        }
    }

    private fun retainUnknown(operation: PendingWriteRetry): PendingWriteRetry {
        val unknown = operation.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
        val summary = unknown.toPersistedSummary()
        _unresolvedWrite.value = unknown
        _unresolvedWriteSummary.value = summary
        if (!traceStage(TraceStage.LEDGER) { pendingWriteJournal.save(summary) } &&
            operation.aapToolName == "expense.create") {
            val prior = pendingWriteJournal.load()
            if (prior == summary.copy(state=WriteOperationState.IN_FLIGHT.name)) _unresolvedWriteSummary.value = prior
        }
        return unknown
    }

    private suspend fun executeReadOnlyTool(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool
    ): SecureToolExecutionOutcome {
        currentCoroutineContext().ensureActive()
        if (!request.isRequestAlive()) {
            return blockedOutcome(
                blockedStatus = "CLIENT_DISCONNECTED",
                status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                errorType = "CLIENT_DISCONNECTED",
                message = "Client disconnected before read execution.",
                effectiveTool = liveTool
            )
        }
        checkRemoteAuth(request.caller, liveTool, AuthorizationCheckStage.PRE_DISPATCH)?.let { return it }

        request.onStateChanged?.invoke(SecureExecutionPhase.EXECUTING_TOOL, "Executing ${liveTool.aapToolName}...")
        val startNs = System.nanoTime()
        val result = toolExecutor.invokeBound(
            liveTool, request.arguments, null,
            request.expectedToolDefinition?.appInstanceGeneration ?: liveTool.appInstanceGeneration, request.timeoutMs,
            verificationBudgetMs = request.verificationBudgetMs,
            preDispatchAuthorize = buildDispatchAuthorizer(request.caller, liveTool, request.isRequestAlive, request.preDispatchAuthorize)
        )
        return SecureToolExecutionOutcome(
            toolResult = sanitizeToolResult(result),
            effectiveTool = liveTool,
            executionDurationMs = elapsedMs(startNs)
        )
    }

    private fun deadlineExpired(tool: AgentCallableTool) = blockedOutcome(
        blockedStatus = "NOT_DISPATCHED", status = ToolExecutionStatus.DENIED_UNAVAILABLE,
        errorType = "EXECUTION_TIMEOUT", message = "Task budget exhausted before dispatch.", effectiveTool = tool
    )

    private suspend fun executeWriteLocked(
        request: SecureToolExecutionRequest,
        liveToolBeforeApproval: AgentCallableTool
    ): SecureToolExecutionOutcome {
        currentCoroutineContext().ensureActive()
        if (!request.isRequestAlive()) {
            return blockedOutcome(
                blockedStatus = "CLIENT_DISCONNECTED",
                status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                errorType = "CLIENT_DISCONNECTED",
                message = "Client disconnected before write approval; write was NOT dispatched.",
                effectiveTool = liveToolBeforeApproval
            )
        }

        if (request.aapToolName == "expense.create" && (!request.requireExplicitApproval ||
                request.caller.sourceKind != CallSourceKind.LOCAL_AGENT || !request.trustRef.isLocalBinderTransport ||
                request.trustRef.appId != "paos.expense" || request.autonomousContext == null || !acceptsEntry(request.arguments)))
            return blockedOutcome("DENIED_PERMISSION",ToolExecutionStatus.DENIED_PERMISSION,
                "EXPLICIT_CONFIRMATION_REQUIRED","Only a verified interactive entry may be proposed.",liveToolBeforeApproval)

        val canonicalArgsHash = CanonicalJson.sha256Hex(request.arguments)
        val proposedDefinition = liveToolBeforeApproval.toolDefinitionHash()
        val serverIdempotencyKey = buildNamespacedIdempotencyKey(request, liveToolBeforeApproval.trustRef, canonicalArgsHash)

        // Gallery 0.5 Section 2: Live pre-approval vision source/version verification before prompting user!
        request.preDispatchGuard?.invoke()?.let { guardReason ->
            return blockedOutcome(
                blockedStatus = "VISION_SOURCE_INVALIDATED",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "VISION_SOURCE_INVALIDATED",
                message = guardReason,
                effectiveTool = liveToolBeforeApproval,
                idempotencyKey = serverIdempotencyKey
            )
        }

        // Check BOTH in-memory unresolved write AND durable journal!
        val existingInMemory = _unresolvedWrite.value
        val existingSummary = existingInMemory?.toPersistedSummary()
            ?: _unresolvedWriteSummary.value
            ?: pendingWriteJournal.load()

        if (existingSummary != null) {
            _unresolvedWriteSummary.value = existingSummary

            if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE &&
                !request.clientOperationId.isNullOrBlank() &&
                existingInMemory != null &&
                existingInMemory.callerNamespace == request.caller.callerNamespace &&
                existingInMemory.trustRef.grantScopeKey == liveToolBeforeApproval.trustRef.grantScopeKey &&
                existingInMemory.aapToolName == liveToolBeforeApproval.aapToolName &&
                existingInMemory.idempotencyKey == serverIdempotencyKey
            ) {
                // Re-verify live remote trust & permission BEFORE retrying!
                checkRemoteAuth(request.caller, liveToolBeforeApproval, AuthorizationCheckStage.PRE_RETRY)?.let { return it }

                if (existingInMemory.canonicalArgsHash != canonicalArgsHash) {
                    return blockedOutcome(
                        blockedStatus = "IDEMPOTENCY_CONFLICT",
                        status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT,
                        errorType = "IDEMPOTENCY_CONFLICT",
                        message = "Operation ID '${request.clientOperationId}' was already used with different arguments.",
                        effectiveTool = liveToolBeforeApproval,
                        idempotencyKey = serverIdempotencyKey
                    )
                }
                if (!liveToolBeforeApproval.idempotencyRequired) {
                    return blockedOutcome(
                        blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                        status = ToolExecutionStatus.FAILED,
                        errorType = "MANUAL_VERIFICATION_REQUIRED",
                        message = "Tool '${liveToolBeforeApproval.aapToolName}' does not guarantee persistent idempotency; manual verification required on phone.",
                        effectiveTool = liveToolBeforeApproval,
                        idempotencyKey = serverIdempotencyKey,
                        pendingWriteRetry = existingInMemory
                    )
                }
                return executeRemoteIdempotentRetryLocked(request, liveToolBeforeApproval, existingInMemory)
            }

            return blockedOutcome(
                blockedStatus = "WRITE_PAUSED_PENDING_RESOLUTION",
                status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                errorType = "WRITE_PAUSED_PENDING_RESOLUTION",
                message = "New write blocked: an earlier write '${existingSummary.aapToolName}' in '${existingSummary.appName}' has ${existingSummary.state} (key=${existingSummary.idempotencyKey}). Verify the target app and either Safe Retry or explicitly Mark Resolved first.",
                effectiveTool = liveToolBeforeApproval,
                idempotencyKey = existingSummary.idempotencyKey,
                pendingWriteRetry = existingInMemory,
                outcomeUncertain = true
            )
        }

        // Phase 3.9.1 / 3.9.2 P1-01 & P1-03: Check durable autonomous operation ledger BEFORE requesting approval or dispatching!
        // ANY read or decryption failure MUST fail closed (OPERATION_LEDGER_UNAVAILABLE), never fall back to empty/null!
        val autoCtx = request.autonomousContext
        var needsExplicitDuplicateConfirmation = false
        var priorInstance: String? = null
        if (autoCtx != null) {
            // Full task ledger scan verifies ALL rows decrypt cleanly, checks for any unresolved write,
            // and distinguishes legitimate identical-args writes from replan/recovery duplicates!
            val taskLedgerRes = try {
                autoCtx.operationLedger.listForTask(autoCtx.taskId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                LedgerReadResult.Failure(
                    com.paos.agent.core.autonomous.LedgerErrorKind.READ_ERROR,
                    "Operation ledger task scan threw: ${e.javaClass.simpleName}"
                )
            }
            val taskRecords = when (taskLedgerRes) {
                is LedgerReadResult.Failure -> return blockedOutcome(
                    blockedStatus = "OPERATION_LEDGER_UNAVAILABLE",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "OPERATION_LEDGER_UNAVAILABLE",
                    message = "Operation ledger unavailable (${taskLedgerRes.kind}); refusing write dispatch to prevent duplicate execution.",
                    effectiveTool = liveToolBeforeApproval,
                    idempotencyKey = serverIdempotencyKey
                )
                is LedgerReadResult.Success -> taskLedgerRes.value
            }

            taskRecords.firstOrNull { it.logicalOperationId == autoCtx.logicalOperationId }?.let { sameLogicalOp ->
                return when (sameLogicalOp.state) {
                    AutonomousOperationState.CONFIRMED_SUCCESS -> blockedOutcome(
                        blockedStatus = "DUPLICATE_WRITE_PREVENTED",
                        status = ToolExecutionStatus.FAILED,
                        errorType = "DUPLICATE_WRITE_PREVENTED",
                        message = "Write '${sameLogicalOp.logicalOperationId}' already committed; refused duplicate dispatch.",
                        effectiveTool = liveToolBeforeApproval,
                        idempotencyKey = sameLogicalOp.idempotencyKey
                    )
                    AutonomousOperationState.DISPATCHED, AutonomousOperationState.OUTCOME_UNKNOWN -> blockedOutcome(
                        blockedStatus = "WRITE_PAUSED_PENDING_RESOLUTION",
                        status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                        errorType = "WRITE_PAUSED_PENDING_RESOLUTION",
                        message = "Write '${sameLogicalOp.logicalOperationId}' is in ${sameLogicalOp.state.name}; resolve via Safe Retry or manual verification first.",
                        effectiveTool = liveToolBeforeApproval,
                        idempotencyKey = sameLogicalOp.idempotencyKey,
                        outcomeUncertain = true
                    )
                    else -> blockedOutcome(
                        blockedStatus = "LOGICAL_OPERATION_CONFLICT",
                        status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT,
                        errorType = "LOGICAL_OPERATION_CONFLICT",
                        message = "Logical operation '${sameLogicalOp.logicalOperationId}' already recorded with state=${sameLogicalOp.state.name}.",
                        effectiveTool = liveToolBeforeApproval,
                        idempotencyKey = sameLogicalOp.idempotencyKey
                    )
                }
            }

            // P1-03 #7: NEVER allow generating a new key while an earlier write in this task is DISPATCHED / OUTCOME_UNKNOWN!
            val unresolvedLedgerOp = taskRecords.firstOrNull {
                it.state == AutonomousOperationState.OUTCOME_UNKNOWN || it.state == AutonomousOperationState.DISPATCHED
            }
            if (unresolvedLedgerOp != null) {
                return blockedOutcome(
                    blockedStatus = "WRITE_PAUSED_PENDING_RESOLUTION",
                    status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                    errorType = "WRITE_PAUSED_PENDING_RESOLUTION",
                    message = "New write blocked: earlier operation '${unresolvedLedgerOp.logicalOperationId}' has ${unresolvedLedgerOp.state.name}. Resolve before dispatching new writes.",
                    effectiveTool = liveToolBeforeApproval,
                    idempotencyKey = unresolvedLedgerOp.idempotencyKey,
                    outcomeUncertain = true
                )
            }

            // This is the same task-wide scan under the write lock. A renamed plan
            // step or edited body must never allocate another copy of an original goal.
            val prior = taskRecords.filter { it.state == AutonomousOperationState.CONFIRMED_SUCCESS &&
                it.targetAppId == liveToolBeforeApproval.trustRef.appId }
            val slot = autoCtx.goalSlot
            // Only confirmed receipts from this task satisfy user-ordered dependencies,
            // including those from another app or an earlier execution attempt.
            if (slot != null && (autoCtx.requiredPriorCount !in 0..slot ||
                    (0 until autoCtx.requiredPriorCount).any { earlier ->
                        taskRecords.none { it.goalSlot == earlier && it.state == AutonomousOperationState.CONFIRMED_SUCCESS }
                    })) return blockedOutcome(
                "PRIOR_GOAL_REQUIRED", ToolExecutionStatus.FAILED, "PRIOR_GOAL_REQUIRED",
                "Complete the earlier requested actions first.", liveToolBeforeApproval
            )
            val repeat = if (slot != null) {
                priorInstance = prior.firstOrNull()?.appInstanceGeneration
                slot < 0 || prior.any { it.goalSlot == null || it.goalSlot == slot ||
                    it.targetGrantScopeKey != liveToolBeforeApproval.trustRef.grantScopeKey ||
                    it.appInstanceGeneration == null || it.appInstanceGeneration != priorInstance } ||
                    (liveToolBeforeApproval.aapToolName == "todo.complete" && prior.singleOrNull()?.let {
                        it.goalSlot == 0 && it.aapToolName == "todo.create" && it.businessObjectId != null &&
                            request.arguments["todoId"] == JsonPrimitive(it.businessObjectId)
                    } != true)
            } else {
                // Replanning / recovery cannot turn changed arguments into a fresh create.
                prior.any { (autoCtx.isRecoveryAttempt || it.planRevision < autoCtx.planRevision) &&
                    it.aapToolName == liveToolBeforeApproval.aapToolName &&
                    it.aapToolName.endsWith(".create") && it.canonicalArgsHash != canonicalArgsHash }
            }
            if (repeat) return blockedOutcome(
                "DUPLICATE_WRITE_PREVENTED", ToolExecutionStatus.FAILED, "DUPLICATE_WRITE_PREVENTED",
                "No distinct remaining operation could be verified. Check the original request and prior records.",
                liveToolBeforeApproval
            )

            if (!autoCtx.allowDuplicateConfirmedWrite) {
                val confirmedDups = taskRecords.filter {
                    it.state == AutonomousOperationState.CONFIRMED_SUCCESS &&
                        it.targetGrantScopeKey == liveToolBeforeApproval.trustRef.grantScopeKey &&
                        it.aapToolName == liveToolBeforeApproval.aapToolName &&
                        it.canonicalArgsHash == canonicalArgsHash
                }
                if (confirmedDups.isNotEmpty()) {
                    val isReplanOrRecoveryRepeat = autoCtx.isRecoveryAttempt || confirmedDups.any {
                        it.planRevision < autoCtx.planRevision ||
                            (it.stepId == autoCtx.stepId && it.operationSequence < autoCtx.attemptStartOperationSequence)
                    }
                    // Registration failure never makes a committed mutation safe to re-dispatch.
                    if (isReplanOrRecoveryRepeat || confirmedDups.any { it.businessOutcome?.verified == false }) {
                        val firstDup = confirmedDups.first()
                        return blockedOutcome(
                            blockedStatus = "DUPLICATE_WRITE_PREVENTED",
                            status = ToolExecutionStatus.FAILED,
                            errorType = "DUPLICATE_WRITE_PREVENTED",
                            message = "Blocked duplicate write for '${liveToolBeforeApproval.aapToolName}': identical operation already CONFIRMED_SUCCESS in step '${firstDup.stepId}' (op=${firstDup.logicalOperationId}).",
                            effectiveTool = liveToolBeforeApproval,
                            idempotencyKey = firstDup.idempotencyKey
                        )
                    }
                    // Phase 3.10 Section 3: NEVER bypass identical-write quota inside the same step!
                    // Quota is strictly scoped to this specific (appId, tool/action).
                    // - Within explicit user-requested quota (whether same step or distinct planned step): allow as independent write.
                    // - Exceeding explicit quota (e.g., user asked for 1 note and model calls notes.create 2nd/3rd time
                    //   with fresh logicalOperationIds in same step OR across steps): pause & require explicit duplicate confirmation!
                    val effectiveToolQuota = autoCtx.effectiveQuotaFor(
                        appId = liveToolBeforeApproval.trustRef.appId,
                        aapToolName = liveToolBeforeApproval.aapToolName,
                        sideEffect = liveToolBeforeApproval.sideEffect
                    )
                    val withinExplicitUserQuota = confirmedDups.size < effectiveToolQuota
                    if (!withinExplicitUserQuota) {
                        if (autoCtx.requireExplicitDuplicateConfirmation) {
                            needsExplicitDuplicateConfirmation = true
                        } else {
                            val firstDup = confirmedDups.first()
                            return blockedOutcome(
                                blockedStatus = "DUPLICATE_WRITE_PREVENTED",
                                status = ToolExecutionStatus.FAILED,
                                errorType = "DUPLICATE_WRITE_PREVENTED",
                                message = "Blocked excess duplicate write for '${liveToolBeforeApproval.aapToolName}': ${confirmedDups.size} identical operation(s) already CONFIRMED_SUCCESS (quota=$effectiveToolQuota, firstOp=${firstDup.logicalOperationId}).",
                                effectiveTool = liveToolBeforeApproval,
                                idempotencyKey = firstDup.idempotencyKey
                            )
                        }
                    }
                }
            }
        }

        // Check persistent RemoteOperationLedger for previously approved/confirmed remote operation replay!
        if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && !request.clientOperationId.isNullOrBlank()) {
            val ledgerRecord = try {
                remoteOperationLedger.find(request.caller.callerNamespace, liveToolBeforeApproval.trustRef.grantScopeKey,
                    liveToolBeforeApproval.aapToolName, serverIdempotencyKey)
            } catch (_: Exception) {
                return blockedOutcome("OPERATION_LEDGER_UNAVAILABLE", ToolExecutionStatus.FAILED, "OPERATION_LEDGER_UNAVAILABLE",
                    "Could not check the original remote operation. No request was sent.")
            }
            if (ledgerRecord != null) {
                if (ledgerRecord.state != "CONFIRMED_SUCCESS") return blockedOutcome(
                    "MANUAL_VERIFICATION_REQUIRED", ToolExecutionStatus.OUTCOME_UNKNOWN, "MANUAL_VERIFICATION_REQUIRED",
                    "No confirmed receipt for this remote operation. Check the target app.",
                    idempotencyKey = serverIdempotencyKey, outcomeUncertain = true
                )
                return handleRemoteLedgerReplayLocked(
                    request = request,
                    liveTool = liveToolBeforeApproval,
                    canonicalArgsHash = canonicalArgsHash,
                    ledgerRecord = ledgerRecord
                )
            }
        }

        // Remote authorization checkpoint #1 (inside write lock): PRE_APPROVAL
        checkRemoteAuth(request.caller, liveToolBeforeApproval, AuthorizationCheckStage.PRE_APPROVAL)?.let { return it }

        // Phase 3.8.1 P1-01: Capture target APP live instance generation BEFORE waiting for approval
        // so APP data clear during user approval is deterministically detected and blocked!
        val instanceGenBeforeApproval = liveGeneration(liveToolBeforeApproval)
        // A live answer must also match discovery. Two matching post-reset probes
        // alone would allow a stale conversation to act on a replacement database.
        val advertised = liveToolBeforeApproval.appInstanceGeneration
        if (advertised != null && advertised != instanceGenBeforeApproval ||
            priorInstance != null && priorInstance != instanceGenBeforeApproval) {
            val reason = if (instanceGenBeforeApproval == null) "APP_UNAVAILABLE" else "APP_INSTANCE_CHANGED"
            return blockedOutcome(
                blockedStatus = reason, status = ToolExecutionStatus.FAILED, errorType = reason,
                message = "Could not verify the discovered app instance. Refresh apps and check the target.",
                effectiveTool = liveToolBeforeApproval
            )
        }

        if (ActiveDeadline.remaining() <= 0) return deadlineExpired(liveToolBeforeApproval)
        val approvalStartNs = System.nanoTime()
        var waitHandle: PendingRemoteWaitHandle? = null
        val receipt = try {
            request.onStateChanged?.invoke(
                SecureExecutionPhase.WAITING_APPROVAL,
                "Waiting for user approval: ${liveToolBeforeApproval.aapToolName}"
            )
            val approvalReq = ApprovalRequest(
                runId = request.runId,
                trustRef = liveToolBeforeApproval.trustRef,
                aapToolName = liveToolBeforeApproval.aapToolName,
                modelAlias = request.modelAlias,
                sideEffect = liveToolBeforeApproval.sideEffect,
                arguments = request.arguments,
                canonicalArgsHash = canonicalArgsHash,
                impactSummary = if (needsExplicitDuplicateConfirmation) {
                    "An identical ${liveToolBeforeApproval.aapToolName} operation already succeeded in this task. Explicitly confirm if you intend to create/execute an additional identical item in ${liveToolBeforeApproval.trustRef.displayOrigin(liveToolBeforeApproval.aapToolName)}."
                } else {
                    "${request.caller.displaySummary} requests ${liveToolBeforeApproval.sideEffect.name.lowercase()} operation '${liveToolBeforeApproval.aapToolName}' in ${liveToolBeforeApproval.trustRef.displayOrigin(liveToolBeforeApproval.aapToolName)}."
                },
                callerSummary = request.caller.displaySummary,
                callerNamespace = request.caller.callerNamespace,
                requireExplicitApproval = request.requireExplicitApproval,
                isAdditionalDuplicateWarning = needsExplicitDuplicateConfirmation
            )
            suspend fun ask() = withTimeout(request.approvalTimeoutMs.coerceAtLeast(1L)) {
                traceStage(TraceStage.APPROVAL) {
                    val budget = currentCoroutineContext()[ActiveDeadline]
                    if (budget == null) approvalGate.requestApproval(approvalReq)
                    else budget.awaitingUser { approvalGate.requestApproval(approvalReq) }
                }
            }
            // Only remote requests need an independently revocable child and a wait handle.
            if (request.caller.sourceKind != CallSourceKind.REMOTE_DEVICE) ask() else coroutineScope {
                val approval = async { ask() }
                val handle = PendingRemoteWaitHandle(
                    handleId = "wait-${UUID.randomUUID().toString().take(12)}",
                    peerDeviceId = request.caller.deviceId,
                    appId = liveToolBeforeApproval.trustRef.appId,
                    toolName = liveToolBeforeApproval.aapToolName,
                    job = approval
                )
                waitHandle = handle
                pendingRemoteApprovals[handle.handleId] = handle
                approval.await()
            }
        } catch (_: TimeoutCancellationException) {
            waitHandle?.let { pendingRemoteApprovals.remove(it.handleId) }
            return blockedOutcome(
                blockedStatus = "APPROVAL_EXPIRED",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "USER_APPROVAL_EXPIRED",
                message = "User approval for '${liveToolBeforeApproval.aapToolName}' timed out before execution; write was NOT dispatched.",
                effectiveTool = liveToolBeforeApproval,
                approvalDurationMs = elapsedMs(approvalStartNs)
            )
        } catch (ce: CancellationException) {
            val cancelReason = waitHandle?.cancelReasonCode
            waitHandle?.let { pendingRemoteApprovals.remove(it.handleId) }
            // Undispatched cancellation (client disconnected / device revoked / permission revoked / server stopped):
            // NEVER touches PendingWriteJournal and NEVER marks OUTCOME_UNKNOWN!
            if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && cancelReason != null) {
                return blockedOutcome(
                    blockedStatus = cancelReason,
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = cancelReason,
                    message = "Pending remote write cancelled before dispatch ($cancelReason); zero side effects executed.",
                    effectiveTool = liveToolBeforeApproval,
                    approvalDurationMs = elapsedMs(approvalStartNs)
                )
            }
            if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && !request.isRequestAlive()) {
                return blockedOutcome(
                    blockedStatus = "CLIENT_DISCONNECTED",
                    status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                    errorType = "CLIENT_DISCONNECTED",
                    message = "Remote client disconnected during approval; write was NOT dispatched.",
                    effectiveTool = liveToolBeforeApproval,
                    approvalDurationMs = elapsedMs(approvalStartNs)
                )
            }
            throw ce
        }

        val approvalDurationMs = elapsedMs(approvalStartNs)

        try {
            currentCoroutineContext().ensureActive()

            // Verify client connection & server are STILL alive right after approval (zero late dispatch!)
            if (!request.isRequestAlive()) {
                return blockedOutcome(
                    blockedStatus = "CLIENT_DISCONNECTED",
                    status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                    errorType = "CLIENT_DISCONNECTED",
                    message = "Remote client disconnected before approval completed; write was NOT dispatched.",
                    effectiveTool = liveToolBeforeApproval,
                    approvalDurationMs = approvalDurationMs
                )
            }

            val bindingValid = receipt.decision == ApprovalDecision.APPROVED &&
                receipt.approvedRunId == request.runId &&
                receipt.approvedTrustScopeKey == liveToolBeforeApproval.trustRef.grantScopeKey &&
                receipt.approvedToolName == liveToolBeforeApproval.aapToolName &&
                receipt.approvedCanonicalArgsHash == canonicalArgsHash &&
                CanonicalJson.sha256Hex(request.arguments) == canonicalArgsHash &&
                (receipt.approvedCallerNamespace == request.caller.callerNamespace ||
                    (request.caller.sourceKind == CallSourceKind.LOCAL_AGENT && receipt.approvedCallerNamespace == "local:agent"))

            if (!bindingValid) {
                val statusLabel = if (receipt.decision == ApprovalDecision.REJECTED) {
                    "USER_REJECTED"
                } else {
                    "APPROVAL_BINDING_MISMATCH"
                }
                return blockedOutcome(
                    blockedStatus = statusLabel,
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = statusLabel,
                    message = if (statusLabel == "USER_REJECTED") {
                        "User explicitly declined to approve '${liveToolBeforeApproval.aapToolName}'. Do not claim this action succeeded."
                    } else {
                        "Approval receipt did not match exact run, caller, tool identity, or canonical arguments; execution blocked."
                    },
                    effectiveTool = liveToolBeforeApproval,
                    approvalDurationMs = approvalDurationMs
                )
            }

            // Re-verify live tool authorization AND live tool definition AFTER approval!
            val liveToolAfterApproval = findLiveAuthorizedTool(request.trustRef, request.aapToolName)
            if (liveToolAfterApproval == null) {
                return blockedOutcome(
                    blockedStatus = "DENIED_PERMISSION",
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = "PERMISSION_DENIED",
                    message = "Tool '${liveToolBeforeApproval.aapToolName}' on '${liveToolBeforeApproval.trustRef.appId}' is no longer authorized or connected.",
                    effectiveTool = liveToolBeforeApproval,
                    approvalDurationMs = approvalDurationMs
                )
            }
            if (!toolDefinitionMatches(liveToolBeforeApproval, liveToolAfterApproval) ||
                proposedDefinition != liveToolAfterApproval.toolDefinitionHash()
            ) {
                return blockedOutcome(
                    blockedStatus = "TOOL_DEFINITION_CHANGED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "TOOL_DEFINITION_CHANGED",
                    message = "Live tool definition for '${liveToolBeforeApproval.aapToolName}' changed after approval (sideEffect/schema/classification/idempotency mismatch); execution blocked.",
                    effectiveTool = liveToolAfterApproval,
                    approvalDurationMs = approvalDurationMs
                )
            }

            // Remote authorization checkpoint #2: POST_APPROVAL (catches device unpair / perm revoke during approval!)
            checkRemoteAuth(request.caller, liveToolAfterApproval, AuthorizationCheckStage.POST_APPROVAL)?.let {
                return it.copy(approvalDurationMs = approvalDurationMs)
            }

            // Phase 3.8.1 P1-01: Re-check target APP live instance generation AFTER approval!
            // If target APP data was cleared while waiting for user approval, refuse with APP_INSTANCE_CHANGED.
            val instanceGenAfterApproval = liveGeneration(liveToolAfterApproval)
            if (instanceGenBeforeApproval != null &&
                (instanceGenAfterApproval == null || instanceGenAfterApproval != instanceGenBeforeApproval)
            ) {
                return blockedOutcome(
                    blockedStatus = "APP_INSTANCE_CHANGED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "APP_INSTANCE_CHANGED",
                    message = "Target app '${liveToolAfterApproval.trustRef.appName}' instance generation changed during user approval; write was NOT executed.",
                    effectiveTool = liveToolAfterApproval,
                    idempotencyKey = serverIdempotencyKey,
                    approvalDurationMs = approvalDurationMs
                )
            }

            if (request.sourceGrantDenial?.invoke() != null || request.verifySources?.invoke() == false) return blockedOutcome(
                blockedStatus = "SOURCE_INVALIDATED",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "SOURCE_INVALIDATED",
                message = "Source changed, expired or unavailable. Read it again before requesting approval.",
                effectiveTool = liveToolAfterApproval,
                approvalDurationMs = approvalDurationMs
            )
            // Gallery 0.5 Section 2: Re-verify live vision source, revocation, expiry & version AFTER user approval,
            // immediately BEFORE dispatching the business write!
            request.preDispatchGuard?.invoke()?.let { guardReason ->
                return blockedOutcome(
                    blockedStatus = "VISION_SOURCE_INVALIDATED",
                    status = ToolExecutionStatus.DENIED_PERMISSION,
                    errorType = "VISION_SOURCE_INVALIDATED",
                    message = guardReason,
                    effectiveTool = liveToolAfterApproval,
                    idempotencyKey = serverIdempotencyKey,
                    approvalDurationMs = approvalDurationMs
                )
            }

            if ((request.verifySources != null || request.preDispatchGuard != null) &&
                findLiveAuthorizedTool(request.trustRef, request.aapToolName) != liveToolAfterApproval
            ) return blockedOutcome(
                blockedStatus = "DENIED_PERMISSION",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED",
                message = "Target no longer authorized after source verification."
            )
            return dispatchPreApprovedWriteLocked(
                request = request,
                liveTool = liveToolAfterApproval,
                canonicalArgsHash = canonicalArgsHash,
                serverIdempotencyKey = serverIdempotencyKey,
                approvalDurationMs = approvalDurationMs,
                waitHandle = waitHandle,
                approvedDefinition = proposedDefinition,
                capturedInstanceGeneration = instanceGenAfterApproval ?: instanceGenBeforeApproval
            )
        } finally {
            waitHandle?.let { pendingRemoteApprovals.remove(it.handleId) }
        }
    }

    private suspend fun handleRemoteLedgerReplayLocked(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool,
        canonicalArgsHash: String,
        ledgerRecord: PersistedRemoteOpRecord
    ): SecureToolExecutionOutcome {
        // 1. Re-verify live peer trust & permissions BEFORE allowing replay!
        checkRemoteAuth(request.caller, liveTool, AuthorizationCheckStage.PRE_RETRY)?.let { return it }

        // 2. Verify full peer certificate SHA-256 matches original execution!
        val currentCert = request.caller.certSha256.orEmpty().lowercase()
        if (currentCert.isBlank() || ledgerRecord.peerCertSha256 != currentCert) {
            return blockedOutcome(
                blockedStatus = "DEVICE_IDENTITY_MISMATCH",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "DEVICE_IDENTITY_MISMATCH",
                message = "Remote replay refused: caller certificate does not match original approved operation.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        // 3. Reject mutated arguments on same operationId!
        if (ledgerRecord.canonicalArgsHash != canonicalArgsHash) {
            return blockedOutcome(
                blockedStatus = "IDEMPOTENCY_CONFLICT",
                status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT,
                errorType = "IDEMPOTENCY_CONFLICT",
                message = "Operation ID '${request.clientOperationId}' was already committed with different arguments.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        // 4. Reject if tool no longer guarantees persistent idempotency OR tool definition changed!
        if (!ledgerRecord.idempotencyRequired || !liveTool.idempotencyRequired) {
            return blockedOutcome(
                blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                status = ToolExecutionStatus.FAILED,
                errorType = "MANUAL_VERIFICATION_REQUIRED",
                message = "Tool '${liveTool.aapToolName}' does not support persistent idempotency replay; verify manually.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }
        if (ledgerRecord.toolDefinitionHash != liveTool.toolDefinitionHash()) {
            return blockedOutcome(
                blockedStatus = "TOOL_DEFINITION_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "TOOL_DEFINITION_CHANGED",
                message = "Remote replay refused: live tool definition for '${liveTool.aapToolName}' changed since original approval.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        // 5. Phase 3.8 Section 3.2 Problem B: Verify BOTH target APP instance generation AND business idempotency
        //    record presence BEFORE allowing automatic replay — EVEN within the same Gateway session!
        val liveInstanceGen = liveGeneration(liveTool)
        if (ledgerRecord.appInstanceGeneration != null &&
            (liveInstanceGen == null || liveInstanceGen != ledgerRecord.appInstanceGeneration)
        ) {
            return blockedOutcome(
                blockedStatus = "APP_INSTANCE_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "APP_INSTANCE_CHANGED",
                message = "Remote replay refused: '${liveTool.trustRef.appName}' instance generation changed since original execution (app data may have been cleared); manual verification required.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        val presence = boundedProbe {
            toolExecutor.checkIdempotencyRecordPresence(liveTool.trustRef, liveTool.aapToolName, ledgerRecord.idempotencyKey)
        }
        if (presence == null || presence == IdempotencyRecordPresence.MISSING) {
            return blockedOutcome(
                blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                status = ToolExecutionStatus.FAILED,
                errorType = "MANUAL_VERIFICATION_REQUIRED",
                message = "Remote replay refused: original business idempotency record is missing or probe failed. Verify manually.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }
        val instanceContinuityProven = ledgerRecord.appInstanceGeneration != null &&
            liveInstanceGen != null &&
            liveInstanceGen == ledgerRecord.appInstanceGeneration
        if (presence == IdempotencyRecordPresence.UNKNOWN && !instanceContinuityProven) {
            return blockedOutcome(
                blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                status = ToolExecutionStatus.FAILED,
                errorType = "MANUAL_VERIFICATION_REQUIRED",
                message = "Remote replay refused: cannot confirm original business idempotency record or app instance generation continuity in '${liveTool.trustRef.appName}'; manual verification required.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        return dispatchPreApprovedWriteLocked(
            request = request,
            liveTool = liveTool,
            canonicalArgsHash = canonicalArgsHash,
            serverIdempotencyKey = ledgerRecord.idempotencyKey,
            approvalDurationMs = 0L,
            waitHandle = null,
            approvedDefinition = ledgerRecord.toolDefinitionHash,
            capturedInstanceGeneration = ledgerRecord.appInstanceGeneration ?: liveInstanceGen,
            isLedgerReplay = true
        )
    }

    private suspend fun executeRemoteIdempotentRetryLocked(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool,
        existingOp: PendingWriteRetry
    ): SecureToolExecutionOutcome {
        checkRemoteAuth(request.caller, liveTool, AuthorizationCheckStage.PRE_DISPATCH)?.let { return it }

        if (existingOp.approvedToolHash == null || existingOp.approvedToolHash != liveTool.toolDefinitionHash()) {
            return blockedOutcome(
                blockedStatus = "TOOL_DEFINITION_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "TOOL_DEFINITION_CHANGED",
                message = "Live tool definition changed since original approval; remote safe retry refused.",
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = existingOp
            )
        }

        // Phase 3.8.1 P1-01: Never replay an uncertain write on a freshly wiped or unverifiable APP instance!
        val liveInstanceGen = liveGeneration(liveTool)
        if (existingOp.appInstanceGeneration != null &&
            (liveInstanceGen == null || liveInstanceGen != existingOp.appInstanceGeneration)
        ) {
            return blockedOutcome(
                blockedStatus = "APP_INSTANCE_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "APP_INSTANCE_CHANGED",
                message = "Remote retry refused: target app '${liveTool.trustRef.appName}' data/instance generation changed or unavailable since original write; manual verification required.",
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = existingOp,
                outcomeUncertain = true
            )
        }
        if (!canReplay(existingOp)) return blockedOutcome(
            blockedStatus = "MANUAL_VERIFICATION_REQUIRED", status = ToolExecutionStatus.FAILED,
            errorType = "MANUAL_VERIFICATION_REQUIRED", message = "Cannot verify the original operation. Check the target app.",
            effectiveTool = liveTool, idempotencyKey = existingOp.idempotencyKey,
            pendingWriteRetry = existingOp, outcomeUncertain = true
        )
        if (!request.isRequestAlive() || findLiveAuthorizedTool(request.trustRef, request.aapToolName) != liveTool)
            return blockedOutcome(
                blockedStatus = "DENIED_PERMISSION", status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED", message = "Original caller or live tool no longer available.",
                pendingWriteRetry = existingOp, outcomeUncertain = true
            )
        checkRemoteAuth(request.caller, liveTool, AuthorizationCheckStage.PRE_DISPATCH)?.let { return it }

        request.onStateChanged?.invoke(SecureExecutionPhase.EXECUTING_TOOL, "Retrying ${liveTool.aapToolName} with same key...")
        val startNs = System.nanoTime()
        val result = toolExecutor.invokeBound(
            liveTool, request.arguments, existingOp.idempotencyKey, existingOp.appInstanceGeneration, request.timeoutMs,
            existingOp.approvedToolHash, request.verificationBudgetMs,
            preDispatchAuthorize = buildDispatchAuthorizer(request.caller, liveTool, request.isRequestAlive, request.preDispatchAuthorize)
        )
        if (result.isSuccess) {
            finalizeReceipt(existingOp, liveTool)?.let { return it }
            return SecureToolExecutionOutcome(
                toolResult = sanitizeToolResult(result),
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = null,
                outcomeUncertain = false,
                executionDurationMs = elapsedMs(startNs)
            )
        } else if (result.isOutcomeUncertain) {
            val updated = retainUnknown(existingOp)
            return SecureToolExecutionOutcome(
                toolResult = sanitizeToolResult(result),
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = updated,
                outcomeUncertain = true,
                executionDurationMs = elapsedMs(startNs)
            )
        } else {
            return SecureToolExecutionOutcome(
                toolResult = sanitizeToolResult(result),
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = existingOp,
                outcomeUncertain = true,
                executionDurationMs = elapsedMs(startNs)
            )
        }
    }

    private suspend fun dispatchPreApprovedWriteLocked(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool,
        canonicalArgsHash: String,
        serverIdempotencyKey: String,
        approvalDurationMs: Long,
        waitHandle: PendingRemoteWaitHandle?,
        approvedDefinition: String,
        capturedInstanceGeneration: String? = null,
        isLedgerReplay: Boolean = false
    ): SecureToolExecutionOutcome {
        currentCoroutineContext().ensureActive()

        // Final pre-dispatch liveness & remote authorization checkpoint #3 (PRE_DISPATCH)!
        if (!request.isRequestAlive()) {
            return blockedOutcome(
                blockedStatus = "CLIENT_DISCONNECTED",
                status = ToolExecutionStatus.DENIED_UNAVAILABLE,
                errorType = "CLIENT_DISCONNECTED",
                message = "Client disconnected right before dispatch; write was NOT executed.",
                effectiveTool = liveTool,
                idempotencyKey = serverIdempotencyKey,
                approvalDurationMs = approvalDurationMs
            )
        }
        checkRemoteAuth(request.caller, liveTool, AuthorizationCheckStage.PRE_DISPATCH)?.let {
            return it.copy(approvalDurationMs = approvalDurationMs)
        }

        if (ActiveDeadline.remaining() <= 0) return deadlineExpired(liveTool)
        val liveInstanceGen = capturedInstanceGeneration
            ?: liveGeneration(liveTool)

        // Phase 3.9.1 P1-01: Durably persist PREPARED in autonomous operation ledger BEFORE saving journal or dispatching IPC!
        val autoCtx = request.autonomousContext
        var preparedAutoRecord: AutonomousOperationRecord? = null
        if (autoCtx != null) {
            val candidateRec = AutonomousOperationRecord(
                taskId = autoCtx.taskId,
                logicalOperationId = autoCtx.logicalOperationId,
                stepId = autoCtx.stepId,
                operationSequence = autoCtx.operationSequence,
                targetGrantScopeKey = liveTool.trustRef.grantScopeKey,
                targetAppId = liveTool.trustRef.appId,
                targetAppName = liveTool.trustRef.appName,
                appInstanceGeneration = liveInstanceGen,
                aapToolName = liveTool.aapToolName,
                sideEffect = liveTool.sideEffect,
                canonicalArgsHash = canonicalArgsHash,
                idempotencyKey = serverIdempotencyKey,
                state = AutonomousOperationState.PREPARED,
                planRevision = autoCtx.planRevision,
                goalSlot = autoCtx.goalSlot,
                dataClassification = liveTool.outputDataClassification
            )
            val preparedSaved = runCatching { traceStage(TraceStage.LEDGER) { autoCtx.operationLedger.recordPrepared(candidateRec) } }.getOrDefault(false)
            if (!preparedSaved) {
                return blockedOutcome(
                    blockedStatus = "OPERATION_LEDGER_WRITE_FAILED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "OPERATION_LEDGER_WRITE_FAILED",
                    message = "Could not durably persist PREPARED write record in operation ledger; write was NOT dispatched.",
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    approvalDurationMs = approvalDurationMs
                )
            }
            preparedAutoRecord = candidateRec
        }

        val preRecordedWrite = PendingWriteRetry(
            runId = request.runId,
            trustRef = liveTool.trustRef,
            aapToolName = liveTool.aapToolName,
            arguments = request.arguments,
            canonicalArgsHash = canonicalArgsHash,
            idempotencyKey = serverIdempotencyKey,
            argumentKeys = request.arguments.keys.sorted(),
            state = WriteOperationState.IN_FLIGHT,
            approvedSideEffect = liveTool.sideEffect,
            approvedInputSchema = liveTool.inputSchema,
            approvedOutputSchema = liveTool.outputSchema,
            approvedDataClassification = liveTool.outputDataClassification,
            idempotencyRequired = liveTool.idempotencyRequired,
            callerNamespace = request.caller.callerNamespace,
            appInstanceGeneration = liveInstanceGen,
            preDispatchGuard = request.preDispatchGuard,
            verifySources = request.verifySources,
            sourceGrantDenial = request.sourceGrantDenial,
            approvedCaller = request.caller,
            approvedToolHash = approvedDefinition,
            taskId = autoCtx?.taskId,
            logicalOperationId = autoCtx?.logicalOperationId
        )
        val summary = preRecordedWrite.toPersistedSummary()
        if (!traceStage(TraceStage.LEDGER) { pendingWriteJournal.save(summary) }) {
            if (autoCtx != null) {
                runCatching {
                    autoCtx.operationLedger.markDefinitelyFailed(autoCtx.taskId, autoCtx.logicalOperationId, "JOURNAL_PERSIST_FAILED")
                }
            }
            return blockedOutcome(
                blockedStatus = "JOURNAL_PERSIST_FAILED",
                status = ToolExecutionStatus.FAILED,
                errorType = "JOURNAL_PERSIST_FAILED",
                message = "Could not durably record write operation before dispatch; write was NOT executed.",
                effectiveTool = liveTool,
                idempotencyKey = serverIdempotencyKey,
                approvalDurationMs = approvalDurationMs
            )
        }

        if (autoCtx != null) {
            val dispatchedSaved = runCatching {
                traceStage(TraceStage.LEDGER) { autoCtx.operationLedger.markDispatched(autoCtx.taskId, autoCtx.logicalOperationId) }
            }.getOrDefault(false)
            if (!dispatchedSaved) {
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                return blockedOutcome(
                    blockedStatus = "OPERATION_LEDGER_WRITE_FAILED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "OPERATION_LEDGER_WRITE_FAILED",
                    message = "Could not durably mark write DISPATCHED in operation ledger; write was NOT executed.",
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    approvalDurationMs = approvalDurationMs
                )
            }
        }

        // Persist privacy-safe APPROVED_IN_FLIGHT remote ledger entry BEFORE dispatch (default-deny if save fails!)
        // On a ledger replay, preserve the existing CONFIRMED_SUCCESS entry rather than downgrading it to APPROVED_IN_FLIGHT.
        if (!isLedgerReplay && request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && liveTool.idempotencyRequired) {
            val savedLedger = prepareRemoteOperation(
                caller = request.caller,
                liveTool = liveTool,
                idempotencyKey = serverIdempotencyKey,
                canonicalArgsHash = canonicalArgsHash,
                appInstanceGeneration = liveInstanceGen
            )
            if (!savedLedger) {
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                return blockedOutcome(
                    blockedStatus = "JOURNAL_PERSIST_FAILED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "JOURNAL_PERSIST_FAILED",
                    message = "Could not durably persist remote operation ledger before dispatch; write was NOT executed.",
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    approvalDurationMs = approvalDurationMs
                )
            }
        }

        _unresolvedWriteSummary.value = summary
        waitHandle?.dispatched?.set(true)

        val startNs = System.nanoTime()
        val confirmedNotDispatched = AtomicBoolean(false)
        val execResult = try {
            request.onStateChanged?.invoke(SecureExecutionPhase.EXECUTING_TOOL, "Executing ${liveTool.aapToolName}...")
            toolExecutor.invokeBound(
                liveTool, request.arguments, serverIdempotencyKey, liveInstanceGen, request.timeoutMs,
                approvedDefinition, request.verificationBudgetMs,
                preDispatchAuthorize = buildDispatchAuthorizer(request.caller, liveTool, request.isRequestAlive, request.preDispatchAuthorize),
                onConfirmedNotDispatched = { confirmedNotDispatched.set(true) }
            )
        } catch (ce: CancellationException) {
            if (confirmedNotDispatched.get()) {
                if (autoCtx != null) withContext(NonCancellable) {
                    runCatching {
                        autoCtx.operationLedger.markDefinitelyFailed(
                            autoCtx.taskId, autoCtx.logicalOperationId, "CANCELLED_BEFORE_DISPATCH"
                        )
                    }
                }
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                if (!isLedgerReplay && request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && liveTool.idempotencyRequired) {
                    runCatching {
                        remoteOperationLedger.remove(
                            callerNamespace = request.caller.callerNamespace,
                            targetGrantScopeKey = liveTool.trustRef.grantScopeKey,
                            aapToolName = liveTool.aapToolName,
                            idempotencyKey = serverIdempotencyKey
                        )
                    }
                }
            } else {
                retainUnknown(preRecordedWrite)
                if (autoCtx != null) withContext(NonCancellable) {
                    runCatching {
                        autoCtx.operationLedger.markOutcomeUnknown(
                            autoCtx.taskId, autoCtx.logicalOperationId, "CANCELLED_IN_FLIGHT"
                        )
                    }
                }
            }
            throw ce
        }

        val execDurationMs = elapsedMs(startNs)

        return when {
            execResult.isSuccess -> {
                // Phase 3.9.1 P1-01 CRITICAL ORDERING:
                // Persist CONFIRMED_SUCCESS evidence in autonomous operation ledger BEFORE clearing PendingWriteJournal!
                if (autoCtx != null) {
                    val confirmedRecord = autoCtx.operationLedger.confirmReceipt(
                        checkNotNull(preparedAutoRecord), request.arguments, execResult
                    )
                    if (confirmedRecord == null) {
                        val unknownOp = retainUnknown(preRecordedWrite)
                        return SecureToolExecutionOutcome(
                            toolResult = AgentToolCallResult(
                                status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                                errorType = "OPERATION_EVIDENCE_PERSIST_FAILED",
                                safeErrorMessage = "Target app write succeeded, but durable operation-ledger confirmation failed; PendingWriteJournal preserved to prevent duplicate writes.",
                                durationMs = execDurationMs
                            ),
                            effectiveTool = liveTool,
                            idempotencyKey = serverIdempotencyKey,
                            pendingWriteRetry = unknownOp,
                            blockedStatus = "OPERATION_EVIDENCE_PERSIST_FAILED",
                            outcomeUncertain = true,
                            approvalDurationMs = approvalDurationMs,
                            executionDurationMs = execDurationMs
                        )
                    }
                    autoCtx.onAfterLedgerConfirmedBeforeJournalClear?.invoke(confirmedRecord)
                }
                finalizeReceipt(preRecordedWrite, liveTool)?.let { return it }
                SecureToolExecutionOutcome(
                    toolResult = sanitizeToolResult(execResult),
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    pendingWriteRetry = null,
                    outcomeUncertain = false,
                    approvalDurationMs = approvalDurationMs,
                    executionDurationMs = execDurationMs
                )
            }
            execResult.isOutcomeUncertain -> {
                if (autoCtx != null) {
                    runCatching {
                        autoCtx.operationLedger.markOutcomeUnknown(
                            taskId = autoCtx.taskId,
                            logicalOperationId = autoCtx.logicalOperationId,
                            statusCode = execResult.status.name
                        )
                    }
                }
                val unknownOp = retainUnknown(preRecordedWrite)
                SecureToolExecutionOutcome(
                    toolResult = sanitizeToolResult(execResult),
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    pendingWriteRetry = unknownOp,
                    outcomeUncertain = true,
                    approvalDurationMs = approvalDurationMs,
                    executionDurationMs = execDurationMs
                )
            }
            else -> {
                if (autoCtx != null) {
                    runCatching {
                        autoCtx.operationLedger.markDefinitelyFailed(
                            taskId = autoCtx.taskId,
                            logicalOperationId = autoCtx.logicalOperationId,
                            statusCode = execResult.status.name
                        )
                    }
                }
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                // Definite non-write (e.g., BUSINESS_REJECTED, INVALID_ARGUMENTS, DENIED_PERMISSION, APP_INSTANCE_CHANGED):
                // MUST NEVER be recorded as CONFIRMED_SUCCESS.
                // On a ledger replay that hit APP_INSTANCE_CHANGED at the target APP, preserve the existing ledger record
                // so subsequent retries of the same old operationId cannot silently re-trigger fresh approval!
                if (!isLedgerReplay && request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && liveTool.idempotencyRequired) {
                    remoteOperationLedger.remove(
                        callerNamespace = request.caller.callerNamespace,
                        targetGrantScopeKey = liveTool.trustRef.grantScopeKey,
                        aapToolName = liveTool.aapToolName,
                        idempotencyKey = serverIdempotencyKey
                    )
                }
                SecureToolExecutionOutcome(
                    toolResult = sanitizeToolResult(execResult),
                    effectiveTool = liveTool,
                    idempotencyKey = serverIdempotencyKey,
                    pendingWriteRetry = null,
                    outcomeUncertain = false,
                    approvalDurationMs = approvalDurationMs,
                    executionDurationMs = execDurationMs
                )
            }
        }
    }

    private fun buildDispatchAuthorizer(
        caller: TrustedCallerPrincipal,
        liveTool: AgentCallableTool,
        isRequestAlive: () -> Boolean = { true },
        extraPolicyCheck: (() -> String?)? = null
    ): (() -> String?) {
        val remoteVerifier = if (caller.sourceKind == CallSourceKind.REMOTE_DEVICE) remoteAuthorizationVerifier else null
        return {
            if (!isRequestAlive()) {
                "CLIENT_DISCONNECTED"
            } else {
                val policyDenial = extraPolicyCheck?.invoke()
                if (policyDenial != null) {
                    policyDenial
                } else if (remoteVerifier != null) {
                    val res = remoteVerifier.verify(caller, liveTool.trustRef, liveTool, AuthorizationCheckStage.PRE_DISPATCH)
                    if (res.allowed) null else (res.errorCode ?: "DEVICE_PERMISSION_DENIED")
                } else {
                    null
                }
            }
        }
    }

    private fun checkRemoteAuth(
        caller: TrustedCallerPrincipal,
        liveTool: AgentCallableTool,
        stage: AuthorizationCheckStage
    ): SecureToolExecutionOutcome? {
        if (caller.sourceKind != CallSourceKind.REMOTE_DEVICE) return null
        val verifier = remoteAuthorizationVerifier ?: return null
        val res = verifier.verify(caller, liveTool.trustRef, liveTool, stage)
        if (res.allowed) return null
        val errCode = res.errorCode ?: "DEVICE_PERMISSION_DENIED"
        return blockedOutcome(
            blockedStatus = errCode,
            status = ToolExecutionStatus.DENIED_PERMISSION,
            errorType = errCode,
            message = res.safeReason ?: "Remote authorization failed at stage ${stage.name}.",
            effectiveTool = liveTool
        )
    }

    private fun remoteRecord(op: PendingWriteRetry): PersistedRemoteOpRecord? = runCatching {
        remoteOperationLedger.find(op.callerNamespace, op.trustRef.grantScopeKey, op.aapToolName, op.idempotencyKey)
            ?.takeIf {
                it.idempotencyRequired && it.idempotencyKey == op.idempotencyKey && it.callerNamespace == op.callerNamespace &&
                    it.peerCertSha256 == op.approvedCaller?.certSha256?.lowercase() && it.peerDeviceId == op.approvedCaller?.deviceId &&
                    it.targetGrantScopeKey == op.trustRef.grantScopeKey && it.aapToolName == op.aapToolName &&
                    it.toolDefinitionHash == op.approvedToolHash && it.canonicalArgsHash == op.canonicalArgsHash &&
                    it.appInstanceGeneration == op.appInstanceGeneration &&
                    (it.state == "APPROVED_IN_FLIGHT" || it.state == "CONFIRMED_SUCCESS")
            }
    }.getOrNull()

    /** A late reply must never recreate a revoked peer's record or clear a failed confirmation. */
    private fun finalizeReceipt(op: PendingWriteRetry, tool: AgentCallableTool): SecureToolExecutionOutcome? {
        if (op.approvedCaller?.sourceKind == CallSourceKind.REMOTE_DEVICE && op.idempotencyRequired) {
            val confirmed = synchronized(remoteOperationLedger) {
                val row = remoteRecord(op) ?: return@synchronized false
                row.state == "CONFIRMED_SUCCESS" || runCatching {
                    remoteOperationLedger.save(row.copy(state = "CONFIRMED_SUCCESS", timestampIso = Instant.now().toString()))
                }.getOrDefault(false)
            }
            if (!confirmed) return blockedOutcome(
                "OPERATION_EVIDENCE_PERSIST_FAILED", ToolExecutionStatus.OUTCOME_UNKNOWN, "OPERATION_EVIDENCE_PERSIST_FAILED",
                "Remote write replied but confirmation is unavailable. Check the app before retrying.",
                tool, op.idempotencyKey, pendingWriteRetry = retainUnknown(op), outcomeUncertain = true
            )
        }
        clearUnresolvedIfOwnedBy(op.operationId)
        return null
    }

    private fun prepareRemoteOperation(
        caller: TrustedCallerPrincipal,
        liveTool: AgentCallableTool,
        idempotencyKey: String,
        canonicalArgsHash: String,
        appInstanceGeneration: String?
    ): Boolean {
        val rec = PersistedRemoteOpRecord(
            callerNamespace = caller.callerNamespace,
            peerDeviceId = caller.deviceId,
            peerCertSha256 = caller.certSha256.orEmpty().lowercase(),
            targetGrantScopeKey = liveTool.trustRef.grantScopeKey,
            aapToolName = liveTool.aapToolName,
            idempotencyKey = idempotencyKey,
            canonicalArgsHash = canonicalArgsHash,
            toolDefinitionHash = liveTool.toolDefinitionHash(),
            idempotencyRequired = liveTool.idempotencyRequired,
            state = "APPROVED_IN_FLIGHT",
            appInstanceGeneration = appInstanceGeneration
        )
        return runCatching { remoteOperationLedger.save(rec) }.getOrDefault(false)
    }

    /** Reopen only a missing local route, not the peer network or unrelated apps.
     * Any refetched tool still has to pass the original grant scope and definition checks. */
    internal suspend fun authorizedLocalTools(): List<AgentCallableTool> =
        if (toolExecutor is LocalBinderToolSource) toolExecutor.listAuthorizedLocalBinderTools()
        else toolExecutor.listAuthorizedTools()

    private suspend fun findLiveAuthorizedTool(
        trustRef: AgentAppTrustRef,
        aapToolName: String,
        restore: Boolean = false
    ): AgentCallableTool? = traceStage(TraceStage.AUTHORIZE) {
        fun exact(tools: List<AgentCallableTool>) = tools.singleOrNull {
            it.trustRef.grantScopeKey == trustRef.grantScopeKey && it.aapToolName == aapToolName
        }
        return boundedProbe {
            if (!trustRef.isLocalBinderTransport) return@boundedProbe exact(toolExecutor.listAuthorizedTools())
            suspend fun local() = if (toolExecutor is LocalBinderToolSource)
                toolExecutor.findAuthorizedLocalTool(trustRef, aapToolName)
            else exact(toolExecutor.listAuthorizedTools())
            val active = local()
            if (active != null || !restore || !toolExecutor.supportsTargetedDiscovery) return@boundedProbe active
            toolExecutor.prepareLocalApps(setOf(trustRef.appId))
            local()
        }
    }

    /** A read waiting for sibling calls or user interaction must still belong to the same live grant. */
    internal suspend fun readCurrent(tool: AgentCallableTool, route: (suspend () -> Boolean)?): Boolean {
        val live = findLiveAuthorizedTool(tool.trustRef, tool.aapToolName, restore = false) ?: return false
        return tool == live && (route == null || boundedProbe { route() } == true)
    }

    private suspend fun liveGeneration(tool: AgentCallableTool): String? =
        boundedProbe { traceStage(TraceStage.GENERATION) { toolExecutor.queryAppInstanceGeneration(tool.trustRef) } }

    /** A failed probe is distinct from a provider explicitly reporting UNKNOWN. */
    private suspend fun <T> boundedProbe(block: suspend () -> T): T? = try {
        withTimeoutOrNull(minOf(ActiveDeadline.remaining(), defaultToolTimeoutMs.coerceAtLeast(1L))) { block() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun toolDefinitionMatches(expected: AgentCallableTool, live: AgentCallableTool): Boolean =
        live.sideEffect == expected.sideEffect &&
            (expected.appInstanceGeneration == null || expected.appInstanceGeneration == live.appInstanceGeneration) &&
            live.requiredPermissions.toSet() == expected.requiredPermissions.toSet() &&
            live.inputSchema == expected.inputSchema &&
            live.outputSchema == expected.outputSchema &&
            live.outputDataClassification == expected.outputDataClassification &&
            live.idempotencyRequired == expected.idempotencyRequired

    private fun clearUnresolvedIfOwnedBy(operationId: String) {
        if (_unresolvedWrite.value?.operationId == operationId) {
            _unresolvedWrite.value = null
        }
        if (_unresolvedWriteSummary.value?.operationId == operationId) {
            _unresolvedWriteSummary.value = null
        }
        if (pendingWriteJournal.load()?.operationId == operationId) {
            pendingWriteJournal.clear()
        }
    }

    /**
     * Derives collision-free, server-controlled, caller-namespaced idempotency keys (Phase 3.1 Section 4):
     * - Remote devices hash the FULL canonical identity (`deviceId` + full `certSha256` + `targetGrantScopeKey` +
     *   `aapToolName` + FULL un-truncated `clientOperationId`) via SHA-256 -> `r2-<48 hex chars>` (192-bit security,
     *   length 51 <= 64 AAP max). Two distinct long operationIds NEVER collide!
     */
    internal fun buildNamespacedIdempotencyKey(
        request: SecureToolExecutionRequest,
        targetTrustRef: AgentAppTrustRef = request.trustRef,
        canonicalArgsHash: String
    ): String {
        val sanitize = { s: String -> s.replace(Regex("[^A-Za-z0-9._:-]"), "").take(28) }
        return when (request.caller.sourceKind) {
            CallSourceKind.REMOTE_DEVICE -> {
                val fullOpId = requireNotNull(request.clientOperationId) {
                    "Remote write requires valid clientOperationId"
                }
                val canonicalInput = buildString {
                    append("v1|dev=").append(request.caller.deviceId)
                    append("|fp=").append(request.caller.certSha256.orEmpty().lowercase())
                    append("|scope=").append(targetTrustRef.grantScopeKey)
                    append("|tool=").append(request.aapToolName)
                    append("|op=").append(fullOpId)
                }
                "r2-${sha256Utf8(canonicalInput).take(48)}"
            }
            CallSourceKind.MANUAL_DEBUG -> {
                val rawOp = request.clientOperationId?.takeIf { it.isNotBlank() }
                    ?: "op-${UUID.randomUUID().toString().take(12)}"
                val hashPart = sha256Utf8("dbg|${targetTrustRef.grantScopeKey}|${request.aapToolName}|$rawOp").take(32)
                "dbg-$hashPart"
            }
            CallSourceKind.LOCAL_AGENT, CallSourceKind.SAFE_RETRY -> {
                val autoCtx = request.autonomousContext
                if (autoCtx != null) {
                    LogicalIdempotencyKeyGenerator.derive(
                        callerNamespace = request.caller.callerNamespace,
                        taskId = autoCtx.taskId,
                        logicalOperationId = autoCtx.logicalOperationId,
                        targetGrantScopeKey = targetTrustRef.grantScopeKey,
                        aapToolName = request.aapToolName,
                        canonicalArgsHash = canonicalArgsHash
                    )
                } else {
                    val safeRun = sanitize(request.runId).take(16)
                    "paos-${safeRun}-c${request.callSequence}-${canonicalArgsHash.take(12)}".take(64)
                }
            }
        }
    }

    private fun sanitizeToolResult(res: AgentToolCallResult): AgentToolCallResult =
        if (res.safeErrorMessage == null) res
        else res.copy(safeErrorMessage = SafeErrorSanitizer.sanitize(res.safeErrorMessage))

    private fun blockedOutcome(
        blockedStatus: String,
        status: ToolExecutionStatus,
        errorType: String,
        message: String,
        effectiveTool: AgentCallableTool? = null,
        idempotencyKey: String? = null,
        pendingWriteRetry: PendingWriteRetry? = null,
        outcomeUncertain: Boolean = false,
        approvalDurationMs: Long = 0L
    ): SecureToolExecutionOutcome = SecureToolExecutionOutcome(
        toolResult = AgentToolCallResult(
            status = status,
            errorType = errorType,
            safeErrorMessage = SafeErrorSanitizer.sanitize(message)
        ),
        effectiveTool = effectiveTool,
        idempotencyKey = idempotencyKey,
        pendingWriteRetry = pendingWriteRetry,
        blockedStatus = blockedStatus,
        outcomeUncertain = outcomeUncertain,
        approvalDurationMs = approvalDurationMs
    )

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

    companion object {
        private val VALID_OP_ID_REGEX = Regex("^[A-Za-z0-9._:/-]{1,128}$")

        fun isValidClientOperationId(opId: String?): Boolean =
            !opId.isNullOrBlank() && VALID_OP_ID_REGEX.matches(opId)

        /** Legacy paired-device grant fingerprint. Operation replay separately pins required permissions. */
        fun computeToolDefinitionHash(tool: AgentCallableTool): String {
            val obj = buildJsonObject {
                put("sideEffect", tool.sideEffect.name)
                put("inputSchema", tool.inputSchema)
                put("outputSchema", tool.outputSchema)
                put("outputDataClassification", tool.outputDataClassification?.name ?: "UNDECLARED_PRIVATE")
                put("idempotencyRequired", tool.idempotencyRequired)
            }
            return CanonicalJson.sha256Hex(obj)
        }
    }
}
