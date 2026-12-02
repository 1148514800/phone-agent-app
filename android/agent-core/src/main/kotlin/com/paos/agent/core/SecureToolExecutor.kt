package com.paos.agent.core

import com.paos.protocol.AapConstants
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

enum class CallSourceKind {
    LOCAL_AGENT,
    MANUAL_DEBUG,
    REMOTE_DEVICE,
    SAFE_RETRY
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
            CallSourceKind.REMOTE_DEVICE -> "remote:dev=$deviceId:fp=${certSha256.orEmpty().take(16)}"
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
            TrustedCallerPrincipal(CallSourceKind.REMOTE_DEVICE, deviceId, deviceName, certSha256)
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
    val onStateChanged: ((SecureExecutionPhase, String) -> Unit)? = null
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

/**
 * Unified, transport-agnostic Secure Tool Execution Layer (PAOS Phase 3 Section 4.1).
 *
 * ALL production tool invocations MUST route through this executor:
 * - Phone Agent local LLM calls ([CallSourceKind.LOCAL_AGENT])
 * - Manual Debug Console calls ([CallSourceKind.MANUAL_DEBUG])
 * - Paired remote device HTTPS calls ([CallSourceKind.REMOTE_DEVICE])
 * - User-initiated Safe Retries ([CallSourceKind.SAFE_RETRY])
 *
 * Enforces uniformly across every caller:
 * - Verified caller identity & target trusted app/tool identity
 * - Live authorization & live tool definition consistency (before AND after approval)
 * - Strict JSON Schema input validation
 * - Side-effect policy (DESTRUCTIVE blocked by default)
 * - Cryptographically bound user approval with explicit timeout & cancellation
 * - Server-controlled per-caller / per-device idempotency namespaces
 * - Unified write serialization (`writeMutex`) and durable [PendingWriteJournal]
 * - Operation-ID-owned journal clearing (old operations can NEVER clear another operation's journal)
 * - Exact identity/hash verification for Safe Retry (expired/dismissed/mismatched retries rejected)
 */
class SecureToolExecutor(
    private val toolExecutor: AgentToolExecutor,
    private val approvalGate: ApprovalGate,
    private val pendingWriteJournal: PendingWriteJournal = InMemoryPendingWriteJournal(),
    private val defaultToolTimeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
) {
    private val writeMutex = Mutex()

    private val _unresolvedWrite = MutableStateFlow<PendingWriteRetry?>(null)
    val unresolvedWrite: StateFlow<PendingWriteRetry?> = _unresolvedWrite.asStateFlow()

    private val _unresolvedWriteSummary = MutableStateFlow<PersistedPendingWriteSummary?>(pendingWriteJournal.load())
    val unresolvedWriteSummary: StateFlow<PersistedPendingWriteSummary?> = _unresolvedWriteSummary.asStateFlow()

    /**
     * Bounded in-memory ledger of remote idempotent writes confirmed in this session.
     * Key = "$callerNamespace|$grantScopeKey|$aapToolName|$idempotencyKey", Value = canonicalArgsHash.
     * Enables safe same-key replay after a mid-response network drop while rejecting mismatched args with IDEMPOTENCY_CONFLICT.
     */
    private val confirmedRemoteOps = LinkedHashMap<String, String>(32, 0.75f, true)

    suspend fun listAuthorizedTools(): List<AgentCallableTool> = toolExecutor.listAuthorizedTools()

    fun hasUnresolvedWrite(): Boolean =
        _unresolvedWrite.value != null || _unresolvedWriteSummary.value != null || pendingWriteJournal.load() != null

    /**
     * Explicit user dismissal of an unresolved write after manually verifying the target app.
     * Mutually exclusive with all writes and safe retries via [writeMutex].
     */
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
            // READ_ONLY tool: execute directly with timeout & safe error sanitization
            return executeReadOnlyTool(request, liveToolInitial)
        }

