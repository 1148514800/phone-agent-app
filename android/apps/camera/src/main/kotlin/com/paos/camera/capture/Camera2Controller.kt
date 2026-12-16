package com.paos.camera.capture

import android.graphics.SurfaceTexture
import com.paos.camera.BuildConfig
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiPolicyApplicationResult
import com.paos.camera.control.CameraControlEngine
import com.paos.camera.control.CameraControlState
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
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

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
    val lastCaptureVerification: ControlVerificationSnapshot? = null,
    val lastStatusBanner: String? = null,
    val lastRequestError: String? = null,
    val errorMessage: String? = null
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _uiState = MutableStateFlow(CameraUiState())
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
    private val exposureFeedbackSolver = LocalExposureFeedbackSolver()
    private val feedbackLock = Any()
    private val openLock = Any()
    private val scanInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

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
        lastDisplayRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun onPermissionChanged(granted: Boolean, deniedExplicitly: Boolean = false) {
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

    fun onForegroundStarted() {
        isForeground = true
        val state = _uiState.value
        if (state.deviceReport == null) {
            scanCapabilities(autoOpenIfReady = true)
        } else if (state.hasCameraPermission && state.availableCameras.isNotEmpty()) {
            openSelectedCameraIfReady()
        }
    }

    fun onForegroundStopped() {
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

    fun onSurfaceAvailable(surfaceTexture: SurfaceTexture) {
        attachedSurfaceTexture = surfaceTexture
        if (isForeground && _uiState.value.hasCameraPermission) {
            openSelectedCameraIfReady()
        }
    }

    fun onSurfaceDestroyed() {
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

        synchronized(openLock) {
            activeOpenedCameraId = null
            activeOpenedSurface = null
            val nextGen = sessionGeneration.incrementAndGet()
            backend.closeSessionAsync(nextGen)
        }
        lastAutoBaselineTelemetry = null
        lastAutoWbTransform3x3 = null
        lastAutoWbGainsRgbg = null
        resetExposureFeedbackState()
        val nextControl = buildInitializedControlState(
            current = state.controlState.copy(requestedZoomRatio = 1.0f, selectedLensTargetId = null, activePhysicalCameraId = null),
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
                isCapturing = false
            )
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
        val state = _uiState.value
        if (state.isCapturing) return
        val unit = state.selectedCamera ?: return
        val raw = rawCharacteristicsById[unit.cameraId] ?: return
        val target = state.controlState.availableLensTargets.firstOrNull { it.targetId == targetId } ?: return

        resetExposureFeedbackState()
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
        applyControlStateUpdate(updated, triggerTapAf = false)
    }

    fun setZoomRatio(ratio: Float) {
        val state = _uiState.value
        if (state.isCapturing) return
        val bounds = state.controlState.activeBounds ?: return
        val clamped = ratio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
        val nearestTarget = state.controlState.availableLensTargets.minByOrNull { kotlin.math.abs(it.zoomRatio - clamped) }
        val updated = state.controlState.copy(
            requestedZoomRatio = clamped,
            selectedLensTargetId = nearestTarget?.takeIf { kotlin.math.abs(it.zoomRatio - clamped) <= 0.15f }?.targetId
        )
        applyControlStateUpdate(updated, triggerTapAf = false)
    }

    // === Unified AUTO / PRO Mode & 4-Parameter Controls ===

    fun setShootingMode(mode: ShootingMode) {
        val state = _uiState.value
        val cur = state.controlState
        if (cur.shootingMode == mode) return
        val updated = if (mode == ShootingMode.AUTO) {
            resetExposureFeedbackState()
            cur.copy(
                shootingMode = ShootingMode.AUTO,
                exposure = cur.exposure.copy(
                    shutterMode = ParamControlMode.AUTO,
                    isoMode = ParamControlMode.AUTO,
                    aeLocked = false,
                    evCompensationSteps = 0
                ),
                focus = cur.focus.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null),
                whiteBalance = cur.whiteBalance.copy(
                    mode = ParamControlMode.AUTO,
                    lockSource = WhiteBalanceLockSource.NONE,
                    preset = WhiteBalancePreset.AUTO
                ),
                lastAiRationale = null
            )
        } else {
            // Smooth transition to PRO: keep parameters AUTO initially until user adjusts/locks them,
            // while pre-seeding reference values from real telemetry so first manual drag has zero jump!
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
        applyControlStateUpdate(updated, triggerTapAf = false)
    }

    fun setShutterNs(shutterNs: Long) {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualShutter) return
        val range = bounds.exposureTimeRangeNs ?: return
        val clamped = shutterNs.coerceIn(range.min, range.max)
        resetExposureFeedbackState()
        val seeded = CameraControlEngine.seedManualExposureFromTelemetry(state.controlState.exposure, state.latestTelemetry, bounds)
        val nextMode = if (seeded.shutterMode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
        applyControlStateUpdate(
            state.controlState.copy(
                shootingMode = ShootingMode.PRO,
                exposure = seeded.copy(shutterMode = nextMode, targetShutterNs = clamped, aeLocked = false)
            ),
            triggerTapAf = false
        )
    }

    fun setShutterAuto() {
        resetExposureFeedbackState()
        val cur = _uiState.value.controlState
        applyControlStateUpdate(
            cur.copy(exposure = cur.exposure.copy(shutterMode = ParamControlMode.AUTO, targetShutterNs = null)),
            triggerTapAf = false
        )
    }

    fun toggleShutterLock() {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualShutter) return
        resetExposureFeedbackState()
        val exp = state.controlState.exposure
        val nextExp = if (exp.shutterMode == ParamControlMode.LOCKED) {
            exp.copy(shutterMode = ParamControlMode.MANUAL)
        } else {
            val seeded = CameraControlEngine.seedManualExposureFromTelemetry(exp, state.latestTelemetry, bounds)
            seeded.copy(shutterMode = ParamControlMode.LOCKED, aeLocked = false)
        }
        applyControlStateUpdate(
            state.controlState.copy(shootingMode = ShootingMode.PRO, exposure = nextExp),
            triggerTapAf = false
        )
    }

    fun setIso(iso: Int) {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualIso) return
        val range = bounds.isoSensitivityRange ?: return
        val clamped = iso.coerceIn(range.min, range.max)
        resetExposureFeedbackState()
        val seeded = CameraControlEngine.seedManualExposureFromTelemetry(state.controlState.exposure, state.latestTelemetry, bounds)
        val nextMode = if (seeded.isoMode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
        applyControlStateUpdate(
            state.controlState.copy(
                shootingMode = ShootingMode.PRO,
                exposure = seeded.copy(isoMode = nextMode, targetIso = clamped, aeLocked = false)
            ),
            triggerTapAf = false
        )
    }

    fun setIsoAuto() {
        resetExposureFeedbackState()
        val cur = _uiState.value.controlState
        applyControlStateUpdate(
            cur.copy(exposure = cur.exposure.copy(isoMode = ParamControlMode.AUTO, targetIso = null)),
            triggerTapAf = false
        )
    }

    fun toggleIsoLock() {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualIso) return
        resetExposureFeedbackState()
        val exp = state.controlState.exposure
        val nextExp = if (exp.isoMode == ParamControlMode.LOCKED) {
            exp.copy(isoMode = ParamControlMode.MANUAL)
        } else {
            val seeded = CameraControlEngine.seedManualExposureFromTelemetry(exp, state.latestTelemetry, bounds)
            seeded.copy(isoMode = ParamControlMode.LOCKED, aeLocked = false)
        }
        applyControlStateUpdate(
            state.controlState.copy(shootingMode = ShootingMode.PRO, exposure = nextExp),
            triggerTapAf = false
        )
    }

    fun setEvCompensationSteps(steps: Int) {
        val state = _uiState.value
        val range = state.controlState.activeBounds?.aeCompensationRange ?: return
        val clamped = steps.coerceIn(range.min, range.max)
        resetExposureFeedbackState()
        applyControlStateUpdate(
            state.controlState.copy(exposure = state.controlState.exposure.copy(evCompensationSteps = clamped)),
            triggerTapAf = false
        )
    }

    fun toggleAeLock() {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsAeLock) return
        val exp = state.controlState.exposure
        applyControlStateUpdate(
            state.controlState.copy(
                shootingMode = ShootingMode.PRO,
                exposure = exp.copy(aeLocked = !exp.aeLocked)
            ),
            triggerTapAf = false
        )
    }

    fun setFocusDistanceDiopters(diopters: Float) {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualFocus) return
        val clamped = diopters.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
        val nextMode = if (state.controlState.focus.mode == ParamControlMode.LOCKED) ParamControlMode.LOCKED else ParamControlMode.MANUAL
        applyControlStateUpdate(
            state.controlState.copy(
                shootingMode = ShootingMode.PRO,
                focus = state.controlState.focus.copy(
                    mode = nextMode,
                    targetFocusDistanceDiopters = clamped,
                    tapPoint = null
                )
            ),
            triggerTapAf = false
        )
    }

    fun setFocusAuto() {
        val cur = _uiState.value.controlState
        applyControlStateUpdate(
            cur.copy(focus = cur.focus.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null, tapPoint = null)),
            triggerTapAf = false
        )
    }

    fun toggleFocusLock() {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualFocus) return
        val foc = state.controlState.focus
        val nextFoc = if (foc.mode == ParamControlMode.LOCKED) {
            foc.copy(mode = ParamControlMode.MANUAL)
        } else {
            val seeded = CameraControlEngine.seedManualFocusFromTelemetry(foc, state.latestTelemetry, bounds)
            seeded.copy(mode = ParamControlMode.LOCKED, tapPoint = null)
        }
        applyControlStateUpdate(
            state.controlState.copy(shootingMode = ShootingMode.PRO, focus = nextFoc),
            triggerTapAf = false
        )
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
        lastDisplayRotationDegrees = displayRotationDegrees
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsTapToFocus) return
        // Do not overwrite user's explicitly LOCKED focus
        if (state.controlState.focus.mode == ParamControlMode.LOCKED) return
        val nextFocus = state.controlState.focus.copy(
            mode = ParamControlMode.AUTO,
            targetFocusDistanceDiopters = null,
            tapPoint = NormalizedPoint(normalizedX.coerceIn(0f, 1f), normalizedY.coerceIn(0f, 1f)),
            tapTriggerNonce = state.controlState.focus.tapTriggerNonce + 1L
        )
        applyControlStateUpdate(
            state.controlState.copy(focus = nextFocus),
            triggerTapAf = true
        )
    }

    fun setWhiteBalancePreset(preset: WhiteBalancePreset) {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (preset !in bounds.supportedAwbPresets) return
        applyControlStateUpdate(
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

    fun setWhiteBalanceApproximateKelvin(kelvin: Int) {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsManualWhiteBalance) return
        val clampedK = kelvin.coerceIn(2500, 8500)
        val gains = CameraControlEngine.approximateKelvinToRgbgGains(clampedK)
        val wasLocked = state.controlState.whiteBalance.mode == ParamControlMode.LOCKED
        val nextMode = if (wasLocked) ParamControlMode.LOCKED else ParamControlMode.MANUAL
        val nextLockSource = if (wasLocked) WhiteBalanceLockSource.MANUAL_CC else WhiteBalanceLockSource.NONE
        val hardwareCcm = state.controlState.whiteBalance.targetTransform3x3
            ?: lastAutoWbTransform3x3
            ?: state.latestTelemetry?.colorCorrectionTransform3x3
        applyControlStateUpdate(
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

    fun setWhiteBalanceAuto() {
        val cur = _uiState.value.controlState
        applyControlStateUpdate(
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

    fun toggleWhiteBalanceLock() {
        val state = _uiState.value
        val bounds = state.controlState.activeBounds ?: return
        if (!bounds.supportsAwbLock && !bounds.supportsManualWhiteBalance) return
        val wb = state.controlState.whiteBalance
        val nextWb = if (wb.mode == ParamControlMode.LOCKED) {
            // Unlock cleanly back to its pre-lock mode without losing manual Kelvin/gains!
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
            // Strictly distinguish AUTO AWB lock vs. MANUAL color-correction lock vs. PRESET lock!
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
        applyControlStateUpdate(
            state.controlState.copy(shootingMode = ShootingMode.PRO, whiteBalance = nextWb),
            triggerTapAf = false
        )
    }

    /** One-tap restore all 4 parameters (Exposure/ISO, Focus, WB, EV) back to AUTO while staying in current mode. */
    fun resetAllParametersToAuto() {
        resetExposureFeedbackState()
        val cur = _uiState.value.controlState
        applyControlStateUpdate(
            cur.copy(
                exposure = cur.exposure.copy(
                    shutterMode = ParamControlMode.AUTO,
                    targetShutterNs = null,
                    isoMode = ParamControlMode.AUTO,
                    targetIso = null,
                    evCompensationSteps = 0,
                    aeLocked = false
                ),
                focus = cur.focus.copy(
                    mode = ParamControlMode.AUTO,
                    targetFocusDistanceDiopters = null,
                    tapPoint = null
                ),
                whiteBalance = cur.whiteBalance.copy(
                    mode = ParamControlMode.AUTO,
                    lockSource = WhiteBalanceLockSource.NONE,
                    preset = WhiteBalancePreset.AUTO,
                    targetApproximateKelvin = null
                ),
                lastAiRationale = null
            ),
            triggerTapAf = false
        )
    }

    /**
     * Section 10: Reserved unified structured AI policy interface.
     * Validates against live active lens bounds and strictly respects all user-LOCKED parameters.
     */
    fun applyAiPhotographyPolicy(policy: AiPhotographyPolicy): AiPolicyApplicationResult? {
        val state = _uiState.value
        val unit = state.selectedCamera ?: return null
        val raw = rawCharacteristicsById[unit.cameraId] ?: return null
        val res = CameraControlEngine.applyAiPolicy(
            currentState = state.controlState,
            policy = policy,
            unit = unit,
            raw = raw,
            baselineTelemetry = lastAutoBaselineTelemetry ?: state.latestTelemetry
        )
        applyControlStateUpdate(res.updatedState, triggerTapAf = policy.focusTarget == com.paos.camera.control.AiFocusTarget.TAP_POINT)
        return res
    }

    fun retryOpen() {
        if (!_uiState.value.hasCameraPermission) return
        if (_uiState.value.availableCameras.isEmpty()) {
            scanCapabilities(autoOpenIfReady = true)
        } else {
            openSelectedCameraIfReady()
        }
    }

    fun capturePhoto(deviceRotationDegrees: Int) {
        val state = _uiState.value
        if (!state.hasCameraPermission || state.isCapturing) return
        if (state.previewState != CameraPreviewState.PREVIEWING) return
        val cam = state.selectedCamera ?: return
        val raw = rawCharacteristicsById[cam.cameraId] ?: RawCameraCharacteristics(cam.cameraId)
        val myGen = sessionGeneration.get()

        val orientation = CameraCapabilityEvaluator.computeJpegOrientation(
            sensorOrientation = cam.sensorOrientation,
            deviceRotationDegrees = deviceRotationDegrees,
            isFrontFacing = cam.lensFacing == "FRONT"
        )
        // Freeze immutable capture-time snapshot (Section 6: never verify capture against later mutated UI state!)
        val captureControlSnapshot = state.controlState
        val resolvedCaptureParams = CameraControlEngine.resolveRequestParams(
            state = captureControlSnapshot,
            raw = raw,
            unit = cam,
            baselineAutoTelemetry = lastAutoBaselineTelemetry ?: state.latestTelemetry,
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
                        if (captureSnapshot.sessionGeneration != sessionGeneration.get()) return@launch
                        saved.fold(
                            onSuccess = { photo ->
                                val info = CapturedPhotoInfo(
                                    uriString = photo.uriString,
                                    displayName = photo.displayName,
                                    width = output.width,
                                    height = output.height,
                                    jpegOrientation = output.jpegOrientation,
                                    cameraId = captureSnapshot.cameraId,
                                    capturedAtIso = Instant.now().toString(),
                                    captureMetadata = output.captureMetadata,
                                    captureMetadataStatus = output.captureMetadataStatus,
                                    sensorTimestampNs = output.sensorTimestampNs,
                                    verificationSummary = captureVerification.compactSummary()
                                )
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
            }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(lastStatusBanner = null) }
    }

    fun shutdown() {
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

    private fun resetExposureFeedbackState() {
        synchronized(feedbackLock) {
            exposureFeedbackSolver.reset()
            feedbackSolvedShutterNs = null
            feedbackSolvedIso = null
        }
    }

    private fun applyControlStateUpdate(nextControl: CameraControlState, triggerTapAf: Boolean) {
        val state = _uiState.value
        val unit = state.selectedCamera
        val raw = unit?.let { rawCharacteristicsById[it.cameraId] }
        if (unit == null || raw == null) {
            _uiState.update { it.copy(controlState = nextControl) }
            return
        }
        val resolved = CameraControlEngine.resolveRequestParams(
            state = nextControl,
            raw = raw,
            unit = unit,
            baselineAutoTelemetry = lastAutoBaselineTelemetry ?: state.latestTelemetry,
            displayRotationDegrees = lastDisplayRotationDegrees,
            feedbackSolvedShutterNs = feedbackSolvedShutterNs,
            feedbackSolvedIso = feedbackSolvedIso,
            lastAutoWbTransform3x3 = lastAutoWbTransform3x3,
            lastAutoWbGainsRgbg = lastAutoWbGainsRgbg
        )
        // Skip redundant HAL submission when effective resolved parameters are unchanged and not a tap-AF trigger
        val needsSubmit = triggerTapAf || resolved != state.resolvedParams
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
            resetExposureFeedbackState()
            val resolvedInitial = CameraControlEngine.resolveRequestParams(
                state = state.controlState,
                raw = raw,
                unit = cam,
                baselineAutoTelemetry = lastAutoBaselineTelemetry,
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
                    val curState = _uiState.value
                    val curUnit = curState.selectedCamera
                    val curRaw = curUnit?.let { rawCharacteristicsById[it.cameraId] }
                    val expectedReqVer = requestVersionCounter.get()

                    // Track latest converged Auto AE baseline and real hardware AWB transform/gains
                    if (curState.resolvedParams?.exposureLinkageMode == "AUTO_AE" &&
                        snapshot.sensorExposureTimeNs != null &&
                        snapshot.sensorSensitivityIso != null
                    ) {
                        lastAutoBaselineTelemetry = snapshot
                    }
                    if (snapshot.awbMode != "OFF") {
                        snapshot.colorCorrectionTransform3x3?.takeIf { it.size == 9 }?.let {
                            lastAutoWbTransform3x3 = it
                        }
                        snapshot.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }?.let {
                            lastAutoWbGainsRgbg = it
                        }
                    }

                    // Drop stale telemetry frames (produced by an earlier requestVersion) for verification/feedback
                    val isStaleFrame = snapshot.requestVersion > 0L && snapshot.requestVersion < expectedReqVer
                    if (isStaleFrame) {
                        return
                    }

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
                            baselineAutoTelemetry = lastAutoBaselineTelemetry ?: snapshot,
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
                        !curState.isCapturing &&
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
                            val decision = synchronized(feedbackLock) {
                                exposureFeedbackSolver.evaluate(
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
                            }
                            if (decision.shouldUpdate) {
                                synchronized(feedbackLock) {
                                    when (prioMode) {
                                        LocalExposureFeedbackSolver.PriorityMode.SHUTTER_PRIORITY -> {
                                            feedbackSolvedIso = decision.nextIso
                                        }
                                        LocalExposureFeedbackSolver.PriorityMode.ISO_PRIORITY -> {
                                            feedbackSolvedShutterNs = decision.nextShutterNs
                                        }
                                    }
                                }
                                val nextFeedbackResolved = CameraControlEngine.resolveRequestParams(
                                    state = updatedControl,
                                    raw = curRaw,
                                    unit = curUnit,
                                    baselineAutoTelemetry = lastAutoBaselineTelemetry ?: snapshot,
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

                    _uiState.update { prev ->
                        if (sessionGeneration != this@Camera2Controller.sessionGeneration.get()) return@update prev
                        // Do not overwrite if a newer user control update already incremented requestVersion
                        if (requestVersionCounter.get() != activeExpectedVer) return@update prev.copy(latestTelemetry = snapshot)
                        prev.copy(
                            controlState = updatedControl,
                            resolvedParams = updatedResolved,
                            liveVerification = liveVerification,
                            latestTelemetry = snapshot,
                            lastRequestError = null
                        )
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
