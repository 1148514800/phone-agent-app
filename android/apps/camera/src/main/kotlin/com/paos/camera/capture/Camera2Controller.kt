package com.paos.camera.capture

import android.graphics.SurfaceTexture
import com.paos.camera.BuildConfig
import com.paos.camera.agent.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import java.util.UUID
import com.paos.camera.agent.Phase
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.paos.camera.ai.AiAnalysisState
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.ai.AiAnalysisTimings
import com.paos.camera.ai.AiCameraModelConfigRepository
import com.paos.camera.ai.AiPhotographyPromptBuilder
import com.paos.camera.ai.AiSceneStrategyResponse
import com.paos.camera.ai.AiStrategyParserValidator
import com.paos.camera.ai.CancelSignal
import com.paos.camera.ai.Vision
import com.paos.camera.ai.VisionGoal
import com.paos.camera.ai.VisionState
import com.paos.camera.ai.CapturedAnalysisFrame
import com.paos.camera.ai.CloudAnalysisRequest
import com.paos.camera.ai.CloudModelConfig
import com.paos.camera.ai.CloudModelCredentials
import com.paos.camera.ai.ConnectionTestResult
import com.paos.camera.ai.InMemoryAiCameraModelConfigStore
import com.paos.camera.ai.MultimodalPhotographyProvider
import com.paos.camera.ai.OpenAiMultimodalPhotographyProvider
import com.paos.camera.ai.PendingStaleAiStrategy
import com.paos.camera.ai.SceneFingerprint
import com.paos.camera.ai.SceneValidityEvaluator
import com.paos.camera.ai.UserParameterEpochs
import com.paos.camera.control.AiFocusTarget
import com.paos.camera.control.restoreUnedited
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiPolicyApplicationResult
import com.paos.camera.control.CameraControlEngine
import com.paos.camera.control.CameraControlState
import com.paos.camera.control.ExposureControlState
import com.paos.camera.control.FocusControlState
import com.paos.camera.control.WhiteBalanceControlState
import com.paos.camera.control.CameraCoordinateMapper
import com.paos.camera.control.ControlVerificationSnapshot
import com.paos.camera.control.LocalExposureFeedbackSolver
import com.paos.camera.control.NormalizedPoint
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.RequestSubmissionState
import com.paos.camera.control.ResolvedCameraRequestParams
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalanceLockSource
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CameraDeviceReport
import com.paos.camera.model.CameraUnitReport
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.CapturedPhotoInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.CameraCharacteristicsProvider
import com.paos.camera.scanner.RawCameraCharacteristics
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import com.paos.camera.ai.SceneValidityStatus
import com.paos.camera.control.ParamVerificationStatus
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

enum class CameraPreviewState {
    PERMISSION_REQUIRED,
    SCANNING,
    NO_CAMERA,
    OPENING,
    PREVIEWING,
    CAPTURING,
    PAUSED,
    ERROR
}

data class CameraUiState(
    val taskId: String? = null,
    val vision: VisionState? = null,
    val queuedTask: Boolean = false,
    val command: PhotoCommand? = null,
    val handoffRejected: Boolean = false,
    val hasCameraPermission: Boolean = false,
    val permissionDeniedOnce: Boolean = false,
    val previewState: CameraPreviewState = CameraPreviewState.PERMISSION_REQUIRED,
    val deviceReport: CameraDeviceReport? = null,
    val availableCameras: List<CameraUnitReport> = emptyList(),
    val selectedCameraId: String? = null,
    val activePreviewSize: SizeInfo? = null,
    val activeJpegSize: SizeInfo? = null,
    val isCapturing: Boolean = false,
    val controlState: CameraControlState = CameraControlState(),
    val resolvedParams: ResolvedCameraRequestParams? = null,
    val liveVerification: ControlVerificationSnapshot? = null,
    val latestTelemetry: CaptureResultSnapshot? = null,
    val lastCapturedPhoto: CapturedPhotoInfo? = null,
    val lastPhotoAiStatus: AiAnalysisStatus = AiAnalysisStatus.IDLE,
    val lastCaptureVerification: ControlVerificationSnapshot? = null,
    val lastStatusBanner: String? = null,
    val lastRequestError: String? = null,
    val errorMessage: String? = null,
    val cloudModelConfig: CloudModelConfig = CloudModelConfig(),
    val aiAnalysis: AiAnalysisState = AiAnalysisState(),
    val recentAiTimings: List<AiAnalysisTimings> = emptyList()
) {
    val selectedCamera: CameraUnitReport?
        get() = availableCameras.firstOrNull { it.cameraId == selectedCameraId }
}

/**
 * Unified Phase 0.2 StateFlow-driven Camera2 controller.
 * - Single source of truth ([CameraControlState]) driving UI, preview repeating requests, and JPEG captures.
 * - Strictly asynchronous camera close/switch (zero Main-thread blocking).
 * - Session-generation isolation preventing stale callbacks from overwriting new session state.
 * - Dynamic per-physical-lens bounds re-clamping (e.g. Telephoto ISO cap vs. Main, Front fixed focus).
 * - Closed-loop CaptureResult verification without substituting preview metadata for missing still metadata.
 * - Reserved [applyAiPhotographyPolicy] entry point honoring user-LOCKED parameter priority.
 */
