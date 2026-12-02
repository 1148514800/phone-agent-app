package com.paos.phoneagent.session

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolExecutor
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
import com.paos.agent.core.SecureToolExecutionOutcome
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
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
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class SessionNoticeCode {
    PROVIDER_CHANGED,
    TASK_ALREADY_RUNNING,
    MODEL_NOT_CONFIGURED,
    TASK_STOPPED,
    RUN_FAILED,
    SAFE_RETRY_REPLAYED,
    SAFE_RETRY_SUCCEEDED,
    SAFE_RETRY_FAILED,
    CANNOT_DISMISS_WHILE_RUNNING
}

data class SessionErrorNotice(
    val code: SessionNoticeCode,
    val detail: String? = null
)

data class ChatUiMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val toolRecords: List<ToolExecutionRecord> = emptyList(),
    val isError: Boolean = false,
    val hasUncertainWrite: Boolean = false,
    val timestampIso: String = Instant.now().toString(),
    val noticeCode: SessionNoticeCode? = null,
    val noticeDetail: String? = null
)

data class PendingEgressUi(
    val request: CloudEgressPromptRequest,
    val deferred: CompletableDeferred<CloudEgressPromptDecision>
)

/**
 * Coordinates interactive chat sessions, shared approval modals, one-time cloud egress prompts,
 * manual debug invocations through unified [SecureToolExecutor], cancellation, cross-provider/revocation
 * session isolation, and safe same-key write retries.
 */
