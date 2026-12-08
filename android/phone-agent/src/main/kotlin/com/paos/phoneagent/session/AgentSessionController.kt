package com.paos.phoneagent.session

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentRunEvent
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
import com.paos.phoneagent.proactive.CoordinatedActiveRun
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.proactive.RunCoordinator
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.storage.ConversationSummary
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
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
    CANNOT_DISMISS_WHILE_RUNNING,
    HISTORY_REDACTED_ON_REVOCATION,
    HISTORY_STORAGE_ERROR,
    BACKGROUND_TASK_RUNNING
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
    val noticeDetail: String? = null,
    val isStreaming: Boolean = false,
    val isCancelled: Boolean = false,
    val isInterrupted: Boolean = false
)

data class LiveToolStepUi(
    val toolCallId: String,
    val appId: String,
    val appName: String,
    val aapToolName: String,
    val sideEffect: SideEffect,
    val status: String, // PREPARED, WAITING_APPROVAL, EXECUTING, WAITING_EGRESS, SUCCESS, BUSINESS_REJECTED, ...
    val durationMs: Long = 0L,
    val outcomeUncertain: Boolean = false,
    val cloudEgressBlocked: Boolean = false,
    val reasonCode: String? = null
)

data class PendingEgressUi(
    val request: CloudEgressPromptRequest,
    val deferred: CompletableDeferred<CloudEgressPromptDecision>
)

/**
 * Coordinates interactive chat sessions, real-time streaming replies, live execution events,
 * encrypted local history persistence, shared approval modals, one-time cloud egress prompts,
 * manual debug invocations through unified [SecureToolExecutor], cancellation, cross-provider/revocation
 * session isolation, and safe same-key write retries.
 */
