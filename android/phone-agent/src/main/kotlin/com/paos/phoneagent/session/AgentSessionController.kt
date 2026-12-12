package com.paos.phoneagent.session

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentRunEvent
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.HybridModelRouter
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.ModelRoutingPolicy
import com.paos.agent.core.PendingWriteJournal
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.PersistedPendingWriteSummary
import com.paos.agent.core.RoutingContext
import com.paos.agent.core.RoutingDecision
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutionOutcome
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.agent.core.TaskComplexity
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.memory.MemoryCandidate
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryConflict
import com.paos.memory.MemoryConflictResolution
import com.paos.memory.MemoryContextPayload
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryExtractor
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryMutationEvent
import com.paos.memory.MemoryMutationKind
import com.paos.memory.MemoryPolicy
import com.paos.memory.MemorySecretGuard
import com.paos.memory.MemoryStatus
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.NetworkConnectivityChecker
import com.paos.phoneagent.memory.MemorySettingsStore
import com.paos.phoneagent.proactive.CoordinatedActiveRun
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.proactive.RunCoordinator
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.storage.ConversationSummary
import com.paos.phoneagent.session.storage.SessionRepository
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
    BACKGROUND_TASK_RUNNING,
    MEMORY_SECRET_REJECTED,
    MEMORY_CANDIDATE_PROMPT,
    LOCAL_MODEL_UNAVAILABLE,
    LOCAL_FALLBACK_BLOCKED,
    CLOUD_AUTH_REVOKED,
    CLOUD_BLOCKED_BY_MODE,
    LOCAL_TASK_UNSUPPORTED
}

data class UsedMemoryUiRef(
    val memoryId: String,
    val subject: String,
    val category: String,
    val revision: Int
)

enum class MemoryCloudEgressDecision {
    ALLOW_ONCE,
    ALLOW_PERSISTENT,
    DENY
}

data class PendingMemoryCandidateUi(
    val candidate: MemoryCandidate,
    val conflicts: List<MemoryConflict>
)

data class PendingMemoryEgressUi(
    val providerName: String,
    val providerFingerprint: String,
    val memories: List<MemoryEntry>,
    val deferred: CompletableDeferred<MemoryCloudEgressDecision>
)

data class SessionErrorNotice(
    val code: SessionNoticeCode,
    val detail: String? = null
)

