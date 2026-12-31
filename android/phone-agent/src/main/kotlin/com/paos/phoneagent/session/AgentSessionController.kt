package com.paos.phoneagent.session

import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentRunEvent
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRunStatusSnapshot
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudEgressClassifier
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ForegroundCloudEgress
import com.paos.agent.core.HybridModelRouter
import com.paos.agent.core.InMemoryCloudEgressStore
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
import com.paos.expense.EntryIntent
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.agent.core.TaskComplexity
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.agent.core.autonomous.AutonomousExecutionBudgetConfig
import com.paos.agent.core.autonomous.AutonomousExecutionResult
import com.paos.agent.core.autonomous.AutonomousOperationLedger
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.BudgetExtension
import com.paos.agent.core.autonomous.BusinessObjectReference
import com.paos.agent.core.autonomous.ClarificationMatcher
import com.paos.agent.core.autonomous.ClarificationReplyIntent
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.StepArtifactManager
import com.paos.agent.core.autonomous.TaskCheckpointSink
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCandidate
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryConflict
import com.paos.memory.MemoryConflictResolution
import com.paos.memory.MemoryContextPayload
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryExtractor
import com.paos.memory.MemoryGrantScope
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
import com.paos.phoneagent.security.PermissionCoordinator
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
    CLOUD_GRANT_FAILED,
    CLOUD_GRANT_SAVED,
    CLOUD_BLOCKED_BY_MODE,
    LOCAL_TASK_UNSUPPORTED,
    CHECKPOINT_SAVE_FAILED,
    CHECKPOINT_UNAVAILABLE,
    CHECKPOINT_RESUME_BLOCKED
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

// A prepare receipt confirms only the handoff. Do not let a generated summary
// turn it into a claim that the user has finished the action in the target app.
internal fun List<ToolExecutionRecord>.pendingHandoff() = lastOrNull { it.sideEffect != com.paos.protocol.SideEffect.READ_ONLY }?.takeIf {
    it.deviceId == com.paos.gateway.TrustedAppIdentity.LOCAL_DEVICE_ID &&
        !it.outcomeUncertain &&
        it.status in setOf("SUCCESS", "REPLAYED", "SUCCESS_EGRESS_DENIED") &&
        it.verifiedBusinessFields["status"] in setOf("PENDING_HANDOFF", "WAITING_FOREGROUND") && it.businessObjectId != null
}

internal fun ToolExecutionRecord.handoffMessage(zh: Boolean): String {
    val reference = if (cloudEgressBlocked) "" else " ($businessObjectId)"
    if (verifiedBusinessFields["status"] == "WAITING_FOREGROUND")
        return if (zh) "$appName 已收到任务$reference 的请求，请打开应用查看执行和验证结果。"
        else "$appName received the request for task$reference. Open the app to check execution and verification."
    return if (zh) "$appName 已准备好任务$reference，请打开应用继续。任务尚未完成。"
        else "$appName prepared the task$reference. Open the app to finish it."
}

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

/**
 * Phase 3.9 real-time event-driven Plan step UI model (strictly reflects actual execution events).
 */
data class AutonomousPlanStepUi(
    val stepId: String,
    val title: String,
    val status: PlanStepStatus = PlanStepStatus.PENDING,
    val durationMs: Long = 0L,
    val reasonCode: String? = null
)

/**
 * Phase 3.9 real-time event-driven Autonomous Plan Card UI state.
 * Never displays hidden reasoning, raw private tool arguments, or API keys.
 */