        // 5. WRITE tool: serialize ALL writes across Phone Agent, Manual Debug, Remote Devices, and Safe Retry
        return writeMutex.withLock {
            executeWriteLocked(request, liveToolInitial)
        }
    }

    /**
     * Explicit user-initiated safe retry for an OUTCOME_UNKNOWN write operation.
     * Enforces Section 4.4: validates exact identity match against current unresolved write & journal
     * so dismissed, expired, or mismatched retry requests can NEVER execute.
     */
    suspend fun retryUnresolvedWrite(retry: PendingWriteRetry): AgentToolCallResult {
        return writeMutex.withLock {
            val activeInMemory = _unresolvedWrite.value
            val activeJournal = pendingWriteJournal.load()

            // Strictly verify the unresolved operation is still active in the authoritative Journal
            // (and matches in-memory state when held by this executor) so dismissed/expired/mismatched retries NEVER execute!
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
            val inMemoryMatches = activeInMemory == null || (
                activeInMemory.operationId == retry.operationId &&
                    activeInMemory.idempotencyKey == retry.idempotencyKey &&
                    activeInMemory.trustRef.grantScopeKey == retry.trustRef.grantScopeKey &&
                    activeInMemory.aapToolName == retry.aapToolName &&
                    activeInMemory.canonicalArgsHash == retry.canonicalArgsHash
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

            // Re-verify live authorized tool identity, permissions, tool definition, and schema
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

            val result = try {
                withTimeout(defaultToolTimeoutMs) {
                    toolExecutor.executeTool(
                        AgentToolCallRequest(
                            trustRef = liveTool.trustRef,
                            aapToolName = liveTool.aapToolName,
                            arguments = retry.arguments,
                            idempotencyKey = retry.idempotencyKey,
                            timeoutMs = defaultToolTimeoutMs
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

        val canonicalArgsHash = CanonicalJson.sha256Hex(request.arguments)
        val serverIdempotencyKey = buildNamespacedIdempotencyKey(request, canonicalArgsHash)

        // Check BOTH in-memory unresolved write AND durable journal!
        val existingInMemory = _unresolvedWrite.value
        val existingSummary = existingInMemory?.toPersistedSummary()
            ?: _unresolvedWriteSummary.value
            ?: pendingWriteJournal.load()

        if (existingSummary != null) {
            _unresolvedWriteSummary.value = existingSummary

            // Special Case (Phase 3 Section 14): If an authenticated REMOTE_DEVICE retries the EXACT SAME
            // logical operation (same verified device namespace + app + tool + idempotencyKey) whose outcome
            // is currently OUTCOME_UNKNOWN, verify args hash strictly and safely replay with the SAME key!
            if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE &&
                !request.clientOperationId.isNullOrBlank() &&
                existingInMemory != null &&
                existingInMemory.callerNamespace == request.caller.callerNamespace &&
                existingInMemory.trustRef.grantScopeKey == liveToolBeforeApproval.trustRef.grantScopeKey &&
                existingInMemory.aapToolName == liveToolBeforeApproval.aapToolName &&
                existingInMemory.idempotencyKey == serverIdempotencyKey
            ) {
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

        // Check confirmed remote operation replay ledger (handles response-lost retry after Phone already committed!)
        val ledgerKey = buildReplayLedgerKey(
            request.caller.callerNamespace,
            liveToolBeforeApproval.trustRef.grantScopeKey,
            liveToolBeforeApproval.aapToolName,
            serverIdempotencyKey
        )
        val priorConfirmedHash = if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && !request.clientOperationId.isNullOrBlank()) {
            confirmedRemoteOps[ledgerKey]
        } else {
            null
        }
        if (priorConfirmedHash != null) {
            if (priorConfirmedHash != canonicalArgsHash) {
                return blockedOutcome(
                    blockedStatus = "IDEMPOTENCY_CONFLICT",
                    status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT,
                    errorType = "IDEMPOTENCY_CONFLICT",
                    message = "Operation ID '${request.clientOperationId}' was already committed with different arguments.",
                    effectiveTool = liveToolBeforeApproval,
                    idempotencyKey = serverIdempotencyKey
                )
            }
            if (!liveToolBeforeApproval.idempotencyRequired) {
                return blockedOutcome(
                    blockedStatus = "MANUAL_VERIFICATION_REQUIRED",
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    message = "Tool '${liveToolBeforeApproval.aapToolName}' does not support persistent idempotency replay; verify manually.",
                    effectiveTool = liveToolBeforeApproval,
                    idempotencyKey = serverIdempotencyKey
                )
            }
            // Safe same-key replay of already-approved & committed remote write after network drop:
            // Re-verify live tool & dispatch with exact serverIdempotencyKey so target app returns REPLAYED.
            return dispatchPreApprovedWriteLocked(
                request = request,
                liveTool = liveToolBeforeApproval,
                canonicalArgsHash = canonicalArgsHash,
                serverIdempotencyKey = serverIdempotencyKey,
                approvalDurationMs = 0L
            )
        }

        // Request cryptographically bound User Approval with explicit timeout & cancellation support!
        request.onStateChanged?.invoke(
            SecureExecutionPhase.WAITING_APPROVAL,
            "Waiting for user approval: ${liveToolBeforeApproval.aapToolName}"
        )
        val approvalStartNs = System.nanoTime()
        val approvalReq = ApprovalRequest(
            runId = request.runId,
            trustRef = liveToolBeforeApproval.trustRef,
            aapToolName = liveToolBeforeApproval.aapToolName,
            modelAlias = request.modelAlias,
            sideEffect = liveToolBeforeApproval.sideEffect,
            arguments = request.arguments,
            canonicalArgsHash = canonicalArgsHash,
            impactSummary = "${request.caller.displaySummary} requests ${liveToolBeforeApproval.sideEffect.name.lowercase()} operation '${liveToolBeforeApproval.aapToolName}' in ${liveToolBeforeApproval.trustRef.displayOrigin(liveToolBeforeApproval.aapToolName)}.",
            callerSummary = request.caller.displaySummary,
            callerNamespace = request.caller.callerNamespace
        )
        val receipt = try {
            withTimeout(request.approvalTimeoutMs.coerceAtLeast(1L)) {
                approvalGate.requestApproval(approvalReq)
            }
        } catch (_: TimeoutCancellationException) {
            // Approval expired BEFORE dispatch -> NEVER execute late!
            return blockedOutcome(
                blockedStatus = "APPROVAL_EXPIRED",
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "USER_APPROVAL_EXPIRED",
                message = "User approval for '${liveToolBeforeApproval.aapToolName}' timed out before execution; write was NOT dispatched.",
                effectiveTool = liveToolBeforeApproval,
                approvalDurationMs = elapsedMs(approvalStartNs)
            )
        }
        val approvalDurationMs = elapsedMs(approvalStartNs)
        currentCoroutineContext().ensureActive()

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

        // Re-verify live tool authorization AND live tool definition AFTER approval (Section 4.4)!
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

        return dispatchPreApprovedWriteLocked(
            request = request,
            liveTool = liveToolAfterApproval,
            canonicalArgsHash = canonicalArgsHash,
            serverIdempotencyKey = serverIdempotencyKey,
            approvalDurationMs = approvalDurationMs
        )
    }

    private suspend fun executeRemoteIdempotentRetryLocked(
        request: SecureToolExecutionRequest,
        liveTool: AgentCallableTool,
        existingOp: PendingWriteRetry
    ): SecureToolExecutionOutcome {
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
                        timeoutMs = request.timeoutMs.coerceAtLeast(1L)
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
            recordConfirmedRemoteOp(
                request.caller.callerNamespace,
                liveTool.trustRef.grantScopeKey,
                liveTool.aapToolName,
                existingOp.idempotencyKey,
                existingOp.canonicalArgsHash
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
        approvalDurationMs: Long
    ): SecureToolExecutionOutcome {
        currentCoroutineContext().ensureActive()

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
            callerNamespace = request.caller.callerNamespace
        )
        val summary = preRecordedWrite.toPersistedSummary()
        if (!pendingWriteJournal.save(summary)) {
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
        _unresolvedWriteSummary.value = summary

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
                        timeoutMs = request.timeoutMs.coerceAtLeast(1L)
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
            // CRITICAL: Write had ALREADY been dispatched across IPC/network!
            // Preserve OUTCOME_UNKNOWN in both memory and durable journal before propagating cancellation.
            val active = inFlightOp
            if (active != null) {
                val unknownOp = active.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val unknownSummary = unknownOp.toPersistedSummary()
                _unresolvedWrite.value = unknownOp
                _unresolvedWriteSummary.value = unknownSummary
                pendingWriteJournal.save(unknownSummary)
            }
            throw ce
        }

        // Normal return: clear inFlightOp and transition write state explicitly
        inFlightOp = null
        val execDurationMs = elapsedMs(startNs)

        return when {
            execResult.isSuccess -> {
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
                if (request.caller.sourceKind == CallSourceKind.REMOTE_DEVICE && liveTool.idempotencyRequired) {
                    recordConfirmedRemoteOp(
                        request.caller.callerNamespace,
                        liveTool.trustRef.grantScopeKey,
                        liveTool.aapToolName,
                        serverIdempotencyKey,
                        canonicalArgsHash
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
                // Definitive pre-commit failure -> clear ONLY if journal is owned by this operationId!
                clearUnresolvedIfOwnedBy(preRecordedWrite.operationId)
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

    private suspend fun findLiveAuthorizedTool(
        trustRef: AgentAppTrustRef,
        aapToolName: String
    ): AgentCallableTool? {
        return toolExecutor.listAuthorizedTools().firstOrNull {
            it.trustRef.grantScopeKey == trustRef.grantScopeKey && it.aapToolName == aapToolName
        }
    }

    private fun toolDefinitionMatches(expected: AgentCallableTool, live: AgentCallableTool): Boolean =
        live.sideEffect == expected.sideEffect &&
            live.inputSchema == expected.inputSchema &&
            live.outputSchema == expected.outputSchema &&
            live.outputDataClassification == expected.outputDataClassification &&
            live.idempotencyRequired == expected.idempotencyRequired

    /**
     * Strictly guarantees an old or unrelated operation can NEVER clear another operation's Journal (Section 4.4).
     */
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

    private fun recordConfirmedRemoteOp(
        callerNamespace: String,
        grantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String,
        canonicalArgsHash: String
    ) {
        val key = buildReplayLedgerKey(callerNamespace, grantScopeKey, aapToolName, idempotencyKey)
        confirmedRemoteOps[key] = canonicalArgsHash
        if (confirmedRemoteOps.size > MAX_CONFIRMED_REMOTE_OPS) {
            val eldest = confirmedRemoteOps.keys.firstOrNull()
            if (eldest != null) confirmedRemoteOps.remove(eldest)
        }
    }

    private fun buildReplayLedgerKey(
        callerNamespace: String,
        grantScopeKey: String,
        aapToolName: String,
        idempotencyKey: String
    ): String = "$callerNamespace|$grantScopeKey|$aapToolName|$idempotencyKey"

    /**
     * Derives server-controlled, caller-namespaced idempotency keys (Section 14):
     * - Remote devices are strictly namespaced by authenticated `deviceId` (SHA-256 prefix) + client logical `operationId`.
     *   Two different remote devices using the same `operationId` ALWAYS receive disjoint keys!
     * - Manual debug calls are namespaced under `dbg-` so they cannot collide with Agent or remote keys.
     * - Local agent calls are namespaced under `paos-` bound to `runId`, call sequence, and `canonicalArgsHash`.
     */
    internal fun buildNamespacedIdempotencyKey(
        request: SecureToolExecutionRequest,
        canonicalArgsHash: String
    ): String {
        val sanitize = { s: String -> s.replace(Regex("[^A-Za-z0-9._:-]"), "").take(28) }
        return when (request.caller.sourceKind) {
            CallSourceKind.REMOTE_DEVICE -> {
                val devHash = sha256Prefix(request.caller.deviceId, 12)
                val opPart = request.clientOperationId?.takeIf { it.isNotBlank() }
                    ?.let { sanitize(it) }
                    ?: "auto-${UUID.randomUUID().toString().take(12)}"
                "dev-${devHash}-op-${opPart}".take(64)
            }
            CallSourceKind.MANUAL_DEBUG -> {
                val opPart = request.clientOperationId?.takeIf { it.isNotBlank() }
                    ?.let { sanitize(it) }
                    ?: "op-${UUID.randomUUID().toString().take(12)}"
                "dbg-${opPart}".take(64)
            }
            CallSourceKind.LOCAL_AGENT, CallSourceKind.SAFE_RETRY -> {
                val safeRun = sanitize(request.runId).take(16)
                "paos-${safeRun}-c${request.callSequence}-${canonicalArgsHash.take(12)}".take(64)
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

    private fun sha256Prefix(input: String, hexChars: Int): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(hexChars)
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

    companion object {
        private const val MAX_CONFIRMED_REMOTE_OPS = 128
    }
}