data class ChatUiMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val toolRecords: List<ToolExecutionRecord> = emptyList(),
    val usedMemories: List<UsedMemoryUiRef> = emptyList(),
    val isError: Boolean = false,
    val hasUncertainWrite: Boolean = false,
    val timestampIso: String = Instant.now().toString(),
    val noticeCode: SessionNoticeCode? = null,
    val noticeDetail: String? = null,
    val isStreaming: Boolean = false,
    val isCancelled: Boolean = false,
    val isInterrupted: Boolean = false,
    val modelSourceTarget: ExecutionRouteTarget? = null,
    val modelSourceName: String? = null,
    val routingFallbackReason: String? = null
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
    sharedRuntime: AgentRuntime? = null,
    private val memoryManager: MemoryLifecycleManager? = null,
    private val memorySettingsStore: MemorySettingsStore? = null,
    private val localModelManager: LocalModelManager? = null,
    private val localModelProvider: ModelProvider? = null,
    private val networkConnectivityChecker: NetworkConnectivityChecker? = null,
    private val hybridModelRouter: HybridModelRouter = HybridModelRouter(),
    private val isZhLocaleProvider: () -> Boolean = { false },
    private val modelRoutingPolicy: ModelRoutingPolicy? = null,
    private val authorityLevelProvider: () -> ExecutionAuthorityLevel = { ExecutionAuthorityLevel.STANDARD },
    private val autoGrantLocalPermissionsForAutonomous: (suspend () -> Unit)? = null,
    private val autonomousGrantLedger: AutonomousGrantLedger? = null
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

    private val _pendingMemoryCandidate = MutableStateFlow<PendingMemoryCandidateUi?>(null)
    val pendingMemoryCandidate: StateFlow<PendingMemoryCandidateUi?> = _pendingMemoryCandidate.asStateFlow()

    private val _pendingMemoryEgress = MutableStateFlow<PendingMemoryEgressUi?>(null)
    val pendingMemoryEgress: StateFlow<PendingMemoryEgressUi?> = _pendingMemoryEgress.asStateFlow()

    @Volatile
    private var activeRunMemoryIds: Set<String> = emptySet()

    val pendingWriteRetry: StateFlow<PendingWriteRetry?> = secureToolExecutor.unresolvedWrite

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastErrorNotice = MutableStateFlow<SessionErrorNotice?>(null)
    val lastErrorNotice: StateFlow<SessionErrorNotice?> = _lastErrorNotice.asStateFlow()

    private val _lastRoutingDecision = MutableStateFlow<RoutingDecision?>(null)
    val lastRoutingDecision: StateFlow<RoutingDecision?> = _lastRoutingDecision.asStateFlow()

    private val sessionHistory = mutableListOf<ModelMessage>()
    private val sessionGeneration = AtomicLong(0L)

    @Volatile
    private var boundProviderFingerprint: String? = modelConfigStore.state.value.config?.computeFingerprint()

    @Volatile
    private var lastObservedEgressGrants: Set<String> = cloudEgressStore.grants.value

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeCloudProvider: ModelProvider? = null

    @Volatile
    private var activeCloudOrigin: ModelRequestOrigin? = null

    @Volatile
    private var activeTaskAuth: TaskAuthorizationHandle? = null

    @Volatile
    private var activeCloudRevokedReason: String? = null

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
            if (authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS &&
                request.dataScope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY
            ) {
                val fp = request.providerFingerprint.ifBlank {
                    activeCloudProvider?.providerFingerprint
                        ?: modelConfigStore.state.value.config?.computeFingerprint().orEmpty()
                }
                val userRevoked = autonomousGrantLedger?.isCloudEgressRevokedByUser(
                    appGrantScopeKey = request.trustRef.grantScopeKey,
                    providerFingerprint = fp,
                    scope = request.dataScope
                ) == true
                if (!userRevoked) {
                    // Phase 3.8.2 Section 3: Run-scoped ALLOW_ONCE only — NEVER creates permanent CloudEgressStore grant!
                    return CloudEgressPromptDecision.ALLOW_ONCE
                }
            }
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
        cloudEgressPrompt = egressPrompt,
        limits = AgentRunLimits(
            allowDestructiveTools = true,
            maxModelTurns = Int.MAX_VALUE,
            maxToolCalls = Int.MAX_VALUE,
            maxRunActiveDurationMs = 600_000L,
            maxContextMessages = 60,
            maxContextChars = 80_000
        )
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

        // Phase 3.7.1 & 3.7.2 Section 4: Observe live ModelRoutingPolicy;
        // - Latch permanent revocation on any active TaskAuthorizationHandle whose cloud/fallback authority
        //   was invalidated (so re-enabling later NEVER resurrects an old task's revoked cloud authority!).
        // - Immediately abort active CLOUD runs & cancel their request permits (without aborting LOCAL runs!).
        modelRoutingPolicy?.let { routingPol ->
            var lastObservedPolicyRev = routingPol.currentRevision()
            scope.launch {
                routingPol.snapshot.collect { snap ->
                    if (snap.revision != lastObservedPolicyRev) {
                        lastObservedPolicyRev = snap.revision
                        val taskAuth = activeTaskAuth
                        val cloudProv = activeCloudProvider
                        if (taskAuth != null && activeJob?.isActive == true) {
                            val checkOrigin = if (cloudProv != null) {
                                activeCloudOrigin ?: ModelRequestOrigin.FOREGROUND_CHAT
                            } else {
                                ModelRequestOrigin.FOREGROUND_FALLBACK
                            }
                            val check = taskAuth.evaluateAgainst(
                                liveSnapshot = snap,
                                requestOrigin = checkOrigin,
                                expectedProviderFingerprint = cloudProv?.providerFingerprint ?: taskAuth.context.boundProviderFingerprint
                            )
                            if (!check.allowed) {
                                // Permanently latch revocation on this task handle (Scenario D guard!)
                                taskAuth.markRevoked(check.reasonCode)
                                if (cloudProv != null) {
                                    activeCloudRevokedReason = check.reasonCode
                                    routingPol.cancelPermitsForTask(taskAuth.context.taskRunId, check.reasonCode)
                                    cloudProv.cancelActiveRequest()
                                    _pendingMemoryEgress.value?.let { pending ->
                                        pending.deferred.complete(MemoryCloudEgressDecision.DENY)
                                        _pendingMemoryEgress.value = null
                                    }
                                    _pendingEgress.value?.let { pending ->
                                        pending.deferred.complete(CloudEgressPromptDecision.DENY)
                                        _pendingEgress.value = null
                                    }
                                    _lastError.value = "Cloud authorization revoked (${check.reasonCode}). Active cloud request stopped."
                                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_AUTH_REVOKED, check.reasonCode)
                                    stopActiveRunInternal(redactedByRevocation = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Phase 3.6 Section 11.4: Observe memory deletion/disable/update/grant-revocation for immediate cleanup
        memoryManager?.let { mgr ->
            scope.launch {
                mgr.mutations.collect { event ->
                    when (event.kind) {
                        MemoryMutationKind.UPDATED,
                        MemoryMutationKind.DISABLED,
                        MemoryMutationKind.DELETED,
                        MemoryMutationKind.GRANT_REVOKED -> onMemoryRevokedOrMutated(event)
                        else -> Unit
                    }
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
        if (idx >= 0 && list[idx].isStreaming && list[idx].text != snapshotText) {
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
     * Phase 3.5 Section 2.2 & Phase 3.6 Section 2.4:
     * Distinguishes privacy authorization revocation from normal user stop:
     * - Bumps `revocationEpoch` and `sessionGeneration` immediately so late streaming/run callbacks cannot write back.
     * - Clears `streamTextBuffer` in-memory and IMMEDIATELY redacts any in-flight streaming message (`""` + `REDACTED`)
     *   instead of saving partial streaming text as `CANCELLED`.
     * - Scrubs affected in-memory reusable model context.
     * - Redacts affected derived assistant messages (including in-flight `STREAMING` placeholders and legacy unknown-provenance rows)
     *   in encrypted local Room history while keeping unrelated history and user/app data untouched.
     */
    private fun onCloudEgressRevoked(revokedGrants: Set<String>, currentGrants: Set<String>) {
        revocationEpoch.incrementAndGet()
        val inFlightConvId = activeStreamConversationId
        val inFlightMsgId = activeStreamMessageId
        if (activeJob?.isActive == true || inFlightMsgId != null) {
            sessionGeneration.incrementAndGet()
            synchronized(streamBufferLock) { streamTextBuffer.setLength(0) }
            streamFlushJob?.cancel()
            activeStreamMessageId = null
            activeStreamConversationId = null
            activeEventRunId = null
            _liveToolSteps.value = emptyList()
            if (inFlightMsgId != null) {
                _messages.value = _messages.value.map { msg ->
                    if (msg.id == inFlightMsgId) {
                        msg.copy(
                            text = "",
                            noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION,
                            isStreaming = false,
                            isCancelled = true
                        )
                    } else {
                        msg
                    }
                }
            }
            stopActiveRunInternal(redactedByRevocation = true)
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
                if (inFlightConvId != null && inFlightMsgId != null) {
                    repo.forceRedactMessage(inFlightConvId, inFlightMsgId)
                }
                repo.redactDerivedHistoryForRevokedGrants(revokedGrants, currentGrants)
            }.onSuccess { cleanup ->
                val allRedactedIds = cleanup.redactedMessageIds + listOfNotNull(inFlightMsgId)
                if (allRedactedIds.isNotEmpty()) {
                    // Redact ONLY matching derived message IDs in place — never clobber newer post-revocation turns!
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id in allRedactedIds) {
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

    /**
     * Phase 3.6 Section 11.4:
     * Immediately stops affected active runs, clears reusable model context, redacts derived
     * assistant messages referencing the revoked/deleted/updated memory, and prevents late writes.
     */
    private fun onMemoryRevokedOrMutated(event: MemoryMutationEvent) {
        revocationEpoch.incrementAndGet()
        val inFlightConvId = activeStreamConversationId
        val inFlightMsgId = activeStreamMessageId
        val activeUsedMemory = event.memoryId in activeRunMemoryIds
        if (activeUsedMemory && (activeJob?.isActive == true || inFlightMsgId != null)) {
            sessionGeneration.incrementAndGet()
            synchronized(streamBufferLock) { streamTextBuffer.setLength(0) }
            streamFlushJob?.cancel()
            activeStreamMessageId = null
            activeStreamConversationId = null
            activeEventRunId = null
            activeRunMemoryIds = emptySet()
            _liveToolSteps.value = emptyList()
            if (inFlightMsgId != null) {
                _messages.value = _messages.value.map { msg ->
                    if (msg.id == inFlightMsgId) {
                        msg.copy(
                            text = "",
                            usedMemories = emptyList(),
                            noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION,
                            isStreaming = false,
                            isCancelled = true
                        )
                    } else {
                        msg
                    }
                }
            }
            stopActiveRunInternal(redactedByRevocation = true)
        }
        val prefix = "${event.memoryId}:"
        val exactRev = event.previousRevision?.let { "${event.memoryId}:r$it" }
        synchronized(sessionHistory) {
            val retained = sessionHistory.filterNot { msg ->
                msg.oneTimeMemoryScoped || msg.memoryProvenance.any { tok ->
                    if (exactRev != null && event.kind == MemoryMutationKind.UPDATED) {
                        tok == exactRev || tok == event.memoryId
                    } else {
                        tok == event.memoryId || tok.startsWith(prefix)
                    }
                }
            }
            if (retained.size != sessionHistory.size) {
                sessionHistory.clear()
                sessionHistory.addAll(retained)
            }
        }
        val repo = sessionRepository ?: return
        scope.launch {
            runCatching {
                if (activeUsedMemory && inFlightConvId != null && inFlightMsgId != null) {
                    repo.forceRedactMessage(inFlightConvId, inFlightMsgId)
                }
                repo.redactDerivedHistoryForRevokedMemory(
                    memoryId = event.memoryId,
                    revokedRevision = if (event.kind == MemoryMutationKind.UPDATED) event.previousRevision else null
                )
            }.onSuccess { cleanup ->
                val allRedactedIds = cleanup.redactedMessageIds +
                    if (activeUsedMemory && inFlightMsgId != null) setOf(inFlightMsgId) else emptySet()
                if (allRedactedIds.isNotEmpty()) {
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id in allRedactedIds) {
                            msg.copy(
                                text = "",
                                usedMemories = emptyList(),
                                noticeCode = SessionNoticeCode.HISTORY_REDACTED_ON_REVOCATION,
                                isStreaming = false
                            )
                        } else {
                            msg
                        }
                    }
                }
            }.onFailure { err ->
                reportHistoryError("Failed to clean history after memory revocation: ${err.message}")
            }
        }
    }

    /**
     * Opens a user-editable memory draft from an existing chat message ("Save as Memory" — Phase 3.6 Section 7.3).
     */
    fun proposeMemoryFromMessage(messageText: String, sourceReference: String) {
        val mgr = memoryManager ?: return
        val candidate = MemoryExtractor.buildCandidateFromChatMessage(messageText, sourceReference)
        val secretCheck = MemorySecretGuard.checkCandidate(candidate)
        if (!secretCheck.allowed) {
            _lastError.value = "Credentials, API keys, OTPs, and passwords cannot be saved to long-term memory (${secretCheck.reasonCode})."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MEMORY_SECRET_REJECTED, secretCheck.reasonCode)
            return
        }
        scope.launch {
            val existing = runCatching { mgr.repository.listActive() }.getOrDefault(emptyList())
            val conflicts = MemoryExtractor.detectConflicts(candidate, existing)
            _pendingMemoryCandidate.value = PendingMemoryCandidateUi(candidate, conflicts)
        }
    }

    fun confirmPendingMemoryCandidate(
        editedCategory: MemoryCategory,
        editedSubject: String,
        editedContent: String,
        editedTags: List<String>,
        resolution: MemoryConflictResolution,
        conflictingMemory: MemoryEntry? = null,
        onCompleted: ((Result<MemoryEntry?>) -> Unit)? = null
    ) {
        val pending = _pendingMemoryCandidate.value ?: return
        val mgr = memoryManager ?: return
        val editedCandidate = pending.candidate.copy(
            category = editedCategory,
            subject = editedSubject.trim(),
            content = editedContent.trim(),
            tags = editedTags.map { it.trim() }.filter { it.isNotEmpty() }
        )
        scope.launch {
            val res = mgr.confirmCandidate(
                candidate = editedCandidate,
                resolution = resolution,
                conflictingMemory = conflictingMemory
            )
            if (res.isSuccess) {
                _pendingMemoryCandidate.value = null
                _lastError.value = null
                _lastErrorNotice.value = null
            } else {
                val errMsg = res.exceptionOrNull()?.message ?: "Failed to save memory"
                _lastError.value = errMsg
                if (errMsg.contains("MEMORY_SECRET_REJECTED")) {
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MEMORY_SECRET_REJECTED, errMsg)
                }
            }
            onCompleted?.invoke(res)
        }
    }

    fun dismissPendingMemoryCandidate() {
        _pendingMemoryCandidate.value = null
    }

    fun resolveMemoryEgress(decision: MemoryCloudEgressDecision) {
        val pending = _pendingMemoryEgress.value ?: return
        _pendingMemoryEgress.value = null
        pending.deferred.complete(decision)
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

        // Phase 3.6 Section 10: Deterministic local query when user explicitly asks to view their memories (ZERO cloud HTTP calls!)
        if (memoryManager != null && MemoryExtractor.isLocalMemoryListQuery(text)) {
            handleLocalMemoryListQuery(text)
            return
        }

        // Phase 3.6 Section 7.2 & 8: Explicit natural-language memory instruction -> structured candidate confirmation (NEVER silent DB write!)
        if (memoryManager != null && memorySettingsStore?.memoryEnabled?.value != false) {
            val extracted = MemoryExtractor.extractCandidateFromUserInstruction(
                rawInput = text,
                sourceReference = _activeConversationId.value?.let { "chat:$it" } ?: "chat"
            )
            if (extracted != null) {
                handleExplicitMemoryInstruction(text, extracted)
                return
            }
        }

        // Phase 3.7.2 Section 4.2: Capture immutable TaskAuthorizationContext AT TASK CREATION TIME!
        // Runtime policy updates may ONLY restrict/revoke this task's cloud authority — NEVER expand it retroactively!
        val taskRunId = "chat-${UUID.randomUUID().toString().take(10)}"
        val taskAuth: TaskAuthorizationHandle? = modelRoutingPolicy?.createTaskAuthorization(
            taskRunId = taskRunId,
            origin = ModelRequestOrigin.FOREGROUND_CHAT
        )
        val initialPolicySnap = modelRoutingPolicy?.currentSnapshot()
        val localSnap = localModelManager?.status?.value
        val activeRoutingMode = taskAuth?.context?.createdRoutingMode
            ?: initialPolicySnap?.routingMode
            ?: localSnap?.config?.routingMode
            ?: ModelRoutingMode.CLOUD
        val allowCloudFallbackAtStart = initialPolicySnap?.allowCloudFallbackInLocalFirst
            ?: (localSnap?.config?.allowCloudFallbackInLocalFirst == true)
        val privacyLocalOnlyAtStart = initialPolicySnap?.privacyRequiresLocalOnly
            ?: (activeRoutingMode == ModelRoutingMode.LOCAL)
        val cloudProviderCandidate = modelConfigStore.buildProvider(
            origin = ModelRequestOrigin.FOREGROUND_CHAT,
            expectedRevision = taskAuth?.context?.createdPolicyRevision ?: initialPolicySnap?.revision,
            policyOverride = modelRoutingPolicy,
            taskAuthorization = taskAuth
        )
        val networkAvailable = networkConnectivityChecker?.isNetworkAvailable() ?: true
        val estimatedCtxChars = text.length + synchronized(sessionHistory) {
            sessionHistory.sumOf { it.content?.length ?: 0 }
        }
        val recentUserMsgs = synchronized(sessionHistory) {
            sessionHistory.filter { it.role == ChatRole.USER }.mapNotNull { it.content }.takeLast(3)
        }
        val effectiveLocalAvailState = when (localSnap?.state) {
            com.paos.phoneagent.localmodel.LocalModelState.READY,
            com.paos.phoneagent.localmodel.LocalModelState.GENERATING,
            com.paos.phoneagent.localmodel.LocalModelState.INSTALLED -> ModelAvailabilityState.READY
            com.paos.phoneagent.localmodel.LocalModelState.LOADING,
            com.paos.phoneagent.localmodel.LocalModelState.IMPORTING -> ModelAvailabilityState.LOADING
            com.paos.phoneagent.localmodel.LocalModelState.INCOMPATIBLE -> ModelAvailabilityState.INCOMPATIBLE
            com.paos.phoneagent.localmodel.LocalModelState.FAILED -> ModelAvailabilityState.FAILED
            com.paos.phoneagent.localmodel.LocalModelState.NOT_INSTALLED, null -> ModelAvailabilityState.NOT_INSTALLED
        }
        val routingCtx = RoutingContext(
            userMessage = text,
            mode = activeRoutingMode,
            allowCloudFallbackInLocalFirst = allowCloudFallbackAtStart,
            hasDeterministicRule = false,
            localModelInstalled = localModelProvider != null && localSnap?.isInstalled == true,
            localModelState = effectiveLocalAvailState,
            localModelName = localSnap?.metadata?.displayName,
            localModelSupportsTools = localModelProvider?.capabilities?.toolCallingSupport != ToolCallingSupport.NONE,
            localModelSupportsWriteTools = localModelProvider?.capabilities?.supportsWriteTools == true,
            localModelMaxContextChars = ((localSnap?.config?.maxContextTokens ?: 2048) * 3).coerceIn(2000, 12000),
            cloudConfigured = cloudProviderCandidate != null,
            cloudModelName = cloudProviderCandidate?.modelId,
            networkAvailable = networkAvailable,
            estimatedContextChars = estimatedCtxChars,
            privacyRequiresLocalOnly = privacyLocalOnlyAtStart || activeRoutingMode == ModelRoutingMode.LOCAL,
            lowMemoryWarning = localModelManager?.isLowMemoryDeviceOrState() == true,
            recentUserMessages = recentUserMsgs
        )
        val initialDecision = hybridModelRouter.route(routingCtx)
        _lastRoutingDecision.value = initialDecision

        val selectedProvider: ModelProvider = when (initialDecision.target) {
            ExecutionRouteTarget.LOCAL_LLM -> {
                localModelProvider ?: run {
                    _lastError.value = "Local model provider is unavailable."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.LOCAL_MODEL_UNAVAILABLE, initialDecision.reasonCode)
                    return
                }
            }
            ExecutionRouteTarget.CLOUD_LLM -> {
                val cloudProv = cloudProviderCandidate ?: run {
                    _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MODEL_NOT_CONFIGURED)
                    return
                }
                val policyGate = modelRoutingPolicy?.evaluateCloudRequest(
                    origin = ModelRequestOrigin.FOREGROUND_CHAT,
                    expectedProviderFingerprint = cloudProv.providerFingerprint,
                    expectedRevision = initialPolicySnap?.revision
                )
                if (policyGate != null && !policyGate.allowed) {
                    val isZh = isZhLocaleProvider()
                    val msg = if (isZh) {
                        "当前模型路由策略禁止访问云端模型（${policyGate.reasonCode}）。"
                    } else {
                        "Current model routing policy blocks cloud model access (${policyGate.reasonCode})."
                    }
                    _lastError.value = msg
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_BLOCKED_BY_MODE, policyGate.reasonCode)
                    _messages.value = _messages.value +
                        ChatUiMessage(isUser = true, text = text) +
                        ChatUiMessage(
                            isUser = false,
                            text = msg,
                            isError = true,
                            noticeCode = SessionNoticeCode.CLOUD_BLOCKED_BY_MODE,
                            noticeDetail = policyGate.reasonCode,
                            modelSourceTarget = ExecutionRouteTarget.BLOCKED
                        )
                    return
                }
                cloudProv
            }
            ExecutionRouteTarget.LOCAL_RULE -> {
                return
            }
            ExecutionRouteTarget.BLOCKED -> {
                val isZh = isZhLocaleProvider()
                val isWriteOrCapUnsupported = initialDecision.reasonCode == "LOCAL_WRITE_UNSUPPORTED" ||
                    initialDecision.reasonCode == "LOCAL_CAPABILITY_UNSUPPORTED" ||
                    initialDecision.reasonCode == "LOCAL_CONTEXT_LIMIT_EXCEEDED"
                val isCloudBlockedPolicy = initialDecision.reasonCode == "CLOUD_FALLBACK_NOT_AUTHORIZED" ||
                    initialDecision.reasonCode == "PRIVACY_BLOCKS_CLOUD_FALLBACK" ||
                    initialDecision.reasonCode == "STRICT_LOCAL_MODE_BLOCKS_CLOUD"
                val isLocalIssue = activeRoutingMode == ModelRoutingMode.LOCAL ||
                    initialDecision.reasonCode.startsWith("LOCAL_") ||
                    isCloudBlockedPolicy

                if (isWriteOrCapUnsupported) {
                    val detail = when (initialDecision.reasonCode) {
                        "LOCAL_CONTEXT_LIMIT_EXCEEDED" ->
                            if (isZh) "当前输入或上下文超出端侧模型容量限制，严格本地模式下未调用云端模型。请精简内容或新建对话。"
                            else "Input exceeds the on-device model context window. Strict Local Mode will not upload to Cloud. Shorten the message or start a new chat."
                        else ->
                            if (isZh) "当前处于本地模式，端侧模型暂不支持创建、修改、删除等写操作或高风险操作（${initialDecision.reasonCode}）。未执行任何写入，也未调用云端模型。"
                            else "On-device model does not currently support write/delete or high-risk operations (${initialDecision.reasonCode}). No changes were made and no cloud call was sent."
                    }
                    _lastError.value = detail
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.LOCAL_TASK_UNSUPPORTED, initialDecision.reasonCode)
                    _messages.value = _messages.value +
                        ChatUiMessage(isUser = true, text = text) +
                        ChatUiMessage(
                            isUser = false,
                            text = detail,
                            isError = true,
                            noticeCode = SessionNoticeCode.LOCAL_TASK_UNSUPPORTED,
                            noticeDetail = initialDecision.reasonCode,
                            modelSourceTarget = ExecutionRouteTarget.BLOCKED
                        )
                } else if (isCloudBlockedPolicy) {
                    val detail = if (isZh) {
                        "端侧模型暂不支持该任务，且当前模式未授权访问云端模型（${initialDecision.reasonCode}）。未执行写入，也未调用云端模型。"
                    } else {
                        "On-device model cannot handle this task and cloud access is disabled by current policy (${initialDecision.reasonCode}). No cloud call was made."
                    }
                    _lastError.value = detail
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_BLOCKED_BY_MODE, initialDecision.reasonCode)
                    _messages.value = _messages.value +
                        ChatUiMessage(isUser = true, text = text) +
                        ChatUiMessage(
                            isUser = false,
                            text = detail,
                            isError = true,
                            noticeCode = SessionNoticeCode.CLOUD_BLOCKED_BY_MODE,
                            noticeDetail = initialDecision.reasonCode,
                            modelSourceTarget = ExecutionRouteTarget.BLOCKED
                        )
                } else if (isLocalIssue) {
                    val detail = when {
                        initialDecision.reasonCode == "LOCAL_MODEL_NOT_INSTALLED" ->
                            if (isZh) "当前模式需要已安装的本地模型，请先在「设置 -> 本地模型」导入 .litertlm 模型文件。"
                            else "An installed on-device model is required for this mode. Import a .litertlm model in Settings -> Local Model."
                        initialDecision.reasonCode.startsWith("LOCAL_MODEL_NOT_READY") ->
                            if (isZh) "本地模型当前不可用（${initialDecision.reasonCode}），严格本地模式不会自动切到云端模型。"
                            else "On-device model is unavailable (${initialDecision.reasonCode}). Strict Local Mode will not fall back to Cloud."
                        else ->
                            if (isZh) "当前模式无法执行该请求（${initialDecision.reasonCode}）。"
                            else "Cannot execute request under current routing mode (${initialDecision.reasonCode})."
                    }
                    _lastError.value = detail
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.LOCAL_MODEL_UNAVAILABLE, initialDecision.reasonCode)
                } else {
                    _lastError.value = "Model API is not configured. Open Settings to configure Base URL, Model ID, and API Key."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MODEL_NOT_CONFIGURED)
                }
                return
            }
        }
        var provider: ModelProvider = selectedProvider
        var effectiveDecision: RoutingDecision = initialDecision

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
        val isInitialLocalProvider = provider.capabilities.kind == ModelProviderKind.LOCAL
        val priorSnapshot = synchronized(sessionHistory) {
            val valid = sessionHistory.filter { msg ->
                (msg.providerFingerprint == null || msg.providerFingerprint == provider.providerFingerprint) &&
                    !msg.oneTimeEgressScoped &&
                    !msg.oneTimeMemoryScoped &&
                    msg.egressProvenance.all { it.storageKey in liveGrants } &&
                    (msg.memoryProvenance.isEmpty() || verifyMemoryProvenanceTokensLiveSync(
                        tokens = msg.memoryProvenance,
                        providerFingerprint = provider.providerFingerprint,
                        isLocalProvider = isInitialLocalProvider
                    ))
            }
            if (valid.size != sessionHistory.size) {
                sessionHistory.clear()
                sessionHistory.addAll(valid)
            }
            valid.toList()
        }
        val priorMemoryProvenanceTokens: Set<String> = priorSnapshot
            .flatMapTo(LinkedHashSet()) { it.memoryProvenance }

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
            isStreaming = true,
            modelSourceTarget = effectiveDecision.target,
            modelSourceName = provider.modelId,
            routingFallbackReason = effectiveDecision.fallbackReasonCode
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

            // Phase 3.7.2: Bind immutable taskAuth for this entire run (both local & cloud phases)!
            activeCloudRevokedReason = null
            activeTaskAuth = taskAuth
            if (provider.capabilities.kind == ModelProviderKind.CLOUD) {
                activeCloudProvider = provider
                activeCloudOrigin = ModelRequestOrigin.FOREGROUND_CHAT
            } else {
                activeCloudProvider = null
                activeCloudOrigin = null
            }

            var memoryPayload = if (provider.capabilities.kind == ModelProviderKind.LOCAL) {
                resolveLocalOnDeviceMemoryContextForTurn(query = text)
            } else {
                resolveAuthorizedMemoryContextForTurn(
                    query = text,
                    providerName = provider.providerName,
                    providerFingerprint = provider.providerFingerprint
                )
            }
            var effectiveMemoryProvenanceTokens: Set<String> = priorMemoryProvenanceTokens + memoryPayload.provenanceTokens
            val priorMemIds = priorMemoryProvenanceTokens.mapTo(LinkedHashSet()) { parseMemoryTokenId(it) }
            activeRunMemoryIds = memoryPayload.usedMemories.mapTo(LinkedHashSet()) { it.memoryId } + priorMemIds
            val runOneTimeMemoryIds = if (memoryPayload.usedOneTimeGrant) {
                memoryPayload.usedMemories.map { it.memoryId }.toSet()
            } else {
                emptySet()
            }

            // Phase 3.7.1 & 3.7.2: Re-verify taskAuth + live policy RIGHT AFTER async confirmation before sending!
            val preRunCloudCheck = if (provider.capabilities.kind == ModelProviderKind.CLOUD && modelRoutingPolicy != null && taskAuth != null) {
                taskAuth.evaluateAgainst(
                    liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                    requestOrigin = ModelRequestOrigin.FOREGROUND_CHAT,
                    expectedProviderFingerprint = provider.providerFingerprint
                )
            } else {
                null
            }

            val combinedLivePolicyRecheck: (() -> String?)? = run {
                val isCloudProv = provider.capabilities.kind == ModelProviderKind.CLOUD
                val capturedFp = provider.providerFingerprint
                val memEntries = memoryPayload.usedMemories
                val priorTokensForRun = priorMemoryProvenanceTokens
                if (!isCloudProv && memEntries.isEmpty() && priorTokensForRun.isEmpty()) {
                    null
                } else {
                    {
                        val cloudDenial = if (isCloudProv && modelRoutingPolicy != null && taskAuth != null) {
                            taskAuth.evaluateAgainst(
                                liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                                requestOrigin = ModelRequestOrigin.FOREGROUND_CHAT,
                                expectedProviderFingerprint = capturedFp
                            ).takeIf { !it.allowed }?.reasonCode
                        } else {
                            null
                        }
                        cloudDenial ?: if (memEntries.isEmpty() && priorTokensForRun.isEmpty()) {
                            null
                        } else {
                            checkLiveForegroundMemoryValiditySync(
                                usedMemories = memEntries,
                                priorProvenanceTokens = priorTokensForRun,
                                oneTimeApprovedIds = runOneTimeMemoryIds,
                                providerFingerprint = capturedFp,
                                expectedRevocationEpoch = runStartRevocationEpoch,
                                isLocalProvider = !isCloudProv
                            )
                        }
                    }
                }
            }

            val capturedFpForPrior = provider.providerFingerprint
            val isLocalForPrior = provider.capabilities.kind == ModelProviderKind.LOCAL
            val runExecutionPolicy = AgentRunExecutionPolicy(
                readOnlyOnly = !provider.capabilities.supportsWriteTools,
                memoryContextBlock = memoryPayload.contextBlock.ifBlank { null },
                memoryProvenanceTokens = effectiveMemoryProvenanceTokens,
                usedOneTimeMemoryGrant = memoryPayload.usedOneTimeGrant,
                livePolicyRecheck = combinedLivePolicyRecheck,
                priorMemoryTokenValidator = { tokens ->
                    verifyMemoryProvenanceTokensLiveSync(
                        tokens = tokens,
                        providerFingerprint = capturedFpForPrior,
                        isLocalProvider = isLocalForPrior
                    )
                }
            )

            var result = if (preRunCloudCheck != null && !preRunCloudCheck.allowed) {
                activeCloudRevokedReason = preRunCloudCheck.reasonCode
                com.paos.agent.core.AgentRunResult(
                    runId = "revoked-${UUID.randomUUID().toString().take(8)}",
                    finalState = RunState.CANCELLED,
                    assistantMessage = null,
                    toolRecords = emptyList(),
                    errorMessage = "CLOUD_AUTH_REVOKED: ${preRunCloudCheck.reasonCode}"
                )
            } else {
                if (authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
                    runCatching { autoGrantLocalPermissionsForAutonomous?.invoke() }
                }
                runtime.executeRun(
                    userMessage = text,
                    priorMessages = priorSnapshot,
                    modelProvider = provider,
                    executionPolicy = runExecutionPolicy
                )
            }

            // Phase 3.7.2 Section 4 (P1-02): Safe On-Device -> Cloud fallback MUST satisfy BOTH:
            //   1. Immutable creation-time TaskAuthorizationContext ceiling (NO retroactive privilege expansion,
            //      NO post-revocation resurrection, NO silent provider/credential switch!)
            //   2. Current live ModelRoutingPolicy & network/side-effect gates!
            if (provider.capabilities.kind == ModelProviderKind.LOCAL &&
                result.finalState == RunState.FAILED &&
                sessionGeneration.get() == myGen
            ) {
                val livePolicySnap = modelRoutingPolicy?.currentSnapshot()
                val liveLocalCfg = localModelManager?.currentConfig()
                val liveRoutingMode = livePolicySnap?.routingMode
                    ?: liveLocalCfg?.routingMode
                    ?: ModelRoutingMode.CLOUD
                val liveAllowFallback = livePolicySnap?.allowCloudFallbackInLocalFirst
                    ?: (liveLocalCfg?.allowCloudFallbackInLocalFirst == true)
                val livePrivacyLocalOnly = livePolicySnap?.privacyRequiresLocalOnly
                    ?: (liveRoutingMode == ModelRoutingMode.LOCAL)
                val liveNetworkAvailable = networkConnectivityChecker?.isNetworkAvailable() ?: true

                // Step A: Enforce immutable creation-time task ceiling & sticky revocation FIRST!
                val taskCeilingCheck = if (taskAuth != null && livePolicySnap != null) {
                    taskAuth.evaluateAgainst(
                        liveSnapshot = livePolicySnap,
                        requestOrigin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                        expectedProviderFingerprint = taskAuth.context.boundProviderFingerprint
                    )
                } else {
                    null
                }
                val taskCeilingAllowsFallback = taskCeilingCheck == null || taskCeilingCheck.allowed

                val liveCloudProvider = if (taskCeilingAllowsFallback) {
                    modelConfigStore.buildProvider(
                        origin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                        expectedRevision = taskAuth?.context?.createdPolicyRevision ?: livePolicySnap?.revision,
                        policyOverride = modelRoutingPolicy,
                        taskAuthorization = taskAuth
                    )
                } else {
                    null
                }

                val fallbackEval = hybridModelRouter.evaluateFallbackAfterLocalFailure(
                    mode = liveRoutingMode,
                    allowCloudFallbackInLocalFirst = liveAllowFallback,
                    hadSideEffects = result.hadSideEffects,
                    hasUncertainWrite = result.hasUncertainWrite,
                    producedVisibleOutput = result.producedVisibleOutput,
                    privacyRequiresLocalOnly = livePrivacyLocalOnly,
                    cloudConfigured = liveCloudProvider != null,
                    networkAvailable = liveNetworkAvailable
                )
                val finalTaskCheck = if (taskCeilingAllowsFallback && fallbackEval.allowCloudFallback && liveCloudProvider != null && taskAuth != null && livePolicySnap != null) {
                    taskAuth.evaluateAgainst(
                        liveSnapshot = livePolicySnap,
                        requestOrigin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                        expectedProviderFingerprint = liveCloudProvider.providerFingerprint
                    )
                } else {
                    taskCeilingCheck
                }
                val policyPermitsFallback = taskCeilingAllowsFallback && (finalTaskCheck == null || finalTaskCheck.allowed)

                if (fallbackEval.allowCloudFallback && policyPermitsFallback && liveCloudProvider != null) {
                    val fallbackDecision = effectiveDecision.copy(
                        target = ExecutionRouteTarget.CLOUD_LLM,
                        selectedProviderLabel = "CLOUD_LLM",
                        actualModelName = liveCloudProvider.modelId,
                        didFallback = true,
                        fallbackReasonCode = fallbackEval.reasonCode
                    )
                    effectiveDecision = fallbackDecision
                    _lastRoutingDecision.value = fallbackDecision
                    provider = liveCloudProvider
                    activeCloudProvider = liveCloudProvider
                    activeCloudOrigin = ModelRequestOrigin.FOREGROUND_FALLBACK
                    synchronized(streamBufferLock) { streamTextBuffer.setLength(0) }
                    _liveToolSteps.value = emptyList()
                    activeEventRunId = null

                    // Re-evaluate memory authorization strictly for Cloud (never reuse local-only memories unapproved!)
                    memoryPayload = resolveAuthorizedMemoryContextForTurn(
                        query = text,
                        providerName = provider.providerName,
                        providerFingerprint = provider.providerFingerprint
                    )
                    // Never auto-upload local model history context when switching/falling back to cloud!
                    val cloudPrior = priorSnapshot.filter {
                        it.providerFingerprint == provider.providerFingerprint &&
                            (it.memoryProvenance.isEmpty() || verifyMemoryProvenanceTokensLiveSync(
                                tokens = it.memoryProvenance,
                                providerFingerprint = provider.providerFingerprint,
                                isLocalProvider = false
                            ))
                    }
                    val cloudPriorTokens = cloudPrior.flatMapTo(LinkedHashSet()) { it.memoryProvenance }
                    effectiveMemoryProvenanceTokens = cloudPriorTokens + memoryPayload.provenanceTokens
                    activeRunMemoryIds = memoryPayload.usedMemories.mapTo(LinkedHashSet()) { it.memoryId } +
                        cloudPriorTokens.mapTo(LinkedHashSet()) { parseMemoryTokenId(it) }
                    val cloudOneTimeIds = if (memoryPayload.usedOneTimeGrant) {
                        memoryPayload.usedMemories.map { it.memoryId }.toSet()
                    } else {
                        emptySet()
                    }

                    // Re-check taskAuth + live policy RIGHT AFTER async memory confirmation before calling Cloud!
                    val postPromptFallbackCheck = if (modelRoutingPolicy != null && taskAuth != null) {
                        taskAuth.evaluateAgainst(
                            liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                            requestOrigin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                            expectedProviderFingerprint = provider.providerFingerprint
                        )
                    } else {
                        null
                    }
                    if (postPromptFallbackCheck != null && !postPromptFallbackCheck.allowed) {
                        activeCloudRevokedReason = postPromptFallbackCheck.reasonCode
                        result = com.paos.agent.core.AgentRunResult(
                            runId = "revoked-fb-${UUID.randomUUID().toString().take(8)}",
                            finalState = RunState.CANCELLED,
                            assistantMessage = null,
                            toolRecords = emptyList(),
                            errorMessage = "CLOUD_AUTH_REVOKED: ${postPromptFallbackCheck.reasonCode}"
                        )
                    } else {
                        val fbFp = provider.providerFingerprint
                        val fbMemEntries = memoryPayload.usedMemories
                        val cloudCombinedRecheck: () -> String? = {
                            val cloudDenial = if (modelRoutingPolicy != null && taskAuth != null) {
                                taskAuth.evaluateAgainst(
                                    liveSnapshot = modelRoutingPolicy.currentSnapshot(),
                                    requestOrigin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                                    expectedProviderFingerprint = fbFp
                                ).takeIf { !it.allowed }?.reasonCode
                            } else {
                                null
                            }
                            cloudDenial ?: if (fbMemEntries.isEmpty() && cloudPriorTokens.isEmpty()) {
                                null
                            } else {
                                checkLiveForegroundMemoryValiditySync(
                                    usedMemories = fbMemEntries,
                                    priorProvenanceTokens = cloudPriorTokens,
                                    oneTimeApprovedIds = cloudOneTimeIds,
                                    providerFingerprint = fbFp,
                                    expectedRevocationEpoch = runStartRevocationEpoch,
                                    isLocalProvider = false
                                )
                            }
                        }
                        result = runtime.executeRun(
                            userMessage = text,
                            priorMessages = cloudPrior,
                            modelProvider = provider,
                            executionPolicy = AgentRunExecutionPolicy(
                                memoryContextBlock = memoryPayload.contextBlock.ifBlank { null },
                                memoryProvenanceTokens = effectiveMemoryProvenanceTokens,
                                usedOneTimeMemoryGrant = memoryPayload.usedOneTimeGrant,
                                livePolicyRecheck = cloudCombinedRecheck,
                                priorMemoryTokenValidator = { tokens ->
                                    verifyMemoryProvenanceTokensLiveSync(
                                        tokens = tokens,
                                        providerFingerprint = fbFp,
                                        isLocalProvider = false
                                    )
                                }
                            )
                        )
                    }
                } else {
                    val deniedFallbackReason = finalTaskCheck?.takeIf { !it.allowed }?.reasonCode
                        ?: fallbackEval.reasonCode
                    effectiveDecision = effectiveDecision.copy(fallbackReasonCode = deniedFallbackReason)
                    _lastRoutingDecision.value = effectiveDecision
                    if (finalTaskCheck != null && !finalTaskCheck.allowed) {
                        val isZh = isZhLocaleProvider()
                        val explanation = if (isZh) {
                            "当前任务的云端授权已失效，或该任务最初创建时未获得云端降级授权（$deniedFallbackReason）。为保护隐私未自动上传至云端，如需使用新设置请重新发起对话。"
                        } else {
                            "Cloud fallback denied: this task's cloud authorization expired/was revoked or was not granted when the task was created ($deniedFallbackReason). Start a new message to use updated settings."
                        }
                        result = result.copy(errorMessage = "${result.errorMessage.orEmpty()} | $explanation".trim(' ', '|'))
                    }
                }
            }

            streamFlushJob?.cancel()
            activeStreamMessageId = null
            activeStreamConversationId = null
            activeEventRunId = null
            activeRunMemoryIds = emptySet()

            val grantsStillValid = revocationEpoch.get() == runStartRevocationEpoch &&
                result.egressProvenanceUsed.all { it.storageKey in cloudEgressStore.grants.value }

            if (sessionGeneration.get() != myGen) {
                // Phase 3.6 Section 2.4: If revocation occurred, force-redact the placeholder with "" (zero partial residue!)
                sessionRepository?.let { repo ->
                    runCatching {
                        if (!grantsStillValid) {
                            repo.forceRedactMessage(convId, assistantMsgId)
                        } else {
                            repo.finalizeStreamingMessage(
                                conversationId = convId,
                                messageId = assistantMsgId,
                                terminalStatus = "CANCELLED",
                                partialContent = ""
                            )
                        }
                    }
                }
                return@launch
            }

            if (!grantsStillValid) {
                // Phase 3.6 Section 2.4: Any revocation during this run conservatively redacts derived or
                // unknown-provenance partial/final content instead of persisting it!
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
                    if (memoryPayload.usedMemories.isNotEmpty()) {
                        runCatching {
                            memoryManager?.repository?.touchLastUsed(memoryPayload.usedMemories.map { it.memoryId })
                        }
                    }
                    synchronized(sessionHistory) {
                        if (sessionGeneration.get() == myGen) {
                            // User's own prompt never derives from private tool/memory outputs, so never tag it
                            // with oneTimeEgressScoped / egressProvenance / memoryProvenance.
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.USER,
                                    content = text,
                                    providerFingerprint = provider.providerFingerprint
                                )
                            )
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.ASSISTANT,
                                    content = reply,
                                    providerFingerprint = provider.providerFingerprint,
                                    egressProvenance = result.egressProvenanceUsed,
                                    oneTimeEgressScoped = result.usedOneTimeEgress,
                                    memoryProvenance = effectiveMemoryProvenanceTokens,
                                    oneTimeMemoryScoped = memoryPayload.usedOneTimeGrant
                                )
                            )
                        }
                    }
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = reply,
                        toolRecords = result.toolRecords,
                        usedMemories = memoryPayload.usedMemories.map { mem ->
                            UsedMemoryUiRef(
                                memoryId = mem.memoryId,
                                subject = mem.subject,
                                category = mem.category.name,
                                revision = mem.revision
                            )
                        },
                        hasUncertainWrite = result.hasUncertainWrite,
                        isStreaming = false,
                        modelSourceTarget = effectiveDecision.target,
                        modelSourceName = provider.modelId,
                        routingFallbackReason = effectiveDecision.fallbackReasonCode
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
                        isCancelled = true,
                        modelSourceTarget = effectiveDecision.target,
                        modelSourceName = provider.modelId,
                        routingFallbackReason = effectiveDecision.fallbackReasonCode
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
                        isStreaming = false,
                        modelSourceTarget = effectiveDecision.target,
                        modelSourceName = provider.modelId,
                        routingFallbackReason = effectiveDecision.fallbackReasonCode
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
                        memoryProvenanceTokens = effectiveMemoryProvenanceTokens,
                        createConversationIfMissing = false
                    )
                }.onFailure { err ->
                    reportHistoryError("Failed to save assistant reply to encrypted history: ${err.message}")
                }
            }
            } finally {
                withContext(NonCancellable) {
                    activeTaskAuth?.let { modelRoutingPolicy?.cancelPermitsForTask(it.context.taskRunId, "RUN_FINISHED") }
                    activeCloudProvider = null
                    activeCloudOrigin = null
                    activeTaskAuth = null
                    activeRunMemoryIds = emptySet()
                    if (_messages.value.any { it.id == assistantMsgId && it.isStreaming }) {
                        _messages.value = _messages.value.map { msg ->
                            if (msg.id == assistantMsgId && msg.isStreaming) {
                                msg.copy(isStreaming = false, isCancelled = true)
                            } else {
                                msg
                            }
                        }
                    }
                    _pendingMemoryEgress.value?.let { pending ->
                        pending.deferred.complete(MemoryCloudEgressDecision.DENY)
                        _pendingMemoryEgress.value = null
                    }
                    if (revocationEpoch.get() != runStartRevocationEpoch) {
                        sessionRepository?.let { repo ->
                            runCatching { repo.forceRedactMessage(convId, assistantMsgId) }
                        }
                    }
                    lease.release()
                }
            }
        }
    }

    private fun handleLocalMemoryListQuery(userQuery: String) {
        val mgr = memoryManager ?: return
        val isZh = isZhLocaleProvider()
        val userMsg = ChatUiMessage(isUser = true, text = userQuery)
        _messages.value = _messages.value + userMsg
        scope.launch {
            val active = runCatching { mgr.repository.listActive() }.getOrElse { err ->
                reportHistoryError("Failed to read encrypted long-term memories: ${err.message}")
                return@launch
            }
            val reply = if (active.isEmpty()) {
                if (isZh) "当前没有已启用的长期记忆。您可以在「设置 -> 长期记忆」中手动添加，或在聊天中对我说“记住……”。"
                else "You currently have no active long-term memories. Add one in Settings -> Memory or say \"Remember that...\" in chat."
            } else {
                val lines = active.mapIndexed { idx, mem ->
                    "${idx + 1}. [${mem.category.name}] ${mem.subject}：${mem.content}"
                }
                if (isZh) {
                    "已从本机加密记忆库查询到 ${active.size} 条有效记忆（未调用云端模型）：\n${lines.joinToString("\n")}"
                } else {
                    "Found ${active.size} active local encrypted memory entry/entries (no cloud model called):\n${lines.joinToString("\n")}"
                }
            }
            _lastRoutingDecision.value = RoutingDecision(
                requestedMode = localModelManager?.currentConfig()?.routingMode ?: ModelRoutingMode.CLOUD,
                target = ExecutionRouteTarget.LOCAL_RULE,
                selectedProviderLabel = "LOCAL_RULE",
                actualModelName = "LocalRule",
                complexity = TaskComplexity.SIMPLE_READ_TOOL,
                reasonCode = "LOCAL_MEMORY_QUERY_RULE",
                networkAvailable = networkConnectivityChecker?.isNetworkAvailable() ?: true,
                localModelState = localModelManager?.status?.value?.toModelAvailabilityState() ?: ModelAvailabilityState.NOT_INSTALLED,
                cloudConfigured = modelConfigStore.state.value.isReady
            )
            _messages.value = _messages.value + ChatUiMessage(
                isUser = false,
                text = reply,
                modelSourceTarget = ExecutionRouteTarget.LOCAL_RULE,
                modelSourceName = "LocalRule"
            )
        }
    }

    private fun handleExplicitMemoryInstruction(userQuery: String, candidate: MemoryCandidate) {
        val mgr = memoryManager ?: return
        val isZh = isZhLocaleProvider()
        val secretCheck = MemorySecretGuard.checkCandidate(candidate)
        if (!secretCheck.allowed) {
            val errText = if (isZh) {
                "为保障隐私安全，API Key、密码、验证码或金融凭证不能保存到长期记忆（${secretCheck.reasonCode}）。"
            } else {
                "For security, API keys, passwords, verification codes, and financial credentials cannot be saved to long-term memory (${secretCheck.reasonCode})."
            }
            _lastError.value = errText
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.MEMORY_SECRET_REJECTED, secretCheck.reasonCode)
            _messages.value = _messages.value +
                ChatUiMessage(isUser = true, text = userQuery) +
                ChatUiMessage(isUser = false, text = errText, isError = true, noticeCode = SessionNoticeCode.MEMORY_SECRET_REJECTED)
            return
        }
        _messages.value = _messages.value +
            ChatUiMessage(isUser = true, text = userQuery) +
            ChatUiMessage(
                isUser = false,
                text = if (isZh) {
                    "已识别为长期记忆候选（主题：${candidate.subject}）。请在弹窗中确认后保存，未经确认不会写入记忆库。"
                } else {
                    "Prepared a long-term memory draft (Subject: ${candidate.subject}). Please review and confirm in the dialog before saving."
                },
                noticeCode = SessionNoticeCode.MEMORY_CANDIDATE_PROMPT
            )
        scope.launch {
            val existing = runCatching { mgr.repository.listActive() }.getOrDefault(emptyList())
            val conflicts = MemoryExtractor.detectConflicts(candidate, existing)
            _pendingMemoryCandidate.value = PendingMemoryCandidateUi(candidate, conflicts)
        }
    }

    /**
     * Resolves relevant local long-term memories strictly for ON-DEVICE inference.
     * Respects global memoryEnabled toggle and active memory status, with ZERO cloud transmission
     * and NO cloud egress confirmation prompt because nothing leaves the device.
     */
    private suspend fun resolveLocalOnDeviceMemoryContextForTurn(query: String): MemoryContextPayload {
        val mgr = memoryManager ?: return MemoryContextPayload.EMPTY
        if (memorySettingsStore?.memoryEnabled?.value == false) return MemoryContextPayload.EMPTY
        val activeEntries = runCatching { mgr.repository.listActive() }.getOrElse { return MemoryContextPayload.EMPTY }
        if (activeEntries.isEmpty()) return MemoryContextPayload.EMPTY
        val retrieved = mgr.retriever.retrieve(query = query, candidates = activeEntries)
        if (retrieved.isEmpty()) return MemoryContextPayload.EMPTY
        return mgr.contextBuilder.build(
            authorizedMemories = retrieved.map { it.entry },
            usedGrantIds = emptySet(),
            usedOneTimeGrant = false
        )
    }

    private suspend fun resolveAuthorizedMemoryContextForTurn(
        query: String,
        providerName: String,
        providerFingerprint: String
    ): MemoryContextPayload {
        val mgr = memoryManager ?: return MemoryContextPayload.EMPTY
        if (memorySettingsStore?.memoryEnabled?.value == false) return MemoryContextPayload.EMPTY

        val activeEntries = runCatching { mgr.repository.listActive() }.getOrElse { return MemoryContextPayload.EMPTY }
        if (activeEntries.isEmpty()) return MemoryContextPayload.EMPTY

        val retrieved = mgr.retriever.retrieve(query = query, candidates = activeEntries)
        if (retrieved.isEmpty()) return MemoryContextPayload.EMPTY

        val allGrants = runCatching { mgr.repository.listAllGrants() }.getOrDefault(emptyList())
        val access = mgr.policy.evaluateForegroundCloudAccess(
            retrieved = retrieved.map { it.entry },
            providerFingerprint = providerFingerprint,
            grants = allGrants
        )

        val authorized = access.authorized.toMutableList()
        val usedGrantIds = access.usedGrantIds.toMutableSet()
        var usedOneTime = access.usedOneTimeGrant

        if (access.requiringConfirmation.isNotEmpty()) {
            if (authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS) {
                // Phase 3.8.2 Sections 2.5 & 3:
                // - Run-scoped ALLOW_ONCE only (never creates permanent memory cloud grants).
                // - Respects user revocation overrides, MemorySecretGuard, SENSITIVE restriction, and revision checks.
                val nowForAuto = System.currentTimeMillis()
                for (mem in access.requiringConfirmation) {
                    if (autonomousGrantLedger?.isMemoryCloudRevokedByUser(mem.memoryId, providerFingerprint) == true) {
                        continue
                    }
                    val live = runCatching { mgr.repository.getById(mem.memoryId) }.getOrNull() ?: continue
                    if (!live.isActiveAt(nowForAuto)) continue
                    if (live.revision != mem.revision) continue
                    if (live.dataClassification == com.paos.protocol.DataClassification.SENSITIVE) continue
                    if (!MemorySecretGuard.checkEntry(live).allowed) continue
                    authorized.add(live)
                    usedOneTime = true
                }
            } else {
                val deferred = CompletableDeferred<MemoryCloudEgressDecision>()
                _pendingMemoryEgress.value = PendingMemoryEgressUi(
                    providerName = providerName,
                    providerFingerprint = providerFingerprint,
                    memories = access.requiringConfirmation,
                    deferred = deferred
                )
                val decision = try {
                    deferred.await()
                } finally {
                    if (_pendingMemoryEgress.value?.deferred === deferred) {
                        _pendingMemoryEgress.value = null
                    }
                }
                val nowAfterPrompt = System.currentTimeMillis()
                when (decision) {
                    MemoryCloudEgressDecision.ALLOW_ONCE -> {
                        // Phase 3.8.1 Section 6.2: Re-verify live entry + exact revision after confirmation!
                        // If the memory was edited/disabled/deleted while the dialog was open, DO NOT send!
                        for (mem in access.requiringConfirmation) {
                            val live = runCatching { mgr.repository.getById(mem.memoryId) }.getOrNull() ?: continue
                            if (!live.isActiveAt(nowAfterPrompt)) continue
                            if (live.revision != mem.revision) continue
                            if (live.dataClassification == com.paos.protocol.DataClassification.SENSITIVE) continue
                            if (!MemorySecretGuard.checkEntry(live).allowed) continue
                            authorized.add(live)
                            usedOneTime = true
                        }
                    }
                    MemoryCloudEgressDecision.ALLOW_PERSISTENT -> {
                        for (mem in access.requiringConfirmation) {
                            val savedGrant = mgr.grantForegroundCloudAccess(
                                memoryId = mem.memoryId,
                                providerFingerprint = providerFingerprint,
                                oneTimeOnly = false,
                                expectedRevision = mem.revision,
                                nowEpochMs = nowAfterPrompt
                            ).getOrNull()
                            if (savedGrant != null) {
                                autonomousGrantLedger?.recordUserMemoryCloudGranted(mem.memoryId, providerFingerprint)
                                authorized.add(mem)
                                usedGrantIds.add(savedGrant.grantId)
                            }
                        }
                    }
                    MemoryCloudEgressDecision.DENY -> Unit
                }
            }
        }

        if (authorized.isEmpty()) return MemoryContextPayload.EMPTY
        return mgr.contextBuilder.build(
            authorizedMemories = authorized,
            usedGrantIds = usedGrantIds,
            usedOneTimeGrant = usedOneTime
        )
    }

    private fun parseMemoryTokenId(token: String): String = token.substringBefore(":r")

    private fun parseMemoryTokenRevision(token: String): Int? =
        token.substringAfter(":r", "").toIntOrNull()

    /**
     * Phase 3.8.1 Section 6.1 & 6.2:
     * Live verification of memory provenance tokens (`"memoryId:rN"`) before reusing ANY
     * prior conversation turn in model context.
     * - For CLOUD models: requires global memory enabled, live entry ACTIVE, exact revision match,
     *   non-SENSITIVE, secret-guard clean, AND an active `FOREGROUND_CLOUD` grant bound to
     *   `(memoryId, revision, providerFingerprint)`.
     * - For LOCAL models: requires global memory enabled, live entry ACTIVE, exact revision match.
     */
    private fun verifyMemoryProvenanceTokensLiveSync(
        tokens: Set<String>,
        providerFingerprint: String,
        isLocalProvider: Boolean
    ): Boolean {
        if (tokens.isEmpty()) return true
        if (memorySettingsStore?.memoryEnabled?.value == false) return false
        val mgr = memoryManager ?: return false
        return runBlocking {
            val now = System.currentTimeMillis()
            val grants = if (isLocalProvider) emptyList() else runCatching { mgr.repository.listAllGrants() }.getOrElse { return@runBlocking false }
            for (tok in tokens) {
                val memId = parseMemoryTokenId(tok)
                val rev = parseMemoryTokenRevision(tok) ?: return@runBlocking false
                val live = runCatching { mgr.repository.getById(memId) }.getOrNull() ?: return@runBlocking false
                if (!live.isActiveAt(now)) return@runBlocking false
                if (live.revision != rev) return@runBlocking false
                if (!MemorySecretGuard.checkEntry(live).allowed) return@runBlocking false
                if (!isLocalProvider) {
                    if (live.dataClassification == com.paos.protocol.DataClassification.SENSITIVE) return@runBlocking false
                    val granted = grants.any { g ->
                        g.enabled &&
                            g.scope == com.paos.memory.MemoryGrantScope.FOREGROUND_CLOUD &&
                            g.memoryId == live.memoryId &&
                            g.memoryRevision == live.revision &&
                            g.providerFingerprint == providerFingerprint &&
                            !g.oneTimeOnly
                    }
                    if (!granted) return@runBlocking false
                }
            }
            true
        }
    }

    private fun checkLiveForegroundMemoryValiditySync(
        usedMemories: List<MemoryEntry>,
        priorProvenanceTokens: Set<String> = emptySet(),
        oneTimeApprovedIds: Set<String>,
        providerFingerprint: String,
        expectedRevocationEpoch: Long,
        isLocalProvider: Boolean = false
    ): String? {
        if (revocationEpoch.get() != expectedRevocationEpoch) return "MEMORY_REVOKED_OR_MODIFIED"
        if (memorySettingsStore?.memoryEnabled?.value == false) return "MEMORY_GLOBALLY_DISABLED"
        val mgr = memoryManager ?: return "MEMORY_MANAGER_UNAVAILABLE"
        return runBlocking {
            val grants = if (isLocalProvider) emptyList() else mgr.repository.listAllGrants()
            val now = System.currentTimeMillis()
            for (mem in usedMemories) {
                val live = mgr.repository.getById(mem.memoryId) ?: return@runBlocking "MEMORY_DELETED:${mem.memoryId}"
                if (!live.isActiveAt(now)) return@runBlocking "MEMORY_DISABLED:${mem.memoryId}"
                if (live.revision != mem.revision) return@runBlocking "MEMORY_REVISION_CHANGED:${mem.memoryId}"
                if (isLocalProvider || mem.memoryId in oneTimeApprovedIds) continue
                val stillGranted = grants.any { g ->
                    g.enabled &&
                        g.scope == com.paos.memory.MemoryGrantScope.FOREGROUND_CLOUD &&
                        g.memoryId == live.memoryId &&
                        g.memoryRevision == live.revision &&
                        g.providerFingerprint == providerFingerprint
                }
                if (!stillGranted) return@runBlocking "MEMORY_GRANT_REVOKED:${mem.memoryId}"
            }
            if (priorProvenanceTokens.isNotEmpty()) {
                for (tok in priorProvenanceTokens) {
                    val memId = parseMemoryTokenId(tok)
                    val rev = parseMemoryTokenRevision(tok) ?: return@runBlocking "PRIOR_MEMORY_INVALID_TOKEN:$tok"
                    val live = mgr.repository.getById(memId) ?: return@runBlocking "PRIOR_MEMORY_DELETED:$memId"
                    if (!live.isActiveAt(now)) return@runBlocking "PRIOR_MEMORY_DISABLED:$memId"
                    if (live.revision != rev) return@runBlocking "PRIOR_MEMORY_REVISION_CHANGED:$memId"
                    if (isLocalProvider) continue
                    val stillGranted = grants.any { g ->
                        g.enabled &&
                            g.scope == com.paos.memory.MemoryGrantScope.FOREGROUND_CLOUD &&
                            g.memoryId == live.memoryId &&
                            g.memoryRevision == live.revision &&
                            g.providerFingerprint == providerFingerprint &&
                            !g.oneTimeOnly
                    }
                    if (!stillGranted) return@runBlocking "PRIOR_MEMORY_GRANT_REVOKED:$memId"
                }
            }
            null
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

    fun stopActiveRun() = stopActiveRunInternal(redactedByRevocation = false)

    private fun stopActiveRunInternal(redactedByRevocation: Boolean) {
        val currentRunId = runtime.status.value.runId
        if (currentRunId != null) {
            interactionCoordinator.rejectActiveApprovalForRun(currentRunId)
        }
        _pendingEgress.value?.let { pending ->
            pending.deferred.complete(CloudEgressPromptDecision.DENY)
            _pendingEgress.value = null
        }
        _pendingMemoryEgress.value?.let { pending ->
            pending.deferred.complete(MemoryCloudEgressDecision.DENY)
            _pendingMemoryEgress.value = null
        }
        streamFlushJob?.cancel()
        activeCloudProvider?.cancelActiveRequest()
        localModelProvider?.cancelActiveRequest()
        if (!redactedByRevocation) {
            finalizeActiveStreamingMessageInStorage("CANCELLED")
        }
        activeJob?.cancel()
    }

    fun resolveApproval(approved: Boolean) = interactionCoordinator.resolveApproval(approved)

    fun resolveCrossDeviceEgress(allowOnce: Boolean) = interactionCoordinator.resolveCrossDeviceEgress(allowOnce)

    fun resolveCloudEgress(allowOnce: Boolean) {
        resolveCloudEgress(
            if (allowOnce) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
        )
    }

    fun resolveCloudEgress(decision: CloudEgressPromptDecision) {
        val pending = _pendingEgress.value ?: return
        _pendingEgress.value = null
        if (decision == CloudEgressPromptDecision.ALLOW_ALWAYS &&
            pending.request.dataScope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY
        ) {
            val fp = pending.request.providerFingerprint.ifBlank {
                activeCloudProvider?.providerFingerprint
                    ?: modelConfigStore.state.value.config?.computeFingerprint().orEmpty()
            }
            if (fp.isNotBlank()) {
                autonomousGrantLedger?.recordUserCloudEgressGranted(
                    appGrantScopeKey = pending.request.trustRef.grantScopeKey,
                    providerFingerprint = fp,
                    scope = pending.request.dataScope
                )
            }
        }
        pending.deferred.complete(decision)
    }

    fun retryPendingWriteWithSameKey(cancelBackgroundIfRunning: Boolean = false) {
        val retry = pendingWriteRetry.value ?: return
        if (activeJob?.isActive == true) return
        if (runCoordinator.isBackgroundTaskRunning() && !cancelBackgroundIfRunning) {
            val activeLabel = runCoordinator.activeRun.value?.label
            _lastError.value = "A scheduled background task (${activeLabel ?: "task"}) is running. Cancel it before retrying."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, activeLabel)
            return
        }
        val myGen = sessionGeneration.get()
        activeJob = scope.launch {
            if (cancelBackgroundIfRunning && runCoordinator.isBackgroundTaskRunning()) {
                runCoordinator.cancelActiveBackgroundTask()
            }
            val leaseId = "safe-retry-${UUID.randomUUID().toString().take(10)}"
            val acquired = runCoordinator.tryAcquire(
                leaseId = leaseId,
                kind = CoordinatedRunKind.MANUAL_CHAT,
                label = "Safe Retry: ${retry.aapToolName}",
                job = activeJob
            )
            if (acquired !is RunAcquireResult.Acquired) {
                val busyLabel = (acquired as? RunAcquireResult.Busy)?.activeRun?.label
                if (sessionGeneration.get() == myGen) {
                    _lastError.value = "Another task (${busyLabel ?: "task"}) is currently running."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, busyLabel)
                }
                return@launch
            }
            val lease = acquired.lease
            try {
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
            } finally {
                withContext(NonCancellable) {
                    lease.release()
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
