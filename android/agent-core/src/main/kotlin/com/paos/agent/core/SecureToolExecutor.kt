package com.paos.agent.core

import com.paos.agent.core.autonomous.AutonomousOperationContext
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.AutonomousOperationRecord
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.BusinessOutcomes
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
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
    val verifySources: (suspend () -> Boolean)? = null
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

    /** Tracks remote writes confirmed within THIS process lifetime (vs. reloaded from disk after restart). */
    private val inSessionConfirmedLedgerKeys = ConcurrentHashMap.newKeySet<String>()

    /** Active undispatched remote approval waiters indexed by handleId for targeted revocation cancellation. */
    private val pendingRemoteApprovals = ConcurrentHashMap<String, PendingRemoteWaitHandle>()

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
        remoteOperationLedger.revokeForDevice(peerDeviceId)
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

    fun dismissUnresolvedWrite(expectedOperationId: String? = null): Boolean {
        if (!writeMutex.tryLock()) return false
        return try {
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
        val liveToolInitial = findLiveAuthorizedTool(request.trustRef, request.aapToolName)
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
        return writeMutex.withLock {
            executeWriteLocked(request, liveToolInitial)
        }
    }

    /**
     * Explicit user-initiated safe retry for an OUTCOME_UNKNOWN write operation.
     */
    suspend fun retryUnresolvedWrite(retry: PendingWriteRetry): AgentToolCallResult {
        return writeMutex.withLock {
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
            val inMemoryMatches = activeInMemory != null && (
                activeInMemory.operationId == retry.operationId &&
                    activeInMemory.idempotencyKey == retry.idempotencyKey &&
                    activeInMemory.trustRef.grantScopeKey == retry.trustRef.grantScopeKey &&
                    activeInMemory.aapToolName == retry.aapToolName &&
                    activeInMemory.canonicalArgsHash == retry.canonicalArgsHash &&
                    activeInMemory.preDispatchGuard === retry.preDispatchGuard &&
                    activeInMemory.verifySources === retry.verifySources &&
                    activeInMemory.appInstanceGeneration == retry.appInstanceGeneration
                )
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

            val liveTool = findLiveAuthorizedTool(retry.trustRef, retry.aapToolName)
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

            val defMatches = liveTool.sideEffect == retry.approvedSideEffect &&
                (retry.approvedInputSchema == null || liveTool.inputSchema == retry.approvedInputSchema) &&
                (retry.approvedOutputSchema == null || liveTool.outputSchema == retry.approvedOutputSchema) &&
                (retry.approvedDataClassification == null || liveTool.outputDataClassification == retry.approvedDataClassification)
            if (!defMatches) {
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
            val liveInstanceGen = runCatching { toolExecutor.queryAppInstanceGeneration(liveTool.trustRef) }.getOrNull()
            if (retry.appInstanceGeneration != null && (liveInstanceGen == null || liveInstanceGen != retry.appInstanceGeneration)) {
                return@withLock AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "APP_INSTANCE_CHANGED",
                    safeErrorMessage = "Safe retry refused: '${liveTool.trustRef.appName}' data/instance generation changed or unavailable since original write (app data may have been cleared). Verify manually and mark resolved."
                )
            }
            if (retry.appInstanceGeneration == null && retry.callerNamespace.startsWith("remote:")) {
                val presence = toolExecutor.checkIdempotencyRecordPresence(
                    trustRef = liveTool.trustRef,
                    aapToolName = liveTool.aapToolName,
                    idempotencyKey = retry.idempotencyKey
                )
                if (presence != IdempotencyRecordPresence.PRESENT) {
                    return@withLock AgentToolCallResult(
                        status = ToolExecutionStatus.FAILED,
                        errorType = "MANUAL_VERIFICATION_REQUIRED",
                        safeErrorMessage = "Safe retry refused: target app '${liveTool.trustRef.appName}' does not expose verifiable instance generation or idempotency record continuity. Verify manually."
                    )
                }
            }

            if (retry.verifySources?.invoke() == false) return@withLock AgentToolCallResult(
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

            if ((retry.verifySources != null || retry.preDispatchGuard != null) &&
                findLiveAuthorizedTool(retry.trustRef, retry.aapToolName) != liveTool
            ) return@withLock AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED",
                safeErrorMessage = "Target no longer authorized after source verification."
            )
            val result = try {
                withTimeout(defaultToolTimeoutMs) {
                    toolExecutor.executeTool(
                        AgentToolCallRequest(
                            trustRef = liveTool.trustRef,
                            aapToolName = liveTool.aapToolName,
                            arguments = retry.arguments,
                            idempotencyKey = retry.idempotencyKey,
                            timeoutMs = defaultToolTimeoutMs,
                            expectedAppInstanceGeneration = retry.appInstanceGeneration
                        )
                    )
                }
            } catch (_: TimeoutCancellationException) {
                AgentToolCallResult(
                    status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                    errorType = "EXECUTION_TIMEOUT",
                    safeErrorMessage = "Safe retry timed out; outcome remains OUTCOME_UNKNOWN. You may retry again with the same key."
                )
            }

            if (result.isSuccess) {
                // Phase 3.9.1 / 3.9.2 P1-01: Update durable autonomous operation ledger BEFORE clearing PendingWriteJournal!
                // Fail closed on ANY ledger read/decryption failure: NEVER clear PendingWriteJournal if ledger is unavailable!
                val ledger = autonomousOperationLedger
                if (ledger != null) {
                    val lookup = try {
                        ledger.findByIdempotencyKey(retry.idempotencyKey)
                    } catch (e: Exception) {
                        LedgerReadResult.Failure(
                            com.paos.agent.core.autonomous.LedgerErrorKind.READ_ERROR,
                            "Operation ledger read threw: ${e.javaClass.simpleName}"
                        )
                    }
                    when (lookup) {
                        is LedgerReadResult.Failure -> {
                            return@withLock AgentToolCallResult(
                                status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                                errorType = "OPERATION_LEDGER_UNAVAILABLE",
                                safeErrorMessage = "Safe retry succeeded on target app, but operation ledger could not be read (${lookup.kind}); PendingWriteJournal preserved for safety."
                            )
                        }
                        is LedgerReadResult.Success -> {
                            val existingLedgerRec = lookup.value
                            if (existingLedgerRec != null) {
                                val receipt = LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(result.output)
                                val isPublicOutput = liveTool.outputDataClassification == DataClassification.PUBLIC
                                val persisted = runCatching {
                                    ledger.markConfirmedSuccess(
                                        taskId = existingLedgerRec.taskId,
                                        logicalOperationId = existingLedgerRec.logicalOperationId,
                                        businessObjectId = receipt.businessObjectId,
                                        businessRevision = receipt.businessRevision,
                                        statusCode = result.status.name,
                                        businessOutcome = BusinessOutcomes.assess(
                                            liveTool.trustRef.appId, liveTool.aapToolName, retry.arguments, result.output
                                        ),
                                        dataClassification = liveTool.outputDataClassification,
                                        cloudEgressApproved = isPublicOutput
                                    )
                                }.getOrDefault(false)
                                if (!persisted) {
                                    return@withLock AgentToolCallResult(
                                        status = ToolExecutionStatus.OUTCOME_UNKNOWN,
                                        errorType = "OPERATION_EVIDENCE_PERSIST_FAILED",
                                        safeErrorMessage = "Safe retry succeeded on target app, but operation ledger persistence failed; PendingWriteJournal preserved for safety."
                                    )
                                }
                            }
                        }
                    }
                }
                clearUnresolvedIfOwnedBy(retry.operationId)
            } else if (result.isOutcomeUncertain) {
                val updated = retry.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val updatedSummary = updated.toPersistedSummary()
                _unresolvedWrite.value = updated
                _unresolvedWriteSummary.value = updatedSummary
                pendingWriteJournal.save(updatedSummary)
            }
            sanitizeToolResult(result)
        }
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
        val result = try {
            withTimeout(request.timeoutMs.coerceAtLeast(1L)) {
                toolExecutor.executeTool(
                    AgentToolCallRequest(
                        trustRef = liveTool.trustRef,
                        aapToolName = liveTool.aapToolName,
                        arguments = request.arguments,
                        idempotencyKey = null,
                        expectedAppInstanceGeneration = request.expectedToolDefinition?.appInstanceGeneration
                            ?: liveTool.appInstanceGeneration,
                        timeoutMs = request.timeoutMs.coerceAtLeast(1L)
                    )
                )
            }
        } catch (_: TimeoutCancellationException) {
            AgentToolCallResult(
                status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                errorType = "EXECUTION_TIMEOUT",
                safeErrorMessage = "Read tool '${liveTool.aapToolName}' timed out after ${request.timeoutMs}ms.",
                durationMs = elapsedMs(startNs)
            )
        }
        return SecureToolExecutionOutcome(
            toolResult = sanitizeToolResult(result),
            effectiveTool = liveTool,
            executionDurationMs = elapsedMs(startNs)
        )
    }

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

        val canonicalArgsHash = CanonicalJson.sha256Hex(request.arguments)
        val serverIdempotencyKey = buildNamespacedIdempotencyKey(request, liveToolBeforeApproval.trustRef, canonicalArgsHash)
        val liveDefHash = computeToolDefinitionHash(liveToolBeforeApproval)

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
        if (autoCtx != null) {
            val sameLogicalRes = try {
                autoCtx.operationLedger.findByLogicalOperationId(autoCtx.taskId, autoCtx.logicalOperationId)
            } catch (e: Exception) {
                LedgerReadResult.Failure(
                    com.paos.agent.core.autonomous.LedgerErrorKind.READ_ERROR,
                    "Operation ledger lookup threw: ${e.javaClass.simpleName}"
                )
            }
            when (sameLogicalRes) {
                is LedgerReadResult.Failure -> return blockedOutcome(
                    blockedStatus = "OPERATION_LEDGER_UNAVAILABLE",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "OPERATION_LEDGER_UNAVAILABLE",
                    message = "Operation ledger unavailable (${sameLogicalRes.kind}); refusing write dispatch to prevent duplicate execution.",
                    effectiveTool = liveToolBeforeApproval,
                    idempotencyKey = serverIdempotencyKey
                )
                is LedgerReadResult.Success -> {
                    val sameLogicalOp = sameLogicalRes.value
                    if (sameLogicalOp != null) {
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
                }
            }

            // Full task ledger scan verifies ALL rows decrypt cleanly, checks for any unresolved write,
            // and distinguishes legitimate identical-args writes from replan/recovery duplicates!
            val taskLedgerRes = try {
                autoCtx.operationLedger.listForTask(autoCtx.taskId)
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
            val ledgerRecord = remoteOperationLedger.find(
                callerNamespace = request.caller.callerNamespace,
                targetGrantScopeKey = liveToolBeforeApproval.trustRef.grantScopeKey,
                aapToolName = liveToolBeforeApproval.aapToolName,
                idempotencyKey = serverIdempotencyKey
            )
            if (ledgerRecord != null) {
                return handleRemoteLedgerReplayLocked(
                    request = request,
                    liveTool = liveToolBeforeApproval,
                    liveDefHash = liveDefHash,
                    canonicalArgsHash = canonicalArgsHash,
                    ledgerRecord = ledgerRecord
                )
            }
        }

        // Remote authorization checkpoint #1 (inside write lock): PRE_APPROVAL
        checkRemoteAuth(request.caller, liveToolBeforeApproval, AuthorizationCheckStage.PRE_APPROVAL)?.let { return it }

        // Phase 3.8.1 P1-01: Capture target APP live instance generation BEFORE waiting for approval
        // so APP data clear during user approval is deterministically detected and blocked!
        val instanceGenBeforeApproval = try {
            toolExecutor.queryAppInstanceGeneration(liveToolBeforeApproval.trustRef)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        // A live answer must also match discovery. Two matching post-reset probes
        // alone would allow a stale conversation to act on a replacement database.
        val advertised = liveToolBeforeApproval.appInstanceGeneration
        if (advertised != null && advertised != instanceGenBeforeApproval) {
            val reason = if (instanceGenBeforeApproval == null) "APP_UNAVAILABLE" else "APP_INSTANCE_CHANGED"
            return blockedOutcome(
                blockedStatus = reason, status = ToolExecutionStatus.FAILED, errorType = reason,
                message = "Could not verify the discovered app instance. Refresh apps and check the target.",
                effectiveTool = liveToolBeforeApproval
            )
        }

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
            // Launch approval in a child Job so targeted device/tool revocation cancels ONLY the approval wait,
            // allowing the parent RPC coroutine to return a clean DEVICE_NOT_PAIRED / DEVICE_PERMISSION_DENIED error!
            coroutineScope {
                val approvalDeferred = async {
                    withTimeout(request.approvalTimeoutMs.coerceAtLeast(1L)) {
                        approvalGate.requestApproval(approvalReq)
                    }
                }
                if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE) {
                    val handle = PendingRemoteWaitHandle(
                        handleId = "wait-${UUID.randomUUID().toString().take(12)}",
                        peerDeviceId = request.caller.deviceId,
                        appId = liveToolBeforeApproval.trustRef.appId,
                        toolName = liveToolBeforeApproval.aapToolName,
                        job = approvalDeferred
                    )
                    waitHandle = handle
                    pendingRemoteApprovals[handle.handleId] = handle
                }
                approvalDeferred.await()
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
            if (!toolDefinitionMatches(liveToolBeforeApproval, liveToolAfterApproval)) {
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
            val instanceGenAfterApproval = runCatching {
                toolExecutor.queryAppInstanceGeneration(liveToolAfterApproval.trustRef)
            }.getOrNull()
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

            if (request.verifySources?.invoke() == false) return blockedOutcome(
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
                capturedInstanceGeneration = instanceGenAfterApproval ?: instanceGenBeforeApproval
            )
        } finally {
            waitHandle?.let { pendingRemoteApprovals.remove(it.handleId) }
        }
    }

    private suspend fun handleRemoteLedgerReplayLocked(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool,
        liveDefHash: String,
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
        if (ledgerRecord.toolDefinitionHash != liveDefHash) {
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
        val ledgerKey = InMemoryRemoteOperationLedger.ledgerKey(
            request.caller.callerNamespace,
            liveTool.trustRef.grantScopeKey,
            liveTool.aapToolName,
            ledgerRecord.idempotencyKey
        )
        val liveInstanceGen = runCatching { toolExecutor.queryAppInstanceGeneration(liveTool.trustRef) }.getOrNull()
        if (ledgerRecord.appInstanceGeneration != null &&
            (liveInstanceGen == null || liveInstanceGen != ledgerRecord.appInstanceGeneration)
        ) {
            inSessionConfirmedLedgerKeys.remove(ledgerKey)
            return blockedOutcome(
                blockedStatus = "APP_INSTANCE_CHANGED",
                status = ToolExecutionStatus.FAILED,
                errorType = "APP_INSTANCE_CHANGED",
                message = "Remote replay refused: '${liveTool.trustRef.appName}' instance generation changed since original execution (app data may have been cleared); manual verification required.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }

        val presence = toolExecutor.checkIdempotencyRecordPresence(
            trustRef = liveTool.trustRef,
            aapToolName = liveTool.aapToolName,
            idempotencyKey = ledgerRecord.idempotencyKey
        )
        if (presence == IdempotencyRecordPresence.MISSING) {
            inSessionConfirmedLedgerKeys.remove(ledgerKey)
            return blockedOutcome(
                blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                status = ToolExecutionStatus.FAILED,
                errorType = "MANUAL_VERIFICATION_REQUIRED",
                message = "Remote replay refused: original business idempotency record is missing (target app data may have been cleared); manual verification required.",
                effectiveTool = liveTool,
                idempotencyKey = ledgerRecord.idempotencyKey
            )
        }
        val instanceContinuityProven = ledgerRecord.appInstanceGeneration != null &&
            liveInstanceGen != null &&
            liveInstanceGen == ledgerRecord.appInstanceGeneration
        if (presence == IdempotencyRecordPresence.UNKNOWN && !instanceContinuityProven) {
            inSessionConfirmedLedgerKeys.remove(ledgerKey)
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

        val defMatches = liveTool.sideEffect == existingOp.approvedSideEffect &&
            (existingOp.approvedInputSchema == null || liveTool.inputSchema == existingOp.approvedInputSchema) &&
            (existingOp.approvedOutputSchema == null || liveTool.outputSchema == existingOp.approvedOutputSchema) &&
            (existingOp.approvedDataClassification == null || liveTool.outputDataClassification == existingOp.approvedDataClassification)
        if (!defMatches) {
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
        val liveInstanceGen = runCatching { toolExecutor.queryAppInstanceGeneration(liveTool.trustRef) }.getOrNull()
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
        if (existingOp.appInstanceGeneration == null) {
            val presence = toolExecutor.checkIdempotencyRecordPresence(
                trustRef = liveTool.trustRef,
                aapToolName = liveTool.aapToolName,
                idempotencyKey = existingOp.idempotencyKey
            )
            if (presence != IdempotencyRecordPresence.PRESENT) {
                return blockedOutcome(
                    blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    message = "Remote retry refused: target app '${liveTool.trustRef.appName}' does not expose verifiable instance generation or idempotency record continuity; manual verification required.",
                    effectiveTool = liveTool,
                    idempotencyKey = existingOp.idempotencyKey,
                    pendingWriteRetry = existingOp,
                    outcomeUncertain = true
                )
            }
        }

        request.onStateChanged?.invoke(SecureExecutionPhase.EXECUTING_TOOL, "Retrying ${liveTool.aapToolName} with same key...")
        val startNs = System.nanoTime()
        val result = try {
            withTimeout(request.timeoutMs.coerceAtLeast(1L)) {
                toolExecutor.executeTool(
                    AgentToolCallRequest(
                        trustRef = liveTool.trustRef,
                        aapToolName = liveTool.aapToolName,
                        arguments = request.arguments,
                        idempotencyKey = existingOp.idempotencyKey,
                        timeoutMs = request.timeoutMs.coerceAtLeast(1L),
                        expectedAppInstanceGeneration = existingOp.appInstanceGeneration
                    )
                )
            }
        } catch (_: TimeoutCancellationException) {
            AgentToolCallResult(
                status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                errorType = "EXECUTION_TIMEOUT",
                safeErrorMessage = "Remote safe retry timed out; outcome remains OUTCOME_UNKNOWN.",
                durationMs = elapsedMs(startNs)
            )
        }

        if (result.isSuccess) {
            clearUnresolvedIfOwnedBy(existingOp.operationId)
            recordRemoteOpInLedger(
                caller = request.caller,
                liveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                canonicalArgsHash = existingOp.canonicalArgsHash,
                state = "CONFIRMED_SUCCESS",
                appInstanceGeneration = liveInstanceGen ?: existingOp.appInstanceGeneration
            )
            return SecureToolExecutionOutcome(
                toolResult = sanitizeToolResult(result),
                effectiveTool = liveTool,
                idempotencyKey = existingOp.idempotencyKey,
                pendingWriteRetry = null,
                outcomeUncertain = false,
                executionDurationMs = elapsedMs(startNs)
            )
        } else if (result.isOutcomeUncertain) {
            val updated = existingOp.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
            val summary = updated.toPersistedSummary()
            _unresolvedWrite.value = updated
            _unresolvedWriteSummary.value = summary
            pendingWriteJournal.save(summary)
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
                outcomeUncertain = false,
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

        val liveInstanceGen = capturedInstanceGeneration
            ?: runCatching { toolExecutor.queryAppInstanceGeneration(liveTool.trustRef) }.getOrNull()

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
                dataClassification = liveTool.outputDataClassification,
                cloudEgressApproved = liveTool.outputDataClassification == DataClassification.PUBLIC
            )
            val preparedSaved = runCatching { autoCtx.operationLedger.recordPrepared(candidateRec) }.getOrDefault(false)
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
            verifySources = request.verifySources
        )
        val summary = preRecordedWrite.toPersistedSummary()
        if (!pendingWriteJournal.save(summary)) {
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
                autoCtx.operationLedger.markDispatched(autoCtx.taskId, autoCtx.logicalOperationId)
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
            val savedLedger = recordRemoteOpInLedger(
                caller = request.caller,
                liveTool = liveTool,
                idempotencyKey = serverIdempotencyKey,
                canonicalArgsHash = canonicalArgsHash,
                state = "APPROVED_IN_FLIGHT",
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

        var inFlightOp: PendingWriteRetry? = preRecordedWrite
        request.onStateChanged?.invoke(SecureExecutionPhase.EXECUTING_TOOL, "Executing ${liveTool.aapToolName}...")
        val startNs = System.nanoTime()

        val execResult = try {
            withTimeout(request.timeoutMs.coerceAtLeast(1L)) {
                toolExecutor.executeTool(
                    AgentToolCallRequest(
                        trustRef = liveTool.trustRef,
                        aapToolName = liveTool.aapToolName,
                        arguments = request.arguments,
                        idempotencyKey = serverIdempotencyKey,
                        timeoutMs = request.timeoutMs.coerceAtLeast(1L),
                        expectedAppInstanceGeneration = liveInstanceGen
                    )
                )
            }
        } catch (_: TimeoutCancellationException) {
            AgentToolCallResult(
                status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                errorType = "EXECUTION_TIMEOUT",
                safeErrorMessage = "Tool execution timed out after ${request.timeoutMs}ms; remote write outcome is unknown.",
                durationMs = elapsedMs(startNs)
            )
        } catch (ce: CancellationException) {
            // Post-dispatch cancellation: MUST preserve OUTCOME_UNKNOWN in BOTH PendingWriteJournal and OperationLedger!
            val active = inFlightOp
            if (active != null) {
                val unknownOp = active.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val unknownSummary = unknownOp.toPersistedSummary()
                _unresolvedWrite.value = unknownOp
                _unresolvedWriteSummary.value = unknownSummary
                pendingWriteJournal.save(unknownSummary)
                if (autoCtx != null) {
                    withContext(NonCancellable) {
                        runCatching {
                            autoCtx.operationLedger.markOutcomeUnknown(
                                taskId = autoCtx.taskId,
                                logicalOperationId = autoCtx.logicalOperationId,
                                statusCode = "CANCELLED_IN_FLIGHT"
                            )
                        }
                    }
                }
            }
            throw ce
        }

        inFlightOp = null
        val execDurationMs = elapsedMs(startNs)

        return when {
            execResult.isSuccess -> {
                // Phase 3.9.1 P1-01 CRITICAL ORDERING:
                // Persist CONFIRMED_SUCCESS evidence in autonomous operation ledger BEFORE clearing PendingWriteJournal!
                if (autoCtx != null) {
                    val receipt = LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(execResult.output)
                    val isPublicOutput = liveTool.outputDataClassification == DataClassification.PUBLIC
                    val businessOutcome = BusinessOutcomes.assess(
                        liveTool.trustRef.appId, liveTool.aapToolName, request.arguments, execResult.output
                    )
                    val confirmedSaved = runCatching {
                        autoCtx.operationLedger.markConfirmedSuccess(
                            taskId = autoCtx.taskId,
                            logicalOperationId = autoCtx.logicalOperationId,
                            businessObjectId = receipt.businessObjectId,
                            businessRevision = receipt.businessRevision,
                            statusCode = execResult.status.name,
                            businessOutcome = businessOutcome,
                            dataClassification = liveTool.outputDataClassification,
                            cloudEgressApproved = isPublicOutput
                        )
                    }.getOrDefault(false)
                    if (!confirmedSaved) {
                        // Fail-closed: DO NOT clear PendingWriteJournal because confirmed evidence failed to persist!
                        val unknownOp = preRecordedWrite.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                        val unknownSummary = unknownOp.toPersistedSummary()
                        _unresolvedWrite.value = unknownOp
                        _unresolvedWriteSummary.value = unknownSummary
                        pendingWriteJournal.save(unknownSummary)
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
                    val confirmedRecord = preparedAutoRecord?.copy(
                        state = AutonomousOperationState.CONFIRMED_SUCCESS,
                        businessObjectId = receipt.businessObjectId,
                        businessRevision = receipt.businessRevision,
                        statusCode = execResult.status.name,
                        businessOutcome = businessOutcome,
                        updatedAtEpochMs = System.currentTimeMillis()
                    )
                    if (confirmedRecord != null) {
                        autoCtx.onAfterLedgerConfirmedBeforeJournalClear?.invoke(confirmedRecord)
                    }
                }
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && liveTool.idempotencyRequired) {
                    recordRemoteOpInLedger(
                        caller = request.caller,
                        liveTool = liveTool,
                        idempotencyKey = serverIdempotencyKey,
                        canonicalArgsHash = canonicalArgsHash,
                        state = "CONFIRMED_SUCCESS",
                        appInstanceGeneration = liveInstanceGen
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
                val unknownOp = preRecordedWrite.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val unknownSummary = unknownOp.toPersistedSummary()
                _unresolvedWrite.value = unknownOp
                _unresolvedWriteSummary.value = unknownSummary
                pendingWriteJournal.save(unknownSummary)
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

    private fun recordRemoteOpInLedger(
        caller: TrustedCallerPrincipal,
        liveTool: AgentCallableTool,
        idempotencyKey: String,
        canonicalArgsHash: String,
        state: String,
        appInstanceGeneration: String? = null
    ): Boolean {
        val rec = PersistedRemoteOpRecord(
            callerNamespace = caller.callerNamespace,
            peerDeviceId = caller.deviceId,
            peerCertSha256 = caller.certSha256.orEmpty().lowercase(),
            targetGrantScopeKey = liveTool.trustRef.grantScopeKey,
            aapToolName = liveTool.aapToolName,
            idempotencyKey = idempotencyKey,
            canonicalArgsHash = canonicalArgsHash,
            toolDefinitionHash = computeToolDefinitionHash(liveTool),
            idempotencyRequired = liveTool.idempotencyRequired,
            state = state,
            appInstanceGeneration = appInstanceGeneration
        )
        val saved = remoteOperationLedger.save(rec)
        if (saved && state == "CONFIRMED_SUCCESS") {
            inSessionConfirmedLedgerKeys.add(
                InMemoryRemoteOperationLedger.ledgerKey(
                    caller.callerNamespace,
                    liveTool.trustRef.grantScopeKey,
                    liveTool.aapToolName,
                    idempotencyKey
                )
            )
        }
        return saved
    }

    private suspend fun findLiveAuthorizedTool(
        trustRef: AgentAppTrustRef,
        aapToolName: String
    ): AgentCallableTool? {
        val list = try {
            if (trustRef.isLocalBinderTransport && toolExecutor is LocalBinderToolSource) {
                toolExecutor.listAuthorizedLocalBinderTools()
            } else {
                toolExecutor.listAuthorizedTools()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }
        return list.firstOrNull {
            it.trustRef.grantScopeKey == trustRef.grantScopeKey && it.aapToolName == aapToolName
        }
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