data class ActiveAutonomousPlanUi(
    val taskId: String,
    val planId: String,
    val planRevision: Int,
    val goalSummary: String,
    val steps: List<AutonomousPlanStepUi>,
    val replanCount: Int = 0,
    val lastReplanReason: String? = null,
    val verificationStatus: GoalVerificationStatus? = null,
    val verifiedEvidenceCount: Int = 0,
    val unverifiedReason: String? = null,
    val isRunning: Boolean = true,
    val budgetExhaustedKind: String? = null
) {
    val completedCount: Int
        get() = steps.count { it.status == PlanStepStatus.COMPLETED || it.status == PlanStepStatus.SKIPPED }
}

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
    private val autonomousGrantLedger: AutonomousGrantLedger? = null,
    private val permissionCoordinator: PermissionCoordinator? = null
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

    @Volatile
    internal var dispatchTestHooks: CloudDispatchTestHooks? = null

    internal suspend fun awaitActiveRunForTests() { activeJob?.join() }

    private val _cloudGrantNotice = MutableStateFlow<SessionNoticeCode?>(null)
    val cloudGrantNotice = _cloudGrantNotice.asStateFlow()

    fun clearCloudGrantNotice() { _cloudGrantNotice.value = null }

    private fun reportGrantResult(saved: Boolean) {
        _cloudGrantNotice.value = if (saved) SessionNoticeCode.CLOUD_GRANT_SAVED else SessionNoticeCode.CLOUD_GRANT_FAILED
    }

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

    /** Phase 3.9: Event-driven Autonomous Plan Card state (null for Fast Path direct turns). */
    private val _activePlanUi = MutableStateFlow<ActiveAutonomousPlanUi?>(null)
    val activePlanUi: StateFlow<ActiveAutonomousPlanUi?> = _activePlanUi.asStateFlow()

    /** Phase 3.9: Latest encrypted resumable checkpoint on disk (requires explicit user Resume). */
    private val _recoverableCheckpoint = MutableStateFlow<AutonomousTaskCheckpoint?>(null)
    val recoverableCheckpoint: StateFlow<AutonomousTaskCheckpoint?> = _recoverableCheckpoint.asStateFlow()

    /** Phase 3.9: Last autonomous execution summary (useful for diagnostics & E2E verification). */
    private val _lastAutonomousResult = MutableStateFlow<AutonomousExecutionResult?>(null)
    val lastAutonomousResult: StateFlow<AutonomousExecutionResult?> = _lastAutonomousResult.asStateFlow()

    val entryEditor get() = interactionCoordinator.entryEditor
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
    /** Phase 3.10 Section 6: Privacy-safe, session-scoped recent verified business object refs (cleared on New Chat/provider switch/revocation). */
    private val recentBusinessObjects = mutableListOf<BusinessObjectReference>()
    private val sessionGeneration = AtomicLong(0L)

    private val providerBindingLock = Any()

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

    // Keep legacy fixtures usable without ever treating a production store as a trusted ledger.
    private val inMemoryFixture = autonomousGrantLedger == null && cloudEgressStore is InMemoryCloudEgressStore &&
        (memoryManager == null || memoryManager.repository is InMemoryMemoryRepository)

    private fun ledgerDenial(epoch: Long?): String? = when {
        inMemoryFixture -> null
        autonomousGrantLedger == null || epoch == null -> "GRANT_LEDGER_UNAVAILABLE"
        else -> autonomousGrantLedger.runDenialReason(epoch)
    }

    /** Exists only for a single provider phase. Nothing in these sets is a durable permission. */
    private inner class CloudRun(
        val fingerprint: String,
        val epoch: Long?,
        private val generation: Long,
        private val startedAutonomous: Boolean,
        private val taskAuth: TaskAuthorizationHandle?,
        private val origin: ModelRequestOrigin
    ) : ForegroundCloudEgress {
        private val manual = mutableSetOf<CloudEgressGrantKey>()
        private val automatic = mutableSetOf<CloudEgressGrantKey>()
        val manualMemory = mutableSetOf<String>()
        val automaticMemory = mutableSetOf<String>()

        fun autonomous() = startedAutonomous && authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS

        fun denial(): String? {
            if (generation != sessionGeneration.get() || fingerprint.isBlank() ||
                modelConfigStore.state.value.config?.computeFingerprint() != fingerprint
            ) return "PROVIDER_CHANGED"
            if (modelRoutingPolicy != null && taskAuth != null) {
                val gate = taskAuth.evaluateAgainst(modelRoutingPolicy.currentSnapshot(), origin, fingerprint)
                if (!gate.allowed) return gate.reasonCode
            }
            return ledgerDenial(epoch)
        }

        override fun allowsPersistent(key: CloudEgressGrantKey): Boolean =
            key.providerFingerprint == fingerprint && key.dataScope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY &&
                cloudEgressStore.isAllowed(key.appGrantScopeKey, fingerprint, key.dataScope) &&
                autonomousGrantLedger?.allowsPersistentCloud(key.appGrantScopeKey, fingerprint, key.dataScope) != false &&
                denial() == null

        private fun canAuto(key: CloudEgressGrantKey): Boolean = autonomous() &&
            key.dataScope != CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY &&
            !cloudEgressStore.isAllowed(key.appGrantScopeKey, fingerprint, key.dataScope) &&
            autonomousGrantLedger?.canAutoCloud(key.appGrantScopeKey, fingerprint, key.dataScope) != false

        override fun allowsOnce(key: CloudEgressGrantKey): Boolean = key.providerFingerprint == fingerprint &&
            (key in manual || (key in automatic && canAuto(key))) && denial() == null

        fun allowsMemory(entry: MemoryEntry): Boolean =
            autonomousGrantLedger?.allowsPersistentMemory(entry.memoryId, entry.revision, fingerprint) != false &&
                denial() == null

        fun canAutoMemory(entry: MemoryEntry): Boolean = autonomous() &&
            autonomousGrantLedger?.canAutoMemory(entry.memoryId, entry.revision, fingerprint) != false && denial() == null

        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
            if (request.providerFingerprint != fingerprint || denial() != null) return CloudEgressPromptDecision.DENY
            val key = CloudEgressGrantKey(request.trustRef.grantScopeKey, fingerprint, request.dataScope)
            if (canAuto(key)) {
                automatic.add(key)
                return CloudEgressPromptDecision.ALLOW_ONCE
            }
            val deferred = CompletableDeferred<CloudEgressPromptDecision>()
            _pendingEgress.value = PendingEgressUi(request, deferred)
            val decision = try {
                deferred.await()
            } finally {
                if (_pendingEgress.value?.deferred === deferred) {
                    _pendingEgress.value = null
                }
            }
            currentCoroutineContext().ensureActive()
            if (decision == CloudEgressPromptDecision.ALLOW_ALWAYS) {
                val saved = runCatching {
                    if (denial() != null || key.dataScope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) return@runCatching false
                    if (inMemoryFixture) {
                        cloudEgressStore.grant(key.appGrantScopeKey, fingerprint, key.dataScope)
                    } else {
                        val coordinator = permissionCoordinator ?: return@runCatching false
                        coordinator.setCloud(
                            key.appGrantScopeKey, fingerprint, key.dataScope, true, expectedEpoch = epoch
                        ).getOrThrow()
                    }
                    allowsPersistent(key)
                }.getOrDefault(false)
                reportGrantResult(saved)
                if (!saved) return CloudEgressPromptDecision.DENY
            } else if (decision == CloudEgressPromptDecision.ALLOW_ONCE && denial() == null) {
                manual.add(key)
            }
            return decision
        }
    }

    private val runtime = sharedRuntime ?: AgentRuntime(
        secureExecutor = secureToolExecutor,
        cloudEgressStore = cloudEgressStore,
        requireCloudPolicy = !inMemoryFixture,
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
    val autonomousOperationLedger: AutonomousOperationLedger =
        sessionRepository?.createOperationLedger() ?: InMemoryAutonomousOperationLedger()
    val autonomousOrchestrator: AutonomousTaskOrchestrator = AutonomousTaskOrchestrator(
        runtime = runtime,
        operationLedger = autonomousOperationLedger
    )
    val runStatus: StateFlow<AgentRunStatusSnapshot> = runtime.status
    val runEvents: SharedFlow<AgentRunEvent> = runtime.events
    val restoredPendingWrite: StateFlow<PersistedPendingWriteSummary?> = runtime.unresolvedWriteSummary
    val activeCoordinatedRun: StateFlow<CoordinatedActiveRun?> = runCoordinator.activeRun

    init {
        // Cold-startup recovery: mark any previously-streaming rows & in-progress checkpoints as INTERRUPTED (never auto-resume!)
        sessionRepository?.let { repo ->
            scope.launch {
                runCatching {
                    repo.markInterruptedOnStartup()
                    _recoverableCheckpoint.value = repo.loadLatestResumableCheckpoint()
                }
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
                synchronized(providerBindingLock) {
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
                _activePlanUi.value = _activePlanUi.value?.copy(isRunning = false)
            }
            is AgentRunEvent.RunWaitingHandoff -> {
                flushStreamingUiNow(currentGen)
                _activePlanUi.value = _activePlanUi.value?.copy(
                    verificationStatus = GoalVerificationStatus.WAITING_HANDOFF,
                    isRunning = false
                )
            }
            is AgentRunEvent.PlanStepPaused -> {
                val parsed = runCatching { PlanStepStatus.valueOf(event.status) }.getOrDefault(PlanStepStatus.WAITING_HANDOFF)
                updateActivePlanStep(event.stepId) {
                    it.copy(status = parsed, reasonCode = event.reasonCode)
                }
                _activePlanUi.value = _activePlanUi.value?.copy(
                    verificationStatus = if (parsed == PlanStepStatus.WAITING_HANDOFF) {
                        GoalVerificationStatus.WAITING_HANDOFF
                    } else {
                        GoalVerificationStatus.WAITING_USER
                    },
                    isRunning = false
                )
            }
            is AgentRunEvent.TaskRouted,
            is AgentRunEvent.TaskEscalatedToSlowPath,
            is AgentRunEvent.PlanValidated,
            is AgentRunEvent.TaskCheckpointSaved -> Unit
            is AgentRunEvent.PlanCreated -> {
                val steps = event.stepIds.mapIndexed { idx, stepId ->
                    AutonomousPlanStepUi(
                        stepId = stepId,
                        title = event.stepTitles.getOrElse(idx) { stepId },
                        status = PlanStepStatus.PENDING
                    )
                }
                _activePlanUi.value = ActiveAutonomousPlanUi(
                    taskId = event.taskId,
                    planId = event.planId,
                    planRevision = event.planRevision,
                    goalSummary = event.goalSummary,
                    steps = steps,
                    isRunning = true
                )
            }
            is AgentRunEvent.PlanReplanned -> {
                val prevById = _activePlanUi.value?.steps?.associateBy { it.stepId }.orEmpty()
                val updatedSteps = event.stepIds.mapIndexed { idx, stepId ->
                    val prev = prevById[stepId]
                    if (prev != null && prev.status == PlanStepStatus.COMPLETED) {
                        prev
                    } else {
                        AutonomousPlanStepUi(
                            stepId = stepId,
                            title = event.stepTitles.getOrElse(idx) { stepId },
                            status = PlanStepStatus.PENDING
                        )
                    }
                }
                val current = _activePlanUi.value
                _activePlanUi.value = ActiveAutonomousPlanUi(
                    taskId = event.taskId,
                    planId = event.planId,
                    planRevision = event.newPlanRevision,
                    goalSummary = current?.goalSummary.orEmpty(),
                    steps = updatedSteps,
                    replanCount = event.replanCount,
                    lastReplanReason = event.reasonCode,
                    isRunning = true
                )
            }
            is AgentRunEvent.PlanStepStarted -> {
                updateActivePlanStep(event.stepId) {
                    it.copy(status = PlanStepStatus.IN_PROGRESS, reasonCode = null)
                }
            }
            is AgentRunEvent.PlanStepCompleted -> {
                val parsed = runCatching { PlanStepStatus.valueOf(event.status) }.getOrDefault(PlanStepStatus.COMPLETED)
                updateActivePlanStep(event.stepId) {
                    it.copy(status = parsed, durationMs = event.durationMs, reasonCode = null)
                }
            }
            is AgentRunEvent.PlanStepFailed -> {
                val failedStatus = if (event.reasonCode == "DENIED_PERMISSION" || event.reasonCode == "USER_REJECTED" || event.reasonCode == "OUTCOME_UNKNOWN") {
                    PlanStepStatus.BLOCKED
                } else {
                    PlanStepStatus.FAILED
                }
                updateActivePlanStep(event.stepId) {
                    it.copy(status = failedStatus, reasonCode = event.reasonCode)
                }
            }
            is AgentRunEvent.GoalVerificationStarted -> Unit
            is AgentRunEvent.GoalVerified -> {
                val parsed = runCatching { GoalVerificationStatus.valueOf(event.verificationStatus) }.getOrNull()
                _activePlanUi.value = _activePlanUi.value?.copy(
                    verificationStatus = parsed,
                    verifiedEvidenceCount = event.evidenceCount,
                    unverifiedReason = event.unverifiedReason,
                    isRunning = false
                )
            }
            is AgentRunEvent.BudgetExhausted -> {
                _activePlanUi.value = _activePlanUi.value?.copy(
                    budgetExhaustedKind = event.budgetKind
                )
            }
        }
    }

    private fun updateActivePlanStep(stepId: String, transform: (AutonomousPlanStepUi) -> AutonomousPlanStepUi) {
        val current = _activePlanUi.value ?: return
        val updated = current.steps.map { if (it.stepId == stepId) transform(it) else it }
        _activePlanUi.value = current.copy(steps = updated)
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
        _activePlanUi.value = null
        _activeConversationId.value = null
        _activeConversationTitle.value = null
        _viewingReadOnlyHistory.value = false
        synchronized(sessionHistory) {
            sessionHistory.clear()
            recentBusinessObjects.clear()
        }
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
            _activePlanUi.value = null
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
            recentBusinessObjects.removeAll { ref ->
                ref.usedOneTimeEgress || ref.egressGrantKeys.any { it !in currentGrants }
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
                _recoverableCheckpoint.value = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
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
            _activePlanUi.value = null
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
                _recoverableCheckpoint.value = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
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

    fun resolveMemoryEgress(
        decision: MemoryCloudEgressDecision,
        pending: PendingMemoryEgressUi? = _pendingMemoryEgress.value
    ) {
        if (pending == null || !_pendingMemoryEgress.compareAndSet(pending, null)) return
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

    private val consumedLegacyHandoffIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun resumeHandoff(messageId: String) {
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }
        val chat = messages.value
        val index = chat.indexOfLast { it.id == messageId }
        if (index < 0) return
        val receipt = chat[index].toolRecords.pendingHandoff() ?: return
        if ("resultTool" !in receipt.verifiedBusinessFields || receipt.cloudEgressBlocked) return
        val handoffTaskId = receipt.businessObjectId ?: return
        // Phase 0.8: Prefer unified checkpoint resume so original task, plan, completed steps,
        // and AutonomousOperationLedger are preserved and repeated clicks NEVER duplicate writes!
        val matchingCp = _recoverableCheckpoint.value?.takeIf {
            it.isResumable && it.pendingHandoff?.handoffTaskId == handoffTaskId
        } ?: _lastAutonomousResult.value?.checkpoint?.takeIf {
            it.isResumable && it.pendingHandoff?.handoffTaskId == handoffTaskId
        }
        if (matchingCp != null) {
            consumedLegacyHandoffIds.add(handoffTaskId)
            resumeRecoverableCheckpoint(matchingCp)
            return
        }
        val alreadyHandledInLastResult = _lastAutonomousResult.value?.checkpoint?.let { cp ->
            cp.pendingHandoff?.handoffTaskId == handoffTaskId ||
                cp.visionSources.any { it.handoffTaskId == handoffTaskId }
        } == true
        if (alreadyHandledInLastResult) return
        val repo = sessionRepository
        if (repo != null) {
            scope.launch {
                val persisted = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
                if (persisted != null && persisted.isResumable && persisted.pendingHandoff?.handoffTaskId == handoffTaskId) {
                    consumedLegacyHandoffIds.add(handoffTaskId)
                    resumeRecoverableCheckpoint(persisted)
                }
            }
            return
        }
        // Fallback ONLY for legacy in-memory fixtures without checkpoints; guard against duplicate clicks.
        if (!consumedLegacyHandoffIds.add(handoffTaskId)) return
        val request = chat.take(index).lastOrNull { it.isUser }?.text ?: return
        sendMessage(
            if (isZhLocaleProvider()) "继续先前的任务。原始请求为 $request" else "Continue my earlier request. $request",
            deferredReceipt = receipt
        )
    }

    /**
     * Phase 0.8: Binds explicit user clarification text back to a paused task checkpoint
     * (`WAITING_CLARIFICATION`) and resumes unfinished steps without re-shooting or recreating the task.
     */
    fun submitTaskClarification(taskId: String, clarificationText: String, cancelBackgroundIfRunning: Boolean = false) {
        val clean = clarificationText.trim()
        if (clean.isEmpty()) return
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }
        val targetCp = _recoverableCheckpoint.value?.takeIf { it.taskId == taskId && it.isResumable }
            ?: _lastAutonomousResult.value?.checkpoint?.takeIf { it.taskId == taskId && it.isResumable }
            ?: return
        val userMsgId = UUID.randomUUID().toString()
        _messages.value = _messages.value + ChatUiMessage(id = userMsgId, isUser = true, text = clean)
        val convId = _activeConversationId.value ?: targetCp.conversationId.ifBlank { UUID.randomUUID().toString() }
        _activeConversationId.value = convId
        sessionRepository?.let { repo ->
            scope.launch {
                runCatching {
                    repo.saveMessageAndTools(
                        conversationId = convId,
                        messageId = userMsgId,
                        isUser = true,
                        content = clean,
                        messageStatus = "COMPLETED",
                        providerFingerprint = targetCp.providerFingerprint,
                        createConversationIfMissing = true
                    )
                }
            }
        }
        resumeRecoverableCheckpoint(
            checkpoint = targetCp,
            cancelBackgroundIfRunning = cancelBackgroundIfRunning,
            userClarificationText = clean
        )
    }

    fun sendMessage(rawInput: String, cancelBackgroundIfRunning: Boolean = false,
                    deferredReceipt: ToolExecutionRecord? = null) {
        val input = rawInput.trim()
        if (input.isEmpty()) return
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
        val prompt = pendingEntryQuestion
        pendingEntryQuestion = null
        val rejected = rejectedEntry
        rejectedEntry = null
        val text = if (deferredReceipt == null && !_viewingReadOnlyHistory.value &&
            _recoverableCheckpoint.value?.isResumable != true && !runCoordinator.isBackgroundTaskRunning() &&
            pendingWriteRetry.value == null && restoredPendingWrite.value == null) {
            val request = prompt?.takeIf { it.current() }?.let { EntryIntent.supplement(it.goal,input) }
                ?: rejected?.takeIf { it.current() }?.let { EntryIntent.correct(it.goal,input) }
                ?: input
            EntryIntent.gap(request)?.let {
                askEntryQuestion(request, it)
                return
            }
            request
        } else input
        // Phase 0.8 & 0.8.1: When a task in the current conversation is paused awaiting user clarification,
        // classify the user's message BEFORE binding:
        // - CLARIFICATION_ANSWER -> bind strictly to the paused task (partial answers preserve & re-ask remaining fields).
        // - CANCEL_TASK -> cancel/dismiss the paused task with zero writes.
        // - NEW_TASK / GENERAL_CHAT -> NEVER treat as confirmation! Keep paused checkpoint untouched and run normal chat.
        if (deferredReceipt == null && !_viewingReadOnlyHistory.value) {
            val waitingClar = _recoverableCheckpoint.value?.takeIf { cp ->
                cp.isResumable && cp.pendingClarification != null &&
                    (_activeConversationId.value == null || cp.conversationId == _activeConversationId.value)
            }
            if (waitingClar != null) {
                val pending = waitingClar.pendingClarification!!
                val assessment = ClarificationMatcher.classifyReply(
                    rawText = text,
                    pending = pending.copy(taskId = pending.taskId.ifBlank { waitingClar.taskId }),
                    visionSources = waitingClar.visionSources,
                    existingEntries = waitingClar.userClarifications
                )
                when (assessment.intent) {
                    ClarificationReplyIntent.CLARIFICATION_ANSWER -> {
                        submitTaskClarification(waitingClar.taskId, text, cancelBackgroundIfRunning)
                        return
                    }
                    ClarificationReplyIntent.CANCEL_TASK -> {
                        dismissRecoverableCheckpoint(waitingClar.taskId)
                        val isZh = isZhLocaleProvider()
                        val cancelReply = if (isZh) {
                            "已取消等待补充信息的任务，未执行后续写入。"
                        } else {
                            "Cancelled the paused task awaiting clarification. No further writes were executed."
                        }
                        val uId = UUID.randomUUID().toString()
                        val aId = UUID.randomUUID().toString()
                        _messages.value = _messages.value +
                            ChatUiMessage(id = uId, isUser = true, text = text) +
                            ChatUiMessage(id = aId, isUser = false, text = cancelReply, isCancelled = true)
                        val convId = _activeConversationId.value ?: waitingClar.conversationId.ifBlank { UUID.randomUUID().toString() }
                        _activeConversationId.value = convId
                        sessionRepository?.let { repo ->
                            scope.launch {
                                runCatching {
                                    repo.saveMessageAndTools(convId, uId, isUser = true, content = text, messageStatus = "COMPLETED", createConversationIfMissing = true)
                                    repo.saveMessageAndTools(convId, aId, isUser = false, content = cancelReply, messageStatus = "CANCELLED", createConversationIfMissing = false)
                                }
                            }
                        }
                        return
                    }
                    ClarificationReplyIntent.NEW_TASK,
                    ClarificationReplyIntent.GENERAL_CHAT -> {
                        // Leave waitingClar untouched and fall through to normal independent chat/task handling!
                    }
                }
            }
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
        val grantEpoch = autonomousGrantLedger?.epoch
        val startedAutonomous = authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS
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
            dispatchTestHooks = dispatchTestHooks,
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
                if (ledgerDenial(grantEpoch) != null) {
                    _lastError.value = "Cloud authorization unavailable."
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_AUTH_REVOKED, "GRANT_LEDGER_UNAVAILABLE")
                    return
                }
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
            synchronized(sessionHistory) {
            sessionHistory.clear()
            recentBusinessObjects.clear()
        }
            _messages.value = emptyList()
            _activeConversationId.value = null
            _activeConversationTitle.value = null
            _viewingReadOnlyHistory.value = false
        }

        synchronized(providerBindingLock) {
            if (boundProviderFingerprint != null && boundProviderFingerprint != provider.providerFingerprint) {
                boundProviderFingerprint = provider.providerFingerprint
                sessionGeneration.incrementAndGet()
                finalizeActiveStreamingMessageInStorage("INTERRUPTED")
                stopActiveRun()
                activeStreamMessageId = null
                activeStreamConversationId = null
                activeEventRunId = null
                _liveToolSteps.value = emptyList()
                _activePlanUi.value = null
                synchronized(sessionHistory) {
            sessionHistory.clear()
            recentBusinessObjects.clear()
        }
                _messages.value = emptyList()
                _activeConversationId.value = null
                _activeConversationTitle.value = null
            } else {
                boundProviderFingerprint = provider.providerFingerprint
            }
        }

        val isInitialLocalProvider = provider.capabilities.kind == ModelProviderKind.LOCAL
        val myGen = sessionGeneration.get()
        val initialCloudRun = if (isInitialLocalProvider) null else CloudRun(
            provider.providerFingerprint, grantEpoch, myGen, startedAutonomous, taskAuth, ModelRequestOrigin.FOREGROUND_CHAT
        )
        val priorSnapshot = synchronized(sessionHistory) {
            val valid = sessionHistory.filter { msg ->
                val derived = msg.egressProvenance.isNotEmpty() || msg.memoryProvenance.isNotEmpty()
                (msg.providerFingerprint == provider.providerFingerprint || (!derived && msg.providerFingerprint == null)) &&
                    (!derived || isInitialLocalProvider || msg.grantEpoch == grantEpoch) &&
                    !msg.oneTimeEgressScoped &&
                    !msg.oneTimeMemoryScoped &&
                    msg.egressProvenance.all { initialCloudRun?.allowsPersistent(it) == true } &&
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
        activeRunGeneration = myGen
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        _activePlanUi.value = null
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

        activeJob = scope.launch(TaskTrace.current() ?: kotlin.coroutines.EmptyCoroutineContext) {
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
                    cloud = requireNotNull(initialCloudRun)
                )
            }
            var effectiveMemoryProvenanceTokens: Set<String> = priorMemoryProvenanceTokens + memoryPayload.provenanceTokens
            val priorMemIds = priorMemoryProvenanceTokens.mapTo(LinkedHashSet()) { parseMemoryTokenId(it) }
            activeRunMemoryIds = memoryPayload.usedMemories.mapTo(LinkedHashSet()) { it.memoryId } + priorMemIds
            var activeCloudRun = initialCloudRun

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

            val runExecutionPolicy = foregroundPolicy(
                provider, initialCloudRun, memoryPayload, priorMemoryProvenanceTokens, runStartRevocationEpoch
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
            } else if (deferredReceipt != null) {
                runtime.executeRun(text, emptyList(), provider,
                    executionPolicy = runExecutionPolicy.copy(deferredReceipt = deferredReceipt))
            } else {
                val taskPolicy = if (!startedAutonomous) runExecutionPolicy else runExecutionPolicy.copy(
                    afterLocalDiscovery = {
                        if (authorityLevelProvider() == ExecutionAuthorityLevel.FULL_AUTONOMOUS &&
                            ledgerDenial(grantEpoch) == null
                        ) autoGrantLocalPermissionsForAutonomous?.invoke()
                    }
                )
                val cpSink = sessionRepository?.let { repo ->
                    TaskCheckpointSink { cp, egressKeys, usedOnce, memTokens ->
                        val saved = repo.saveAutonomousCheckpoint(
                            checkpoint = cp,
                            egressGrantKeys = egressKeys,
                            usedOneTimeEgress = usedOnce,
                            memoryProvenanceTokens = memTokens
                        )
                        if (saved) {
                            _recoverableCheckpoint.value = if (cp.isResumable) cp else repo.loadLatestResumableCheckpoint()
                        } else {
                            _lastError.value = "Failed to persist task checkpoint safely."
                            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CHECKPOINT_SAVE_FAILED)
                            _recoverableCheckpoint.value = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
                        }
                        saved
                    }
                }
                val liveCredRev = modelRoutingPolicy?.currentCredentialRevision() ?: modelConfigStore.state.value.credentialRevision
                val recentObjectsSnapshot = synchronized(sessionHistory) {
                    recentBusinessObjects.filter { ref -> !ref.usedOneTimeEgress }.toList()
                }
                val autoResult = autonomousOrchestrator.execute(
                    userGoal = text,
                    priorMessages = priorSnapshot,
                    modelProvider = provider,
                    executionPolicy = taskPolicy,
                    conversationId = convId,
                    checkpointSink = cpSink,
                    credentialRevision = liveCredRev,
                    isEgressGrantAllowed = { key ->
                        val parsed = CloudEgressGrantKey.parseStorageKey(key)
                        if (parsed != null && activeCloudRun != null) {
                            activeCloudRun!!.allowsPersistent(parsed)
                        } else {
                            key in cloudEgressStore.grants.value
                        }
                    },
                    isOneTimeEgressStillValid = { targetScopeKey, dataClass ->
                        val cloudRun = activeCloudRun
                        if (cloudRun == null) {
                            true
                        } else if (cloudRun.denial() != null) {
                            false
                        } else if (targetScopeKey.isNullOrBlank()) {
                            false
                        } else {
                            val effClass = CloudEgressClassifier.effectiveClassification(dataClass)
                            val reqScope = CloudEgressClassifier.requiredScopeForClassification(effClass)
                            if (reqScope == null) {
                                true
                            } else {
                                val grantKey = CloudEgressGrantKey(targetScopeKey, cloudRun.fingerprint, reqScope)
                                cloudRun.allowsOnce(grantKey) || cloudRun.allowsPersistent(grantKey)
                            }
                        }
                    },
                    recentBusinessObjects = recentObjectsSnapshot
                )
                _lastAutonomousResult.value = autoResult
                if (autoResult.checkpoint != null && autoResult.checkpoint!!.isResumable) {
                    _recoverableCheckpoint.value = autoResult.checkpoint
                } else if (autoResult.verification.status == GoalVerificationStatus.COMPLETED && autoResult.checkpoint != null) {
                    if (sessionRepository != null) {
                        runCatching {
                            _recoverableCheckpoint.value = sessionRepository.loadLatestResumableCheckpoint()
                        }
                    } else if (_recoverableCheckpoint.value?.taskId == autoResult.taskId) {
                        _recoverableCheckpoint.value = null
                    }
                }
                autoResult.runResult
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

                val liveCloudProvider = if (taskCeilingAllowsFallback && ledgerDenial(grantEpoch) == null) {
                    modelConfigStore.buildProvider(
                        origin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                        expectedRevision = taskAuth?.context?.createdPolicyRevision ?: livePolicySnap?.revision,
                        policyOverride = modelRoutingPolicy,
                        dispatchTestHooks = dispatchTestHooks,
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
                    val fallbackCloudRun = CloudRun(
                        provider.providerFingerprint, grantEpoch, myGen, startedAutonomous, taskAuth, ModelRequestOrigin.FOREGROUND_FALLBACK
                    )
                    activeCloudRun = fallbackCloudRun
                    memoryPayload = resolveAuthorizedMemoryContextForTurn(
                        query = text,
                        providerName = provider.providerName,
                        cloud = fallbackCloudRun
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
                        result = runtime.executeRun(
                            userMessage = text,
                            priorMessages = cloudPrior,
                            modelProvider = provider,
                            executionPolicy = foregroundPolicy(
                                provider, fallbackCloudRun, memoryPayload, cloudPriorTokens, runStartRevocationEpoch
                            ).copy(deferredReceipt = deferredReceipt)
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
                result.egressProvenanceUsed.all { activeCloudRun?.allowsPersistent(it) == true } &&
                activeCloudRun?.denial() == null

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
                    val reply = result.toolRecords.pendingHandoff()?.handoffMessage(isZhLocaleProvider())
                        ?: result.assistantMessage.orEmpty()
                    val isPartiallyCompleted = result.verificationStatus == GoalVerificationStatus.PARTIALLY_COMPLETED.name
                    if (memoryPayload.usedMemories.isNotEmpty()) {
                        runCatching {
                            memoryManager?.repository?.touchLastUsed(memoryPayload.usedMemories.map { it.memoryId })
                        }
                    }
                    synchronized(sessionHistory) {
                        // The verified local reply can reveal a withheld registration outcome.
                        // Never turn it into unscoped model history on the next user turn.
                        val withheld = result.toolRecords.any {
                            it.cloudEgressBlocked && it.businessOutcome != null ||
                                it.appId == "paos.expense" && it.aapToolName == "expense.create"
                        }
                        if (sessionGeneration.get() == myGen && !isPartiallyCompleted && !withheld) {
                            // User's own prompt never derives from private tool/memory outputs, so never tag it
                            // with oneTimeEgressScoped / egressProvenance / memoryProvenance.
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.USER,
                                    content = text,
                                    providerFingerprint = provider.providerFingerprint
                                )
                            )
                            val taskTaintedBySensitive = result.hasUntrustedExternalEvidence || result.consumedVisionSources.isNotEmpty()
                            sessionHistory.add(
                                ModelMessage(
                                    role = ChatRole.ASSISTANT,
                                    content = reply,
                                    providerFingerprint = provider.providerFingerprint,
                                    egressProvenance = result.egressProvenanceUsed,
                                    grantEpoch = activeCloudRun?.epoch,
                                    oneTimeEgressScoped = result.usedOneTimeEgress || taskTaintedBySensitive,
                                    memoryProvenance = effectiveMemoryProvenanceTokens,
                                    oneTimeMemoryScoped = memoryPayload.usedOneTimeGrant
                                )
                            )
                            val extractedRefs = StepArtifactManager.extractBusinessObjectReferences(
                                toolRecords = result.toolRecords,
                                taskHasSensitiveSource = taskTaintedBySensitive
                            ).filter { !it.usedOneTimeEgress && !it.cloudEgressBlocked && it.cloudEgressApproved }
                            for (ref in extractedRefs) {
                                recentBusinessObjects.removeAll { it.appId == ref.appId && it.objectId == ref.objectId }
                                recentBusinessObjects.add(ref)
                            }
                            while (recentBusinessObjects.size > 12) {
                                recentBusinessObjects.removeAt(0)
                            }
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
                RunState.WAITING_HANDOFF -> {
                    val handoffText = result.toolRecords.pendingHandoff()?.handoffMessage(isZhLocaleProvider())
                        ?: result.assistantMessage
                        ?: if (isZhLocaleProvider()) "任务已暂停，请打开目标应用完成采集后返回继续。" else "Task paused awaiting foreground app handoff. Return and tap continue once ready."
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = handoffText,
                        toolRecords = result.toolRecords,
                        isError = false,
                        hasUncertainWrite = result.hasUncertainWrite,
                        isStreaming = false,
                        modelSourceTarget = effectiveDecision.target,
                        modelSourceName = provider.modelId,
                        routingFallbackReason = effectiveDecision.fallbackReasonCode
                    )
                }
                RunState.WAITING_APPROVAL -> {
                    val waitingText = result.assistantMessage ?: result.errorMessage ?: "Task paused waiting for user action."
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = waitingText,
                        toolRecords = result.toolRecords,
                        isError = false,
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
                    val partial = result.verificationStatus == GoalVerificationStatus.PARTIALLY_COMPLETED.name
                    val detail = result.assistantMessage?.takeIf { it.isNotBlank() }
                        ?: result.errorMessage
                        ?: "Agent run failed."
                    val msg = if (!partial) detail else (if (isZhLocaleProvider()) "部分完成 · " else "Partially completed · ") + detail
                    // Keep the detailed diagnostic in the execution record. A verified
                    // user-facing explanation already appears in this message.
                    _lastError.value = msg.takeUnless { partial }
                    _lastErrorNotice.value = if (!partial && result.assistantMessage.isNullOrBlank())
                        SessionErrorNotice(SessionNoticeCode.RUN_FAILED, null) else null
                    ChatUiMessage(
                        id = assistantMsgId,
                        isUser = false,
                        text = msg,
                        toolRecords = result.toolRecords,
                        isError = !partial || result.hasUncertainWrite,
                        hasUncertainWrite = result.hasUncertainWrite,
                        noticeCode = if (result.assistantMessage.isNullOrBlank()) SessionNoticeCode.RUN_FAILED else null,
                        noticeDetail = result.errorMessage,
                        isStreaming = false,
                        modelSourceTarget = effectiveDecision.target,
                        modelSourceName = provider.modelId,
                        routingFallbackReason = effectiveDecision.fallbackReasonCode
                    )
                }
            }

            if (sessionGeneration.get() == myGen) {
                traceStage(TraceStage.PRESENT) { replaceMessageByIdOrAppend(assistantMsgId, finalMsg) }
                _liveToolSteps.value = emptyList()
            }

            sessionRepository?.let { repo ->
                runCatching {
                    val statusTag = result.verificationStatus?.takeIf { it.isNotBlank() } ?: when (result.finalState) {
                        RunState.COMPLETED -> "COMPLETED"
                        RunState.CANCELLED -> "CANCELLED"
                        RunState.WAITING_HANDOFF -> "WAITING_HANDOFF"
                        RunState.WAITING_APPROVAL -> "WAITING_USER"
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
                        usedOneTimeEgress = result.usedOneTimeEgress || result.hasUntrustedExternalEvidence || result.consumedVisionSources.isNotEmpty(),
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
                    if (revocationEpoch.get() != runStartRevocationEpoch ||
                        (provider.capabilities.kind == ModelProviderKind.CLOUD && autonomousGrantLedger?.epoch != grantEpoch)
                    ) {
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
        cloud: CloudRun
    ): MemoryContextPayload {
        val mgr = memoryManager ?: return MemoryContextPayload.EMPTY
        if (memorySettingsStore?.memoryEnabled?.value == false || cloud.denial() != null) return MemoryContextPayload.EMPTY
        val activeEntries = runCatching { mgr.repository.listActive() }.getOrElse { return MemoryContextPayload.EMPTY }
        val retrieved = mgr.retriever.retrieve(query = query, candidates = activeEntries)
        if (retrieved.isEmpty()) return MemoryContextPayload.EMPTY
        // A read failure is not an empty grant table. Never convert it to autonomous approval.
        val grants = runCatching { mgr.repository.listAllGrants() }.getOrElse { return MemoryContextPayload.EMPTY }
        val access = mgr.policy.evaluateForegroundCloudAccess(
            retrieved = retrieved.map { it.entry }, providerFingerprint = cloud.fingerprint,
            grants = grants, persistentGrantValidator = cloud::allowsMemory
        )
        val authorized = access.authorized.toMutableList()
        val usedGrantIds = access.usedGrantIds.toMutableSet()
        val prompt = mutableListOf<MemoryEntry>()
        for (entry in access.requiringConfirmation) {
            val raw = grants.any { it.scope == MemoryGrantScope.FOREGROUND_CLOUD && it.memoryId == entry.memoryId }
            when {
                cloud.autonomous() && autonomousGrantLedger?.isMemoryCloudRevokedByUser(entry.memoryId, cloud.fingerprint) == true -> continue
                !raw && cloud.canAutoMemory(entry) -> {
                    cloud.automaticMemory.add(entry.provenanceToken())
                    authorized.add(entry)
                }
                else -> prompt.add(entry)
            }
        }
        if (prompt.isNotEmpty() && cloud.denial() == null) {
            val deferred = CompletableDeferred<MemoryCloudEgressDecision>()
            _pendingMemoryEgress.value = PendingMemoryEgressUi(providerName, cloud.fingerprint, prompt.toList(), deferred)
            val decision = try {
                deferred.await()
            } finally {
                if (_pendingMemoryEgress.value?.deferred === deferred) _pendingMemoryEgress.value = null
            }
            currentCoroutineContext().ensureActive()
            var savedCount = 0
            if (decision != MemoryCloudEgressDecision.DENY) for (entry in prompt) {
                val live = runCatching { mgr.repository.getById(entry.memoryId) }.getOrNull() ?: continue
                if (live.revision != entry.revision || !mgr.policy.isEligibleForLocalUse(live) ||
                    live.dataClassification == com.paos.protocol.DataClassification.SENSITIVE ||
                    memorySettingsStore?.memoryEnabled?.value == false || cloud.denial() != null
                ) continue
                if (decision == MemoryCloudEgressDecision.ALLOW_ONCE) {
                    cloud.manualMemory.add(live.provenanceToken())
                } else {
                    val saved = runCatching {
                        if (inMemoryFixture) {
                            mgr.grantForegroundCloudAccess(live.memoryId, cloud.fingerprint, expectedRevision = live.revision).getOrThrow()
                        } else {
                            val coordinator = permissionCoordinator ?: return@runCatching false
                            coordinator.setMemory(
                                live.memoryId, cloud.fingerprint, true,
                                expectedRevision = live.revision, expectedEpoch = cloud.epoch
                            ).getOrThrow()
                        }
                        cloud.allowsMemory(live)
                    }.getOrDefault(false)
                    if (!saved) continue
                    usedGrantIds.add(MemoryPolicy.foregroundGrantId(live.memoryId, cloud.fingerprint))
                    savedCount++
                }
                authorized.add(live)
            }
            if (decision == MemoryCloudEgressDecision.ALLOW_PERSISTENT) reportGrantResult(savedCount == prompt.size)
        }
        if (authorized.isEmpty() || cloud.denial() != null) return MemoryContextPayload.EMPTY
        return mgr.contextBuilder.build(
            authorizedMemories = authorized,
            usedGrantIds = usedGrantIds,
            usedOneTimeGrant = cloud.manualMemory.isNotEmpty() || cloud.automaticMemory.isNotEmpty()
        )
    }

    private fun parseMemoryTokenId(token: String): String = token.substringBeforeLast(":r")

    private fun foregroundPolicy(
        provider: ModelProvider,
        cloud: CloudRun?,
        memory: MemoryContextPayload,
        priorTokens: Set<String>,
        expectedRevocationEpoch: Long
    ): AgentRunExecutionPolicy {
        val local = provider.capabilities.kind == ModelProviderKind.LOCAL
        val fingerprint = provider.providerFingerprint
        val tokens = priorTokens + memory.provenanceTokens
        return AgentRunExecutionPolicy(
            readOnlyOnly = !provider.capabilities.supportsWriteTools,
            memoryContextBlock = memory.contextBlock.ifBlank { null },
            memoryProvenanceTokens = tokens,
            usedOneTimeMemoryGrant = memory.usedOneTimeGrant,
            foregroundCloudEgress = cloud,
            priorMemoryTokenValidator = { verifyMemoryProvenanceTokensLiveSync(it, fingerprint, local) },
            livePolicyRecheck = {
                when {
                    !local && cloud == null -> "CLOUD_AUTH_UNAVAILABLE"
                    tokens.isNotEmpty() && !verifyMemoryProvenanceTokensLiveSync(
                        tokens, fingerprint, local, cloud, memory.provenanceTokens - priorTokens
                    ) -> "MEMORY_AUTH_REVOKED"
                    tokens.isNotEmpty() && revocationEpoch.get() != expectedRevocationEpoch -> "MEMORY_REVOKED_OR_MODIFIED"
                    // Check epoch last: repository reads above can suspend while a user revokes access.
                    else -> cloud?.denial()
                }
            }
        )
    }

    /** Historical content always requires a durable grant. A one-time decision can cover only
     * an exact token newly injected in this run, never another memory or a previous reply. */
    private fun verifyMemoryProvenanceTokensLiveSync(
        tokens: Set<String>,
        providerFingerprint: String,
        isLocalProvider: Boolean,
        cloud: CloudRun? = null,
        freshTokens: Set<String> = emptySet()
    ): Boolean {
        if (tokens.isEmpty()) return true
        if (memorySettingsStore?.memoryEnabled?.value == false) return false
        val mgr = memoryManager ?: return false
        return runCatching {
            runBlocking {
                val grants = if (isLocalProvider) emptyList() else mgr.repository.listAllGrants()
                for (token in tokens) {
                    val id = parseMemoryTokenId(token)
                    val entry = mgr.repository.getById(id) ?: return@runBlocking false
                    if (entry.provenanceToken() != token || !mgr.policy.isEligibleForLocalUse(entry)) return@runBlocking false
                    if (isLocalProvider) continue
                    if (entry.dataClassification == com.paos.protocol.DataClassification.SENSITIVE) return@runBlocking false
                    if (cloud != null && token in freshTokens) {
                        if (token in cloud.manualMemory) continue
                        if (token in cloud.automaticMemory) {
                            if (!cloud.canAutoMemory(entry) || grants.any {
                                    it.memoryId == id && it.scope == MemoryGrantScope.FOREGROUND_CLOUD
                                }) return@runBlocking false
                            continue
                        }
                    }
                    val access = mgr.policy.evaluateForegroundCloudAccess(
                        listOf(entry), providerFingerprint, grants,
                        persistentGrantValidator = {
                            autonomousGrantLedger?.allowsPersistentMemory(id, it.revision, providerFingerprint) != false
                        }
                    )
                    if (access.authorized.isEmpty()) return@runBlocking false
                }
                memorySettingsStore?.memoryEnabled?.value != false
            }
        }.getOrDefault(false)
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
        synchronized(sessionHistory) {
            sessionHistory.clear()
            recentBusinessObjects.clear()
        }
        _liveToolSteps.value = emptyList()
        _activePlanUi.value = null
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

    // In-memory, single-turn text only. No candidate from a submitted or unknown write.
    private inner class EntryQuestion(val goal: String, private val at: java.time.Instant, private val zone: java.time.ZoneId,
                                      private val stillGranted: () -> Boolean = { true }) {
        private val generation = sessionGeneration.get()
        private val revoked = revocationEpoch.get()
        private val grants = autonomousGrantLedger?.epoch
        private val day = at.atZone(zone).toLocalDate()
        fun current() = sessionGeneration.get() == generation && revocationEpoch.get() == revoked &&
            autonomousGrantLedger?.epoch == grants && stillGranted() && java.time.LocalDate.now(zone) == day
    }

    @Volatile private var pendingEntryQuestion: EntryQuestion? = null
    @Volatile private var rejectedEntry: EntryQuestion? = null

    private fun askEntryQuestion(request: String, gap: EntryIntent.Gap) {
        val at = java.time.Instant.now()
        val generation = sessionGeneration.get()
        val epoch = revocationEpoch.get()
        val grants = autonomousGrantLedger?.epoch
        val zh = isZhLocaleProvider()
        activeJob = scope.launch {
            val book = entryEditor.book()
            currentCoroutineContext().ensureActive()
            if (generation != sessionGeneration.get() || revocationEpoch.get() != epoch ||
                autonomousGrantLedger?.epoch != grants || runtime.hasUnresolvedWrite()) return@launch
            val reply = if (book == null || !book.current() || !book.sameDay(at)) {
                if (zh) "未新增消费。请检查记账应用是否支持写入并已授权读写。" else
                    "Nothing added. Check that Expense supports entries and has read and write access."
            } else {
                pendingEntryQuestion = EntryQuestion(request,at,book.zone,book.current)
                when (gap) {
                    EntryIntent.Gap.AMOUNT -> if (zh) "这笔消费多少钱？请带上币种，例如 48 元。" else "How much was it? Include the currency, e.g. USD 48."
                    EntryIntent.Gap.CURRENCY -> if (zh) "这笔消费用什么币种？" else "Which currency did you pay in?"
                    EntryIntent.Gap.CATEGORY -> if (zh) "这笔消费记在哪一类？例如餐饮或交通。" else "Which category, e.g. food or transport?"
                    EntryIntent.Gap.DATE -> if (zh) "消费是哪一天？请用 YYYY-MM-DD。" else "Which date (YYYY-MM-DD)?"
                    EntryIntent.Gap.TIME -> if (zh) "消费是几点？请用 HH:mm。" else "What time (HH:mm)?"
                }
            }
            _lastError.value = null
            _lastErrorNotice.value = null
            _messages.value = _messages.value + ChatUiMessage(isUser = true, text = request) +
                ChatUiMessage(isUser = false, text = reply)
        }
    }
    fun resolveApproval(approved: Boolean, id: String? = null) {
        val req = interactionCoordinator.pendingApproval.value?.request ?: return
        if (id != null && id != req.approvalId) return
        if (!approved && req.aapToolName == "expense.create") {
            val goal = (req.arguments["originalRequest"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            val zone = (req.arguments["timeZone"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            if (goal != null && zone != null && !goal.startsWith("ui1|") && !goal.startsWith("photo1|"))
                rejectedEntry = EntryQuestion(goal,java.time.Instant.now(),zone)
        }
        interactionCoordinator.resolveApproval(approved,req.approvalId)
    }

    fun resolveCrossDeviceEgress(allowOnce: Boolean) = interactionCoordinator.resolveCrossDeviceEgress(allowOnce)

    fun resolveCloudEgress(allowOnce: Boolean) {
        resolveCloudEgress(
            if (allowOnce) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
        )
    }

    fun resolveCloudEgress(
        decision: CloudEgressPromptDecision,
        pending: PendingEgressUi? = _pendingEgress.value
    ) {
        if (pending == null || !_pendingEgress.compareAndSet(pending, null)) return
        pending.deferred.complete(decision)
    }

    fun retryPendingWriteWithSameKey(cancelBackgroundIfRunning: Boolean = false) {
        val retry = pendingWriteRetry.value ?: return
        if (retry.aapToolName == "expense.create") {
            restoredPendingWrite.value?.let(::checkEntry)
            return
        }
        if (activeJob?.isActive == true) return
        if (runCoordinator.isBackgroundTaskRunning() && !cancelBackgroundIfRunning) {
            val activeLabel = runCoordinator.activeRun.value?.label
            _lastError.value = "A scheduled background task (${activeLabel ?: "task"}) is running. Cancel it before retrying."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, activeLabel)
            return
        }
        val myGen = sessionGeneration.get()
        activeJob = scope.launch(TaskTrace.current() ?: kotlin.coroutines.EmptyCoroutineContext) {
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
                    val outcome = retry.verifiedOutcome(res)
                    val label = outcome?.message(isZhLocaleProvider()) ?: if (isReplayed) {
                        "Safe retry confirmed original write succeeded (replayed with same idempotencyKey; zero duplicate created)."
                    } else {
                        "Safe retry succeeded with original idempotencyKey."
                    }
                    if (sessionGeneration.get() == myGen) {
                        _messages.value = _messages.value + ChatUiMessage(
                            isUser = false,
                            text = label,
                            noticeCode = when {
                                outcome != null -> null
                                isReplayed -> SessionNoticeCode.SAFE_RETRY_REPLAYED
                                else -> SessionNoticeCode.SAFE_RETRY_SUCCEEDED
                            },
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
                                    businessOutcome = outcome,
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

    fun checkEntry(summary: PersistedPendingWriteSummary) {
        if (activeJob?.isActive == true || restoredPendingWrite.value != summary) return
        val epoch = autonomousGrantLedger?.epoch
        val generation = sessionGeneration.get()
        scope.launch {
            val repo = sessionRepository ?: return@launch
            val verified = try {
                secureToolExecutor.reconcileEntry(summary, {
                    entryEditor.lookup(it) { ledgerDenial(epoch) == null }
                },repo::confirmEntry)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (_: Exception) { false }
            if (verified) {
                _lastError.value = null
                _lastErrorNotice.value = null
                if (sessionGeneration.get() == generation) {
                    val text = if (isZhLocaleProvider()) "已核实 PAOS Expense 中的原记录，未重复记账。"
                        else "Verified the original entry in PAOS Expense. No new entry was added."
                    _messages.value = _messages.value + ChatUiMessage(isUser=false,text=text)
                }
                refreshRecoverableCheckpoint()
            } else if (restoredPendingWrite.value == summary) {
                _lastError.value = if (isZhLocaleProvider()) "尚未核实，请检查读取授权和本机账本。"
                    else "Entry still unverified. Check read permission and the local ledger."
            }
        }
    }

    fun dismissPendingWrite(): Boolean {
        if (restoredPendingWrite.value?.aapToolName == "expense.create") return false
        if (activeJob?.isActive == true) {
            _lastError.value = "Cannot dismiss unresolved write while a task is running."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CANNOT_DISMISS_WHILE_RUNNING)
            return false
        }
        return runtime.dismissUnresolvedWrite()
    }

    /**
     * Phase 3.9: Refreshes latest encrypted resumable checkpoint from Room (never auto-resumes).
     */
    fun refreshRecoverableCheckpoint() {
        val repo = sessionRepository ?: return
        scope.launch {
            runCatching { repo.loadLatestResumableCheckpoint() }
                .onSuccess { _recoverableCheckpoint.value = it }
        }
    }

    /**
     * Phase 3.9: Explicitly dismisses/deletes a persisted resumable checkpoint without touching PendingWriteJournal.
     */
    fun dismissRecoverableCheckpoint(taskId: String? = _recoverableCheckpoint.value?.taskId) {
        val targetId = taskId ?: return
        if (_recoverableCheckpoint.value?.taskId == targetId) {
            _recoverableCheckpoint.value = null
        }
        val repo = sessionRepository ?: return
        scope.launch {
            runCatching {
                repo.deleteCheckpoint(targetId)
                _recoverableCheckpoint.value = repo.loadLatestResumableCheckpoint()
            }
        }
    }

    /**
     * Phase 3.9 Section 10: Explicit user-initiated safe checkpoint recovery.
     *
     * Security guarantees:
     * - NEVER auto-invoked on startup; requires explicit user tap.
     * - Acquires unified [RunCoordinator] lease and fresh [TaskAuthorizationHandle] + [CloudRun].
     * - NEVER restores expired Full Autonomous or one-time cloud/memory grants.
     * - Re-verifies live permissions, [ModelRoutingPolicy], [PendingWriteJournal], and APP `instanceGeneration`.
     * - Skips already-completed steps so confirmed writes are NEVER duplicated.
     */
    fun resumeRecoverableCheckpoint(
        checkpoint: AutonomousTaskCheckpoint? = _recoverableCheckpoint.value,
        cancelBackgroundIfRunning: Boolean = false,
        explicitBudgetExtension: BudgetExtension? = null,
        userClarificationText: String? = null
    ) {
        val requestedUiCheckpoint = checkpoint ?: return
        val requestedTaskId = requestedUiCheckpoint.taskId
        if (activeJob?.isActive == true) {
            _lastError.value = "A task is already running. Stop it or wait for completion."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.TASK_ALREADY_RUNNING)
            return
        }
        if (runCoordinator.isBackgroundTaskRunning() && !cancelBackgroundIfRunning) {
            val activeLabel = runCoordinator.activeRun.value?.label
            _lastError.value = "A scheduled background task (${activeLabel ?: "task"}) is running. Cancel it before resuming."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.BACKGROUND_TASK_RUNNING, activeLabel)
            return
        }
        if (requestedUiCheckpoint.hasUncertainWrite || runtime.hasUnresolvedWrite()) {
            _lastError.value = "Cannot resume while an OUTCOME_UNKNOWN write is unresolved. Use Safe Retry or Mark Resolved first."
            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.SAFE_RETRY_FAILED, "UNRESOLVED_WRITE_BLOCKS_RESUME")
            return
        }

        val taskRunId = "resume-${UUID.randomUUID().toString().take(10)}"
        val grantEpoch = autonomousGrantLedger?.epoch
        // Security invariant: NEVER auto-restore Full Autonomous privileges across restart/recovery!
        val startedAutonomous = false
        val taskAuth = modelRoutingPolicy?.createTaskAuthorization(
            taskRunId = taskRunId,
            origin = ModelRequestOrigin.FOREGROUND_CHAT
        )
        val initialPolicySnap = modelRoutingPolicy?.currentSnapshot()
        val activeRoutingMode = taskAuth?.context?.createdRoutingMode
            ?: initialPolicySnap?.routingMode
            ?: localModelManager?.status?.value?.config?.routingMode
            ?: ModelRoutingMode.CLOUD

        val provider: ModelProvider = if (activeRoutingMode == ModelRoutingMode.LOCAL) {
            localModelProvider ?: run {
                _lastError.value = "Local model provider is unavailable."
                _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.LOCAL_MODEL_UNAVAILABLE)
                return
            }
        } else {
            if (ledgerDenial(grantEpoch) != null) {
                _lastError.value = "Cloud authorization unavailable."
                _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_AUTH_REVOKED, "GRANT_LEDGER_UNAVAILABLE")
                return
            }
            val cloudProv = modelConfigStore.buildProvider(
                origin = ModelRequestOrigin.FOREGROUND_CHAT,
                expectedRevision = taskAuth?.context?.createdPolicyRevision ?: initialPolicySnap?.revision,
                policyOverride = modelRoutingPolicy,
                dispatchTestHooks = dispatchTestHooks,
                taskAuthorization = taskAuth
            ) ?: run {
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
                _lastError.value = "Current model routing policy blocks cloud model access (${policyGate.reasonCode})."
                _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CLOUD_BLOCKED_BY_MODE, policyGate.reasonCode)
                return
            }
            cloudProv
        }

        val myGen = sessionGeneration.get()
        val isLocal = provider.capabilities.kind == ModelProviderKind.LOCAL
        val cloudRun = if (isLocal) null else CloudRun(
            provider.providerFingerprint, grantEpoch, myGen, startedAutonomous, taskAuth, ModelRequestOrigin.FOREGROUND_CHAT
        )
        val convId = _activeConversationId.value ?: requestedUiCheckpoint.conversationId.ifBlank { UUID.randomUUID().toString() }
        _activeConversationId.value = convId
        _lastError.value = null
        _lastErrorNotice.value = null
        activeRunGeneration = myGen
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        _activePlanUi.value = null
        val assistantMsgId = UUID.randomUUID().toString()
        val runStartRevEpoch = revocationEpoch.get()
        activeStreamMessageId = assistantMsgId
        activeStreamConversationId = convId
        _messages.value = _messages.value + ChatUiMessage(
            id = assistantMsgId,
            isUser = false,
            text = "",
            isStreaming = true,
            modelSourceTarget = if (isLocal) ExecutionRouteTarget.LOCAL_LLM else ExecutionRouteTarget.CLOUD_LLM,
            modelSourceName = provider.modelId
        )

        activeJob = scope.launch(TaskTrace.current() ?: kotlin.coroutines.EmptyCoroutineContext) {
            if (cancelBackgroundIfRunning && runCoordinator.isBackgroundTaskRunning()) {
                runCoordinator.cancelActiveBackgroundTask()
            }
            val leaseId = "resume-${UUID.randomUUID().toString().take(10)}"
            val acquired = runCoordinator.tryAcquire(
                leaseId = leaseId,
                kind = CoordinatedRunKind.MANUAL_CHAT,
                label = "Resume: ${SessionRepository.deriveCompactTitle(requestedUiCheckpoint.userGoal)}",
                job = activeJob
            )
            if (acquired !is RunAcquireResult.Acquired) {
                if (sessionGeneration.get() == myGen) {
                    _messages.value = _messages.value.filterNot { it.id == assistantMsgId }
                }
                return@launch
            }
            val lease = acquired.lease
            try {
                // Phase 3.9.1 P1-02 #1: ALWAYS reload the latest persisted checkpoint from Room by taskId;
                // NEVER trust stale UI memory objects that may have been deleted, redacted, or replaced!
                val freshTarget: AutonomousTaskCheckpoint? = if (sessionRepository != null) {
                    runCatching { sessionRepository.loadCheckpoint(requestedTaskId) }.getOrNull()
                } else {
                    requestedUiCheckpoint
                }
                if (freshTarget == null) {
                    val unavailableMsg = "Checkpoint '$requestedTaskId' was deleted, redacted, or is no longer available."
                    _lastError.value = unavailableMsg
                    _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CHECKPOINT_UNAVAILABLE, requestedTaskId)
                    if (sessionGeneration.get() == myGen) {
                        _messages.value = _messages.value.filterNot { it.id == assistantMsgId }
                    }
                    sessionRepository?.let { repo ->
                        _recoverableCheckpoint.value = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
                    }
                    return@launch
                }

                // Hydrate live AutonomousPlanCard immediately from the reloaded checkpoint plan so the user
                // sees already-completed steps and the active resumed step in real time.
                freshTarget.plan?.let { p ->
                    _activePlanUi.value = ActiveAutonomousPlanUi(
                        taskId = freshTarget.taskId,
                        planId = p.planId,
                        planRevision = p.planRevision,
                        goalSummary = p.goal,
                        steps = p.steps.map { st ->
                            AutonomousPlanStepUi(
                                stepId = st.stepId,
                                title = st.stepGoal,
                                status = st.status,
                                durationMs = st.durationMs,
                                reasonCode = st.errorCode
                            )
                        },
                        isRunning = true
                    )
                }

                activeTaskAuth = taskAuth
                activeCloudProvider = if (isLocal) null else provider
                activeCloudOrigin = if (isLocal) null else ModelRequestOrigin.FOREGROUND_CHAT
                // Preserve original memory provenance tokens from the reloaded checkpoint so livePolicyRecheck
                // and CheckpointRecoveryValidator verify every memory revision before sending to cloud!
                val policy = foregroundPolicy(
                    provider = provider,
                    cloud = cloudRun,
                    memory = MemoryContextPayload.EMPTY,
                    priorTokens = freshTarget.memoryProvenanceTokens,
                    expectedRevocationEpoch = runStartRevEpoch
                )
                val cpSink = sessionRepository?.let { repo ->
                    TaskCheckpointSink { cp, egressKeys, usedOnce, memTokens ->
                        val saved = repo.saveAutonomousCheckpoint(cp, egressKeys, usedOnce, memTokens)
                        if (saved) {
                            _recoverableCheckpoint.value = if (cp.isResumable) cp else repo.loadLatestResumableCheckpoint()
                        } else {
                            _lastError.value = "Failed to persist task checkpoint safely."
                            _lastErrorNotice.value = SessionErrorNotice(SessionNoticeCode.CHECKPOINT_SAVE_FAILED)
                            _recoverableCheckpoint.value = runCatching { repo.loadLatestResumableCheckpoint() }.getOrNull()
                        }
                        saved
                    }
                }
                val liveCredRev = modelRoutingPolicy?.currentCredentialRevision() ?: modelConfigStore.state.value.credentialRevision
                val resumed = autonomousOrchestrator.resumeFromCheckpoint(
                    checkpoint = freshTarget,
                    modelProvider = provider,
                    executionPolicy = policy,
                    checkpointSink = cpSink,
                    currentRoutingMode = activeRoutingMode,
                    credentialRevision = liveCredRev,
                    isEgressGrantAllowed = { key ->
                        val parsed = CloudEgressGrantKey.parseStorageKey(key)
                        if (parsed != null && cloudRun != null) {
                            cloudRun.allowsPersistent(parsed)
                        } else {
                            key in cloudEgressStore.grants.value
                        }
                    },
                    explicitBudgetExtension = explicitBudgetExtension,
                    userClarificationText = userClarificationText
                )
                _lastAutonomousResult.value = resumed
                if (resumed.checkpoint != null && resumed.checkpoint!!.isResumable) {
                    _recoverableCheckpoint.value = resumed.checkpoint
                } else if (sessionRepository == null && _recoverableCheckpoint.value?.taskId == freshTarget.taskId) {
                    _recoverableCheckpoint.value = null
                }
                resumed.plan?.let { p ->
                    _activePlanUi.value = ActiveAutonomousPlanUi(
                        taskId = resumed.taskId,
                        planId = p.planId,
                        planRevision = p.planRevision,
                        goalSummary = p.goal,
                        steps = p.steps.map { st ->
                            AutonomousPlanStepUi(
                                stepId = st.stepId,
                                title = st.stepGoal,
                                status = st.status,
                                durationMs = st.durationMs,
                                reasonCode = st.errorCode
                            )
                        },
                        verificationStatus = resumed.verification.status,
                        verifiedEvidenceCount = resumed.verification.verifiedEvidenceCount,
                        unverifiedReason = resumed.verification.unverifiedReasonCode,
                        isRunning = false
                    )
                }
                val result = resumed.runResult
                val replyText = if (result.finalState == RunState.WAITING_HANDOFF) {
                    result.toolRecords.pendingHandoff()?.handoffMessage(isZhLocaleProvider())
                        ?: result.assistantMessage
                        ?: resumed.verification.summary
                } else {
                    result.assistantMessage ?: result.errorMessage ?: resumed.verification.summary
                }
                if (resumed.routingReasonCode.startsWith("CHECKPOINT_RESUME_BLOCKED_")) {
                    _lastError.value = replyText
                    _lastErrorNotice.value = SessionErrorNotice(
                        SessionNoticeCode.CHECKPOINT_RESUME_BLOCKED,
                        resumed.verification.unverifiedReasonCode
                    )
                }
                val partial = resumed.verification.status == GoalVerificationStatus.PARTIALLY_COMPLETED
                val finalUi = ChatUiMessage(
                    id = assistantMsgId,
                    isUser = false,
                    text = if (!partial) replyText else (if (isZhLocaleProvider()) "部分完成 · " else "Partially completed · ") + replyText,
                    toolRecords = result.toolRecords,
                    isError = result.finalState == RunState.FAILED && (!partial || result.hasUncertainWrite),
                    hasUncertainWrite = result.hasUncertainWrite,
                    isStreaming = false,
                    isCancelled = result.finalState == RunState.CANCELLED,
                    modelSourceTarget = if (isLocal) ExecutionRouteTarget.LOCAL_LLM else ExecutionRouteTarget.CLOUD_LLM,
                    modelSourceName = provider.modelId
                )
                if (sessionGeneration.get() == myGen) {
                    replaceMessageByIdOrAppend(assistantMsgId, finalUi)
                    _liveToolSteps.value = emptyList()
                }
                sessionRepository?.let { repo ->
                    runCatching {
                        val persistedStatus = result.verificationStatus?.takeIf { it.isNotBlank() } ?: result.finalState.name
                        repo.saveMessageAndTools(
                            conversationId = convId,
                            messageId = assistantMsgId,
                            isUser = false,
                            content = replyText,
                            messageStatus = persistedStatus,
                            hasUncertainWrite = result.hasUncertainWrite,
                            runId = result.runId,
                            toolRecords = result.toolRecords,
                            providerFingerprint = provider.providerFingerprint,
                            egressGrantKeys = (result.egressProvenanceUsed.map { it.storageKey }.toSet() + freshTarget.egressGrantKeys),
                            usedOneTimeEgress = result.usedOneTimeEgress || freshTarget.usedOneTimeEgress || result.hasUntrustedExternalEvidence || freshTarget.hasUntrustedExternalEvidence,
                            memoryProvenanceTokens = (result.memoryProvenanceUsed + freshTarget.memoryProvenanceTokens),
                            createConversationIfMissing = true
                        )
                        _recoverableCheckpoint.value = repo.loadLatestResumableCheckpoint()
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    activeTaskAuth?.let { modelRoutingPolicy?.cancelPermitsForTask(it.context.taskRunId, "RESUME_FINISHED") }
                    activeCloudProvider = null
                    activeCloudOrigin = null
                    activeTaskAuth = null
                    activeStreamMessageId = null
                    activeStreamConversationId = null
                    activeEventRunId = null
                    lease.release()
                }
            }
        }
    }

    fun startNewChat() {
        sessionGeneration.incrementAndGet()
        finalizeActiveStreamingMessageInStorage("CANCELLED")
        stopActiveRun()
        activeStreamMessageId = null
        activeStreamConversationId = null
        activeEventRunId = null
        _liveToolSteps.value = emptyList()
        _activePlanUi.value = null
        _activeConversationId.value = null
        _activeConversationTitle.value = null
        _viewingReadOnlyHistory.value = false
        synchronized(sessionHistory) {
            sessionHistory.clear()
            recentBusinessObjects.clear()
        }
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
