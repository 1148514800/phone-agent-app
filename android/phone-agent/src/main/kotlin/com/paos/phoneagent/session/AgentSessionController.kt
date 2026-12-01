package com.paos.phoneagent.session

import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.PendingWriteJournal
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.ToolExecutionStatus
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class ChatUiMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val toolRecords: List<ToolExecutionRecord> = emptyList(),
    val isError: Boolean = false,
    val hasUncertainWrite: Boolean = false,
    val timestampIso: String = Instant.now().toString()
)

data class PendingApprovalUi(
    val request: ApprovalRequest,
    val deferred: CompletableDeferred<ApprovalReceipt>
)

data class PendingEgressUi(
    val request: CloudEgressPromptRequest,
    val deferred: CompletableDeferred<CloudEgressPromptDecision>
)

/**
 * Coordinates interactive chat sessions, approval modals, one-time cloud egress prompts,
 * cancellation, cross-provider/revocation session isolation, and safe same-key write retries.
 *
 * Holds ONLY the restricted [AgentToolExecutor] via [AgentRuntime] — never PhoneGateway or PermissionStore.
 */
class AgentSessionController(
    toolExecutor: AgentToolExecutor,
    private val modelConfigStore: ModelConfigStore,
    private val cloudEgressStore: CloudEgressStore,
    private val pendingWriteJournal: PendingWriteJournal = InMemoryPendingWriteJournal()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _messages = MutableStateFlow<List<ChatUiMessage>>(emptyList())
    val messages: StateFlow<List<ChatUiMessage>> = _messages.asStateFlow()

    private val _pendingApproval = MutableStateFlow<PendingApprovalUi?>(null)
    val pendingApproval: StateFlow<PendingApprovalUi?> = _pendingApproval.asStateFlow()

    private val _pendingEgress = MutableStateFlow<PendingEgressUi?>(null)
    val pendingEgress: StateFlow<PendingEgressUi?> = _pendingEgress.asStateFlow()

    private val _pendingWriteRetry = MutableStateFlow<PendingWriteRetry?>(null)
    val pendingWriteRetry: StateFlow<PendingWriteRetry?> = _pendingWriteRetry.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val sessionHistory = mutableListOf<ModelMessage>()
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var boundProviderFingerprint: String? = modelConfigStore.state.value.config?.computeFingerprint()

    @Volatile
    private var lastObservedEgressGrants: Set<String> = cloudEgressStore.grants.value

    @Volatile
    private var activeJob: Job? = null

    private val approvalGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            val deferred = CompletableDeferred<ApprovalReceipt>()
            _pendingApproval.value = PendingApprovalUi(request, deferred)
            return try {
                deferred.await()
            } finally {
                if (_pendingApproval.value?.request?.approvalId == request.approvalId) {
                    _pendingApproval.value = null
                }
            }
        }
    }

    private val egressPrompt = object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
            val deferred = CompletableDeferred<CloudEgressPromptDecision>()
            _pendingEgress.value = PendingEgressUi(request, deferred)
            return try {
                deferred.await()
            } finally {
                if (_pendingEgress.value?.request?.runId == request.runId) {
                    _pendingEgress.value = null
                }
            }
        }
    }

    private val runtime = AgentRuntime(
        toolExecutor = toolExecutor,
        approvalGate = approvalGate,
        cloudEgressStore = cloudEgressStore,
        cloudEgressPrompt = egressPrompt,
        pendingWriteJournal = pendingWriteJournal
    )

    val runStatus: StateFlow<AgentRunStatusSnapshot> = runtime.status
    val restoredPendingWrite: StateFlow<PersistedPendingWriteSummary?> = runtime.unresolvedWriteSummary

    init {
        // Observe ModelConfig changes: switching Provider / Base URL / Model ID immediately isolates session
        scope.launch {
            modelConfigStore.state.collect { state ->
                val nextFp = state.config?.computeFingerprint()
                val prevFp = boundProviderFingerprint
                if (prevFp != null && nextFp != prevFp) {
                    boundProviderFingerprint = nextFp
                    isolateSessionForPolicyChange(
                        notice = "Model provider or configuration changed. Previous conversation context was isolated to prevent cross-provider data leakage."
                    )
                } else if (prevFp == null && nextFp != null) {
                    boundProviderFingerprint = nextFp
                }
            }
        }

        // Observe Cloud Egress revocations: immediately cancel active run & scrub affected model context
        scope.launch {
            cloudEgressStore.grants.collect { currentGrants ->
                val revoked = lastObservedEgressGrants - currentGrants
                lastObservedEgressGrants = currentGrants
                if (revoked.isNotEmpty()) {
                    onCloudEgressRevoked(currentGrants)
                }
            }
        }
    }

    private fun isolateSessionForPolicyChange(notice: String) {
        sessionGeneration.incrementAndGet()
        stopActiveRun()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = listOf(
            ChatUiMessage(
                isUser = false,
                text = notice
            )
        )
        _lastError.value = null
        // Intentionally NEVER clears _pendingWriteRetry or _restoredPendingWrite!
    }

    private fun onCloudEgressRevoked(currentGrants: Set<String>) {
        // Cancel any active run immediately so settings changes cannot race with outgoing model requests
        if (activeJob?.isActive == true) {
            stopActiveRun()
        }
        // Scrub any history turns that depended on revoked grants or one-time egress
        synchronized(sessionHistory) {
            val retained = sessionHistory.filter { msg ->
                !msg.oneTimeEgressScoped && msg.egressProvenance.all { it.storageKey in currentGrants }
            }
            if (retained.size != sessionHistory.size) {
                sessionHistory.clear()
                sessionHistory.addAll(retained)
            }
        }
    }

    fun sendMessage(rawInput: String) {
        val text = rawInput.trim()
        if (text.isEmpty()) return
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            return
        }

        val provider = modelConfigStore.buildProvider()
        if (provider == null) {
            _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
            return
        }

        // Synchronous double-check in case model config changed just before sendMessage (before collector ran)
        if (boundProviderFingerprint != null && boundProviderFingerprint != provider.providerFingerprint) {
            boundProviderFingerprint = provider.providerFingerprint
            sessionGeneration.incrementAndGet()
            synchronized(sessionHistory) { sessionHistory.clear() }
            _messages.value = emptyList()
        } else {
            boundProviderFingerprint = provider.providerFingerprint
        }

        // Synchronous double-check on revoked cloud egress grants before snapshotting prior history
        val liveGrants = cloudEgressStore.grants.value
        val priorSnapshot = synchronized(sessionHistory) {
            val valid = sessionHistory.filter { msg ->
                (msg.providerFingerprint == null || msg.providerFingerprint == provider.providerFingerprint) &&
                    !msg.oneTimeEgressScoped &&
                    msg.egressProvenance.all { it.storageKey in liveGrants }
            }
            if (valid.size != sessionHistory.size) {
                sessionHistory.clear()
                sessionHistory.addAll(valid)
            }
            valid.toList()
        }

        _lastError.value = null
        // IMPORTANT: Do NOT clear _pendingWriteRetry or _restoredPendingWrite on normal sendMessage!
        val myGen = sessionGeneration.get()
        _messages.value = _messages.value + ChatUiMessage(isUser = true, text = text)

        activeJob = scope.launch {
            val result = runtime.executeRun(
                userMessage = text,
                priorMessages = priorSnapshot,
                modelProvider = provider
            )

            // Always preserve unresolved write state even if user started a new chat while write was in flight!
            if (result.pendingWriteRetry != null) {
                _pendingWriteRetry.value = result.pendingWriteRetry
            }

            // Guard against late responses from old/superseded runs polluting a new chat session
            if (sessionGeneration.get() != myGen) {
                return@launch
            }

            when (result.finalState) {
                RunState.COMPLETED -> {
                    val reply = result.assistantMessage.orEmpty()
                    synchronized(sessionHistory) {
                        if (sessionGeneration.get() == myGen) {
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.USER,
                                    content = text,
                                    providerFingerprint = provider.providerFingerprint,
                                    egressProvenance = result.egressProvenanceUsed,
                                    oneTimeEgressScoped = result.usedOneTimeEgress
                                )
                            )
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.ASSISTANT,
                                    content = reply,
                                    providerFingerprint = provider.providerFingerprint,
                                    egressProvenance = result.egressProvenanceUsed,
                                    oneTimeEgressScoped = result.usedOneTimeEgress
                                )
                            )
                        }
                    }
                    if (sessionGeneration.get() == myGen) {
                        _messages.value = _messages.value + ChatUiMessage(
                            isUser = false,
                            text = reply,
                            toolRecords = result.toolRecords,
                            hasUncertainWrite = result.hasUncertainWrite
                        )
                    }
                }
                RunState.CANCELLED -> {
                    val msg = result.errorMessage ?: "Task stopped by user."
                    if (sessionGeneration.get() == myGen) {
                        _messages.value = _messages.value + ChatUiMessage(
                            isUser = false,
                            text = msg,
                            toolRecords = result.toolRecords,
                            isError = true,
                            hasUncertainWrite = result.hasUncertainWrite
                        )
                    }
                }
                else -> {
                    val msg = result.errorMessage ?: "Agent run failed."
                    if (sessionGeneration.get() == myGen) {
                        _lastError.value = msg
                        _messages.value = _messages.value + ChatUiMessage(
                            isUser = false,
                            text = msg,
                            toolRecords = result.toolRecords,
                            isError = true,
                            hasUncertainWrite = result.hasUncertainWrite
                        )
                    }
                }
            }
        }
    }

    fun stopActiveRun() {
        _pendingApproval.value?.let { pending ->
            pending.deferred.complete(pending.request.reject())
            _pendingApproval.value = null
        }
        _pendingEgress.value?.let { pending ->
            pending.deferred.complete(CloudEgressPromptDecision.DENY)
            _pendingEgress.value = null
        }
        activeJob?.cancel()
    }

    fun resolveApproval(approved: Boolean) {
        val pending = _pendingApproval.value ?: return
        _pendingApproval.value = null
        val receipt = if (approved) pending.request.approve() else pending.request.reject()
        pending.deferred.complete(receipt)
    }

    fun resolveCloudEgress(allowOnce: Boolean) {
        val pending = _pendingEgress.value ?: return
        _pendingEgress.value = null
        pending.deferred.complete(
            if (allowOnce) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
        )
    }

    fun retryPendingWriteWithSameKey() {
        val retry = _pendingWriteRetry.value ?: return
        if (activeJob?.isActive == true) return
        val myGen = sessionGeneration.get()
        activeJob = scope.launch {
            val res = runtime.retryTimedOutWriteWithSameKey(retry)
            if (res.isSuccess) {
                _pendingWriteRetry.value = null
                val label = if (res.status == ToolExecutionStatus.REPLAYED) {
                    "Safe retry confirmed original write succeeded (replayed with same idempotencyKey; zero duplicate created)."
                } else {
                    "Safe retry succeeded with original idempotencyKey."
                }
                if (sessionGeneration.get() == myGen) {
                    _messages.value = _messages.value + ChatUiMessage(
                        isUser = false,
                        text = label,
                        toolRecords = listOf(
                            ToolExecutionRecord(
                                toolCallId = "safe-retry-${retry.operationId}",
                                appId = retry.trustRef.appId,
                                appName = retry.trustRef.appName,
                                aapToolName = retry.aapToolName,
                                modelAlias = retry.aapToolName,
                                sideEffect = SideEffect.WRITE,
                                argumentKeys = retry.argumentKeys,
                                status = res.status.name,
                                idempotencyKey = retry.idempotencyKey,
                                durationMs = res.durationMs
                            )
                        )
                    )
                }
            } else {
                if (sessionGeneration.get() == myGen) {
                    _lastError.value = res.safeErrorMessage ?: "Safe retry failed (${res.status})."
                }
            }
        }
    }

    /**
     * Explicit user confirmation to clear an unresolved write after manually verifying the target app.
     * Mutually exclusive with active runs/retries via [AgentRuntime.dismissUnresolvedWrite].
     */
    fun dismissPendingWrite(): Boolean {
        if (activeJob?.isActive == true) {
            _lastError.value = "Cannot dismiss unresolved write while a task is running."
            return false
        }
        val cleared = runtime.dismissUnresolvedWrite()
        if (cleared) {
            _pendingWriteRetry.value = null
        }
        return cleared
    }

    fun startNewChat() {
        sessionGeneration.incrementAndGet()
        stopActiveRun()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = emptyList()
        _lastError.value = null
        // IMPORTANT: Starting a new chat NEVER silently drops unresolved write state!
    }
}