class AgentSessionController(
    val secureToolExecutor: SecureToolExecutor,
    private val interactionCoordinator: SharedUiInteractionCoordinator,
    private val modelConfigStore: ModelConfigStore,
    private val cloudEgressStore: CloudEgressStore,
    private val sessionRepository: SessionRepository? = null,
    val runCoordinator: RunCoordinator = RunCoordinator(),
    sharedRuntime: AgentRuntime? = null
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
        cloudEgressStore = cloudEgressStore,
        sessionRepository = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _messages = MutableStateFlow<List<ChatUiMessage>>(emptyList())
    val messages: StateFlow<List<ChatUiMessage>> = _messages.asStateFlow()

    private val _conversations = MutableStateFlow<List<ConversationSummary>>(emptyList())
    val conversations: StateFlow<List<ConversationSummary>> = _conversations.asStateFlow()

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

    private val _activeConversationTitle = MutableStateFlow<String?>(null)
    val activeConversationTitle: StateFlow<String?> = _activeConversationTitle.asStateFlow()

    private val _viewingReadOnlyHistory = MutableStateFlow(false)
    val viewingReadOnlyHistory: StateFlow<Boolean> = _viewingReadOnlyHistory.asStateFlow()

    private val _liveToolSteps = MutableStateFlow<List<LiveToolStepUi>>(emptyList())
    val liveToolSteps: StateFlow<List<LiveToolStepUi>> = _liveToolSteps.asStateFlow()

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

    @Volatile
    private var activeStreamMessageId: String? = null

    @Volatile
    private var activeStreamConversationId: String? = null

    private val revocationEpoch = AtomicLong(0L)

    @Volatile
    private var activeRunGeneration: Long = -1L

    @Volatile
    private var activeEventRunId: String? = null

    private val streamBufferLock = Any()
    private val streamTextBuffer = StringBuilder()

    @Volatile
    private var streamFlushJob: Job? = null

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

    private val runtime = sharedRuntime ?: AgentRuntime(
        secureExecutor = secureToolExecutor,
        cloudEgressStore = cloudEgressStore,
        cloudEgressPrompt = egressPrompt
    )

    val sharedAgentRuntime: AgentRuntime get() = runtime
    val runStatus: StateFlow<AgentRunStatusSnapshot> = runtime.status
    val runEvents: SharedFlow<AgentRunEvent> = runtime.events
    val restoredPendingWrite: StateFlow<PersistedPendingWriteSummary?> = runtime.unresolvedWriteSummary
    val activeCoordinatedRun: StateFlow<CoordinatedActiveRun?> = runCoordinator.activeRun

    init {
        // Cold-startup recovery: mark any previously-streaming rows as INTERRUPTED (never auto-resume!)
        sessionRepository?.let { repo ->
            scope.launch {
                runCatching { repo.markInterruptedOnStartup() }
            }
            scope.launch {
                repo.observeConversations().collect { list ->
                    _conversations.value = list
                    val currentId = _activeConversationId.value
                    if (currentId != null) {
                        val match = list.firstOrNull { it.conversationId == currentId }
                        if (match != null) {
                            _activeConversationTitle.value = match.title
                        }
                    }
                }
            }
        }

        // Subscribe to real-time AgentRuntime execution events (strictly filtered by active runId & generation!)
        scope.launch {
            runtime.events.collect { event ->
                handleRuntimeEvent(event)
            }
        }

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
                    onCloudEgressRevoked(revoked, currentGrants)
                }
            }
        }
    }

    private fun handleRuntimeEvent(event: AgentRunEvent) {
        if (activeJob?.isActive != true) return
        val currentGen = sessionGeneration.get()
        if (currentGen != activeRunGeneration) return

        // Bind to first RunStarted for this launch; reject late events from any older runId!
        if (event is AgentRunEvent.RunStarted) {
            if (activeEventRunId == null) {
                activeEventRunId = event.runId
            } else if (activeEventRunId != event.runId) {
                return
            }
        } else {
            val expectedRun = activeEventRunId
            if (expectedRun != null && event.runId != expectedRun) return
        }

        when (event) {
            is AgentRunEvent.RunStarted -> {
                _liveToolSteps.value = emptyList()
            }
            is AgentRunEvent.ModelStarted -> {
                synchronized(streamBufferLock) {
                    streamTextBuffer.setLength(0)
                }
            }
            is AgentRunEvent.ModelTextDelta -> {
                synchronized(streamBufferLock) {
                    streamTextBuffer.append(event.delta)
                }
                scheduleStreamingUiFlush(currentGen)
            }
            is AgentRunEvent.ModelCompleted -> {
                flushStreamingUiNow(currentGen)
            }
            is AgentRunEvent.ToolCallPrepared -> {
                upsertLiveToolStep(
                    LiveToolStepUi(
                        toolCallId = event.toolCallId,
                        appId = event.appId,
                        appName = event.appName,
                        aapToolName = event.aapToolName,
                        sideEffect = event.sideEffect,
                        status = "PREPARED"
                    )
                )
            }
            is AgentRunEvent.ToolApprovalRequired -> {
                upsertLiveToolStep(
                    LiveToolStepUi(
                        toolCallId = event.toolCallId,
                        appId = event.appId,
                        appName = event.appName,
                        aapToolName = event.aapToolName,
                        sideEffect = event.sideEffect,
                        status = "WAITING_APPROVAL"
                    )
                )
            }
            is AgentRunEvent.ToolExecutionStarted -> {
                updateLiveToolStep(event.toolCallId) { it.copy(status = "EXECUTING") }
            }
            is AgentRunEvent.DataEgressRequired -> {
                updateLiveToolStep(event.toolCallId) { it.copy(status = "WAITING_EGRESS") }
            }
            is AgentRunEvent.ToolBusinessRejected -> {
                updateLiveToolStep(event.toolCallId) {
                    it.copy(
                        status = "BUSINESS_REJECTED",
                        durationMs = event.durationMs,
                        cloudEgressBlocked = event.detailsEgressBlocked,
                        reasonCode = event.reasonCode
                    )
                }
            }
            is AgentRunEvent.ToolExecutionCompleted -> {
                updateLiveToolStep(event.toolCallId) {
                    it.copy(
                        status = event.status,
                        durationMs = event.durationMs,
                        outcomeUncertain = event.outcomeUncertain,
                        cloudEgressBlocked = event.cloudEgressBlocked
                    )
                }
            }
            is AgentRunEvent.RunCompleted,
            is AgentRunEvent.RunFailed,
            is AgentRunEvent.RunCancelled -> {
                flushStreamingUiNow(currentGen)
            }
        }
    }

    private fun upsertLiveToolStep(step: LiveToolStepUi) {
        val current = _liveToolSteps.value.toMutableList()
        val idx = current.indexOfFirst { it.toolCallId == step.toolCallId }
        if (idx >= 0) {
            current[idx] = step
        } else {
            current.add(step)
        }
        _liveToolSteps.value = current
    }

    private fun updateLiveToolStep(toolCallId: String, transform: (LiveToolStepUi) -> LiveToolStepUi) {
        val current = _liveToolSteps.value
        val idx = current.indexOfFirst { it.toolCallId == toolCallId }
        if (idx >= 0) {
            val updated = current.toMutableList()
            updated[idx] = transform(updated[idx])
            _liveToolSteps.value = updated
        }
    }

    /**
     * Coalesces rapid SSE token deltas into ~50ms UI updates on the single active streaming bubble,
     * preventing per-token recomposition storms and layout jitter (Phase 3.4 Section 3.1).
     */
    private fun scheduleStreamingUiFlush(expectedGen: Long) {
        if (streamFlushJob?.isActive == true) return
        streamFlushJob = scope.launch {
            delay(STREAM_UI_THROTTLE_MS)
            flushStreamingUiNow(expectedGen)
        }
    }

    private fun flushStreamingUiNow(expectedGen: Long) {
        if (sessionGeneration.get() != expectedGen) return
        val msgId = activeStreamMessageId ?: return
        val snapshotText = synchronized(streamBufferLock) { streamTextBuffer.toString() }
        if (snapshotText.isEmpty()) return

        val list = _messages.value
        val idx = list.indexOfLast { it.id == msgId }
        if (idx >= 0 && list[idx].text != snapshotText) {
            val updated = list.toMutableList()
            updated[idx] = updated[idx].copy(text = snapshotText, isStreaming = true)
            _messages.value = updated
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
        finalizeActiveStreamingMessageInStorage("INTERRUPTED")
        stopActiveRun()
        activeStreamMessageId = null
        activeStreamConversationId = null
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        _activeConversationId.value = null
        _activeConversationTitle.value = null
        _viewingReadOnlyHistory.value = false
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

    /**
     * Phase 3.5 Section 2.2:
     * - Immediately stops any active run and bumps revocationEpoch/sessionGeneration so late callbacks cannot write back.
     * - Scrubs affected in-memory reusable model context.
     * - Redacts affected derived assistant messages in encrypted local Room history (and conservatively redacts legacy
     *   unknown-provenance assistant rows), while keeping unrelated history and user/app data untouched.
     */
    private fun onCloudEgressRevoked(revokedGrants: Set<String>, currentGrants: Set<String>) {
        revocationEpoch.incrementAndGet()
        if (activeJob?.isActive == true) {
            sessionGeneration.incrementAndGet()
            finalizeActiveStreamingMessageInStorage("CANCELLED")
            stopActiveRun()
            activeStreamMessageId = null
            activeStreamConversationId = null
            activeEventRunId = null
            _liveToolSteps.value = emptyList()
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
        val repo = sessionRepository ?: return
        scope.launch {
            runCatching {
                repo.redactDerivedHistoryForRevokedGrants(revokedGrants, currentGrants)
            }.onSuccess { cleanup ->
                if (cleanup.redactedMessageIds.isNotEmpty()) {
                    // Redact ONLY matching derived message IDs in place — never clobber newer post-revocation turns!
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id in cleanup.redactedMessageIds) {
                            msg.copy(
                                text = "",
                                noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION,
                                isStreaming = false
                            )
                        } else {
                            msg
                        }
                    }
                }
            }.onFailure { err ->
                reportHistoryError("Failed to clean history after cloud authorization revocation: ${err.message}")
            }
        }
    }

    private fun finalizeActiveStreamingMessageInStorage(terminalStatus: String) {
        val repo = sessionRepository ?: return
        val convId = activeStreamConversationId ?: return
        val msgId = activeStreamMessageId ?: return
        val partial = synchronized(streamBufferLock) { streamTextBuffer.toString() }
        activeStreamMessageId = null
        activeStreamConversationId = null
        scope.launch {
            runCatching {
                repo.finalizeStreamingMessage(
                    conversationId = convId,
                    messageId = msgId,
                    terminalStatus = terminalStatus,
                    partialContent = partial
                )
            }.onFailure { err ->
                reportHistoryError("Failed to update cancelled history message: ${err.message}")
            }
        }
    }

    private fun reportHistoryError(detail: String) {
        _lastError.value = detail
        _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.HISTORY_STORAGE_ERROR, detail)
    }

    private fun com.paos.phoneagent.session.storage.PersistedChatMessage.toUiMessage(): ChatUiMessage =
        ChatUiMessage(
            id = messageId,
            isUser = isUser,
            text = content,
            toolRecords = toolRecords,
            isError = messageStatus == "FAILED",
            hasUncertainWrite = hasUncertainWrite,
            timestampIso = Instant.ofEpochMilli(createdAtEpochMs).toString(),
            noticeCode = noticeCode?.let { code -> runCatching { SessionNoticeCode.valueOf(code) }.getOrNull() },
            isStreaming = false,
            isCancelled = messageStatus == "CANCELLED",
            isInterrupted = messageStatus == "INTERRUPTED"
        )

    fun cancelActiveBackgroundTaskForChat() {
        scope.launch {
            runCoordinator.cancelActiveBackgroundTask()
        }
    }

    fun sendMessage(rawInput: String, cancelBackgroundIfRunning: Boolean = false) {
        val text = rawInput.trim()
        if (text.isEmpty()) return
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }
        if (runCoordinator.isBackgroundTaskRunning() && !cancelBackgroundIfRunning) {
            val activeLabel = runCoordinator.activeRun.value?.label
            _lastError.value = "A scheduled background task (${activeLabel ?: "task"}) is running. Cancel it to start chatting."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, activeLabel)
            return
        }

        val provider = modelConfigStore.buildProvider()
        if (provider == null) {
            _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MODEL_NOT_CONFIGURED)
            return
        }

        // If user was viewing read-only history, start a clean new conversation so old persisted history
        // NEVER leaks into model context automatically (Phase 3.4 Section 6.1).
        if (_viewingReadOnlyHistory.value) {
            sessionGeneration.incrementAndGet()
            synchronized(sessionHistory) { sessionHistory.clear() }
            _messages.value = emptyList()
            _activeConversationId.value = null
            _activeConversationTitle.value = null
            _viewingReadOnlyHistory.value = false
        }

        if (boundProviderFingerprint != null && boundProviderFingerprint != provider.providerFingerprint) {
            boundProviderFingerprint = provider.providerFingerprint
            sessionGeneration.incrementAndGet()
            synchronized(sessionHistory) { sessionHistory.clear() }
            _messages.value = emptyList()
            _activeConversationId.value = null
            _activeConversationTitle.value = null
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

        // Ensure active conversation exists for local encrypted persistence
        val convId = _activeConversationId.value ?: UUID.randomUUID().toString().also { newId ->
            _activeConversationId.value = newId
            _activeConversationTitle.value = SessionRepository.deriveCompactTitle(text)
        }

        _lastError.value = null
        _lastErrorNotice.value = null
        val myGen = sessionGeneration.get()
        activeRunGeneration = myGen
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        synchronized(streamBufferLock) { streamTextBuffer.setLength(0) }

        val userMsgId = UUID.randomUUID().toString()
        val assistantMsgId = UUID.randomUUID().toString()
        val runStartRevocationEpoch = revocationEpoch.get()
        activeStreamMessageId = assistantMsgId
        activeStreamConversationId = convId

        val userUiMsg = ChatUiMessage(id = userMsgId, isUser = true, text = text)
        val streamingPlaceholder = ChatUiMessage(
            id = assistantMsgId,
            isUser = false,
            text = "",
            isStreaming = true
        )
        _messages.value = _messages.value + userUiMsg + streamingPlaceholder

        activeJob = scope.launch {
            if (cancelBackgroundIfRunning && runCoordinator.isBackgroundTaskRunning()) {
                runCoordinator.cancelActiveBackgroundTask()
            }
            val leaseId = "chat-${UUID.randomUUID().toString().take(10)}"
            val acquired = runCoordinator.tryAcquire(
                leaseId = leaseId,
                kind = CoordinatedRunKind.MANUAL_CHAT,
                label = SessionRepository.deriveCompactTitle(text),
                job = activeJob
            )
            if (acquired !is RunAcquireResult.Acquired) {
                val busyLabel = (acquired as? RunAcquireResult.Busy)?.activeRun?.label
                if (sessionGeneration.get() == myGen) {
                    _messages.value = _messages.value.filterNot { it.id == assistantMsgId }
                    _lastError.value = "Another task (${busyLabel ?: "task"}) is currently running."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, busyLabel)
                }
                activeStreamMessageId = null
                activeStreamConversationId = null
                return@launch
            }
            val lease = acquired.lease
            try {
            sessionRepository?.let { repo ->
                runCatching {
                    repo.saveMessageAndTools(
                        conversationId = convId,
                        messageId = userMsgId,
                        isUser = true,
                        content = text,
                        messageStatus = "COMPLETED",
                        providerFingerprint = provider.providerFingerprint,
                        createConversationIfMissing = true
                    )
                    // Persist STREAMING placeholder so a crash/force-stop marks it INTERRUPTED on cold restart
                    repo.saveMessageAndTools(
                        conversationId = convId,
                        messageId = assistantMsgId,
                        isUser = false,
                        content = "",
                        messageStatus = "STREAMING",
                        providerFingerprint = provider.providerFingerprint,
                        createConversationIfMissing = false
                    )
                }.onFailure { err ->
                    reportHistoryError("Failed to save message to encrypted history: ${err.message}")
                }
            }

            val result = runtime.executeRun(
                userMessage = text,
                priorMessages = priorSnapshot,
                modelProvider = provider
            )

            streamFlushJob?.cancel()
            activeStreamMessageId = null
            activeStreamConversationId = null
            activeEventRunId = null

            val grantsStillValid = revocationEpoch.get() == runStartRevocationEpoch &&
                result.egressProvenanceUsed.all { it.storageKey in cloudEgressStore.grants.value }

            if (sessionGeneration.get() != myGen) {
                // Ensure the previously persisted STREAMING placeholder is never left dangling
                sessionRepository?.let { repo ->
                    runCatching {
                        repo.finalizeStreamingMessage(
                            conversationId = convId,
                            messageId = assistantMsgId,
                            terminalStatus = if (grantsStillValid) "CANCELLED" else "REDACTED",
                            partialContent = ""
                        )
                    }
                }
                return@launch
            }

            if (!grantsStillValid && (result.egressProvenanceUsed.isNotEmpty() || result.usedOneTimeEgress)) {
                val redactedMsg = ChatUiMessage(
                    id = assistantMsgId,
                    isUser = false,
                    text = "",
                    toolRecords = result.toolRecords,
                    hasUncertainWrite = result.hasUncertainWrite,
                    noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION,
                    isStreaming = false,
                    isCancelled = true
                )
                replaceMessageByIdOrAppend(assistantMsgId, redactedMsg)
                _liveToolSteps.value = emptyList()
                sessionRepository?.let { repo ->
                    runCatching {
                        repo.saveMessageAndTools(
                            conversationId = convId,
                            messageId = assistantMsgId,
                            isUser = false,
                            content = "",
                            messageStatus = "REDACTED",
                            hasUncertainWrite = result.hasUncertainWrite,
                            noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION.name,
                            runId = result.runId,
                            toolRecords = result.toolRecords,
                            providerFingerprint = provider.providerFingerprint,
                            egressGrantKeys = result.egressProvenanceUsed.map { it.storageKey }.toSet(),
                            usedOneTimeEgress = result.usedOneTimeEgress,
                            createConversationIfMissing = false
                        )
                    }.onFailure { err ->
                        reportHistoryError("Failed to persist redacted history state: ${err.message}")
                    }
                }
                return@launch
            }

            val finalMsg: ChatUiMessage = when (result.finalState) {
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
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = reply,
                        toolRecords = result.toolRecords,
                        hasUncertainWrite = result.hasUncertainWrite,
                        isStreaming = false
                    )
                }
                RunState.CANCELLED -> {
                    val partial = result.partialAssistantText?.trim().orEmpty()
                    val fallbackMsg = result.errorMessage ?: "Task stopped by user."
                    val displayText = if (partial.isNotEmpty() && !result.hasUncertainWrite) {
                        partial
                    } else if (partial.isNotEmpty()) {
                        "$partial\n\n[$fallbackMsg]"
                    } else {
                        fallbackMsg
                    }
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = displayText,
                        toolRecords = result.toolRecords,
                        isError = partial.isEmpty() || result.hasUncertainWrite,
                        hasUncertainWrite = result.hasUncertainWrite,
                        noticeCode = if (partial.isEmpty() && result.errorMessage == null) SessionNoticeCode.TASK_STOPPED else null,
                        isStreaming = false,
                        isCancelled = true
                    )
                }
                else -> {
                    val msg = result.errorMessage ?: "Agent run failed."
                    _lastError.value = msg
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.RUN_FAILED, result.errorMessage)
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = msg,
                        toolRecords = result.toolRecords,
                        isError = true,
                        hasUncertainWrite = result.hasUncertainWrite,
                        noticeCode = SessionNoticeCode.RUN_FAILED,
                        noticeDetail = result.errorMessage,
                        isStreaming = false
                    )
                }
            }

            if (sessionGeneration.get() == myGen) {
                replaceMessageByIdOrAppend(assistantMsgId, finalMsg)
                _liveToolSteps.value = emptyList()
            }

            sessionRepository?.let { repo ->
                runCatching {
                    val statusTag = when (result.finalState) {
                        RunState.COMPLETED -> "COMPLETED"
                        RunState.CANCELLED -> "CANCELLED"
                        else -> "FAILED"
                    }
                    repo.saveMessageAndTools(
                        conversationId = convId,
                        messageId = assistantMsgId,
                        isUser = false,
                        content = finalMsg.text,
                        messageStatus = statusTag,
                        hasUncertainWrite = finalMsg.hasUncertainWrite,
                        noticeCode = finalMsg.noticeCode?.name,
                        runId = result.runId,
                        toolRecords = finalMsg.toolRecords,
                        providerFingerprint = provider.providerFingerprint,
                        egressGrantKeys = result.egressProvenanceUsed.map { it.storageKey }.toSet(),
                        usedOneTimeEgress = result.usedOneTimeEgress,
                        createConversationIfMissing = false
                    )
                }.onFailure { err ->
                    reportHistoryError("Failed to save assistant reply to encrypted history: ${err.message}")
                }
            }
            } finally {
                lease.release()
            }
        }
    }

    private fun replaceMessageByIdOrAppend(id: String, replacement: ChatUiMessage) {
        val list = _messages.value
        val idx = list.indexOfLast { it.id == id }
        _messages.value = if (idx >= 0) {
            list.toMutableList().apply { this[idx] = replacement }
        } else {
            list + replacement
        }
    }

    /**
     * Opens a persisted historical conversation strictly in READ-ONLY display mode:
     * - Never triggers a model call automatically.
     * - Never restores old tool-output messages into live model `sessionHistory`.
     */
    fun openConversation(conversationId: String) {
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it before switching conversations."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }
        val repo = sessionRepository ?: return
        sessionGeneration.incrementAndGet()
        synchronized(sessionHistory) { sessionHistory.clear() }
        _liveToolSteps.value = emptyList()
        _lastError.value = null
        _lastErrorNotice.value = null
        _activeConversationId.value = conversationId
        _activeConversationTitle.value = _conversations.value.firstOrNull { it.conversationId == conversationId }?.title
        _viewingReadOnlyHistory.value = true

        val targetGen = sessionGeneration.get()
        scope.launch {
            runCatching { repo.loadConversationMessages(conversationId) }
                .onSuccess { loaded ->
                    if (sessionGeneration.get() != targetGen) return@launch
                    _messages.value = loaded.map { it.toUiMessage() }
                }
                .onFailure { err ->
                    if (sessionGeneration.get() == targetGen) {
                        reportHistoryError("Failed to read encrypted conversation history: ${err.message}")
                    }
                }
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        val repo = sessionRepository ?: return
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        scope.launch {
            runCatching { repo.renameConversation(conversationId, clean) }
                .onSuccess { updated ->
                    if (updated && _activeConversationId.value == conversationId) {
                        _activeConversationTitle.value = SessionRepository.deriveCompactTitle(clean)
                    } else if (!updated) {
                        reportHistoryError("Conversation no longer exists and could not be renamed.")
                    }
                }
                .onFailure { err ->
                    reportHistoryError("Failed to rename conversation: ${err.message}")
                }
        }
    }

    /**
     * Deletes a single conversation from local history.
     * CRITICAL SECURITY INVARIANT: NEVER touches or clears global [PendingWriteJournal]!
     */
    fun deleteConversation(conversationId: String) {
        val repo = sessionRepository ?: return
        if (_activeConversationId.value == conversationId) {
            startNewChat()
        }
        scope.launch {
            runCatching { repo.deleteConversation(conversationId) }
                .onFailure { err ->
                    reportHistoryError("Failed to delete conversation: ${err.message}")
                }
        }
    }

    /**
     * Clears all local conversation history.
     * CRITICAL SECURITY INVARIANT: NEVER touches or clears global [PendingWriteJournal]!
     */
    fun clearAllConversations() {
        val repo = sessionRepository ?: return
        startNewChat()
        scope.launch {
            runCatching { repo.clearAllConversations() }
                .onFailure { err ->
                    reportHistoryError("Failed to clear conversation history: ${err.message}")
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
        streamFlushJob?.cancel()
        finalizeActiveStreamingMessageInStorage("CANCELLED")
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
        finalizeActiveStreamingMessageInStorage("CANCELLED")
        stopActiveRun()
        activeStreamMessageId = null
        activeStreamConversationId = null
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        _activeConversationId.value = null
        _activeConversationTitle.value = null
        _viewingReadOnlyHistory.value = false
        synchronized(sessionHistory) { sessionHistory.clear() }
        _messages.value = emptyList()
        _lastError.value = null
        _lastErrorNotice.value = null
    }

    companion object {
        private const val STREAM_UI_THROTTLE_MS = 50L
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