class Camera2Controller(
    private val characteristicsProvider: CameraCharacteristicsProvider,
    private val backend: CameraSessionBackend,
    private val photoSaver: PhotoSaver,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val aiModelConfigRepository: AiCameraModelConfigRepository = InMemoryAiCameraModelConfigStore(),
    private val multimodalProvider: MultimodalPhotographyProvider = OpenAiMultimodalPhotographyProvider(),
    private val tasks: CameraTasks? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _uiState = MutableStateFlow(
        CameraUiState(cloudModelConfig = aiModelConfigRepository.currentConfig())
    )
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private data class CaptureExecutionSnapshot(
        val sessionGeneration: Long,
        val requestVersion: Long,
        val cameraId: String,
        val controlState: CameraControlState,
        val resolvedParams: ResolvedCameraRequestParams,
        val orientation: Int
    )

    private val sessionGeneration = AtomicLong(0L)
    private val requestVersionCounter = AtomicLong(0L)
    private val aiAnalysisIdCounter = AtomicLong(0L)
    private val exposureFeedbackSolver = LocalExposureFeedbackSolver()

    /**
     * Unified serialization lock (Phase 0.3 Section 2):
     * Strictly serializes ALL user parameter adjustments, local exposure feedback updates,
     * physical-lens re-clamps, and Cloud AI strategy applications so stale updates can NEVER
     * overwrite newer user operations.
     */
    private val controlMutationLock = Any()
    private val openLock = Any()
    private var undoEpochs = UserParameterEpochs()
    private val stillSequence = AtomicLong()
    private val scanInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private var userEpochs = UserParameterEpochs()
    private var preAiControlSnapshot: CameraControlState? = null
    private var activeAiCancelSignal: CancelSignal? = null
    private var activeAiAnalysisId: Long = 0L
    private var pendingAiVerifyRequestVersion: Long = 0L
    private var pendingAiApplyStartNano: Long = 0L
    private var pendingAiAnalysisStartNano: Long = 0L

    private val commandWake = Channel<Unit>(Channel.CONFLATED)
    private val analysisConfirmations = Channel<String>(Channel.CONFLATED)
    private val processId = UUID.randomUUID()
    private var taskBaseline: Pair<CameraControlState, UserParameterEpochs>? = null
    @Volatile private var taskExpires = 0L
    @Volatile private var foregroundTarget: String? = null
    private var commandVersion = 0L
    private var restoreAfterStill: Long? = null

    init {
        tasks?.let { store ->
            store.onClosed = ::detachTask
            store.onQueued = { commandWake.trySend(Unit) }
            scope.launch {
                uiState.map { Triple(it.taskId, it.previewState, it.aiAnalysis.isInFlight) }.distinctUntilChanged().collect {
                    commandWake.trySend(Unit)
                }
            }
            scope.launch {
                for (wake in commandWake) {
                    val state = uiState.value
                    val id = state.taskId ?: continue
                    if (foregroundTarget?.let { it != id } == true) continue
                    if (!isForeground || state.previewState != CameraPreviewState.PREVIEWING || state.aiAnalysis.isInFlight) continue
                    val cmd = store.pending(id) ?: continue
                    val generation = sessionGeneration.get()
                    try {
                        executeCommand(store, cmd, generation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: IllegalArgumentException) {
                        store.failCommand(cmd, "$processId/$generation")
                    }
                    commandWake.trySend(Unit)
                }
            }
            scope.launch {
                uiState.map { Triple(it.taskId.takeIf { _ -> it.vision == null }, it.aiAnalysis.status, it.command?.status) }.distinctUntilChanged().collect { (id, status, command) ->
                    if (id != null) store.transition(id, when (status) {
                        AiAnalysisStatus.CAPTURING_FRAME, AiAnalysisStatus.UPLOADING_AND_ANALYZING,
                        AiAnalysisStatus.APPLYING, AiAnalysisStatus.SUBMITTED -> Phase.ANALYZING
                        AiAnalysisStatus.APPLIED, AiAnalysisStatus.PARTIAL -> Phase.WAITING_CAPTURE
                        else -> if (command in setOf(CommandStatus.APPLIED, CommandStatus.PARTIAL))
                            Phase.WAITING_CAPTURE else Phase.WAITING_ANALYSIS
                    })
                }
            }
        }
        scope.launch {
            aiModelConfigRepository.configFlow.collect { cfg ->
                _uiState.update { it.copy(cloudModelConfig = cfg) }
            }
        }
    }

    @Volatile
    private var activeOpenedCameraId: String? = null

    @Volatile
    private var activeOpenedSurface: SurfaceTexture? = null

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var attachedSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var rawCharacteristicsById: Map<String, RawCameraCharacteristics> = emptyMap()

    @Volatile
    private var lastDisplayRotationDegrees: Int = 0

    @Volatile
    private var lastAutoBaselineTelemetry: CaptureResultSnapshot? = null
    @Volatile private var baselineNs = 0L
    @Volatile private var telemetryNs = 0L
    private fun freshBaseline() = lastAutoBaselineTelemetry?.takeIf { System.nanoTime() - baselineNs < 2_000_000_000L }
    private fun liveBaseline(state: CameraUiState) = freshBaseline() ?: state.latestTelemetry?.takeIf {
        System.nanoTime() - telemetryNs < 2_000_000_000L
    }

    @Volatile
    private var lastAutoWbTransform3x3: List<Float>? = null

    @Volatile
    private var lastAutoWbGainsRgbg: List<Float>? = null

    @Volatile
    private var feedbackSolvedShutterNs: Long? = null

    @Volatile
    private var feedbackSolvedIso: Int? = null

    @Volatile
    private var requiresSurfaceTextureForBackend: Boolean = true

    fun setRequiresSurfaceTextureForTests(required: Boolean) {
        requiresSurfaceTextureForBackend = required
    }

    fun updateDisplayRotationDegrees(degrees: Int) {
        val rotation = ((degrees % 360) + 360) % 360
        if (rotation != lastDisplayRotationDegrees) {
            cancelAiSceneAnalysis()
            lastDisplayRotationDegrees = rotation
        }
    }

    fun onPermissionChanged(granted: Boolean, deniedExplicitly: Boolean = false) {
        if (!granted) cancelAiSceneAnalysis()
        _uiState.update { prev ->
            prev.copy(
                hasCameraPermission = granted,
                permissionDeniedOnce = if (granted) false else (prev.permissionDeniedOnce || deniedExplicitly),
                previewState = if (!granted) CameraPreviewState.PERMISSION_REQUIRED else prev.previewState,
                errorMessage = if (granted) null else prev.errorMessage
            )
        }
        if (granted) {
            scanCapabilities(autoOpenIfReady = true)
        } else {
            val nextGen = sessionGeneration.incrementAndGet()
            backend.closeSessionAsync(nextGen)
        }
    }

    fun scanCapabilities(autoOpenIfReady: Boolean = false) {
        if (!scanInFlight.compareAndSet(false, true)) return
        _uiState.update { prev ->
            prev.copy(
                previewState = if (prev.hasCameraPermission &&
                    prev.previewState != CameraPreviewState.PREVIEWING &&
                    prev.previewState != CameraPreviewState.OPENING
                ) {
                    CameraPreviewState.SCANNING
                } else {
                    prev.previewState
                },
                errorMessage = null
            )
        }
        scope.launch {
            try {
                // Single-pass scan eliminates duplicate CameraCharacteristics IPC calls per camera
                val scanResult = CameraCapabilityEvaluator.scanDeviceWithRaw(characteristicsProvider, appVersion)
                val report = scanResult.report
                val rawMap = scanResult.rawByCameraId
                rawCharacteristicsById = rawMap

                val openable = report.cameras.filter { it.queryError == null && it.isDirectlyOpenable }
                val currentSelected = _uiState.value.selectedCameraId
                val nextSelected = if (currentSelected != null && openable.any { it.cameraId == currentSelected }) {
                    currentSelected
                } else {
                    report.defaultCameraId ?: openable.firstOrNull()?.cameraId
                }

                val selectedUnit = openable.firstOrNull { it.cameraId == nextSelected }
                val selectedRaw = nextSelected?.let { rawMap[it] }
                val initializedControl = if (selectedUnit != null && selectedRaw != null) {
                    buildInitializedControlState(_uiState.value.controlState, selectedUnit, selectedRaw)
                } else {
                    _uiState.value.controlState
                }

                _uiState.update { prev ->
                    val nextState = when {
                        !prev.hasCameraPermission -> CameraPreviewState.PERMISSION_REQUIRED
                        openable.isEmpty() -> CameraPreviewState.NO_CAMERA
                        (prev.previewState == CameraPreviewState.PREVIEWING || prev.previewState == CameraPreviewState.OPENING) &&
                            nextSelected == prev.selectedCameraId -> prev.previewState
                        else -> CameraPreviewState.PAUSED
                    }
                    prev.copy(
                        deviceReport = report,
                        availableCameras = openable,
                        selectedCameraId = nextSelected,
                        controlState = initializedControl,
                        previewState = nextState,
                        errorMessage = if (openable.isEmpty()) report.scanErrors.firstOrNull() else null
                    )
                }

                if (autoOpenIfReady && openable.isNotEmpty() && _uiState.value.hasCameraPermission && isForeground) {
                    openSelectedCameraIfReady()
                }
            } finally {
                scanInFlight.set(false)
            }
        }
    }

    private fun protectedTaskFields(): Set<String> {
        val (base, start) = taskBaseline ?: return emptySet()
        return buildSet {
            if (base.exposure.shutterMode != ParamControlMode.AUTO || start.shutterEpoch != userEpochs.shutterEpoch) add("shutter")
            if (base.exposure.isoMode != ParamControlMode.AUTO || start.isoEpoch != userEpochs.isoEpoch) add("iso")
            if (base.exposure.evCompensationSteps != 0 || start.evEpoch != userEpochs.evEpoch) add("ev")
            if (base.focus != FocusControlState() || start.focusEpoch != userEpochs.focusEpoch) add("focus")
            if (base.whiteBalance != WhiteBalanceControlState() || start.whiteBalanceEpoch != userEpochs.whiteBalanceEpoch) add("whiteBalance")
        }
    }

    private fun agentAdjustment(state: CameraUiState, args: JsonObject): Adjustment? {
        val cur = state.controlState
        val b = cur.activeBounds ?: return null
        val protected = protectedTaskFields()
        val goal = args["goal"]?.jsonPrimitive?.content?.let(Goal::valueOf)
            ?: return parameters(cur, args, state.latestTelemetry, protected)
        val unit = state.selectedCamera ?: return null
        val policy = goal.policy(b)
        val result = CameraControlEngine.applyAiPolicy(cur, policy, unit, rawCharacteristicsById[unit.cameraId] ?: return null,
            liveBaseline(state), protected)
        val blocked = (result.lockedOverridesSkipped + result.userEditedAfterStartSkipped).toMutableSet()
        if (goal != Goal.NATURAL_COLOR && cur.exposure.aeLocked) blocked.add("ev")
        val fields = when (goal) {
            Goal.NATURAL_COLOR -> setOf("whiteBalance")
            Goal.FREEZE_MOTION, Goal.REDUCE_NOISE -> setOf("iso", "shutter")
            else -> setOf("iso", "shutter", "ev")
        }
        val warnings = result.unsupportedSkipped.toMutableList()
        if (goal in listOf(Goal.LIFT_SHADOWS, Goal.PROTECT_HIGHLIGHTS) && policy.evBiasSteps == 0) warnings.add("ev:unsupported")
        return Adjustment(result.updatedState, fields - blocked.map { if (it == "evBias") "ev" else it }.toSet(), warnings + blocked.map { "$it:locked" })
    }

    private suspend fun executeCommand(store: CameraTasks, original: PhotoCommand, gen: Long) {
        val session = "$processId/$gen"
        var cmd = original
        val args = Json.parseToJsonElement(cmd.args).jsonObject
        val label = args.filterKeys { it != "taskId" && it != "intent" }.entries.joinToString(" ") {
            it.key + "=" + it.value.jsonPrimitive.content
        }
        fun current() = isForeground && sessionGeneration.get() == gen && uiState.value.taskId == cmd.taskId &&
            foregroundTarget.let { it == null || it == cmd.taskId } &&
            System.currentTimeMillis() < taskExpires && uiState.value.hasCameraPermission
        suspend fun move(status: CommandStatus, detail: String = ""): Boolean {
            cmd = store.advance(cmd, status, session, detail) ?: return false
            _uiState.update {
                if (it.taskId != cmd.taskId) it else it.copy(command = cmd.copy(args = label))
            }
            return true
        }
        if (!current()) {
            move(if (System.currentTimeMillis() >= taskExpires) CommandStatus.EXPIRED else CommandStatus.CANCELLED)
            return
        }
        if (!store.authorized(cmd)) {
            move(CommandStatus.CANCELLED, "permission")
            return
        }
        if (cmd.analysis) {
            if (!move(CommandStatus.WAITING_AUTHORIZATION)) return
            synchronized(controlMutationLock) {
                if (current()) args["intent"]?.jsonPrimitive?.content?.let(::updateAiUserIntent)
            }
            // Only the foreground Analyze button can supply this exact command ID.
            while (current()) {
                val confirmed = kotlinx.coroutines.withTimeoutOrNull(1000) { analysisConfirmations.receive() }
                if (!store.authorized(cmd)) {
                    move(CommandStatus.CANCELLED, "permission")
                    return
                }
                if (confirmed == cmd.commandId) break
            }
            if (!current()) {
                move(CommandStatus.CANCELLED)
                return
            }
            if (!move(CommandStatus.EXECUTING)) return
            val version = synchronized(controlMutationLock) {
                if (current() && !uiState.value.aiAnalysis.isInFlight &&
                    uiState.value.previewState == CameraPreviewState.PREVIEWING) {
                    beginAnalysis(cmd)
                    uiState.value.aiAnalysis.analysisId
                } else null
            }
            if (version == null) {
                move(CommandStatus.CANCELLED)
                return
            }
            while (current()) {
                val ai = uiState.value.aiAnalysis
                if (ai.analysisId != version || !store.authorized(cmd)) {
                    synchronized(controlMutationLock) {
                        if (uiState.value.aiAnalysis.analysisId == version && uiState.value.taskId == cmd.taskId) {
                            val submitted = pendingAiVerifyRequestVersion
                            cancelAiSceneAnalysis()
                            if (submitted != 0L && requestVersionCounter.get() == submitted) restoreLastAdjustment(false)
                        }
                    }
                    break
                }
                if (ai.status == AiAnalysisStatus.SUBMITTED && cmd.status != CommandStatus.VERIFYING)
                    if (!move(CommandStatus.VERIFYING)) return
                if (!ai.isInFlight) {
                    move(when (ai.status) {
                        AiAnalysisStatus.APPLIED -> CommandStatus.APPLIED
                        AiAnalysisStatus.PARTIAL -> CommandStatus.PARTIAL
                        AiAnalysisStatus.FAILED -> CommandStatus.FAILED
                        else -> CommandStatus.CANCELLED
                    }, ai.status.name)
                    return
                }
                delay(150)
            }
            move(CommandStatus.CANCELLED)
            return
        }
        if (!move(CommandStatus.EXECUTING)) return
        val start = System.nanoTime()
        while (current() && (uiState.value.latestTelemetry == null ||
                "goal" in args && freshBaseline() == null) && System.nanoTime() - start < 1_500_000_000L) delay(50)
        if (!current() || !store.authorized(cmd)) {
            move(CommandStatus.CANCELLED, "permission")
            return
        }
        if (!store.validCommand(cmd)) {
            move(CommandStatus.CANCELLED, "permission")
            return
        }
        val adjustment = synchronized(controlMutationLock) {
            val state = uiState.value
            if (!current() || state.previewState != CameraPreviewState.PREVIEWING || state.aiAnalysis.isInFlight) null
            else agentAdjustment(state, args)?.also { change ->
                if (change.requested.isNotEmpty()) {
                    undoEpochs = userEpochs
                    preAiControlSnapshot = state.controlState
                    resetExposureFeedbackStateLocked()
                    commandVersion = applyControlStateUpdateLocked(change.state, false, forceSubmit = true)
                    _uiState.update { it.copy(aiAnalysis = AiAnalysisState(userIntent = it.aiAnalysis.userIntent, canUndoAi = true)) }
                }
            }
        }
        if (adjustment == null || adjustment.requested.isEmpty()) {
            move(CommandStatus.FAILED, adjustment?.skipped?.joinToString() ?: "unavailable")
            return
        }
        val version = commandVersion
        try {
            if (!move(CommandStatus.VERIFYING)) return
            val until = System.nanoTime() + 3_500_000_000L
            var checked = emptyList<String>()
            while (current() && System.nanoTime() < until) {
                val state = uiState.value
                if (requestVersionCounter.get() != version || state.lastRequestError != null) break
                if (!store.authorized(cmd)) {
                    synchronized(controlMutationLock) {
                        if (current() && requestVersionCounter.get() == version) restoreLastAdjustment(userUndo = false)
                    }
                    move(CommandStatus.CANCELLED, "permission")
                    return
                }
                val v = state.liveVerification
                val m = state.latestTelemetry
                if (m?.requestVersion == version && v?.requestVersion == version && v.captureMetadataAvailable &&
                    v.submissionState == RequestSubmissionState.CONFIRMED) {
                    checked = listOf(v.iso, v.shutter, v.focus, v.whiteBalance, v.evCompensation).filter {
                        it.parameter in adjustment.requested && (it.status == ParamVerificationStatus.APPLIED ||
                            it.status == ParamVerificationStatus.AUTO_MANAGED && when (it.parameter) {
                                "focus" -> m.afState in setOf("PASSIVE_FOCUSED", "FOCUSED_LOCKED")
                                "whiteBalance" -> m.awbMode == "AUTO" && m.awbState != "SEARCHING"
                                "iso" -> m.sensorSensitivityIso != null && m.aeState != "SEARCHING"
                                "shutter" -> m.sensorExposureTimeNs != null && m.aeState != "SEARCHING"
                                else -> false
                            })
                    }.map { it.parameter + "=" + it.actualDisplay }
                    if (checked.size == adjustment.requested.size) break
                }
                delay(125)
            }
            val outcome = when {
                !current() || requestVersionCounter.get() != version -> CommandStatus.CANCELLED
                checked.isEmpty() -> CommandStatus.FAILED
                checked.size < adjustment.requested.size || adjustment.skipped.isNotEmpty() -> CommandStatus.PARTIAL
                else -> CommandStatus.APPLIED
            }
            if (outcome == CommandStatus.CANCELLED || outcome == CommandStatus.FAILED) {
                synchronized(controlMutationLock) {
                    if (uiState.value.taskId == cmd.taskId && commandVersion == version &&
                        requestVersionCounter.get() == version) restoreLastAdjustment(userUndo = false)
                }
            }
            val unverified = adjustment.requested - checked.map { it.substringBefore('=') }.toSet()
            move(outcome, (checked + adjustment.skipped + unverified.map { "$it:unverified" }).joinToString())
        } finally {
            synchronized(controlMutationLock) { if (commandVersion == version) commandVersion = 0 }
        }
    }

    private var expiryJob: kotlinx.coroutines.Job? = null

    private fun detachTask(id: String) {
        synchronized(controlMutationLock) {
            if (uiState.value.taskId != id) return
            expiryJob?.cancel()
            expiryJob = null
            cancelAiSceneAnalysis()
            restoreTaskControls()
            _uiState.update { it.copy(taskId = null, vision = null, command = null, aiAnalysis = AiAnalysisState()) }
        }
        scope.launch {
            val pending = tasks?.next() != null
            _uiState.update { it.copy(queuedTask = pending && it.taskId == null) }
        }
    }

    fun validateActiveVision() {
        val state = uiState.value
        val id = state.taskId ?: return
        val store = tasks ?: return
        if (state.vision != null) scope.launch {
            if (!store.validVision(id)) {
                store.transition(id, Phase.CANCELLED)
                detachTask(id)
            }
        }
    }

    fun cancelCurrentTask() {
        val id = uiState.value.taskId ?: return
        scope.launch { tasks?.transition(id, Phase.CANCELLED) }
    }

    private fun restoreTaskControls() {
        val (base, epochs) = taskBaseline ?: return
        taskBaseline = null
        commandVersion = 0L
        preAiControlSnapshot = null
        val cur = uiState.value.controlState
        val restored = base.restoreUnedited(cur, epochs, userEpochs)
        resetExposureFeedbackStateLocked()
        val next = cur.copy(shootingMode = restored.shootingMode, exposure = restored.exposure,
            focus = restored.focus, whiteBalance = restored.whiteBalance, lastAiRationale = null)
        if (uiState.value.isCapturing) restoreAfterStill = sessionGeneration.get()
        applyControlStateUpdateLocked(cur.activeBounds?.let { CameraControlEngine.clampStateToBounds(next, it) } ?: next, false, forceSubmit = true)
    }

    fun takeNextTask(explicit: Boolean = true, requested: String? = null) {
        val store = tasks ?: return
        val owner = foregroundOwner
        scope.launch {
            val accepted = store.claim(requested) { task ->
                synchronized(controlMutationLock) {
                    val state = uiState.value
                    if (owner !== foregroundOwner) return@claim false
                    if (!explicit && task.phase == Phase.PENDING_HANDOFF) return@claim false
                    if (!isForeground || state.taskId == task.id || state.taskId != null && requested == null) return@claim false
                    if (state.isCapturing || state.aiAnalysis.isInFlight ||
                        (!explicit && state.aiAnalysis.userIntent.isNotBlank())) {
                        _uiState.update { it.copy(queuedTask = true) }
                        return@claim false
                    }
                    cancelAiSceneAnalysis()
                    expiryJob?.cancel()
                    restoreTaskControls()
                    if (preAiControlSnapshot != null) undoLastAiAdjustment()
                    foregroundTarget = task.id
                    if (task.visionGoal == null) taskBaseline = uiState.value.controlState to userEpochs
                    taskExpires = task.expires
                    _uiState.update { it.copy(taskId = task.id, queuedTask = false, command = null, handoffRejected = false,
                        vision = task.visionGoal?.let { name -> VisionState(VisionGoal.valueOf(name)) },
                        aiAnalysis = AiAnalysisState(userIntent = task.intent)) }
                    val id = task.id
                    val expires = task.expires
                    expiryJob = scope.launch {
                        do {
                            delay((expires - System.currentTimeMillis()).coerceAtLeast(1))
                        } while (store.next()?.id == id)
                        detachTask(id)
                    }
                    true
                }
            }
            val next = store.next()
            if (owner !== foregroundOwner) return@launch
            _uiState.update { it.copy(queuedTask = next != null && it.taskId == null,
                handoffRejected = requested != null && !accepted && it.taskId != requested) }
        }
    }

    // An old Activity can stop and destroy its TextureView after the next one has started.
    @Volatile private var foregroundOwner: Any? = null
    private var surfaceOwner: Any? = null

    fun onForegroundStarted(requested: String? = null, owner: Any? = null) {
        if (isForeground && foregroundOwner !== owner) onForegroundStopped(foregroundOwner)
        if (surfaceOwner !== owner) attachedSurfaceTexture = null
        foregroundOwner = owner
        // Never run the previous queue while a different (or invalid) handoff is being resolved.
        foregroundTarget = requested
        isForeground = true
        validateActiveVision()
        takeNextTask(explicit = requested != null, requested = requested)
        val state = _uiState.value
        if (state.deviceReport == null) {
            scanCapabilities(autoOpenIfReady = true)
        } else if (state.hasCameraPermission && state.availableCameras.isNotEmpty()) {
            openSelectedCameraIfReady()
        }
    }

    fun onForegroundStopped(owner: Any? = null) {
        if (owner !== foregroundOwner) return
        isForeground = false
        lastAutoBaselineTelemetry = null
        telemetryNs = 0L
        cancelInFlightAiInternal(markCancelledUi = true, clearPendingStale = true)
        synchronized(openLock) {
            isForeground = false
            activeOpenedCameraId = null
            activeOpenedSurface = null
            val nextGen = sessionGeneration.incrementAndGet()
            backend.closeSessionAsync(nextGen)
        }
        _uiState.update { prev ->
            val nextState = when {
                !prev.hasCameraPermission -> CameraPreviewState.PERMISSION_REQUIRED
                prev.availableCameras.isEmpty() -> CameraPreviewState.NO_CAMERA
                else -> CameraPreviewState.PAUSED
            }
            prev.copy(
                previewState = nextState,
                isCapturing = false
            )
        }
    }

    fun onSurfaceAvailable(surfaceTexture: SurfaceTexture, owner: Any? = null) {
        if (isForeground && owner !== foregroundOwner) return
        surfaceOwner = owner
        attachedSurfaceTexture = surfaceTexture
        if (isForeground && _uiState.value.hasCameraPermission) {
            openSelectedCameraIfReady()
        }
    }

    fun onSurfaceDestroyed(owner: Any? = null) {
        if (owner !== surfaceOwner) return
        surfaceOwner = null
        cancelAiSceneAnalysis()
        synchronized(openLock) {
            attachedSurfaceTexture = null
            activeOpenedCameraId = null
            activeOpenedSurface = null
            val nextGen = sessionGeneration.incrementAndGet()
            backend.closeSessionAsync(nextGen)
        }
        _uiState.update { prev ->
            if (prev.previewState == CameraPreviewState.PREVIEWING || prev.previewState == CameraPreviewState.OPENING) {
                prev.copy(previewState = CameraPreviewState.PAUSED, isCapturing = false)
            } else {
                prev
            }
        }
    }

    fun selectCamera(cameraId: String) {
        val state = _uiState.value
        if (state.isCapturing) return
        if (state.selectedCameraId == cameraId && state.previewState == CameraPreviewState.PREVIEWING) return
        val unit = state.availableCameras.firstOrNull { it.cameraId == cameraId } ?: return
        val raw = rawCharacteristicsById[cameraId] ?: RawCameraCharacteristics(cameraId)

        cancelInFlightAiInternal(markCancelledUi = true, clearPendingStale = true)
        synchronized(openLock) {
            activeOpenedCameraId = null
            activeOpenedSurface = null
            val nextGen = sessionGeneration.incrementAndGet()
            backend.closeSessionAsync(nextGen)
        }
        synchronized(controlMutationLock) {
            lastAutoBaselineTelemetry = null
            lastAutoWbTransform3x3 = null
            lastAutoWbGainsRgbg = null
            preAiControlSnapshot = null
            pendingAiVerifyRequestVersion = 0L
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(shutter = true, iso = true, ev = true, focus = true, wb = true)
            val nextControl = buildInitializedControlState(
                current = _uiState.value.controlState.copy(requestedZoomRatio = 1.0f, selectedLensTargetId = null, activePhysicalCameraId = null),
                unit = unit,
                raw = raw
            )
            _uiState.update {
                it.copy(
                    selectedCameraId = cameraId,
                    controlState = nextControl,
                    resolvedParams = null,
                    liveVerification = null,
                    latestTelemetry = null,
                    errorMessage = null,
                    isCapturing = false,
                    aiAnalysis = AiAnalysisState(userIntent = it.aiAnalysis.userIntent)
                )
            }
        }
        openSelectedCameraIfReady()
    }

    fun flipFrontBack() {
        val state = _uiState.value
        if (state.isCapturing) return
        val current = state.selectedCamera ?: return
        val targetFacing = if (current.lensFacing == "FRONT") "BACK" else "FRONT"
        val candidates = state.availableCameras.filter { it.lensFacing == targetFacing }
        if (candidates.isEmpty()) return
        val preferred = CameraCapabilityEvaluator.selectDefaultCameraId(candidates) ?: candidates.first().cameraId
        selectCamera(preferred)
    }

    /**
     * Switches among logical multi-camera rear lenses (e.g. Ultra-Wide / Main / Telephoto on Xiaomi 15 Pro)
     * strictly via public Camera2 CONTROL_ZOOM_RATIO — never opening unexposed physical Camera IDs directly.
     * Re-evaluates active lens bounds immediately against expected physical lens characteristics!
     */
    fun selectLensTarget(targetId: String) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            if (state.isCapturing) return
            val unit = state.selectedCamera ?: return
            val raw = rawCharacteristicsById[unit.cameraId] ?: return
            val target = state.controlState.availableLensTargets.firstOrNull { it.targetId == targetId } ?: return
            invalidateLensState()

            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked()
            val nextBounds = CameraControlEngine.computeActiveLensBounds(
                unit = unit,
                raw = raw,
                activePhysicalCameraId = target.expectedPhysicalCameraId
            )
            val updated = CameraControlEngine.clampStateToBounds(
                state.controlState.copy(
                    selectedLensTargetId = target.targetId,
                    requestedZoomRatio = target.zoomRatio,
                    activePhysicalCameraId = target.expectedPhysicalCameraId,
                    activeBounds = nextBounds
                ),
                nextBounds
            )
            applyControlStateUpdateLocked(updated, triggerTapAf = false)
        }
    }

    private fun invalidateLensState() {
        cancelAiSceneAnalysis()
        preAiControlSnapshot = null
        lastAutoBaselineTelemetry = null
        lastAutoWbTransform3x3 = null
        lastAutoWbGainsRgbg = null
        resetExposureFeedbackStateLocked()
        _uiState.update { it.copy(aiAnalysis = AiAnalysisState(userIntent = it.aiAnalysis.userIntent)) }
    }

    fun setZoomRatio(ratio: Float) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            if (state.isCapturing) return
            val bounds = state.controlState.activeBounds ?: return
            val clamped = ratio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
            if (clamped != state.controlState.requestedZoomRatio) invalidateLensState()
            val nearestTarget = state.controlState.availableLensTargets.minByOrNull { kotlin.math.abs(it.zoomRatio - clamped) }
            bumpUserEpochsLocked()
            val updated = state.controlState.copy(
                requestedZoomRatio = clamped,
                selectedLensTargetId = nearestTarget?.takeIf { kotlin.math.abs(it.zoomRatio - clamped) <= 0.15f }?.targetId
            )
            applyControlStateUpdateLocked(updated, triggerTapAf = false)
        }
    }

    // === Unified AUTO / PRO Mode & 4-Parameter Controls (ALL serialized under controlMutationLock) ===

    fun setShootingMode(mode: ShootingMode) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val cur = state.controlState
            if (cur.shootingMode == mode) return
            val updated = if (mode == ShootingMode.AUTO) {
                cancelAiSceneAnalysis()
                resetExposureFeedbackStateLocked()
                bumpUserEpochsLocked(shutter = true, iso = true, ev = true, focus = true, wb = true)
                preAiControlSnapshot = null
                _uiState.update { it.copy(aiAnalysis = AiAnalysisState(userIntent = it.aiAnalysis.userIntent)) }
                cur.automaticParameters().copy(shootingMode = ShootingMode.AUTO)
            } else {
                bumpUserEpochsLocked()
                val bounds = cur.activeBounds
                val seededExp = if (bounds != null) {
                    CameraControlEngine.seedManualExposureFromTelemetry(cur.exposure, state.latestTelemetry, bounds)
                } else {
                    cur.exposure
                }
                val seededWb = CameraControlEngine.seedManualWhiteBalanceFromTelemetry(cur.whiteBalance, state.latestTelemetry)
                cur.copy(
                    shootingMode = ShootingMode.PRO,
                    exposure = seededExp,
                    whiteBalance = seededWb
                )
            }
            applyControlStateUpdateLocked(updated, triggerTapAf = false)
        }
    }

    fun setShutterNs(shutterNs: Long) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualShutter) return
            val range = bounds.exposureTimeRangeNs ?: return
            val clamped = shutterNs.coerceIn(range.min, range.max)
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(shutter = true)
            val seeded = CameraControlEngine.seedManualExposureFromTelemetry(state.controlState.exposure, state.latestTelemetry, bounds)
            val nextMode = if (seeded.shutterMode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    exposure = seeded.copy(shutterMode = nextMode, targetShutterNs = clamped, aeLocked = false)
                ),
                triggerTapAf = false
            )
        }
    }

    fun setShutterAuto() {
        synchronized(controlMutationLock) {
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(shutter = true)
            val cur = _uiState.value.controlState
            applyControlStateUpdateLocked(
                cur.copy(exposure = cur.exposure.copy(shutterMode = ParamControlMode.AUTO, targetShutterNs = null)),
                triggerTapAf = false
            )
        }
    }

    fun toggleShutterLock() {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualShutter) return
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(shutter = true)
            val exp = state.controlState.exposure
            val nextExp = if (exp.shutterMode == ParamControlMode.LOCKED) {
                exp.copy(shutterMode = ParamControlMode.MANUAL)
            } else {
                val seeded = CameraControlEngine.seedManualExposureFromTelemetry(exp, state.latestTelemetry, bounds)
                seeded.copy(shutterMode = ParamControlMode.LOCKED, aeLocked = false)
            }
            applyControlStateUpdateLocked(
                state.controlState.copy(shootingMode = ShootingMode.PRO, exposure = nextExp),
                triggerTapAf = false
            )
        }
    }

    fun setIso(iso: Int) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualIso) return
            val range = bounds.isoSensitivityRange ?: return
            val clamped = iso.coerceIn(range.min, range.max)
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(iso = true)
            val seeded = CameraControlEngine.seedManualExposureFromTelemetry(state.controlState.exposure, state.latestTelemetry, bounds)
            val nextMode = if (seeded.isoMode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    exposure = seeded.copy(isoMode = nextMode, targetIso = clamped, aeLocked = false)
                ),
                triggerTapAf = false
            )
        }
    }

    fun setIsoAuto() {
        synchronized(controlMutationLock) {
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(iso = true)
            val cur = _uiState.value.controlState
            applyControlStateUpdateLocked(
                cur.copy(exposure = cur.exposure.copy(isoMode = ParamControlMode.AUTO, targetIso = null)),
                triggerTapAf = false
            )
        }
    }

    fun toggleIsoLock() {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualIso) return
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(iso = true)
            val exp = state.controlState.exposure
            val nextExp = if (exp.isoMode == ParamControlMode.LOCKED) {
                exp.copy(isoMode = ParamControlMode.MANUAL)
            } else {
                val seeded = CameraControlEngine.seedManualExposureFromTelemetry(exp, state.latestTelemetry, bounds)
                seeded.copy(isoMode = ParamControlMode.LOCKED, aeLocked = false)
            }
            applyControlStateUpdateLocked(
                state.controlState.copy(shootingMode = ShootingMode.PRO, exposure = nextExp),
                triggerTapAf = false
            )
        }
    }

    fun setEvCompensationSteps(steps: Int) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val range = state.controlState.activeBounds?.aeCompensationRange ?: return
            val clamped = steps.coerceIn(range.min, range.max)
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(ev = true)
            applyControlStateUpdateLocked(
                state.controlState.copy(exposure = state.controlState.exposure.copy(evCompensationSteps = clamped)),
                triggerTapAf = false
            )
        }
    }

    fun toggleAeLock() {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsAeLock) return
            bumpUserEpochsLocked(shutter = true, iso = true, ev = true)
            val exp = state.controlState.exposure
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    exposure = exp.copy(aeLocked = !exp.aeLocked)
                ),
                triggerTapAf = false
            )
        }
    }

    fun setFocusDistanceDiopters(diopters: Float) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualFocus) return
            val clamped = diopters.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
            bumpUserEpochsLocked(focus = true)
            val nextMode = if (state.controlState.focus.mode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    focus = state.controlState.focus.copy(
                        mode = nextMode,
                        targetFocusDistanceDiopters = clamped,
                        tapPoint = null,
                        subjectBox = null
                    )
                ),
                triggerTapAf = false
            )
        }
    }

    fun setFocusAuto() {
        synchronized(controlMutationLock) {
            bumpUserEpochsLocked(focus = true)
            val cur = _uiState.value.controlState
            applyControlStateUpdateLocked(
                cur.copy(focus = cur.focus.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null, tapPoint = null, subjectBox = null)),
                triggerTapAf = false
            )
        }
    }

    fun toggleFocusLock() {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualFocus) return
            bumpUserEpochsLocked(focus = true)
            val foc = state.controlState.focus
            val nextFoc = if (foc.mode == ParamControlMode.LOCKED) {
                foc.copy(mode = ParamControlMode.MANUAL)
            } else {
                val seeded = CameraControlEngine.seedManualFocusFromTelemetry(foc, state.latestTelemetry, bounds)
                seeded.copy(mode = ParamControlMode.LOCKED, tapPoint = null, subjectBox = null)
            }
            applyControlStateUpdateLocked(
                state.controlState.copy(shootingMode = ShootingMode.PRO, focus = nextFoc),
                triggerTapAf = false
            )
        }
    }

    fun tapToFocusViewfinder(
        viewX: Float,
        viewY: Float,
        viewWidth: Int,
        viewHeight: Int,
        displayRotationDegrees: Int
    ) {
        val state = _uiState.value
        val unit = state.selectedCamera ?: return
        val normalized = CameraCoordinateMapper.viewfinderTouchToBufferNormalized(
            viewX = viewX,
            viewY = viewY,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            previewSize = state.activePreviewSize,
            sensorOrientation = unit.sensorOrientation,
            displayRotationDegrees = displayRotationDegrees
        )
        tapToFocus(normalized.x, normalized.y, displayRotationDegrees)
    }

    fun tapToFocus(normalizedX: Float, normalizedY: Float, displayRotationDegrees: Int) {
        synchronized(controlMutationLock) {
            updateDisplayRotationDegrees(displayRotationDegrees)
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsTapToFocus) return
            if (state.controlState.focus.mode == ParamControlMode.LOCKED) return
            bumpUserEpochsLocked(focus = true)
            val nextFocus = state.controlState.focus.copy(
                mode = ParamControlMode.AUTO,
                targetFocusDistanceDiopters = null,
                tapPoint = NormalizedPoint(normalizedX.coerceIn(0f, 1f), normalizedY.coerceIn(0f, 1f)),
                subjectBox = null,
                tapTriggerNonce = state.controlState.focus.tapTriggerNonce + 1L
            )
            applyControlStateUpdateLocked(
                state.controlState.copy(focus = nextFocus),
                triggerTapAf = true
            )
        }
    }

    fun setWhiteBalancePreset(preset: WhiteBalancePreset) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (preset !in bounds.supportedAwbPresets) return
            bumpUserEpochsLocked(wb = true)
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    whiteBalance = state.controlState.whiteBalance.copy(
                        mode = ParamControlMode.AUTO,
                        lockSource = WhiteBalanceLockSource.NONE,
                        preset = preset,
                        targetApproximateKelvin = null
                    )
                ),
                triggerTapAf = false
            )
        }
    }

    fun setWhiteBalanceApproximateKelvin(kelvin: Int) {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsManualWhiteBalance) return
            bumpUserEpochsLocked(wb = true)
            val clampedK = kelvin.coerceIn(2500, 8500)
            val gains = CameraControlEngine.approximateKelvinToRgbgGains(clampedK)
            val wasLocked = state.controlState.whiteBalance.mode == ParamControlMode.LOCKED
            val nextMode = if (wasLocked) ParamControlMode.LOCKED else ParamControlMode.MANUAL
            val nextLockSource = if (wasLocked) WhiteBalanceLockSource.MANUAL_CC else WhiteBalanceLockSource.NONE
            val hardwareCcm = state.controlState.whiteBalance.targetTransform3x3
                ?: lastAutoWbTransform3x3
                ?: state.latestTelemetry?.colorCorrectionTransform3x3
            applyControlStateUpdateLocked(
                state.controlState.copy(
                    shootingMode = ShootingMode.PRO,
                    whiteBalance = state.controlState.whiteBalance.copy(
                        mode = nextMode,
                        lockSource = nextLockSource,
                        preset = WhiteBalancePreset.AUTO,
                        targetApproximateKelvin = clampedK,
                        targetGainsRgbg = gains,
                        targetTransform3x3 = hardwareCcm
                    )
                ),
                triggerTapAf = false
            )
        }
    }

    fun setWhiteBalanceAuto() {
        synchronized(controlMutationLock) {
            bumpUserEpochsLocked(wb = true)
            val cur = _uiState.value.controlState
            applyControlStateUpdateLocked(
                cur.copy(
                    whiteBalance = cur.whiteBalance.copy(
                        mode = ParamControlMode.AUTO,
                        lockSource = WhiteBalanceLockSource.NONE,
                        preset = WhiteBalancePreset.AUTO,
                        targetApproximateKelvin = null
                    )
                ),
                triggerTapAf = false
            )
        }
    }

    fun toggleWhiteBalanceLock() {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val bounds = state.controlState.activeBounds ?: return
            if (!bounds.supportsAwbLock && !bounds.supportsManualWhiteBalance) return
            bumpUserEpochsLocked(wb = true)
            val wb = state.controlState.whiteBalance
            val nextWb = if (wb.mode == ParamControlMode.LOCKED) {
                when (wb.lockSource) {
                    WhiteBalanceLockSource.MANUAL_CC -> wb.copy(
                        mode = ParamControlMode.MANUAL,
                        lockSource = WhiteBalanceLockSource.NONE
                    )
                    WhiteBalanceLockSource.PRESET -> wb.copy(
                        mode = ParamControlMode.AUTO,
                        lockSource = WhiteBalanceLockSource.NONE
                    )
                    WhiteBalanceLockSource.AUTO_AWB, WhiteBalanceLockSource.NONE -> wb.copy(
                        mode = ParamControlMode.AUTO,
                        lockSource = WhiteBalanceLockSource.NONE
                    )
                }
            } else {
                when {
                    wb.mode == ParamControlMode.MANUAL -> {
                        val seeded = CameraControlEngine.seedManualWhiteBalanceFromTelemetry(wb, state.latestTelemetry)
                        seeded.copy(
                            mode = ParamControlMode.LOCKED,
                            lockSource = WhiteBalanceLockSource.MANUAL_CC,
                            targetTransform3x3 = seeded.targetTransform3x3 ?: lastAutoWbTransform3x3
                        )
                    }
                    wb.preset != WhiteBalancePreset.AUTO -> wb.copy(
                        mode = ParamControlMode.LOCKED,
                        lockSource = WhiteBalanceLockSource.PRESET
                    )
                    else -> wb.copy(
                        mode = ParamControlMode.LOCKED,
                        lockSource = WhiteBalanceLockSource.AUTO_AWB,
                        targetGainsRgbg = lastAutoWbGainsRgbg ?: state.latestTelemetry?.colorCorrectionGainsRgbg ?: wb.targetGainsRgbg,
                        targetTransform3x3 = lastAutoWbTransform3x3 ?: state.latestTelemetry?.colorCorrectionTransform3x3 ?: wb.targetTransform3x3
                    )
                }
            }
            applyControlStateUpdateLocked(
                state.controlState.copy(shootingMode = ShootingMode.PRO, whiteBalance = nextWb),
                triggerTapAf = false
            )
        }
    }

    private fun CameraControlState.automaticParameters() = copy(
        exposure = ExposureControlState(), focus = FocusControlState(),
        whiteBalance = WhiteBalanceControlState(), lastAiRationale = null
    )

    /** One-tap restore all 4 parameters (Exposure/ISO, Focus, WB, EV) back to AUTO while staying in current mode. */
    fun resetAllParametersToAuto() {
        cancelAiSceneAnalysis()
        synchronized(controlMutationLock) {
            resetExposureFeedbackStateLocked()
            bumpUserEpochsLocked(shutter = true, iso = true, ev = true, focus = true, wb = true)
            preAiControlSnapshot = null
            pendingAiVerifyRequestVersion = 0L
            val cur = _uiState.value.controlState
            applyControlStateUpdateLocked(cur.automaticParameters(), triggerTapAf = false)
            _uiState.update { it.copy(aiAnalysis = AiAnalysisState(userIntent = it.aiAnalysis.userIntent)) }
        }
    }

    /**
     * Phase 0.2/0.3 unified structured AI policy entry point (serialized under [controlMutationLock]).
     * Validates against live active lens bounds and strictly respects all user-LOCKED parameters.
     */
    fun applyAiPhotographyPolicy(
        policy: AiPhotographyPolicy,
    ): AiPolicyApplicationResult? {
        synchronized(controlMutationLock) {
            val state = _uiState.value
            val unit = state.selectedCamera ?: return null
            val raw = rawCharacteristicsById[unit.cameraId] ?: return null
            val preSnapshot = state.controlState
            val res = CameraControlEngine.applyAiPolicy(
                currentState = preSnapshot,
                policy = policy,
                unit = unit,
                raw = raw,
                baselineTelemetry = liveBaseline(state),
            )
            undoEpochs = userEpochs
            preAiControlSnapshot = preSnapshot
            resetExposureFeedbackStateLocked()
            applyControlStateUpdateLocked(
                res.updatedState,
                triggerTapAf = policy.focusTarget == AiFocusTarget.TAP_POINT && "focus" !in res.lockedOverridesSkipped
            )
            _uiState.update { it.copy(aiAnalysis = it.aiAnalysis.copy(canUndoAi = true)) }
            return res
        }
    }

    // === Phase 0.3: Cloud Multimodal Model Settings & Active Single-Frame AI Photography ===

    fun saveCloudModelConfig(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        newApiKey: String? = null
    ): Result<CloudModelConfig> {
        val result = aiModelConfigRepository.saveConfig(baseUrl, modelName, timeoutSeconds, newApiKey)
        result.onSuccess { cfg ->
            _uiState.update { it.copy(cloudModelConfig = cfg) }
        }
        return result
    }

    fun clearCloudApiKey(): Result<CloudModelConfig> {
        val result = aiModelConfigRepository.clearApiKey()
        result.onSuccess { cfg ->
            _uiState.update { it.copy(cloudModelConfig = cfg) }
        }
        return result
    }

    fun testCloudModelConnection(
        baseUrl: String,
        modelName: String,
        timeoutSeconds: Int,
        apiKeyOverride: String?,
        onResult: (ConnectionTestResult) -> Unit
    ): CancelSignal {
        val signal = CancelSignal()
        scope.launch {
            val normalizedUrl = OpenAiMultimodalPhotographyProvider.normalizeBaseUrl(baseUrl)
            val resolvedKey = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: aiModelConfigRepository.readCredentialsForRequest()
                    ?.takeIf { it.baseUrl == normalizedUrl }
                    ?.apiKey
            if (normalizedUrl == null) {
                onResult(ConnectionTestResult(success = false, message = "Base URL is required."))
                return@launch
            }
            if (modelName.trim().isEmpty()) {
                onResult(ConnectionTestResult(success = false, message = "Model name is required."))
                return@launch
            }
            if (resolvedKey.isNullOrBlank()) {
                onResult(ConnectionTestResult(success = false, message = "API key is required."))
                return@launch
            }
            val creds = CloudModelCredentials(
                baseUrl = normalizedUrl,
                modelName = modelName.trim(),
                apiKey = resolvedKey,
                timeoutSeconds = timeoutSeconds.coerceIn(
                    CloudModelConfig.MIN_TIMEOUT_SECONDS,
                    CloudModelConfig.MAX_TIMEOUT_SECONDS
                )
            )
            val res = multimodalProvider.testConnection(creds, signal)
            onResult(res)
        }
        return signal
    }

    fun updateAiUserIntent(intent: String) {
        val trimmed = intent.take(if (uiState.value.vision != null) 400 else AiPhotographyPromptBuilder.MAX_INTENT_LENGTH)
        _uiState.update { it.copy(aiAnalysis = it.aiAnalysis.copy(userIntent = trimmed)) }
    }

    fun dismissAiResult() {
        _uiState.update { prev ->
            if (prev.aiAnalysis.isInFlight) prev
            else prev.copy(
                aiAnalysis = prev.aiAnalysis.copy(
                    status = AiAnalysisStatus.IDLE,
                    pendingStaleStrategy = null,
                    errorMessage = null
                )
            )
        }
    }

    /**
     * Explicit user-triggered single-frame AI Photography analysis (Phase 0.3 Sections 4–9).
     * Strictly single-flight: cancels any prior in-flight request; NEVER triggers automatically;
     * NEVER blocks normal viewfinder or still photo shutter!
     */
    fun setVisionGoal(goal: VisionGoal?) = synchronized(controlMutationLock) {
        val state = uiState.value
        if (state.taskId != null || state.aiAnalysis.isInFlight || state.isCapturing) return@synchronized
        cancelAiSceneAnalysis()
        _uiState.update { it.copy(vision = goal?.let { g -> VisionState(g) },
            aiAnalysis = AiAnalysisState(userIntent = if (goal != null && state.vision != null) state.aiAnalysis.userIntent else "")) }
    }

    fun startAiSceneAnalysis() {
        val cmd = uiState.value.command
        if (cmd?.analysis == true) {
            if (cmd.status == CommandStatus.WAITING_AUTHORIZATION) {
                if (isForeground) analysisConfirmations.trySend(cmd.commandId)
                return
            }
            if (cmd.status == CommandStatus.EXECUTING || cmd.status == CommandStatus.VERIFYING) return
        }
        beginAnalysis()
    }

    private fun beginAnalysis(command: PhotoCommand? = null): Unit = synchronized(controlMutationLock) {
        cancelAiSceneAnalysis()
        val snapshotState = _uiState.value
        if (!snapshotState.hasCameraPermission || !isForeground || snapshotState.previewState != CameraPreviewState.PREVIEWING) {
            _uiState.update {
                it.copy(
                    aiAnalysis = it.aiAnalysis.copy(
                        status = AiAnalysisStatus.FAILED,
                        errorMessage = "Camera preview is not active."
                    )
                )
            }
            return
        }
        val cam = snapshotState.selectedCamera ?: return
        val credentials = aiModelConfigRepository.readCredentialsForRequest()
        if (credentials == null) {
            _uiState.update {
                it.copy(
                    aiAnalysis = it.aiAnalysis.copy(
                        status = AiAnalysisStatus.FAILED,
                        errorMessage = "Cloud AI model is not configured. Open Model Settings first."
                    )
                )
            }
            return
        }

        val analysisId = aiAnalysisIdCounter.incrementAndGet()
        val cancelSignal = CancelSignal()
        val myGen = sessionGeneration.get()
        val startedEpochs = synchronized(controlMutationLock) { userEpochs }
        val userIntent = snapshotState.aiAnalysis.userIntent
        val vision = snapshotState.vision
        val task = snapshotState.taskId
        val token = "$processId/$myGen/$analysisId"
        fun current() = isAnalysisStillCurrent(analysisId, myGen) && !cancelSignal.isCancelled &&
            uiState.value.taskId == task && (task == null || System.currentTimeMillis() < taskExpires)
        val startControlState = snapshotState.controlState
        val startDisplayRot = lastDisplayRotationDegrees
        val totalStartNano = System.nanoTime()

        synchronized(controlMutationLock) {
            activeAiCancelSignal?.cancel()
            activeAiCancelSignal = cancelSignal
            activeAiAnalysisId = analysisId
        }

        _uiState.update { prev ->
            prev.copy(
                vision = vision?.copy(result = null),
                aiAnalysis = prev.aiAnalysis.copy(
                    status = AiAnalysisStatus.CAPTURING_FRAME,
                    analysisId = analysisId,
                    timings = null, latestStrategy = null, lastApplicationResult = null, manuallyEdited = false,
                    uploadedDimensions = null, uploadedByteCount = null,
                    errorMessage = null,
                    sceneValidity = null,
                    pendingStaleStrategy = null
                )
            )
        }

        val grantWatch = if (vision != null && task != null) scope.launch {
            while (current()) {
                delay(500)
                if (current() && tasks?.validVision(task) != true) {
                    synchronized(controlMutationLock) {
                        if (current()) cancelAiSceneAnalysis()
                    }
                    break
                }
            }
        } else null
        val deadline = scope.launch {
            delay(credentials.timeoutSeconds.coerceIn(1, 25) * 1000L)
            synchronized(controlMutationLock) {
                if (activeAiAnalysisId == analysisId && activeAiCancelSignal === cancelSignal && uiState.value.aiAnalysis.isInFlight) {
                    pendingAiVerifyRequestVersion = 0
                    failAiIfCurrent(analysisId, "Analysis deadline exceeded")
                    activeAiAnalysisId = aiAnalysisIdCounter.incrementAndGet()
                    cancelSignal.cancel()
                }
            }
        }
        scope.launch {
            try {
                if (vision != null && task != null && (!current() || tasks?.beginVision(task, token) != true)) {
                    markAiCancelledIfCurrent(analysisId)
                    return@launch
                }
                if (!current()) return@launch
                // Stage 1 & 2: Capture single full-frame preview-resolution upright JPEG + 16x12 fingerprint in memory
                val frameResult = suspendCancellableCoroutine<Result<CapturedAnalysisFrame>> { cont ->
                    val unregister = cancelSignal.registerHook { cont.cancel() }
                    backend.captureAnalysisFrame(
                        sessionGeneration = myGen,
                        sensorOrientation = cam.sensorOrientation,
                        displayRotationDegrees = startDisplayRot,
                        isFrontFacing = cam.lensFacing == "FRONT",
                        zoomRatio = startControlState.requestedZoomRatio,
                        activePhysicalCameraId = startControlState.activePhysicalCameraId,
                        analysisId = analysisId,
                        maxLongEdgePx = vision?.edge ?: com.paos.camera.ai.AnalysisFrameProcessor.DEFAULT_MAX_LONG_EDGE_PX,
                        jpegQuality = if (vision != null) 92 else com.paos.camera.ai.AnalysisFrameProcessor.DEFAULT_JPEG_QUALITY
                    ) { res ->
                        unregister()
                        if (cont.isActive) cont.resume(res)
                    }
                }

                if (cancelSignal.isCancelled || !isAnalysisStillCurrent(analysisId, myGen)) {
                    markAiCancelledIfCurrent(analysisId)
                    return@launch
                }

                val capturedFrame = frameResult.getOrElse { err ->
                    failAiIfCurrent(analysisId, err.message ?: "Failed to capture preview frame.")
                    return@launch
                }

                val exact = capturedFrame.telemetrySnapshot
                if (capturedFrame.analysisId != analysisId || capturedFrame.sessionGeneration != myGen ||
                    capturedFrame.cameraId != cam.cameraId || capturedFrame.sensorTimestampNs == null ||
                    exact?.sensorTimestampNs != capturedFrame.sensorTimestampNs || capturedFrame.sceneFingerprint == null) {
                    failAiIfCurrent(analysisId, "Analysis frame could not be verified.")
                    return@launch
                }

                // Update UI to UPLOADING_AND_ANALYZING (frame memory ready; viewfinder & shutter stay fully interactive!)
                _uiState.update { prev ->
                    if (prev.aiAnalysis.analysisId != analysisId || !prev.aiAnalysis.isInFlight) return@update prev
                    prev.copy(
                        aiAnalysis = prev.aiAnalysis.copy(
                            status = AiAnalysisStatus.UPLOADING_AND_ANALYZING,
                            uploadedByteCount = capturedFrame.byteCount,
                            uploadedDimensions = "${capturedFrame.imageWidth}x${capturedFrame.imageHeight}",
                            timings = AiAnalysisTimings(
                                frameCaptureMs = capturedFrame.frameCaptureMs,
                                imageProcessingMs = capturedFrame.imageProcessingMs
                            )
                        )
                    )
                }

                // Stage 3 & 4: Build structured multimodal request and upload ONCE (ZERO auto-retry!)
                val systemPrompt = if (vision != null) Vision.prompt else AiPhotographyPromptBuilder.buildSystemPrompt()
                val userContext = if (vision != null) "${vision.goal.name}: $userIntent" else AiPhotographyPromptBuilder.buildUserContextText(
                    userIntent = userIntent,
                    controlState = startControlState,
                    telemetry = exact,
                    bounds = startControlState.activeBounds,
                    cameraId = capturedFrame.cameraId,
                    activePhysicalCameraId = capturedFrame.activePhysicalCameraId,
                    zoomRatio = capturedFrame.zoomRatio,
                    imageWidth = capturedFrame.imageWidth,
                    imageHeight = capturedFrame.imageHeight
                )
                if (command != null && tasks?.validCommand(command) != true ||
                    vision != null && task != null && tasks?.validVision(task, token) != true || !current()) {
                    markAiCancelledIfCurrent(analysisId)
                    return@launch
                }
                val cloudResult = multimodalProvider.analyzeScene(
                    request = CloudAnalysisRequest(
                        credentials = credentials,
                        systemPrompt = systemPrompt,
                        userContextText = userContext,
                        jpegBytes = capturedFrame.jpegBytes
                    ),
                    cancelSignal = cancelSignal
                )

                if (cancelSignal.isCancelled || !isAnalysisStillCurrent(analysisId, myGen)) {
                    markAiCancelledIfCurrent(analysisId)
                    return@launch
                }

                if (vision != null) {
                    val parsed = runCatching { Vision.parse(cloudResult.getOrThrow().rawModelText) }.getOrNull()
                    if (parsed == null) {
                        failAiIfCurrent(analysisId, "Invalid vision response")
                        return@launch
                    }
                    if (task != null && tasks?.finishVision(task, token, parsed, ::current) != true) {
                        markAiCancelledIfCurrent(analysisId)
                        return@launch
                    }
                    synchronized(controlMutationLock) {
                        if (current()) _uiState.update { it.copy(vision = vision.copy(result = parsed),
                            aiAnalysis = it.aiAnalysis.copy(status = AiAnalysisStatus.IDLE, errorMessage = null)) }
                    }
                    return@launch
                }

                val rawCloud = cloudResult.getOrElse { err ->
                    if (err is CancellationException || cancelSignal.isCancelled) {
                        markAiCancelledIfCurrent(analysisId)
                    } else {
                        failAiIfCurrent(analysisId, err.message ?: "Cloud AI request failed.")
                    }
                    return@launch
                }

                // Stage 5: Strictly parse & validate JSON strategy against hardware bounds & safety rules
                val tParseStart = System.nanoTime()
                val liveBounds = _uiState.value.controlState.activeBounds ?: startControlState.activeBounds
                val parsedStrategy = AiStrategyParserValidator.parseAndValidate(rawCloud.rawModelText, liveBounds)
                val parseMs = ((System.nanoTime() - tParseStart) / 1_000_000L).coerceAtLeast(0L)

                val parsed = parsedStrategy.getOrElse { err ->
                    failAiIfCurrent(analysisId, err.message ?: "Invalid AI strategy response.")
                    return@launch
                }

                if (cancelSignal.isCancelled || !isAnalysisStillCurrent(analysisId, myGen)) {
                    markAiCancelledIfCurrent(analysisId)
                    return@launch
                }

                val strategy = parsed.copy(policy = parsed.policy.copy(
                    sourceAspect = capturedFrame.sourceWidth.toFloat() / capturedFrame.sourceHeight))
                _uiState.update { prev ->
                    if (prev.aiAnalysis.analysisId != analysisId || !prev.aiAnalysis.isInFlight) prev else
                        prev.copy(aiAnalysis = prev.aiAnalysis.copy(status = AiAnalysisStatus.APPLYING))
                }
                // Re-sample after a concurrent still, including one started during fingerprint acquisition.
                // Only the local 16x12 fingerprint is sampled again, never the cloud request.
                while (isAnalysisStillCurrent(analysisId, myGen)) {
                    withTimeout(25_000L) {
                        uiState.first { !it.isCapturing || it.aiAnalysis.analysisId != analysisId }
                    }
                    if (!_uiState.value.aiAnalysis.awaitingSceneCheck()) return@launch
                    val sequence = stillSequence.get()
                    if (!isAnalysisStillCurrent(analysisId, myGen)) return@launch
                    val liveFingerprint = suspendCancellableCoroutine<SceneFingerprint?> { cont ->
                        val unregister = cancelSignal.registerHook {
                            cont.cancel()
                        }
                        backend.captureLiveSceneFingerprint(
                            sessionGeneration = myGen,
                            sensorOrientation = cam.sensorOrientation,
                            displayRotationDegrees = lastDisplayRotationDegrees,
                            isFrontFacing = cam.lensFacing == "FRONT"
                        ) { fp ->
                            unregister()
                            if (cont.isActive) cont.resume(fp)
                        }
                    }

                    if (cancelSignal.isCancelled || !isAnalysisStillCurrent(analysisId, myGen)) {
                        markAiCancelledIfCurrent(analysisId)
                        return@launch
                    }

                    val stateNow = _uiState.value
                    if (!stateNow.aiAnalysis.awaitingSceneCheck()) return@launch
                    if (stateNow.isCapturing || sequence != stillSequence.get()) continue
                    val validity = SceneValidityEvaluator.evaluate(
                        captured = capturedFrame,
                        currentSessionGeneration = sessionGeneration.get(),
                        currentCameraId = stateNow.selectedCameraId,
                        currentPhysicalCameraId = stateNow.latestTelemetry?.activePhysicalCameraId,
                        currentZoomRatio = stateNow.controlState.requestedZoomRatio,
                        currentDisplayRotationDegrees = lastDisplayRotationDegrees,
                        liveFingerprint = liveFingerprint,
                        nowMs = System.currentTimeMillis()
                    )

                    val preApplyTotalMs = ((System.nanoTime() - totalStartNano) / 1_000_000L).coerceAtLeast(0L)
                    val partialTimings = AiAnalysisTimings(
                        frameCaptureMs = capturedFrame.frameCaptureMs,
                        imageProcessingMs = capturedFrame.imageProcessingMs,
                        uploadAndNetworkMs = rawCloud.uploadAndNetworkMs,
                        cloudResponseMs = rawCloud.cloudResponseMs,
                        strategyParseMs = parseMs,
                        parameterApplyVerifyMs = null,
                        totalEndToEndMs = preApplyTotalMs
                    )

                    if (!validity.isValid) {
                        // A lowered phone can return to the same subject within the original time limit.
                        val canResume = command == null && validity.status == SceneValidityStatus.STALE_SCENE_CHANGED
                        val pendingStale = PendingStaleAiStrategy(
                            analysisId = analysisId,
                            sessionGeneration = myGen,
                            cameraId = capturedFrame.cameraId,
                            capturedAtMs = capturedFrame.capturedAtMs,
                            physicalId = capturedFrame.activePhysicalCameraId,
                            zoom = capturedFrame.zoomRatio,
                            rotation = capturedFrame.displayRotationDegrees,
                            startedAtUserEpochs = startedEpochs,
                            strategy = strategy,
                            timings = partialTimings,
                            validity = validity
                        )
                        _uiState.update { prev ->
                            if (prev.aiAnalysis.analysisId != analysisId || !prev.aiAnalysis.awaitingSceneCheck()) return@update prev
                            prev.copy(
                                aiAnalysis = prev.aiAnalysis.copy(
                                    status = AiAnalysisStatus.STALE_AWAITING_CONFIRM,
                                    latestStrategy = strategy,
                                    timings = partialTimings,
                                    sceneValidity = validity,
                                    pendingStaleStrategy = pendingStale.takeIf { canResume },
                                    errorMessage = null
                                )
                            )
                        }
                        if (!canResume) return@launch
                        delay(350L)
                        continue
                    }

                    if (command != null && tasks?.validCommand(command) != true || !current()) {
                        markAiCancelledIfCurrent(analysisId)
                        return@launch
                    }
                    // Stage 7: Scene valid -> auto-apply immediately under unified controlMutationLock!
                    if (applyValidatedCloudStrategy(
                        expectedStill = sequence,
                        analysisId = analysisId,
                        expectedSessionGen = myGen,
                        startedAtEpochs = startedEpochs,
                        strategy = strategy,
                        partialTimings = partialTimings,
                        validity = validity,
                        totalStartNano = totalStartNano
                    )) break
                }
            } catch (ce: CancellationException) {
                markAiCancelledIfCurrent(analysisId)
            } catch (t: Throwable) {
                failAiIfCurrent(analysisId, t.message ?: "Unexpected AI photography error.")
            } finally {
                deadline.cancel()
                grantWatch?.cancel()
                if (vision != null && task != null) tasks?.finishVision(task, token, null) { false }
                synchronized(controlMutationLock) {
                    if (activeAiAnalysisId == analysisId && activeAiCancelSignal === cancelSignal) {
                        activeAiCancelSignal = null
                    }
                }
            }
        }
    }

    private fun AiAnalysisState.awaitingSceneCheck() = status == AiAnalysisStatus.APPLYING || waitingForFraming

    fun cancelAiSceneAnalysis() {
        cancelInFlightAiInternal(markCancelledUi = true, clearPendingStale = true)
    }

    /**
     * Explicit user confirmation to apply a strategy that was flagged STALE due to scene/framing drift.
     * Still enforces strict user locks, mid-flight user edits, and forbidden lens/zoom rules!
     */
    fun confirmApplyStaleAiStrategy() {
        val pending = _uiState.value.aiAnalysis.pendingStaleStrategy ?: return
        val curGen = sessionGeneration.get()
        val state = _uiState.value
        if (!isForeground || curGen != pending.sessionGeneration || state.selectedCameraId != pending.cameraId ||
            state.latestTelemetry?.activePhysicalCameraId != pending.physicalId ||
            kotlin.math.abs(state.controlState.requestedZoomRatio - pending.zoom) > SceneValidityEvaluator.MAX_ZOOM_DRIFT ||
            lastDisplayRotationDegrees != pending.rotation ||
            System.currentTimeMillis() - pending.capturedAtMs !in 0L..SceneValidityEvaluator.MAX_STRATEGY_AGE_MS) {
            _uiState.update {
                if (it.aiAnalysis.analysisId != pending.analysisId) return@update it
                it.copy(
                    aiAnalysis = it.aiAnalysis.copy(
                        status = AiAnalysisStatus.FAILED,
                        pendingStaleStrategy = null,
                        errorMessage = "Strategy expired. Please re-analyze."
                    )
                )
            }
            return
        }
        applyValidatedCloudStrategy(
            analysisId = pending.analysisId,
            expectedSessionGen = curGen,
            startedAtEpochs = pending.startedAtUserEpochs,
            strategy = pending.strategy,
            partialTimings = pending.timings,
            validity = pending.validity,
            totalStartNano = System.nanoTime() - (pending.timings.totalEndToEndMs * 1_000_000L)
        )
    }

    /**
     * One-tap Undo of the most recent AI parameter adjustment, restoring the exact pre-AI [CameraControlState].
     */
    fun undoLastAiAdjustment() = restoreLastAdjustment(userUndo = true)

    private fun restoreLastAdjustment(userUndo: Boolean) {
        synchronized(controlMutationLock) {
            val original = preAiControlSnapshot ?: return
            val now = _uiState.value.controlState
            val snapshot = original.restoreUnedited(now, undoEpochs, userEpochs)
            val state = _uiState.value
            val unit = state.selectedCamera ?: return
            val raw = rawCharacteristicsById[unit.cameraId] ?: return
            preAiControlSnapshot = null
            pendingAiVerifyRequestVersion = 0L
            resetExposureFeedbackStateLocked()
            // A failed command rollback is not a user edit. It must not protect old Agent settings.
            if (userUndo) bumpUserEpochsLocked(shutter = true, iso = true, ev = true, focus = true, wb = true)
            val liveBounds = CameraControlEngine.computeActiveLensBounds(unit, raw, state.controlState.activePhysicalCameraId)
            val restored = CameraControlEngine.clampStateToBounds(
                snapshot.copy(
                    requestedZoomRatio = state.controlState.requestedZoomRatio,
                    selectedLensTargetId = state.controlState.selectedLensTargetId,
                    activePhysicalCameraId = state.controlState.activePhysicalCameraId,
                    activeBounds = liveBounds
                ),
                liveBounds
            )
            applyControlStateUpdateLocked(restored, triggerTapAf = false)
            _uiState.update { prev ->
                prev.copy(
                    aiAnalysis = prev.aiAnalysis.copy(
                        status = AiAnalysisStatus.IDLE,
                        canUndoAi = false,
                        pendingStaleStrategy = null
                    )
                )
            }
        }
    }

    private fun applyValidatedCloudStrategy(
        analysisId: Long,
        expectedSessionGen: Long,
        startedAtEpochs: UserParameterEpochs,
        strategy: AiSceneStrategyResponse,
        partialTimings: AiAnalysisTimings,
        validity: com.paos.camera.ai.SceneValidityResult,
        totalStartNano: Long,
        expectedStill: Long = stillSequence.get()
    ): Boolean {
        synchronized(controlMutationLock) {
            if (!isAnalysisStillCurrent(analysisId, expectedSessionGen)) return true
            val state = _uiState.value
            // A local recheck and an explicit confirmation may finish at the same time.
            if (!state.aiAnalysis.awaitingSceneCheck()) return true
            if (state.isCapturing || expectedStill != stillSequence.get()) return false
            if (state.previewState != CameraPreviewState.PREVIEWING) {
                failAiIfCurrent(analysisId, "Preview unavailable")
                return true
            }
            val unit = state.selectedCamera ?: return true
            val raw = rawCharacteristicsById[unit.cameraId] ?: return true

            // Identify any parameters manually edited by the user AFTER this AI analysis began!
            val modifiedByUser = buildSet {
                if (state.command?.analysis == true) addAll(protectedTaskFields())
                if (userEpochs.shutterEpoch > startedAtEpochs.shutterEpoch) add("shutter")
                if (userEpochs.isoEpoch > startedAtEpochs.isoEpoch) add("iso")
                if (userEpochs.evEpoch > startedAtEpochs.evEpoch) add("ev")
                if (userEpochs.focusEpoch > startedAtEpochs.focusEpoch) add("focus")
                if (userEpochs.whiteBalanceEpoch > startedAtEpochs.whiteBalanceEpoch) add("whiteBalance")
            }

            val preSnapshot = state.controlState
            val appRes = CameraControlEngine.applyAiPolicy(
                currentState = preSnapshot,
                policy = strategy.policy,
                unit = unit,
                raw = raw,
                baselineTelemetry = liveBaseline(state),
                userModifiedSinceStart = modifiedByUser
            )

            undoEpochs = userEpochs
            preAiControlSnapshot = preSnapshot
            resetExposureFeedbackStateLocked()

            val tApplySubmit = System.nanoTime()
            val triggerTapAf = strategy.policy.focusTarget == AiFocusTarget.TAP_POINT &&
                "focus" !in appRes.lockedOverridesSkipped &&
                "focus" !in appRes.userEditedAfterStartSkipped
            pendingAiApplyStartNano = tApplySubmit
            pendingAiAnalysisStartNano = totalStartNano
            pendingAiVerifyRequestVersion = requestVersionCounter.get() + 1
            _uiState.update { prev ->
                prev.copy(aiAnalysis = prev.aiAnalysis.copy(
                    status = AiAnalysisStatus.SUBMITTED, latestStrategy = strategy,
                    lastApplicationResult = appRes, userEditedAfterStartSkipped = appRes.userEditedAfterStartSkipped,
                    timings = partialTimings, sceneValidity = validity, pendingStaleStrategy = null,
                    canUndoAi = true, errorMessage = null))
            }
            applyControlStateUpdateLocked(appRes.updatedState, triggerTapAf, forceSubmit = true)
            scope.launch {
                delay(3500)
                synchronized(controlMutationLock) {
                    if (activeAiAnalysisId == analysisId && pendingAiVerifyRequestVersion > 0) {
                        pendingAiVerifyRequestVersion = 0
                        failAiIfCurrent(analysisId, "Camera did not confirm the request.")
                    }
                }
            }
            return true
        }
    }

    private fun isAnalysisStillCurrent(analysisId: Long, expectedGen: Long): Boolean {
        val ai = uiState.value.aiAnalysis
        return isForeground && ai.analysisId == analysisId && ai.isInFlight &&
            synchronized(controlMutationLock) { activeAiAnalysisId == analysisId } && sessionGeneration.get() == expectedGen
    }

    private fun cancelInFlightAiInternal(markCancelledUi: Boolean, clearPendingStale: Boolean) {
        val signalToCancel: CancelSignal?
        synchronized(controlMutationLock) {
            signalToCancel = activeAiCancelSignal
            activeAiCancelSignal = null
            // Advance activeAiAnalysisId so any late response from the cancelled request is ignored
            activeAiAnalysisId = aiAnalysisIdCounter.incrementAndGet()
            pendingAiVerifyRequestVersion = 0L
        }
        signalToCancel?.cancel()
        if (markCancelledUi || clearPendingStale) {
            _uiState.update { prev ->
                val wasInFlight = prev.aiAnalysis.isInFlight
                val nextStatus = when {
                    markCancelledUi && wasInFlight -> AiAnalysisStatus.CANCELLED
                    clearPendingStale && prev.aiAnalysis.status == AiAnalysisStatus.STALE_AWAITING_CONFIRM -> AiAnalysisStatus.IDLE
                    else -> prev.aiAnalysis.status
                }
                prev.copy(
                    aiAnalysis = prev.aiAnalysis.copy(
                        status = nextStatus,
                        analysisId = activeAiAnalysisId,
                        pendingStaleStrategy = if (clearPendingStale) null else prev.aiAnalysis.pendingStaleStrategy
                    )
                )
            }
        }
    }

    private fun markAiCancelledIfCurrent(analysisId: Long) {
        _uiState.update { prev ->
            if (prev.aiAnalysis.analysisId != analysisId || !prev.aiAnalysis.isInFlight) return@update prev
            prev.copy(
                aiAnalysis = prev.aiAnalysis.copy(
                    status = AiAnalysisStatus.CANCELLED,
                    pendingStaleStrategy = null,
                    errorMessage = null
                )
            )
        }
    }

    private fun failAiIfCurrent(analysisId: Long, message: String) {
        val safeMsg = OpenAiMultimodalPhotographyProvider.sanitizeErrorMessage(message)
        _uiState.update { prev ->
            if (prev.aiAnalysis.analysisId != analysisId || !prev.aiAnalysis.isInFlight) return@update prev
            prev.copy(
                aiAnalysis = prev.aiAnalysis.copy(
                    status = AiAnalysisStatus.FAILED,
                    pendingStaleStrategy = null,
                    errorMessage = safeMsg
                )
            )
        }
    }

    private fun bumpUserEpochsLocked(
        shutter: Boolean = false,
        iso: Boolean = false,
        ev: Boolean = false,
        focus: Boolean = false,
        wb: Boolean = false
    ) {
        if (uiState.value.command?.status in setOf(CommandStatus.APPLIED, CommandStatus.PARTIAL,
                CommandStatus.CANCELLED, CommandStatus.FAILED, CommandStatus.EXPIRED))
            _uiState.update { it.copy(command = null) }
        if (pendingAiVerifyRequestVersion != 0L || _uiState.value.aiAnalysis.status == AiAnalysisStatus.APPLIED) {
            pendingAiVerifyRequestVersion = 0L
            _uiState.update { it.copy(aiAnalysis = it.aiAnalysis.copy(status = AiAnalysisStatus.PARTIAL, manuallyEdited = true)) }
        }
        userEpochs = userEpochs.copy(
            globalEpoch = userEpochs.globalEpoch + 1L,
            shutterEpoch = if (shutter) userEpochs.shutterEpoch + 1L else userEpochs.shutterEpoch,
            isoEpoch = if (iso) userEpochs.isoEpoch + 1L else userEpochs.isoEpoch,
            evEpoch = if (ev) userEpochs.evEpoch + 1L else userEpochs.evEpoch,
            focusEpoch = if (focus) userEpochs.focusEpoch + 1L else userEpochs.focusEpoch,
            whiteBalanceEpoch = if (wb) userEpochs.whiteBalanceEpoch + 1L else userEpochs.whiteBalanceEpoch
        )
    }

    fun retryOpen() {
        if (!_uiState.value.hasCameraPermission) return
        if (_uiState.value.availableCameras.isEmpty()) {
            scanCapabilities(autoOpenIfReady = true)
        } else {
            openSelectedCameraIfReady()
        }
    }

    fun capturePhoto(deviceRotationDegrees: Int): Unit = synchronized(controlMutationLock) {
        val state = _uiState.value
        if (!isForeground || !state.hasCameraPermission || state.isCapturing || state.vision != null) return
        if (state.previewState != CameraPreviewState.PREVIEWING) return
        val cam = state.selectedCamera ?: return
        val raw = rawCharacteristicsById[cam.cameraId] ?: RawCameraCharacteristics(cam.cameraId)
        val myGen = sessionGeneration.get()

        val orientation = CameraCapabilityEvaluator.computeJpegOrientation(
            sensorOrientation = cam.sensorOrientation,
            deviceRotationDegrees = deviceRotationDegrees,
            isFrontFacing = cam.lensFacing == "FRONT"
        )
        val takenAt = Instant.now().toString()
        stillSequence.incrementAndGet()
        // Freeze immutable capture-time snapshot (Section 6: never verify capture against later mutated UI state!)
        val captureControlSnapshot = state.controlState
        val resolvedCaptureParams = CameraControlEngine.resolveRequestParams(
            state = captureControlSnapshot,
            raw = raw,
            unit = cam,
            baselineAutoTelemetry = liveBaseline(state),
            displayRotationDegrees = lastDisplayRotationDegrees,
            feedbackSolvedShutterNs = feedbackSolvedShutterNs,
            feedbackSolvedIso = feedbackSolvedIso,
            lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
            lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
        )
        val captureSnapshot = CaptureExecutionSnapshot(
            sessionGeneration = myGen,
            requestVersion = requestVersionCounter.get(),
            cameraId = cam.cameraId,
            controlState = captureControlSnapshot,
            resolvedParams = resolvedCaptureParams,
            orientation = orientation
        )

        _uiState.update {
            it.copy(
                isCapturing = true,
                previewState = CameraPreviewState.CAPTURING,
                resolvedParams = resolvedCaptureParams,
                lastStatusBanner = null,
                errorMessage = null
            )
        }

        backend.captureStill(myGen, orientation, resolvedCaptureParams) { captureResult ->
            scope.launch {
                // Section 6: Drop stale capture callback if session changed (camera switched / backgrounded)!
                if (captureSnapshot.sessionGeneration != sessionGeneration.get()) return@launch
                if (captureResult.isFailure) state.taskId?.let { tasks?.transition(it, Phase.FAILED) }
                captureResult.fold(
                    onSuccess = { output ->
                        // Section 8 #2 + Phase 0.2.1 Section 6:
                        // Strictly NEVER substitute preview telemetry for missing still metadata,
                        // and ALWAYS verify against capture-time snapshot (not later UI mutations)!
                        val captureVerification = CameraControlEngine.verifyAgainstCaptureResult(
                            state = captureSnapshot.controlState,
                            resolved = captureSnapshot.resolvedParams,
                            actual = output.captureMetadata,
                            expectedRequestVersion = 0L,
                            submissionState = if (output.captureMetadata != null) {
                                RequestSubmissionState.CONFIRMED
                            } else {
                                RequestSubmissionState.PENDING
                            }
                        )
                        val saved = photoSaver.saveJpeg(output.jpegBytes)
                        if (saved.isFailure) state.taskId?.let { tasks?.transition(it, Phase.FAILED) }
                        saved.fold(
                            onSuccess = { photo ->
                                val info = CapturedPhotoInfo(
                                    uriString = photo.uriString,
                                    displayName = photo.displayName,
                                    width = output.width,
                                    height = output.height,
                                    jpegOrientation = output.jpegOrientation,
                                    cameraId = captureSnapshot.cameraId,
                                    capturedAtIso = takenAt,
                                    captureMetadata = output.captureMetadata,
                                    captureMetadataStatus = output.captureMetadataStatus,
                                    sensorTimestampNs = output.sensorTimestampNs,
                                    verificationSummary = captureVerification.compactSummary()
                                )
                                state.taskId?.let { id ->
                                    tasks?.transition(id, Phase.COMPLETED, info, state.aiAnalysis.status, state.aiAnalysis.manuallyEdited, captureVerification)
                                }
                                _uiState.update { prev ->
                                    if (captureSnapshot.sessionGeneration != sessionGeneration.get()) return@update prev
                                    prev.copy(
                                        isCapturing = false,
                                        previewState = if (isForeground && prev.previewState == CameraPreviewState.CAPTURING) {
                                            CameraPreviewState.PREVIEWING
                                        } else {
                                            prev.previewState
                                        },
                                        lastCapturedPhoto = info,
                                        lastPhotoAiStatus = state.aiAnalysis.status,
                                        lastCaptureVerification = captureVerification,
                                        lastStatusBanner = "SAVED:${photo.displayName}",
                                        errorMessage = null
                                    )
                                }
                            },
                            onFailure = { err ->
                                _uiState.update { prev ->
                                    if (captureSnapshot.sessionGeneration != sessionGeneration.get()) return@update prev
                                    prev.copy(
                                        isCapturing = false,
                                        previewState = if (isForeground && prev.previewState == CameraPreviewState.CAPTURING) {
                                            CameraPreviewState.PREVIEWING
                                        } else {
                                            prev.previewState
                                        },
                                        lastStatusBanner = "SAVE_FAILED:${err.message ?: err::class.java.simpleName}"
                                    )
                                }
                            }
                        )
                    },
                    onFailure = { err ->
                        _uiState.update { prev ->
                            if (captureSnapshot.sessionGeneration != sessionGeneration.get()) return@update prev
                            prev.copy(
                                isCapturing = false,
                                previewState = if (isForeground && prev.previewState == CameraPreviewState.CAPTURING) {
                                    CameraPreviewState.PREVIEWING
                                } else {
                                    prev.previewState
                                },
                                lastStatusBanner = "SAVE_FAILED:${err.message ?: err::class.java.simpleName}"
                            )
                        }
                    }
                )
                synchronized(controlMutationLock) {
                    if (restoreAfterStill == myGen) {
                        restoreAfterStill = null
                        val now = uiState.value
                        if (isForeground && myGen == sessionGeneration.get() && now.previewState == CameraPreviewState.PREVIEWING)
                            applyControlStateUpdateLocked(now.controlState, false, forceSubmit = true)
                    }
                }
            }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(lastStatusBanner = null) }
    }

    fun shutdown() {
        cancelInFlightAiInternal(markCancelledUi = false, clearPendingStale = true)
        isForeground = false
        attachedSurfaceTexture = null
        sessionGeneration.incrementAndGet()
        backend.shutdown()
        scope.cancel()
    }

    private fun buildInitializedControlState(
        current: CameraControlState,
        unit: CameraUnitReport,
        raw: RawCameraCharacteristics
    ): CameraControlState {
        val targets = CameraControlEngine.discoverLogicalLensTargets(unit, raw)
        val defaultTarget = targets.firstOrNull { it.role == com.paos.camera.model.InferredLensRole.MAIN }
            ?: targets.firstOrNull()
        val bounds = CameraControlEngine.computeActiveLensBounds(
            unit = unit,
            raw = raw,
            activePhysicalCameraId = defaultTarget?.expectedPhysicalCameraId
        )
        return CameraControlEngine.clampStateToBounds(
            current.copy(
                availableLensTargets = targets,
                selectedLensTargetId = current.selectedLensTargetId?.takeIf { id -> targets.any { it.targetId == id } }
                    ?: defaultTarget?.targetId,
                requestedZoomRatio = defaultTarget?.zoomRatio ?: 1.0f,
                activePhysicalCameraId = defaultTarget?.expectedPhysicalCameraId,
                activeBounds = bounds
            ),
            bounds
        )
    }

    private fun resetExposureFeedbackStateLocked() {
        exposureFeedbackSolver.reset()
        feedbackSolvedShutterNs = null
        feedbackSolvedIso = null
    }

    private fun applyControlStateUpdateLocked(nextControl: CameraControlState, triggerTapAf: Boolean, forceSubmit: Boolean = false): Long {
        val state = _uiState.value
        val unit = state.selectedCamera
        val raw = unit?.let { rawCharacteristicsById[it.cameraId] }
        if (unit == null || raw == null) {
            _uiState.update { it.copy(controlState = nextControl) }
            return requestVersionCounter.get()
        }
        val resolved = CameraControlEngine.resolveRequestParams(
            state = nextControl,
            raw = raw,
            unit = unit,
            baselineAutoTelemetry = liveBaseline(state),
            displayRotationDegrees = lastDisplayRotationDegrees,
            feedbackSolvedShutterNs = feedbackSolvedShutterNs,
            feedbackSolvedIso = feedbackSolvedIso,
            lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
            lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
        )
        // Skip redundant HAL submission when effective resolved parameters are unchanged and not a tap-AF trigger
        val needsSubmit = forceSubmit || triggerTapAf || resolved != state.resolvedParams
        val nextReqVersion = if (needsSubmit) requestVersionCounter.incrementAndGet() else requestVersionCounter.get()

        // Section 6: Never validate newly submitted parameters against an OLD CaptureResult!
        // Mark newly submitted requests PENDING (UNVERIFIED) until a hardware frame with requestVersion >= nextReqVersion arrives.
        val liveVer = if (needsSubmit && state.previewState == CameraPreviewState.PREVIEWING) {
            CameraControlEngine.verifyAgainstCaptureResult(
                state = nextControl,
                resolved = resolved,
                actual = null,
                expectedRequestVersion = nextReqVersion,
                submissionState = RequestSubmissionState.PENDING
            )
        } else {
            CameraControlEngine.verifyAgainstCaptureResult(
                state = nextControl,
                resolved = resolved,
                actual = state.latestTelemetry,
                expectedRequestVersion = nextReqVersion,
                submissionState = if (state.latestTelemetry != null) RequestSubmissionState.CONFIRMED else RequestSubmissionState.PENDING
            )
        }
        _uiState.update {
            it.copy(
                controlState = nextControl,
                resolvedParams = resolved,
                liveVerification = liveVer,
                lastRequestError = if (needsSubmit) null else it.lastRequestError
            )
        }
        if (needsSubmit && state.previewState == CameraPreviewState.PREVIEWING) {
            val myGen = sessionGeneration.get()
            if (triggerTapAf) {
                backend.triggerTapToFocus(myGen, resolved, nextReqVersion)
            } else {
                backend.updateRepeatingRequest(myGen, resolved, nextReqVersion)
            }
        }
        return nextReqVersion
    }

    private fun verifiedAiStatus(state: CameraUiState, actual: CaptureResultSnapshot,
        verification: ControlVerificationSnapshot): AiAnalysisStatus? {
        val checks = listOf(verification.shutter, verification.iso, verification.evCompensation, verification.whiteBalance)
        val elapsed = (System.nanoTime() - pendingAiApplyStartNano) / 1_000_000
        val unconfirmed = checks.any { it.status != ParamVerificationStatus.APPLIED &&
            it.status != ParamVerificationStatus.AUTO_MANAGED } ||
            actual.sensorExposureTimeNs == null || actual.sensorSensitivityIso == null ||
            (state.resolvedParams?.aeMode == 0 && actual.aeMode != "OFF") ||
            (state.resolvedParams?.aeMode != 0 && (actual.aeMode in listOf(null, "OFF") ||
                actual.aeState in listOf("SEARCHING", "PRECAPTURE", "INACTIVE"))) ||
            (state.resolvedParams?.awbMode == 1 && (actual.awbMode != "AUTO" || actual.awbState == "SEARCHING")) ||
            (state.resolvedParams?.awbMode == 0 && (actual.awbMode != "OFF" ||
                actual.colorCorrectionTransform3x3?.size != 9 || state.resolvedParams.colorCorrectionTransformMatrix3x3
                    ?.zip(actual.colorCorrectionTransform3x3)?.any { (a, b) -> kotlin.math.abs(a - b) > 0.05f } != false))
        val focusPending = verification.focus.status !in listOf(ParamVerificationStatus.APPLIED, ParamVerificationStatus.AUTO_MANAGED) ||
            (state.resolvedParams?.afMode != 0 && actual.afState !in listOf("PASSIVE_FOCUSED", "FOCUSED_LOCKED"))
        // An explicit AF failure can be reported as partial without waiting for the scan timeout.
        val unfocused = actual.afState == "NOT_FOCUSED_LOCKED" || actual.afState == "PASSIVE_UNFOCUSED"
        if (elapsed < 1600 && (unconfirmed || (focusPending && !(unfocused && elapsed >= 300)))) return null
        val applied = state.aiAnalysis.lastApplicationResult
        return if (unconfirmed || focusPending || !applied?.unsupportedSkipped.isNullOrEmpty() ||
            !applied?.userEditedAfterStartSkipped.isNullOrEmpty()) AiAnalysisStatus.PARTIAL else AiAnalysisStatus.APPLIED
    }

    private fun openSelectedCameraIfReady() {
        synchronized(openLock) {
            val state = _uiState.value
            if (!isForeground || !state.hasCameraPermission) return
            val surface = attachedSurfaceTexture
            if (requiresSurfaceTextureForBackend && surface == null) return

            val cam = state.selectedCamera ?: run {
                _uiState.update { it.copy(previewState = CameraPreviewState.NO_CAMERA) }
                return
            }
            // Prevent redundant double-open when the exact same (cameraId, surface) is already OPENING or PREVIEWING!
            if ((state.previewState == CameraPreviewState.OPENING || state.previewState == CameraPreviewState.PREVIEWING) &&
                activeOpenedCameraId == cam.cameraId &&
                activeOpenedSurface === surface
            ) {
                return
            }
            val raw = rawCharacteristicsById[cam.cameraId] ?: RawCameraCharacteristics(cam.cameraId)
            val jpegSize = cam.outputs?.recommendedStandardJpegSize ?: SizeInfo(1920, 1440)
            val previewSize = cam.outputs?.recommendedPreviewSize ?: SizeInfo(1280, 960)
            synchronized(controlMutationLock) { resetExposureFeedbackStateLocked() }
            lastAutoBaselineTelemetry = null
            telemetryNs = 0L
            val resolvedInitial = CameraControlEngine.resolveRequestParams(
                state = state.controlState,
                raw = raw,
                unit = cam,
                baselineAutoTelemetry = freshBaseline(),
                displayRotationDegrees = lastDisplayRotationDegrees,
                lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
                lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
            )
            val myGen = sessionGeneration.incrementAndGet()
            val initialReqVer = requestVersionCounter.incrementAndGet()
            activeOpenedCameraId = cam.cameraId
            activeOpenedSurface = surface

            _uiState.update {
                it.copy(
                    previewState = CameraPreviewState.OPENING,
                    activePreviewSize = previewSize,
                    activeJpegSize = jpegSize,
                    resolvedParams = resolvedInitial,
                    liveVerification = CameraControlEngine.verifyAgainstCaptureResult(
                        state = state.controlState,
                        resolved = resolvedInitial,
                        actual = null,
                        expectedRequestVersion = initialReqVer,
                        submissionState = RequestSubmissionState.PENDING
                    ),
                    lastRequestError = null,
                    errorMessage = null
                )
            }

            backend.openSession(
                sessionGeneration = myGen,
                cameraId = cam.cameraId,
                rawCharacteristics = raw,
                previewSize = previewSize,
                jpegSize = jpegSize,
                initialParams = resolvedInitial,
                surfaceTexture = surface,
                requestVersion = initialReqVer,
                callbacks = object : CameraSessionCallbacks {
                override fun onPreviewStarted(sessionGeneration: Long, cameraId: String, previewSize: SizeInfo, jpegSize: SizeInfo) {
                    if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                    _uiState.update { prev ->
                        if (prev.selectedCameraId != cameraId || !isForeground) return@update prev
                        prev.copy(
                            previewState = CameraPreviewState.PREVIEWING,
                            activePreviewSize = previewSize,
                            activeJpegSize = jpegSize,
                            errorMessage = null
                        )
                    }
                }

                override fun onRequestUpdateFailed(sessionGeneration: Long, requestVersion: Long, message: String) {
                    if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                    synchronized(controlMutationLock) {
                        if (requestVersion > 0 && requestVersion == pendingAiVerifyRequestVersion) {
                            pendingAiVerifyRequestVersion = 0
                            failAiIfCurrent(activeAiAnalysisId, message)
                        }
                    }
                    val activeReqVer = requestVersionCounter.get()
                    if (requestVersion > 0L && requestVersion < activeReqVer) return
                    _uiState.update { prev ->
                        if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return@update prev
                        val failedVer = prev.resolvedParams?.let { res ->
                            CameraControlEngine.verifyAgainstCaptureResult(
                                state = prev.controlState,
                                resolved = res,
                                actual = null,
                                expectedRequestVersion = activeReqVer,
                                submissionState = RequestSubmissionState.FAILED,
                                submissionError = message
                            )
                        }
                        prev.copy(
                            liveVerification = failedVer,
                            lastRequestError = message
                        )
                    }
                }

                override fun onPreviewTelemetry(sessionGeneration: Long, snapshot: CaptureResultSnapshot) {
                    if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                    // Phase 0.3 Section 2: Serialize telemetry-driven physical-lens re-clamp and local exposure
                    // feedback under the exact same [controlMutationLock] as user edits and AI strategy applies!
                    synchronized(controlMutationLock) {
                        if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                        val curState = _uiState.value
                        val curUnit = curState.selectedCamera
                        val curRaw = curUnit?.let { rawCharacteristicsById[it.cameraId] }
                        val expectedReqVer = requestVersionCounter.get()

                        if (snapshot.requestVersion > 0L && snapshot.requestVersion < expectedReqVer) return
                        telemetryNs = System.nanoTime()
                        // Track latest converged Auto AE baseline and real hardware AWB transform/gains
                        if (curState.resolvedParams?.exposureLinkageMode == "AUTO_AE" &&
                            snapshot.aeMode != "OFF" && snapshot.aeState !in listOf("SEARCHING", "PRECAPTURE", "INACTIVE") &&
                            snapshot.sensorExposureTimeNs != null &&
                            snapshot.sensorSensitivityIso != null
                        ) {
                            baselineNs = System.nanoTime()
                            lastAutoBaselineTelemetry = snapshot
                        }
                        if (snapshot.awbMode == "AUTO") {
                            snapshot.colorCorrectionTransform3x3?.takeIf { it.size == 9 }?.let {
                                lastAutoWbTransform3x3 = it
                            }
                            snapshot.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }?.let {
                                lastAutoWbGainsRgbg = it
                            }
                        }

                        val verifying = pendingAiVerifyRequestVersion > 0 &&
                            snapshot.requestVersion == pendingAiVerifyRequestVersion &&
                            curState.aiAnalysis.status == AiAnalysisStatus.SUBMITTED
                        // Dynamic physical-lens bounds re-validation when logical camera switches physical lens!
                        var updatedControl = curState.controlState
                        var updatedResolved = curState.resolvedParams
                        var activeExpectedVer = expectedReqVer
                        var triggeredSubmission = false
                        val reportedPhysId = snapshot.activePhysicalCameraId
                        if (curUnit != null && curRaw != null &&
                            !reportedPhysId.isNullOrBlank() &&
                            reportedPhysId != updatedControl.activePhysicalCameraId
                        ) {
                            val nextBounds = CameraControlEngine.computeActiveLensBounds(curUnit, curRaw, reportedPhysId)
                            updatedControl = CameraControlEngine.clampStateToBounds(
                                updatedControl.copy(activePhysicalCameraId = reportedPhysId, activeBounds = nextBounds),
                                nextBounds
                            )
                            val reResolved = CameraControlEngine.resolveRequestParams(
                                state = updatedControl,
                                raw = curRaw,
                                unit = curUnit,
                                baselineAutoTelemetry = freshBaseline() ?: snapshot,
                                displayRotationDegrees = lastDisplayRotationDegrees,
                                feedbackSolvedShutterNs = feedbackSolvedShutterNs,
                                feedbackSolvedIso = feedbackSolvedIso,
                                lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
                                lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
                            )
                            if (curState.previewState == CameraPreviewState.PREVIEWING &&
                                reResolved != updatedResolved
                            ) {
                                updatedResolved = reResolved
                                activeExpectedVer = requestVersionCounter.incrementAndGet()
                                triggeredSubmission = true
                                backend.updateRepeatingRequest(sessionGeneration, reResolved, activeExpectedVer)
                            }
                        }

                        // Closed-loop local exposure feedback for Shutter-Priority / ISO-Priority when hardware lacks native AE priority
                        val currentResForFeedback = updatedResolved
                        val luma01 = snapshot.measuredLuma01
                        val boundsNow = updatedControl.activeBounds
                        if (!triggeredSubmission &&
                            !verifying && commandVersion == 0L && !curState.isCapturing &&
                            curState.previewState == CameraPreviewState.PREVIEWING &&
                            curUnit != null &&
                            curRaw != null &&
                            currentResForFeedback != null &&
                            currentResForFeedback.requiresLumaFeedback &&
                            luma01 != null &&
                            boundsNow?.exposureTimeRangeNs != null &&
                            boundsNow.isoSensitivityRange != null &&
                            currentResForFeedback.sensorExposureTimeNs != null &&
                            currentResForFeedback.sensorSensitivityIso != null
                        ) {
                            val prioMode = when (currentResForFeedback.exposureLinkageMode) {
                                "SHUTTER_PRIORITY" -> LocalExposureFeedbackSolver.PriorityMode.SHUTTER_PRIORITY
                                "ISO_PRIORITY" -> LocalExposureFeedbackSolver.PriorityMode.ISO_PRIORITY
                                else -> null
                            }
                            if (prioMode != null) {
                                val decision = exposureFeedbackSolver.evaluate(
                                    mode = prioMode,
                                    measuredLuma01 = luma01,
                                    currentActualShutterNs = snapshot.sensorExposureTimeNs ?: currentResForFeedback.sensorExposureTimeNs,
                                    currentActualIso = snapshot.sensorSensitivityIso ?: currentResForFeedback.sensorSensitivityIso,
                                    currentSubmittedShutterNs = currentResForFeedback.sensorExposureTimeNs,
                                    currentSubmittedIso = currentResForFeedback.sensorSensitivityIso,
                                    evBiasStops = currentResForFeedback.evBiasStops,
                                    shutterRange = boundsNow.exposureTimeRangeNs,
                                    isoRange = boundsNow.isoSensitivityRange,
                                    nowMs = System.currentTimeMillis()
                                )
                                if (decision.shouldUpdate) {
                                    when (prioMode) {
                                        LocalExposureFeedbackSolver.PriorityMode.SHUTTER_PRIORITY -> {
                                            feedbackSolvedIso = decision.nextIso
                                        }
                                        LocalExposureFeedbackSolver.PriorityMode.ISO_PRIORITY -> {
                                            feedbackSolvedShutterNs = decision.nextShutterNs
                                        }
                                    }
                                    val nextFeedbackResolved = CameraControlEngine.resolveRequestParams(
                                        state = updatedControl,
                                        raw = curRaw,
                                        unit = curUnit,
                                        baselineAutoTelemetry = freshBaseline() ?: snapshot,
                                        displayRotationDegrees = lastDisplayRotationDegrees,
                                        feedbackSolvedShutterNs = feedbackSolvedShutterNs,
                                        feedbackSolvedIso = feedbackSolvedIso,
                                        lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
                                        lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
                                    )
                                    if (nextFeedbackResolved != updatedResolved) {
                                        updatedResolved = nextFeedbackResolved
                                        activeExpectedVer = requestVersionCounter.incrementAndGet()
                                        triggeredSubmission = true
                                        backend.updateRepeatingRequest(sessionGeneration, nextFeedbackResolved, activeExpectedVer)
                                    }
                                }
                            }
                        }

                        val liveVerification = updatedResolved?.let { res ->
                            if (triggeredSubmission) {
                                CameraControlEngine.verifyAgainstCaptureResult(
                                    state = updatedControl,
                                    resolved = res,
                                    actual = null,
                                    expectedRequestVersion = activeExpectedVer,
                                    submissionState = RequestSubmissionState.PENDING
                                )
                            } else {
                                CameraControlEngine.verifyAgainstCaptureResult(
                                    state = updatedControl,
                                    resolved = res,
                                    actual = snapshot,
                                    expectedRequestVersion = activeExpectedVer,
                                    submissionState = RequestSubmissionState.CONFIRMED
                                )
                            }
                        }

                        val verified = if (verifying && liveVerification != null && !triggeredSubmission)
                            verifiedAiStatus(curState, snapshot, liveVerification) else null
                        val confirmedTiming = if (verified != null) {
                            pendingAiVerifyRequestVersion = 0
                            val now = System.nanoTime()
                            curState.aiAnalysis.timings?.copy(
                                parameterApplyVerifyMs = (now - pendingAiApplyStartNano) / 1_000_000,
                                totalEndToEndMs = (now - pendingAiAnalysisStartNano) / 1_000_000)
                        } else null
                        _uiState.update { prev ->
                            if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return@update prev
                            if (requestVersionCounter.get() != activeExpectedVer) return@update prev.copy(latestTelemetry = snapshot)
                            val nextAi = if (verified != null && prev.aiAnalysis.status == AiAnalysisStatus.SUBMITTED &&
                                prev.aiAnalysis.analysisId == curState.aiAnalysis.analysisId)
                                prev.aiAnalysis.copy(status = verified, timings = confirmedTiming)
                            else prev.aiAnalysis
                            prev.copy(
                                controlState = updatedControl,
                                resolvedParams = updatedResolved,
                                liveVerification = liveVerification,
                                latestTelemetry = snapshot,
                                aiAnalysis = nextAi,
                                recentAiTimings = if (confirmedTiming != null && nextAi.sceneValidity?.isValid == true &&
                                    prev.aiAnalysis.analysisId == curState.aiAnalysis.analysisId)
                                    (prev.recentAiTimings + confirmedTiming).takeLast(32) else prev.recentAiTimings,
                                lastRequestError = null
                            )
                        }
                    }
                }

                override fun onCameraError(sessionGeneration: Long, cameraId: String, message: String) {
                    if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                    synchronized(openLock) {
                        if (activeOpenedCameraId == cameraId) {
                            activeOpenedCameraId = null
                            activeOpenedSurface = null
                        }
                    }
                    _uiState.update { prev ->
                        if (prev.selectedCameraId != cameraId) return@update prev
                        prev.copy(
                            previewState = CameraPreviewState.ERROR,
                            isCapturing = false,
                            errorMessage = message
                        )
                    }
                }

                override fun onCameraDisconnected(sessionGeneration: Long, cameraId: String) {
                    if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return
                    synchronized(openLock) {
                        if (activeOpenedCameraId == cameraId) {
                            activeOpenedCameraId = null
                            activeOpenedSurface = null
                        }
                    }
                    _uiState.update { prev ->
                        if (prev.selectedCameraId != cameraId) return@update prev
                        prev.copy(
                            previewState = CameraPreviewState.ERROR,
                            isCapturing = false,
                            errorMessage = "Camera $cameraId was disconnected."
                        )
                    }
                }
            }
        )
        }
    }
}