class AgentSessionController(
    val secureToolExecutor: SecureToolExecutor,
    private val interactionCoordinator: SharedUiInteractionCoordinator,
    private val modelConfigStore: ModelConfigStore,
    private val cloudEgressStore: CloudEgressStore
) {
    /**
     * Backward-compatible constructor for existing instrumentation tests.
     */
    constructor(
        toolExecutor: AgentToolExecutor,
        modelConfigStore: ModelConfigStore,
        cloudEgressStore: CloudEgressStore,
        pendingWriteJournal: PendingWriteJournal = InMemoryPendingWriteJournal()
    ) : this(
        secureToolExecutor = createCompatExecutor(toolExecutor, pendingWriteJournal),
        interactionCoordinator = compatCoordinatorHolder.get()!!,
        modelConfigStore = modelConfigStore,
        cloudEgressStore = cloudEgressStore
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _messages = MutableStateFlow<List<ChatUiMessage>>(emptyList())
    val messages: StateFlow<List<ChatUiMessage>> = _messages.asStateFlow()

    val pendingApproval: StateFlow<PendingApprovalUi?> = interactionCoordinator.pendingApproval
    val pendingCrossDeviceEgress: StateFlow<PendingCrossDeviceEgressUi?> = interactionCoordinator.pendingCrossDeviceEgress

    private val _pendingEgress = MutableStateFlow<PendingEgressUi?>(null)
    val pendingEgress: StateFlow<PendingEgressUi?> = _pendingEgress.asStateFlow()

    val pendingWriteRetry: StateFlow<PendingWriteRetry?> = secureToolExecutor.unresolvedWrite

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastErrorNotice = MutableStateFlow<SessionErrorNotice?>(null)
    val lastErrorNotice: StateFlow<SessionErrorNotice?> = _lastErrorNotice.asStateFlow()

    private val sessionHistory = mutableListOf<ModelMessage>()
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var boundProviderFingerprint: String? = modelConfigStore.state.value.config?.computeFingerprint()

    @Volatile
    private var lastObservedEgressGrants: Set<String> = cloudEgressStore.grants.value

    @Volatile
    private var activeJob: Job? = null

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
        secureExecutor = secureToolExecutor,
        cloudEgressStore = cloudEgressStore,
        cloudEgressPrompt = egressPrompt
    )

    val runStatus: StateFlow<AgentRunStatusSnapshot> = runtime.status
    val restoredPendingWrite: StateFlow<PersistedPendingWriteSummary?> = runtime.unresolvedWriteSummary

    init {
        scope.launch {
            modelConfigStore.state.collect { state ->
                val nextFp = state.config?.computeFingerprint()
                val prevFp = boundProviderFingerprint
                if (prevFp != null && nextFp != prevFp) {
                    boundProviderFingerprint = nextFp
                    isolateSessionForPolicyChange(
                        noticeCode = SessionNoticeCode.PROVIDER_CHANGED,
                        notice = "Model provider or configuration changed. Previous conversation context was isolated to prevent cross-provider data leakage."
                    )
                } else if (prevFp == null && nextFp != null) {
                    boundProviderFingerprint = nextFp
                }
            }
        }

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

    /**
     * Executes a manual debug console tool call strictly through unified [SecureToolExecutor]
     * (never bypassing unresolved-write locks, schema validation, or user write approval!).
     */
    suspend fun executeManualDebugTool(
        trustRef: AgentAppTrustRef,
        toolName: String,
        arguments: JsonObject,
        clientOperationId: String?
    ): SecureToolExecutionOutcome {
        return secureToolExecutor.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.manualDebug(),
                runId = "dbg-${UUID.randomUUID().toString().take(10)}",
                trustRef = trustRef,
                aapToolName = toolName,
                arguments = arguments,
                clientOperationId = clientOperationId
            )
        )
    }

    private fun isolateSessionForPolicyChange(noticeCode: SessionNoticeCode, notice: String) {
        sessionGeneration.incrementAndGet()
        stopActiveRun()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = listOf(
            ChatUiMessage(
                isUser = false,
                text = notice,
                noticeCode = noticeCode
            )
        )
        _lastError.value = null
        _lastErrorNotice.value = null
    }

    private fun onCloudEgressRevoked(currentGrants: Set<String>) {
        if (activeJob?.isActive == true) {
            stopActiveRun()
        }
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
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }

        val provider = modelConfigStore.buildProvider()
        if (provider == null) {
            _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MODEL_NOT_CONFIGURED)
            return
        }

        if (boundProviderFingerprint != null && boundProviderFingerprint != provider.providerFingerprint) {
            boundProviderFingerprint = provider.providerFingerprint
            sessionGeneration.incrementAndGet()
            synchronized(sessionHistory) { sessionHistory.clear() }
            _messages.value = emptyList()
        } else {
            boundProviderFingerprint = provider.providerFingerprint
        }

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
        _lastErrorNotice.value = null
        val myGen = sessionGeneration.get()
        _messages.value = _messages.value + ChatUiMessage(isUser = true, text = text)

        activeJob = scope.launch {
            val result = runtime.executeRun(
                userMessage = text,
                priorMessages = priorSnapshot,
                modelProvider = provider
            )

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
                            hasUncertainWrite = result.hasUncertainWrite,
                            noticeCode = if (result.errorMessage == null) SessionNoticeCode.TASK_STOPPED else null
                        )
                    }
                }
                else -> {
                    val msg = result.errorMessage ?: "Agent run failed."
                    if (sessionGeneration.get() == myGen) {
                        _lastError.value = msg
                        _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.RUN_FAILED, result.errorMessage)
                        _messages.value = _messages.value + ChatUiMessage(
                            isUser = false,
                            text = msg,
                            toolRecords = result.toolRecords,
                            isError = true,
                            hasUncertainWrite = result.hasUncertainWrite,
                            noticeCode = SessionNoticeCode.RUN_FAILED,
                            noticeDetail = result.errorMessage
                        )
                    }
                }
            }
        }
    }

    fun stopActiveRun() {
        val currentRunId = runtime.status.value.runId
        if (currentRunId != null) {
            interactionCoordinator.rejectActiveApprovalForRun(currentRunId)
        }
        _pendingEgress.value?.let { pending ->
            pending.deferred.complete(CloudEgressPromptDecision.DENY)
            _pendingEgress.value = null
        }
        activeJob?.cancel()
    }

    fun resolveApproval(approved: Boolean) = interactionCoordinator.resolveApproval(approved)

    fun resolveCrossDeviceEgress(allowOnce: Boolean) = interactionCoordinator.resolveCrossDeviceEgress(allowOnce)

    fun resolveCloudEgress(allowOnce: Boolean) {
        val pending = _pendingEgress.value ?: return
        _pendingEgress.value = null
        pending.deferred.complete(
            if (allowOnce) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
        )
    }

    fun retryPendingWriteWithSameKey() {
        val retry = pendingWriteRetry.value ?: return
        if (activeJob?.isActive == true) return
        val myGen = sessionGeneration.get()
        activeJob = scope.launch {
            val res = runtime.retryTimedOutWriteWithSameKey(retry)
            if (res.isSuccess) {
                val isReplayed = res.status == ToolExecutionStatus.REPLAYED
                val label = if (isReplayed) {
                    "Safe retry confirmed original write succeeded (replayed with same idempotencyKey; zero duplicate created)."
                } else {
                    "Safe retry succeeded with original idempotencyKey."
                }
                if (sessionGeneration.get() == myGen) {
                    _messages.value = _messages.value + ChatUiMessage(
                        isUser = false,
                        text = label,
                        noticeCode = if (isReplayed) SessionNoticeCode.SAFE_RETRY_REPLAYED else SessionNoticeCode.SAFE_RETRY_SUCCEEDED,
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
                                durationMs = res.durationMs,
                                deviceId = retry.trustRef.deviceId,
                                deviceName = retry.trustRef.deviceName
                            )
                        )
                    )
                }
            } else {
                if (sessionGeneration.get() == myGen) {
                    val detail = res.safeErrorMessage ?: res.status.name
                    _lastError.value = res.safeErrorMessage ?: "Safe retry failed (${res.status})."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.SAFE_RETRY_FAILED, detail)
                }
            }
        }
    }

    fun dismissPendingWrite(): Boolean {
        if (activeJob?.isActive == true) {
            _lastError.value = "Cannot dismiss unresolved write while a task is running."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CANNOT_DISMISS_WHILE_RUNNING)
            return false
        }
        return runtime.dismissUnresolvedWrite()
    }

    fun startNewChat() {
        sessionGeneration.incrementAndGet()
        stopActiveRun()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = emptyList()
        _lastError.value = null
        _lastErrorNotice.value = null
    }

    companion object {
        private val compatCoordinatorHolder = ThreadLocal<SharedUiInteractionCoordinator>()

        private fun createCompatExecutor(
            toolExecutor: AgentToolExecutor,
            journal: PendingWriteJournal
        ): SecureToolExecutor {
            val coord = SharedUiInteractionCoordinator()
            compatCoordinatorHolder.set(coord)
            return SecureToolExecutor(
                toolExecutor = toolExecutor,
                approvalGate = coord,
                pendingWriteJournal = journal
            )
        }
    }
}
