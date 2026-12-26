package com.paos.camera

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import com.paos.camera.agent.CameraTasks
import com.paos.protocol.CallerContext
import com.paos.protocol.CanonicalJson
import com.paos.protocol.ToolExecutionContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.ai.AiCameraModelConfigStore
import com.paos.camera.ai.AndroidKeystoreCameraSecretStore
import com.paos.camera.ai.CancelSignal
import com.paos.camera.ai.CapturedAnalysisFrame
import com.paos.camera.ai.CloudAnalysisRawResult
import com.paos.camera.ai.CloudAnalysisRequest
import com.paos.camera.ai.CloudModelConfig
import com.paos.camera.ai.CloudModelCredentials
import com.paos.camera.ai.ConnectionTestResult
import com.paos.camera.ai.InMemoryAiCameraModelConfigStore
import com.paos.camera.ai.MultimodalPhotographyProvider
import com.paos.camera.ai.SceneFingerprint
import com.paos.camera.ai.SceneValidityStatus
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraPreviewState
import com.paos.camera.capture.CameraSessionBackend
import com.paos.camera.capture.CameraSessionCallbacks
import com.paos.camera.capture.CameraUiState
import com.paos.camera.capture.MediaStoreDelegate
import com.paos.camera.capture.MediaStorePhotoSaver
import com.paos.camera.capture.PhotoSaveResult
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.StillCaptureOutput
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiWhiteBalanceStrategy
import com.paos.camera.control.LensSwitchActualMode
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.ParamVerificationStatus
import com.paos.camera.control.RequestSubmissionState
import com.paos.camera.control.ResolvedCameraRequestParams
import com.paos.camera.control.ShootingMode
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.DeviceBuildInfo
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCharacteristicsProvider
import com.paos.camera.scanner.CameraReportExporter
import com.paos.camera.scanner.RawCameraCharacteristics
import com.paos.camera.ui.AiModelSettingsScreen
import com.paos.camera.ui.CameraDiagnosticsScreen
import com.paos.camera.ui.CameraScreen
import com.paos.camera.ui.MainActivity
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic Android Instrumented Tests for PAOS AI Camera 0.2.
 * Runs strictly against FakeCameraProvider & FakeCameraBackend (and real Android MediaStore / Clipboard / FileProvider)
 * on the dedicated project emulator — zero reliance on emulator webcam hardware.
 */
@RunWith(AndroidJUnit4::class)
class CameraAppInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun sampleJpegBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.rgb(32, 96, 160))
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }

    internal fun fakeCharacteristicsProvider(empty: Boolean = false): CameraCharacteristicsProvider =
        object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = DeviceBuildInfo(
                manufacturer = "FakeOEM",
                brand = "FakeBrand",
                model = "FakeCameraDevice",
                device = "fakedev",
                product = "fakeprod",
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                buildDisplay = "FAKE.BUILD.2",
                buildIncremental = "2001"
            )

            override fun listAccessibleCameraIds(): List<String> =
                if (empty) emptyList() else listOf("fake_rear_0", "fake_front_1")

            override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics = when (cameraId) {
                "fake_rear_0" -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_BACK,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
                    sensorOrientation = 90,
                    flashAvailable = true,
                    capabilities = setOf(
                        Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
                        Camera2Constants.CAPABILITY_MANUAL_SENSOR,
                        Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING,
                        Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA
                    ),
                    physicalCameraIds = listOf("phys_main_2", "phys_uw_3", "phys_tele_4"),
                    activeArraySize = RectInfo(0, 0, 4096, 3072),
                    exposureTimeRangeNs = LongRangeInfo(48_829L, 1_000_000_000L),
                    isoSensitivityRange = IntRangeInfo(50, 3188),
                    maxFrameDurationNs = 1_000_000_000L,
                    maxAnalogSensitivity = 1600,
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
                    aeCompensationRange = IntRangeInfo(-24, 24),
                    aeCompensationStep = RationalInfo(1, 6),
                    aeLockAvailable = true,
                    maxRegionsAe = 1,
                    afAvailableModes = listOf(
                        Camera2Constants.CONTROL_AF_MODE_OFF,
                        Camera2Constants.CONTROL_AF_MODE_AUTO,
                        Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    ),
                    minimumFocusDistanceDiopters = 8.333f,
                    focusDistanceCalibrationCode = Camera2Constants.FOCUS_CALIBRATION_APPROXIMATE,
                    maxRegionsAf = 1,
                    awbAvailableModes = listOf(
                        Camera2Constants.CONTROL_AWB_MODE_OFF,
                        Camera2Constants.CONTROL_AWB_MODE_AUTO,
                        Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT,
                        Camera2Constants.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                    ),
                    awbLockAvailable = true,
                    focalLengthsMm = listOf(6.68f),
                    apertures = listOf(1.44f),
                    zoomRatioRange = FloatRangeInfo(0.6f, 30.0f),
                    jpegSizes = listOf(SizeInfo(4096, 3072), SizeInfo(1920, 1440)),
                    yuv420888Sizes = listOf(SizeInfo(1920, 1440)),
                    highResolutionJpegSizes = emptyList(),
                    previewSizes = listOf(SizeInfo(1920, 1440), SizeInfo(1280, 960)),
                    availableRequestKeyNames = setOf(
                        Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
                        Camera2Constants.KEY_SENSOR_SENSITIVITY,
                        Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
                        Camera2Constants.KEY_COLOR_CORRECTION_MODE,
                        Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
                        Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM,
                        Camera2Constants.KEY_CONTROL_ZOOM_RATIO
                    ),
                    availableResultKeyNames = setOf(Camera2Constants.KEY_LENS_FOCUS_DISTANCE)
                )
                "phys_main_2" -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_BACK,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
                    capabilities = setOf(
                        Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
                        Camera2Constants.CAPABILITY_MANUAL_SENSOR,
                        Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING
                    ),
                    exposureTimeRangeNs = LongRangeInfo(24_000L, 1_000_000_000L),
                    isoSensitivityRange = IntRangeInfo(50, 3188),
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
                    afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_OFF, Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
                    minimumFocusDistanceDiopters = 8.333f,
                    awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_OFF, Camera2Constants.CONTROL_AWB_MODE_AUTO),
                    focalLengthsMm = listOf(6.68f),
                    apertures = listOf(1.44f),
                    jpegSizes = listOf(SizeInfo(4096, 3072)),
                    availableRequestKeyNames = setOf(
                        Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
                        Camera2Constants.KEY_SENSOR_SENSITIVITY,
                        Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
                        Camera2Constants.KEY_COLOR_CORRECTION_MODE,
                        Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
                        Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM
                    )
                )
                "phys_uw_3" -> readCameraCharacteristics("phys_main_2").copy(
                    cameraId = cameraId,
                    focalLengthsMm = listOf(2.16f),
                    apertures = listOf(2.2f),
                    isoSensitivityRange = IntRangeInfo(50, 3200),
                    minimumFocusDistanceDiopters = 20.0f
                )
                "phys_tele_4" -> readCameraCharacteristics("phys_main_2").copy(
                    cameraId = cameraId,
                    focalLengthsMm = listOf(19.4f),
                    apertures = listOf(2.5f),
                    isoSensitivityRange = IntRangeInfo(50, 1119),
                    minimumFocusDistanceDiopters = 3.333f
                )
                "fake_front_1" -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_FRONT,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_3,
                    sensorOrientation = 270,
                    activeArraySize = RectInfo(0, 0, 3264, 2448),
                    capabilities = setOf(
                        Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE,
                        Camera2Constants.CAPABILITY_MANUAL_SENSOR,
                        Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING
                    ),
                    exposureTimeRangeNs = LongRangeInfo(25_002L, 409_629_081L),
                    isoSensitivityRange = IntRangeInfo(50, 800),
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
                    afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_OFF),
                    minimumFocusDistanceDiopters = 0f,
                    maxRegionsAf = 0,
                    awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_OFF, Camera2Constants.CONTROL_AWB_MODE_AUTO),
                    focalLengthsMm = listOf(2.84f),
                    apertures = listOf(2.0f),
                    zoomRatioRange = FloatRangeInfo(1.0f, 4.0f),
                    jpegSizes = listOf(SizeInfo(3264, 2448)),
                    previewSizes = listOf(SizeInfo(1280, 960)),
                    availableRequestKeyNames = setOf(
                        Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
                        Camera2Constants.KEY_SENSOR_SENSITIVITY,
                        Camera2Constants.KEY_COLOR_CORRECTION_MODE,
                        Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
                        Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM
                    )
                )
                else -> RawCameraCharacteristics(cameraId, queryError = "Unknown")
            }
        }

    internal class FakeCameraBackend(
        var jpegBytes: ByteArray,
        var simulateMissingCaptureMetadata: Boolean = false,
        var failNextRepeatingUpdate: Boolean = false,
        var holdCaptureCallback: Boolean = false
    ) : CameraSessionBackend {
        val openedCameraIds = CopyOnWriteArrayList<String>()
        val closeCount = AtomicInteger(0)
        val captureCount = AtomicInteger(0)
        val tapFocusCount = AtomicInteger(0)
        val repeatingUpdateCount = AtomicInteger(0)
        var lastOrientation: Int = -1
        val lastParams = AtomicReference<ResolvedCameraRequestParams?>(null)
        val lastSessionGen = AtomicLong(0L)
        val lastRequestVersion = AtomicLong(0L)
        val analysisCaptureCount = AtomicInteger(0)
        var simulatedLuma01: Float? = null
        var capturedAnalysisFingerprint: SceneFingerprint = createTestFingerprint(0.30f, 0.35f)
        @Volatile var liveSceneFingerprint: SceneFingerprint = createTestFingerprint(0.30f, 0.35f)
        private var lastCallbacks: CameraSessionCallbacks? = null
        private var currentCamId: String? = null
        private var heldCaptureInvoker: (() -> Unit)? = null

        override fun openSession(
            sessionGeneration: Long,
            cameraId: String,
            rawCharacteristics: RawCameraCharacteristics,
            previewSize: SizeInfo,
            jpegSize: SizeInfo,
            initialParams: ResolvedCameraRequestParams,
            surfaceTexture: SurfaceTexture?,
            callbacks: CameraSessionCallbacks,
            requestVersion: Long
        ) {
            openedCameraIds.add(cameraId)
            currentCamId = cameraId
            lastSessionGen.set(sessionGeneration)
            lastRequestVersion.set(requestVersion)
            lastCallbacks = callbacks
            lastParams.set(initialParams)
            callbacks.onPreviewStarted(sessionGeneration, cameraId, previewSize, jpegSize)
            emitTelemetry(sessionGeneration, initialParams, callbacks, requestVersion)
        }

        override fun updateRepeatingRequest(
            sessionGeneration: Long,
            params: ResolvedCameraRequestParams,
            requestVersion: Long
        ) {
            repeatingUpdateCount.incrementAndGet()
            lastParams.set(params)
            lastRequestVersion.set(requestVersion)
            val cb = lastCallbacks ?: return
            if (failNextRepeatingUpdate) {
                failNextRepeatingUpdate = false
                cb.onRequestUpdateFailed(sessionGeneration, requestVersion, "Simulated HAL request failure")
                return
            }
            emitTelemetry(sessionGeneration, params, cb, requestVersion)
        }

        override fun triggerTapToFocus(
            sessionGeneration: Long,
            params: ResolvedCameraRequestParams,
            requestVersion: Long
        ) {
            tapFocusCount.incrementAndGet()
            lastParams.set(params)
            lastRequestVersion.set(requestVersion)
            val cb = lastCallbacks ?: return
            emitTelemetry(sessionGeneration, params, cb, requestVersion)
        }

        @Volatile var deferTelemetry = false
        fun deliverTelemetry(offset: Long = 0, focused: Boolean = true) {
            deferTelemetry = false
            emitTelemetry(lastSessionGen.get(), lastParams.get()!!, lastCallbacks!!,
                lastRequestVersion.get() + offset, focused)
        }

        fun injectTelemetry(snapshot: CaptureResultSnapshot) {
            val cb = lastCallbacks ?: return
            cb.onPreviewTelemetry(lastSessionGen.get(), snapshot)
        }

        fun releaseHeldCapture() {
            heldCaptureInvoker?.invoke()
            heldCaptureInvoker = null
        }

        private fun emitTelemetry(
            sessionGen: Long,
            params: ResolvedCameraRequestParams,
            cb: CameraSessionCallbacks,
            requestVersion: Long, focused: Boolean = true
        ) {
            if (deferTelemetry) return
            cb.onPreviewTelemetry(
                sessionGen,
                CaptureResultSnapshot(
                    sensorTimestampNs = System.nanoTime(),
                    sensorExposureTimeNs = params.sensorExposureTimeNs ?: 10_000_000L,
                    sensorSensitivityIso = params.sensorSensitivityIso ?: 100,
                    lensFocusDistanceDiopters = params.lensFocusDistanceDiopters ?: 1.5f,
                    aeMode = if (params.aeMode == 0) "OFF" else "ON",
                    aeExposureCompensation = params.aeExposureCompensation,
                    aeState = "CONVERGED",
                    afState = if (focused) "PASSIVE_FOCUSED" else "ACTIVE_SCAN",
                    awbMode = if (params.colorCorrectionGainsRgbg != null) "OFF" else "AUTO",
                    awbState = "CONVERGED",
                    awbLock = params.awbLock,
                    colorCorrectionGainsRgbg = params.colorCorrectionGainsRgbg ?: listOf(1.8f, 1.0f, 1.0f, 1.5f),
                    colorCorrectionTransform3x3 = listOf(1.5f, -0.4f, -0.1f, -0.1f, 1.2f, -0.1f, 0.0f, -0.3f, 1.3f),
                    activePhysicalCameraId = params.expectedPhysicalCameraId,
                    zoomRatio = params.zoomRatio ?: 1.0f,
                    requestVersion = requestVersion,
                    measuredLuma01 = if (params.requiresLumaFeedback) simulatedLuma01 else null,
                    timestampIso = "2026-12-16T10:00:00Z"
                )
            )
        }

        override fun captureStill(
            sessionGeneration: Long,
            jpegOrientation: Int,
            params: ResolvedCameraRequestParams,
            onComplete: (Result<StillCaptureOutput>) -> Unit
        ) {
            val cid = captureCount.incrementAndGet().toLong()
            lastOrientation = jpegOrientation
            lastParams.set(params)
            val meta = if (simulateMissingCaptureMetadata) {
                null
            } else {
                CaptureResultSnapshot(
                    sensorTimestampNs = 123456789L + cid,
                    sensorExposureTimeNs = params.sensorExposureTimeNs ?: 8_000_000L,
                    sensorSensitivityIso = params.sensorSensitivityIso ?: 125,
                    lensFocusDistanceDiopters = params.lensFocusDistanceDiopters ?: 2.0f,
                    aeMode = if (params.aeMode == 0) "OFF" else "ON",
                    aeExposureCompensation = params.aeExposureCompensation,
                    aeState = "CONVERGED",
                    afState = "FOCUSED_LOCKED",
                    awbState = "CONVERGED",
                    activePhysicalCameraId = params.expectedPhysicalCameraId,
                    zoomRatio = params.zoomRatio ?: 1.0f,
                    timestampIso = "2026-12-16T10:00:01Z"
                )
            }
            val deliver = {
                onComplete(
                    Result.success(
                        StillCaptureOutput(
                            captureId = cid,
                            sessionGeneration = sessionGeneration,
                            jpegBytes = jpegBytes,
                            width = 64,
                            height = 48,
                            jpegOrientation = jpegOrientation,
                            sensorTimestampNs = 123456789L + cid,
                            captureMetadata = meta,
                            captureMetadataStatus = if (meta != null) {
                                CaptureMetadataStatus.MATCHED_EXACT
                            } else {
                                CaptureMetadataStatus.UNAVAILABLE_TIMEOUT
                            }
                        )
                    )
                )
            }
            if (holdCaptureCallback) {
                heldCaptureInvoker = deliver
            } else {
                deliver()
            }
        }

        fun simulateDisconnect(genOverride: Long? = null) {
            val id = currentCamId ?: return
            lastCallbacks?.onCameraDisconnected(genOverride ?: lastSessionGen.get(), id)
        }

        fun simulateStaleError(staleGen: Long, staleCamId: String) {
            lastCallbacks?.onCameraError(staleGen, staleCamId, "STALE_SESSION_ERROR")
        }

        override fun captureAnalysisFrame(
            sessionGeneration: Long,
            sensorOrientation: Int,
            displayRotationDegrees: Int,
            isFrontFacing: Boolean,
            zoomRatio: Float,
            activePhysicalCameraId: String?,
            analysisId: Long,
            maxLongEdgePx: Int,
            jpegQuality: Int,
            onComplete: (Result<CapturedAnalysisFrame>) -> Unit
        ) {
            analysisCaptureCount.incrementAndGet()
            val timestamp = System.nanoTime()
            onComplete(
                Result.success(
                    CapturedAnalysisFrame(
                        jpegBytes = jpegBytes,
                        imageWidth = 768,
                        imageHeight = 1024,
                        sourceWidth = 1280,
                        sourceHeight = 960,
                        jpegQuality = jpegQuality,
                        sessionGeneration = sessionGeneration,
                        cameraId = currentCamId ?: "fake_rear_0",
                        activePhysicalCameraId = activePhysicalCameraId,
                        zoomRatio = zoomRatio,
                        sensorOrientation = sensorOrientation,
                        displayRotationDegrees = displayRotationDegrees,
                        isFrontFacing = isFrontFacing,
                        analysisId = analysisId,
                        sensorTimestampNs = timestamp,
                        capturedAtMs = System.currentTimeMillis(),
                        telemetrySnapshot = CaptureResultSnapshot(sensorTimestampNs = timestamp, timestampIso = "test"),
                        sceneFingerprint = capturedAnalysisFingerprint,
                        frameCaptureMs = 18L,
                        imageProcessingMs = 22L
                    )
                )
            )
        }

        override fun captureLiveSceneFingerprint(
            sessionGeneration: Long,
            sensorOrientation: Int,
            displayRotationDegrees: Int,
            isFrontFacing: Boolean,
            onComplete: (SceneFingerprint?) -> Unit
        ) {
            onComplete(liveSceneFingerprint)
        }

        override fun closeSessionAsync(sessionGeneration: Long?) {
            closeCount.incrementAndGet()
        }

        override fun shutdown() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun i01_cameraPermissionDeniedAndRegrantedFlow() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/1", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = false, deniedExplicitly = true)
            controller.onForegroundStarted()

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraScreen(
                    uiState = st,
                    displayRotation = 0,
                    onRequestPermission = { controller.onPermissionChanged(granted = true) },
                    onOpenAppSettings = {},
                    onSurfaceAvailable = {},
                    onSurfaceDestroyed = {},
                    onSelectCamera = controller::selectCamera,
                    onSelectLensTarget = controller::selectLensTarget,
                    onFlipCamera = controller::flipFrontBack,
                    onCapture = { controller.capturePhoto(0) },
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = controller::clearStatusBanner
                )
            }

            composeRule.onNodeWithTag("card_camera_permission").assertIsDisplayed()
            assertTrue(backend.openedCameraIds.isEmpty())

            composeRule.onNodeWithTag("btn_grant_camera_permission").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }
            assertEquals("fake_rear_0", controller.uiState.value.selectedCameraId)
            assertTrue(composeRule.onAllNodesWithTag("card_camera_permission").fetchSemanticsNodes().isEmpty())
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i02_noCameraDeviceShowsExplicitErrorCard() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.failure<PhotoSaveResult>(IOException("not called"))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(empty = true), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraScreen(
                    uiState = st,
                    displayRotation = 0,
                    onRequestPermission = {},
                    onOpenAppSettings = {},
                    onSurfaceAvailable = {},
                    onSurfaceDestroyed = {},
                    onSelectCamera = {},
                    onSelectLensTarget = {},
                    onFlipCamera = {},
                    onCapture = {},
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = {}
                )
            }

            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.NO_CAMERA
            }
            composeRule.onNodeWithTag("card_camera_error").assertIsDisplayed()
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i03_fakeCameraPreviewFlipCaptureAndAsyncLifecycleRelease() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val savedNames = CopyOnWriteArrayList<String>()
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
                savedNames.add(displayName)
                return Result.success(PhotoSaveResult("content://fake/photo/1", displayName, jpegBytes.size))
            }
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraScreen(
                    uiState = st,
                    displayRotation = 0,
                    onRequestPermission = {},
                    onOpenAppSettings = {},
                    onSurfaceAvailable = {},
                    onSurfaceDestroyed = {},
                    onSelectCamera = controller::selectCamera,
                    onSelectLensTarget = controller::selectLensTarget,
                    onFlipCamera = controller::flipFrontBack,
                    onCapture = { controller.capturePhoto(0) },
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = controller::clearStatusBanner
                )
            }

            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }
            assertEquals("fake_rear_0", controller.uiState.value.selectedCameraId)

            // Flip to front camera -> closes old camera asynchronously
            val closesBeforeFlip = backend.closeCount.get()
            composeRule.onNodeWithTag("btn_flip_camera").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.selectedCameraId == "fake_front_1" &&
                    controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }
            assertTrue(backend.closeCount.get() > closesBeforeFlip)

            // Capture JPEG photo via shutter button
            composeRule.onNodeWithTag("btn_shutter").performClick()
            composeRule.waitUntil(5_000L) { controller.uiState.value.lastCapturedPhoto != null }
            assertEquals(1, backend.captureCount.get())
            assertEquals(1, savedNames.size)
            assertEquals(270, backend.lastOrientation)
            assertEquals(CaptureMetadataStatus.MATCHED_EXACT, controller.uiState.value.lastCapturedPhoto?.captureMetadataStatus)

            // Lifecycle ON_STOP releases camera; ON_START restores preview
            val closesBeforeStop = backend.closeCount.get()
            controller.onForegroundStopped()
            assertEquals(CameraPreviewState.PAUSED, controller.uiState.value.previewState)
            assertTrue(backend.closeCount.get() > closesBeforeStop)

            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }

            // Active-generation disconnect surfaces error card without crashing
            backend.simulateDisconnect()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.ERROR
            }
            composeRule.onNodeWithTag("card_camera_error").assertIsDisplayed()
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i04_cameraDiagnosticsUiRendersCapabilitiesCopiesAndExportsJsonReport() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/1", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.scanCapabilities(autoOpenIfReady = false)
            composeRule.waitUntil(5_000L) { controller.uiState.value.deviceReport != null }

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraDiagnosticsScreen(
                    report = st.deviceReport,
                    onBack = {},
                    onRescan = { controller.scanCapabilities(autoOpenIfReady = false) },
                    onOpenLanguagePicker = {}
                )
            }

            composeRule.onNodeWithTag("card_diag_device").assertIsDisplayed()
            composeRule.onNodeWithText("FakeCameraDevice", substring = true).assertIsDisplayed()
            composeRule.onNodeWithTag("card_diag_camera_fake_rear_0").assertIsDisplayed()

            composeRule.onNodeWithTag("btn_copy_report_json").performClick()
            composeRule.waitForIdle()
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            assertTrue(clipText.contains("\"schemaVersion\": \"1.0\""))
            assertTrue(clipText.contains("\"cameraId\": \"fake_rear_0\""))

            val report = controller.uiState.value.deviceReport!!
            val file = CameraReportExporter.writeReportFile(context, report)
            assertTrue(file.exists() && file.length() > 100L)
            assertNotNull(CameraReportExporter.createShareIntent(context, report, "Share"))
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i05_mediaStorePhotoSaverSetsAndClearsIsPendingAndDeletesOnFailure() {
        val fakeUri = Uri.parse("content://media/external/images/media/9901")
        val insertedValues = mutableListOf<ContentValues>()
        val updatedValues = mutableListOf<ContentValues>()
        val deletedUris = mutableListOf<Uri>()
        val writtenBytes = ByteArrayOutputStream()

        val okDelegate = object : MediaStoreDelegate {
            override fun insert(values: ContentValues): Uri {
                insertedValues.add(ContentValues(values))
                return fakeUri
            }
            override fun openOutputStream(uri: Uri): OutputStream = writtenBytes
            override fun update(uri: Uri, values: ContentValues): Int {
                updatedValues.add(ContentValues(values))
                return 1
            }
            override fun delete(uri: Uri): Int {
                deletedUris.add(uri)
                return 1
            }
        }
        val okSaver = MediaStorePhotoSaver(okDelegate, sdkInt = Build.VERSION_CODES.Q)
        val jpeg = sampleJpegBytes()
        assertTrue(okSaver.saveJpeg(jpeg, "PAOS_TEST_OK.jpg").isSuccess)
        assertEquals(1, insertedValues.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(0, updatedValues.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertTrue(deletedUris.isEmpty())

        val failingDeletes = mutableListOf<Uri>()
        val failDelegate = object : MediaStoreDelegate {
            override fun insert(values: ContentValues): Uri = fakeUri
            override fun openOutputStream(uri: Uri): OutputStream = object : OutputStream() {
                override fun write(b: Int) { throw IOException("Simulated disk full") }
            }
            override fun update(uri: Uri, values: ContentValues): Int = 1
            override fun delete(uri: Uri): Int {
                failingDeletes.add(uri)
                return 1
            }
        }
        assertTrue(MediaStorePhotoSaver(failDelegate, sdkInt = Build.VERSION_CODES.Q).saveJpeg(jpeg, "FAIL.jpg").isFailure)
        assertEquals(listOf(fakeUri), failingDeletes)

        // Real Android MediaStore round-trip + clean up on emulator
        val realSaver = MediaStorePhotoSaver(context)
        val realRes = realSaver.saveJpeg(jpeg, "PAOS_E2E_V02_${System.currentTimeMillis()}.jpg")
        assertTrue(realRes.isSuccess)
        val realUri = Uri.parse(realRes.getOrThrow().uriString)
        try {
            val readBack = context.contentResolver.openInputStream(realUri)?.use { it.readBytes() }
            assertEquals(jpeg.size, readBack!!.size)
        } finally {
            context.contentResolver.delete(realUri, null, null)
        }
    }

    @Test
    fun i06_mainActivityLaunchesCleanlyAndSupportsChineseEnglishSwitching() {
        val app = context as CameraApplication
        app.autoRequestCameraPermissionOnLaunch = false
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/6", displayName, jpegBytes.size))
        }
        app.installTestController(fakeCharacteristicsProvider(), backend, saver)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE) }
                Thread.sleep(500)
                scenario.onActivity { activity ->
                    assertEquals("PAOS AI 相机", activity.getString(R.string.app_name))
                    assertEquals("专业", activity.getString(R.string.mode_pro))
                    AppLocaleManager.applyOption(AppLanguageOption.ENGLISH)
                }
                Thread.sleep(500)
                scenario.onActivity { activity ->
                    assertEquals("PAOS AI Camera", activity.getString(R.string.app_name))
                    assertEquals("PRO", activity.getString(R.string.mode_pro))
                    AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
                }
            }
        } finally {
            app.resetTestController()
            app.autoRequestCameraPermissionOnLaunch = true
        }
    }

    @Test
    fun i07_proModeControlsLockingResetAndFixedFocusFrontDisabledInUi() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/7", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraScreen(
                    uiState = st,
                    displayRotation = 0,
                    onRequestPermission = {},
                    onOpenAppSettings = {},
                    onSurfaceAvailable = {},
                    onSurfaceDestroyed = {},
                    onSelectCamera = controller::selectCamera,
                    onSelectLensTarget = controller::selectLensTarget,
                    onFlipCamera = controller::flipFrontBack,
                    onCapture = { controller.capturePhoto(0) },
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = controller::clearStatusBanner,
                    onSetShootingMode = controller::setShootingMode,
                    onShutterNsChange = controller::setShutterNs,
                    onShutterAuto = controller::setShutterAuto,
                    onToggleShutterLock = controller::toggleShutterLock,
                    onIsoChange = controller::setIso,
                    onIsoAuto = controller::setIsoAuto,
                    onToggleIsoLock = controller::toggleIsoLock,
                    onFocusDistanceChange = controller::setFocusDistanceDiopters,
                    onFocusAuto = controller::setFocusAuto,
                    onToggleFocusLock = controller::toggleFocusLock,
                    onResetAllAuto = controller::resetAllParametersToAuto
                )
            }

            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // Switch to PRO mode -> Pro control panel appears
            composeRule.onNodeWithTag("btn_mode_pro").performClick()
            composeRule.onNodeWithTag("panel_pro_controls").assertIsDisplayed()
            assertEquals(ShootingMode.PRO, controller.uiState.value.controlState.shootingMode)

            // Lock shutter via UI -> shutter becomes LOCKED and AI policy cannot override it!
            composeRule.onNodeWithTag("btn_shutter_lock").performClick()
            composeRule.waitForIdle()
            assertEquals(ParamControlMode.LOCKED, controller.uiState.value.controlState.exposure.shutterMode)
            val aiRes = controller.applyAiPhotographyPolicy(
                AiPhotographyPolicy(preferredShutterNs = 500_000_000L, wbStrategy = AiWhiteBalanceStrategy.COOL)
            )
            assertNotNull(aiRes)
            assertTrue("shutter" in aiRes!!.lockedOverridesSkipped)

            // One-tap All Auto restores shutter & WB to AUTO
            composeRule.onNodeWithTag("btn_pro_reset_all").performScrollTo().performClick()
            composeRule.waitForIdle()
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.exposure.shutterMode)
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.whiteBalance.mode)

            // Flip to fixed-focus Front camera -> Focus tab must show disabled hint!
            composeRule.onNodeWithTag("btn_flip_camera").performClick()
            composeRule.waitUntil(5_000L) { controller.uiState.value.selectedCameraId == "fake_front_1" }
            composeRule.onNodeWithTag("tab_pro_focus").performScrollTo().performClick()
            composeRule.onNodeWithTag("text_fixed_focus_disabled").assertIsDisplayed()
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i08_logicalLensSwitchReclampsTelephotoIsoAndVerifiesOpticalSwitch() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/8", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // Set ISO 2500 on Rear Main (allowed up to 3188)
            controller.setShootingMode(ShootingMode.PRO)
            controller.setIso(2500)
            assertEquals(2500, controller.uiState.value.controlState.exposure.targetIso)

            // Switch logical lens target to Telephoto (phys_tele_4, ISO max 1119) -> ISO MUST re-clamp to 1119!
            controller.selectLensTarget("phys_phys_tele_4")
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.liveVerification?.lensSwitchMode == LensSwitchActualMode.OPTICAL_PHYSICAL_CONFIRMED
            }
            assertEquals(1119, controller.uiState.value.controlState.exposure.targetIso)
            assertEquals("phys_tele_4", controller.uiState.value.liveVerification?.actualPhysicalCameraId)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i09_staleSessionCallbackIgnoredAndMissingStillMetadataNeverUsesPreviewTelemetry() {
        val backend = FakeCameraBackend(sampleJpegBytes(), simulateMissingCaptureMetadata = true)
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/9", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            val activeGen = backend.lastSessionGen.get()
            // Inject stale session error from older generation -> MUST NOT overwrite current PREVIEWING state!
            backend.simulateStaleError(staleGen = activeGen - 1L, staleCamId = "fake_rear_0")
            assertEquals(CameraPreviewState.PREVIEWING, controller.uiState.value.previewState)
            assertNull(controller.uiState.value.errorMessage)

            // Preview telemetry IS populated, yet still capture returns missing metadata -> MUST NOT copy preview telemetry!
            assertNotNull("Preview telemetry should exist", controller.uiState.value.latestTelemetry)
            controller.capturePhoto(0)
            composeRule.waitUntil(5_000L) { controller.uiState.value.lastCapturedPhoto != null }
            val captured = controller.uiState.value.lastCapturedPhoto!!
            assertNull("Missing still capture metadata MUST remain null (never fake with preview telemetry!)", captured.captureMetadata)
            assertEquals(CaptureMetadataStatus.UNAVAILABLE_TIMEOUT, captured.captureMetadataStatus)
            assertFalse(controller.uiState.value.lastCaptureVerification!!.captureMetadataAvailable)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i10_closedLoopExposureFeedbackAdaptsIsoAndShutterToLiveLumaWithoutAlteringLockedParam() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/10", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // Lock Shutter at 1/250s (4ms), ISO Auto -> inject dark luma -> ISO MUST rise while Shutter stays 4ms!
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(4_000_000L)
            controller.toggleShutterLock()
            controller.setIsoAuto()
            val initialIso = controller.uiState.value.resolvedParams!!.sensorSensitivityIso!!

            backend.injectTelemetry(
                CaptureResultSnapshot(
                    sensorExposureTimeNs = 4_000_000L,
                    sensorSensitivityIso = initialIso,
                    requestVersion = backend.lastRequestVersion.get(),
                    measuredLuma01 = 0.14f, // Very dark scene -> solver must increase ISO!
                    timestampIso = "t1"
                )
            )
            composeRule.waitUntil(5_000L) {
                (controller.uiState.value.resolvedParams?.sensorSensitivityIso ?: 0) > initialIso
            }
            assertEquals("Locked shutter must remain 4,000,000ns", 4_000_000L, controller.uiState.value.resolvedParams!!.sensorExposureTimeNs)
            assertTrue(
                "ISO should increase dynamically in dark scene",
                controller.uiState.value.resolvedParams!!.sensorSensitivityIso!! > initialIso
            )
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i11_requestVersioningRejectsStaleTelemetryAndRequestFailureMarksFailedNeverApplied() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/11", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(10_000_000L)
            controller.setIso(200)
            val confirmedVer = backend.lastRequestVersion.get()

            // Simulate HAL failure on next repeating update -> MUST show FAILED & UNVERIFIED, NEVER APPLIED!
            backend.failNextRepeatingUpdate = true
            controller.setIso(800)
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.liveVerification?.submissionState == RequestSubmissionState.FAILED
            }
            assertEquals(ParamVerificationStatus.UNVERIFIED, controller.uiState.value.liveVerification!!.iso.status)
            assertNotNull(controller.uiState.value.lastRequestError)

            // Inject stale telemetry from older requestVersion -> MUST be dropped and NOT mark failed request as APPLIED!
            backend.injectTelemetry(
                CaptureResultSnapshot(
                    sensorExposureTimeNs = 10_000_000L,
                    sensorSensitivityIso = 800,
                    requestVersion = confirmedVer,
                    timestampIso = "stale"
                )
            )
            assertEquals(RequestSubmissionState.FAILED, controller.uiState.value.liveVerification!!.submissionState)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i12_captureSnapshotIsolationPreventsLateMutationOrStaleSessionCallbackCorruption() {
        val backend = FakeCameraBackend(sampleJpegBytes(), holdCaptureCallback = true)
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/12", displayName, jpegBytes.size))
        }
        val controller = Camera2Controller(fakeCharacteristicsProvider(), backend, saver).apply {
            setRequiresSurfaceTextureForTests(false)
        }
        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // Start capture at 1/100s + ISO 200
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(10_000_000L)
            controller.setIso(200)
            controller.capturePhoto(0)
            assertTrue(controller.uiState.value.isCapturing)

            // While capture is in flight, mutate live ISO slider to 1600
            controller.setIso(1600)
            // Release held capture -> capture verification MUST compare against capture-time ISO 200 (APPLIED), NOT 1600!
            backend.releaseHeldCapture()
            composeRule.waitUntil(5_000L) { !controller.uiState.value.isCapturing && controller.uiState.value.lastCapturedPhoto != null }
            assertEquals("200", controller.uiState.value.lastCaptureVerification!!.iso.submittedDisplay)
            assertEquals(ParamVerificationStatus.APPLIED, controller.uiState.value.lastCaptureVerification!!.iso.status)

            // Now start a second capture and background the app BEFORE it completes -> stale callback MUST be ignored!
            val prevPhoto = controller.uiState.value.lastCapturedPhoto
            controller.capturePhoto(0)
            controller.onForegroundStopped()
            backend.releaseHeldCapture()
            Thread.sleep(250L)
            assertEquals(CameraPreviewState.PAUSED, controller.uiState.value.previewState)
            assertEquals(prevPhoto, controller.uiState.value.lastCapturedPhoto)
        } finally {
            controller.shutdown()
        }
    }

    companion object {
        fun createTestFingerprint(base: Float, gradient: Float): SceneFingerprint {
            val cells = ArrayList<Float>(SceneFingerprint.GRID_WIDTH * SceneFingerprint.GRID_HEIGHT)
            for (y in 0 until SceneFingerprint.GRID_HEIGHT) {
                for (x in 0 until SceneFingerprint.GRID_WIDTH) {
                    val fx = x.toFloat() / SceneFingerprint.GRID_WIDTH
                    cells.add((base + fx * gradient).coerceIn(0f, 1f))
                }
            }
            val mean = cells.average().toFloat()
            val std = kotlin.math.sqrt(cells.map { (it - mean) * (it - mean) }.average()).toFloat()
            return SceneFingerprint(cells = cells, meanLuma = mean, stdLuma = std)
        }
    }

    private fun defaultTestFingerprint(base: Float, gradient: Float): SceneFingerprint =
        createTestFingerprint(base, gradient)

    private fun validAiStrategyJson(
        shutterPref: String = "FAST_FREEZE",
        isoPref: String = "TARGET_ISO",
        preferredIso: Int? = 400,
        wbStrategy: String = "WARM_TONE",
        rationale: String = "Freeze subject motion and warm tones."
    ): String = """
        {
          "sceneSummary": "Indoor portrait with slight motion",
          "primarySubject": "person",
          "exposureStrategy": "FREEZE_MOTION",
          "shutterPreference": "$shutterPref",
          "preferredShutterNs": null,
          "isoPreference": "$isoPref",
          "preferredIso": ${preferredIso ?: "null"},
          "evBiasSteps": 0,
          "focusStrategy": "SUBJECT_BOX",
          "subjectBox": {"left": 0.25, "top": 0.20, "right": 0.75, "bottom": 0.80},
          "whiteBalanceStrategy": "$wbStrategy",
          "whiteBalancePreset": null,
          "approximateKelvin": null,
          "rationale": "$rationale"
        }
    """.trimIndent()

    @Test
    fun i13_zeroNetworkUploadWithoutExplicitAiAnalyzeButtonClick() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saveCount = AtomicInteger(0)
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
                saveCount.incrementAndGet()
                return Result.success(PhotoSaveResult("content://fake/13", displayName, jpegBytes.size))
            }
        }
        val providerCalls = AtomicInteger(0)
        val fakeProvider = object : MultimodalPhotographyProvider {
            override val providerId = "fake-spy"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal): Result<CloudAnalysisRawResult> {
                providerCalls.incrementAndGet()
                return Result.success(CloudAnalysisRawResult(validAiStrategyJson(), 200, 10L, 40L))
            }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 15L, "OK")
        }
        val cfgStore = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://api.example.com/v1", "vision-v1", 20, true),
            initialApiKey = "sk-test-never-auto-called"
        )
        val controller = Camera2Controller(
            fakeCharacteristicsProvider(), backend, saver,
            aiModelConfigRepository = cfgStore,
            multimodalProvider = fakeProvider
        ).apply { setRequiresSurfaceTextureForTests(false) }

        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // Perform normal camera interactions (PRO mode, sliders, lens switch, still capture) WITHOUT clicking AI Analyze
            controller.setShootingMode(ShootingMode.PRO)
            controller.setIso(400)
            controller.selectLensTarget("phys_phys_tele_4")
            controller.capturePhoto(0)
            composeRule.waitUntil(5_000L) { saveCount.get() == 1 && !controller.uiState.value.isCapturing }
            Thread.sleep(300L)

            assertEquals("Cloud provider MUST NEVER be called without explicit AI Analyze click", 0, providerCalls.get())
            assertEquals("Analysis frame MUST NEVER be captured without explicit AI Analyze click", 0, backend.analysisCaptureCount.get())
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i14_userTriggeredAiAnalyzeAutoAppliesStrategySupportsUndoAndRestoreAutoWithoutGalleryWrite() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val gallerySaveCount = AtomicInteger(0)
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
                gallerySaveCount.incrementAndGet()
                return Result.success(PhotoSaveResult("content://fake/14", displayName, jpegBytes.size))
            }
        }
        val receivedContext = AtomicReference<String>("")
        val fakeProvider = object : MultimodalPhotographyProvider {
            override val providerId = "fake-vision"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal): Result<CloudAnalysisRawResult> {
                receivedContext.set(request.userContextText)
                return Result.success(CloudAnalysisRawResult(validAiStrategyJson(), 200, 14L, 55L))
            }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 12L, "OK")
        }
        val cfgStore = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://api.example.com/v1", "vision-v1", 20, true),
            initialApiKey = "sk-test-phase03-key"
        )
        val controller = Camera2Controller(
            fakeCharacteristicsProvider(), backend, saver,
            aiModelConfigRepository = cfgStore,
            multimodalProvider = fakeProvider
        ).apply { setRequiresSurfaceTextureForTests(false) }

        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()

            composeRule.setContent {
                val st by controller.uiState.collectAsState()
                CameraScreen(
                    uiState = st,
                    displayRotation = 0,
                    onRequestPermission = {},
                    onOpenAppSettings = {},
                    onSurfaceAvailable = {},
                    onSurfaceDestroyed = {},
                    onSelectCamera = controller::selectCamera,
                    onSelectLensTarget = controller::selectLensTarget,
                    onFlipCamera = controller::flipFrontBack,
                    onCapture = { controller.capturePhoto(0) },
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenAiSettings = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = controller::clearStatusBanner,
                    onAiIntentChange = controller::updateAiUserIntent,
                    onStartAiAnalysis = controller::startAiSceneAnalysis,
                    onCancelAiAnalysis = controller::cancelAiSceneAnalysis,
                    onUndoAi = controller::undoLastAiAdjustment,
                    onConfirmApplyStaleAi = controller::confirmApplyStaleAiStrategy,
                    onDismissAiStatus = controller::dismissAiResult,
                    onSetShootingMode = controller::setShootingMode,
                    onResetAllAuto = controller::resetAllParametersToAuto
                )
            }

            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }
            assertEquals(ShootingMode.AUTO, controller.uiState.value.controlState.shootingMode)

            // Enter optional shooting intent and invoke AI Analyze cleanly (immune to async Gboard IME resize)
            composeRule.onNodeWithTag("input_ai_intent").performTextInput("Freeze walking subject")
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.aiAnalysis.userIntent == "Freeze walking subject"
            }
            backend.deferTelemetry = true
            composeRule.onNodeWithTag("btn_ai_analyze").performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.SUBMITTED }
            composeRule.onNodeWithText(context.getString(R.string.ai_checking)).assertIsDisplayed()
            backend.deliverTelemetry(offset = -1)
            assertEquals(AiAnalysisStatus.SUBMITTED, controller.uiState.value.aiAnalysis.status)
            backend.deliverTelemetry(focused = false)
            assertEquals(AiAnalysisStatus.SUBMITTED, controller.uiState.value.aiAnalysis.status)
            backend.deliverTelemetry()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.APPLIED
            }
            assertTrue("Intent must be forwarded to cloud prompt", receivedContext.get().contains("Freeze walking subject"))
            assertEquals("AI analysis frame MUST NOT be saved to gallery", 0, gallerySaveCount.get())
            assertEquals(ShootingMode.PRO, controller.uiState.value.controlState.shootingMode)
            val request = controller.uiState.value.resolvedParams!!
            assertTrue(request.sensorExposureTimeNs!! < 10_000_000L)
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.exposure.isoMode)
            assertEquals(1e9, request.sensorExposureTimeNs!!.toDouble() * request.sensorSensitivityIso!!, 1e7)
            assertNotNull("AI subject box should be mapped to focus state", controller.uiState.value.controlState.focus.subjectBox)
            assertNotNull("AI timings must be recorded", controller.uiState.value.aiAnalysis.timings)
            composeRule.waitForIdle()
            fun compactView() {
                for (tag in listOf("text_ai_rationale", "panel_pro_controls", "panel_ai_photography",
                    "ai_subject_box_overlay", "text_live_telemetry")) {
                    composeRule.onNodeWithTag(tag).assertDoesNotExist()
                }
                val preview = composeRule.onNodeWithTag("camera_preview_surface").fetchSemanticsNode().boundsInRoot
                val toolbar = composeRule.onNodeWithTag("ai_result_toolbar").fetchSemanticsNode().boundsInRoot
                val dock = composeRule.onNodeWithTag("camera_dock").fetchSemanticsNode().boundsInRoot
                assertTrue("Preview must sit between toolbar and shutter: $preview $toolbar $dock",
                    preview.height > 0 && preview.top >= toolbar.bottom && preview.bottom <= dock.top)
                composeRule.onNodeWithTag("btn_shutter").assertIsDisplayed()
            }
            compactView()
            composeRule.onNodeWithTag("btn_ai_details").performClick()
            composeRule.onNodeWithTag("text_ai_rationale").assertIsDisplayed()
            composeRule.onNodeWithTag("btn_ai_controls").performClick()
            composeRule.onNodeWithTag("text_ai_rationale").assertDoesNotExist()
            composeRule.onNodeWithTag("panel_pro_controls").assertIsDisplayed()
            composeRule.onNodeWithTag("btn_ai_controls").performClick()
            compactView()
            assertEquals(request, controller.uiState.value.resolvedParams)
            composeRule.onNodeWithTag("text_ai_timings").assertDoesNotExist()

            composeRule.onNodeWithText(context.getString(R.string.ai_ready)).assertIsDisplayed()
            assertEquals(1, controller.uiState.value.recentAiTimings.size)
            // One-tap Undo AI restores exact pre-AI AUTO state!
            composeRule.onNodeWithTag("btn_ai_undo").performClick()
            composeRule.waitUntil(5_000L) { controller.uiState.value.controlState.shootingMode == ShootingMode.AUTO }
            assertEquals(ShootingMode.AUTO, controller.uiState.value.controlState.shootingMode)
            assertFalse(controller.uiState.value.aiAnalysis.canUndoAi)

            // Re-run after undo using the same action, independent of IME resize.
            composeRule.onNodeWithTag("btn_ai_analyze").performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitUntil(5_000L) { !controller.uiState.value.aiAnalysis.isInFlight }
            assertEquals(AiAnalysisStatus.APPLIED, controller.uiState.value.aiAnalysis.status)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("btn_ai_restore_auto").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.controlState.exposure.shutterMode == ParamControlMode.AUTO
            }
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.exposure.shutterMode)
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.exposure.isoMode)
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.whiteBalance.mode)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i15_userLockedAndMidFlightEditedParamsProtectedAndNormalCaptureUnblockedDuringAiAnalysis() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val gallerySaveCount = AtomicInteger(0)
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
                gallerySaveCount.incrementAndGet()
                return Result.success(PhotoSaveResult("content://fake/15", displayName, jpegBytes.size))
            }
        }
        val aiStarted = CountDownLatch(1)
        val allowAiFinish = CountDownLatch(1)
        val fakeProvider = object : MultimodalPhotographyProvider {
            override val providerId = "fake-slow"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal): Result<CloudAnalysisRawResult> {
                aiStarted.countDown()
                allowAiFinish.await(5, TimeUnit.SECONDS)
                return Result.success(
                    CloudAnalysisRawResult(
                        validAiStrategyJson(shutterPref = "LONG_EXPOSURE", isoPref = "TARGET_ISO", preferredIso = 640, wbStrategy = "COOL_TONE"),
                        200, 15L, 120L
                    )
                )
            }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 10L, "OK")
        }
        val cfgStore = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://api.example.com/v1", "vision-v1", 20, true),
            initialApiKey = "sk-test-concurrency-key"
        )
        val controller = Camera2Controller(
            fakeCharacteristicsProvider(), backend, saver,
            aiModelConfigRepository = cfgStore,
            multimodalProvider = fakeProvider
        ).apply { setRequiresSurfaceTextureForTests(false) }

        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // User LOCKS Shutter at 1/250s (4,000,000ns)
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(4_000_000L)
            controller.toggleShutterLock()

            // Start slow cloud AI analysis
            controller.startAiSceneAnalysis()
            assertTrue("Cloud AI should start promptly", aiStarted.await(3, TimeUnit.SECONDS))
            assertTrue(controller.uiState.value.aiAnalysis.isInFlight)

            // Hold a real still callback across the cloud response.
            backend.holdCaptureCallback = true
            controller.capturePhoto(0)
            assertTrue(controller.uiState.value.isCapturing)

            // 2. User manually adjusts White Balance to 3800K WHILE AI is in flight!
            controller.setWhiteBalanceApproximateKelvin(3800)

            // Now let cloud AI finish -> locked Shutter (4ms) AND mid-flight edited WB (3800K) MUST be preserved, while ISO remains adaptive.
            allowAiFinish.countDown()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.APPLYING }
            assertFalse(controller.uiState.value.aiAnalysis.canUndoAi)
            backend.releaseHeldCapture()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.PARTIAL }
            assertEquals(1, gallerySaveCount.get())
            assertEquals(AiAnalysisStatus.UPLOADING_AND_ANALYZING, controller.uiState.value.lastPhotoAiStatus)

            val st = controller.uiState.value
            assertEquals("User LOCKED shutter must stay 4ms", 4_000_000L, st.controlState.exposure.targetShutterNs)
            assertEquals(ParamControlMode.LOCKED, st.controlState.exposure.shutterMode)
            assertEquals("User mid-flight edited WB must stay 3800K", 3800, st.controlState.whiteBalance.targetApproximateKelvin)
            assertEquals(ParamControlMode.AUTO, st.controlState.exposure.isoMode)
            assertTrue("shutter" in st.aiAnalysis.lastApplicationResult!!.lockedOverridesSkipped)
            assertTrue("whiteBalance" in st.aiAnalysis.userEditedAfterStartSkipped)
            controller.setIso(320)
            controller.undoLastAiAdjustment()
            assertEquals(320, controller.uiState.value.controlState.exposure.targetIso)
        } finally {
            allowAiFinish.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun i16_staleSceneDetectionBlocksAutoApplyAndAllowsManualConfirm() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        // Captured frame is dark/left-bright, but live scene right before apply is bright/inverted -> STALE_SCENE_CHANGED!
        backend.capturedAnalysisFingerprint = defaultTestFingerprint(base = 0.20f, gradient = 0.40f)
        backend.liveSceneFingerprint = defaultTestFingerprint(base = 0.80f, gradient = -0.50f)

        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/16", displayName, jpegBytes.size))
        }
        val requests = AtomicInteger()
        val fakeProvider = object : MultimodalPhotographyProvider {
            override val providerId = "fake-stale"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal) =
                Result.success(CloudAnalysisRawResult(validAiStrategyJson(preferredIso = 800), 200, 12L, 35L)).also { requests.incrementAndGet() }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 10L, "OK")
        }
        val cfgStore = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://api.example.com/v1", "vision-v1", 20, true),
            initialApiKey = "sk-test-stale-key"
        )
        val controller = Camera2Controller(
            fakeCharacteristicsProvider(), backend, saver,
            aiModelConfigRepository = cfgStore,
            multimodalProvider = fakeProvider
        ).apply { setRequiresSurfaceTextureForTests(false) }

        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            controller.startAiSceneAnalysis()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.STALE_AWAITING_CONFIRM
            }
            // Scene changed -> MUST NOT auto-apply! Camera remains in AUTO mode
            assertEquals(SceneValidityStatus.STALE_SCENE_CHANGED, controller.uiState.value.aiAnalysis.sceneValidity?.status)
            assertEquals(ShootingMode.AUTO, controller.uiState.value.controlState.shootingMode)

            // Lowering the phone and returning to the scene uses the same cloud result.
            val away = backend.liveSceneFingerprint
            backend.liveSceneFingerprint = backend.capturedAnalysisFingerprint
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.APPLIED }
            assertEquals(1, requests.get())
            controller.setIso(250)
            assertTrue(controller.uiState.value.aiAnalysis.manuallyEdited)
            assertEquals(AiAnalysisStatus.PARTIAL, controller.uiState.value.aiAnalysis.status)
            controller.undoLastAiAdjustment()
            backend.liveSceneFingerprint = away
            controller.startAiSceneAnalysis()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.waitingForFraming }
            // Explicit user confirmation applies the strategy safely
            controller.confirmApplyStaleAiStrategy()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.APPLIED }
            assertEquals(ShootingMode.PRO, controller.uiState.value.controlState.shootingMode)
            assertEquals(ParamControlMode.AUTO, controller.uiState.value.controlState.exposure.isoMode)
            assertTrue(controller.uiState.value.resolvedParams!!.sensorExposureTimeNs!! < 10_000_000L)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun i17_cancelAndBackgroundStopAbortInFlightAiAndRejectLateResponses() {
        val backend = FakeCameraBackend(sampleJpegBytes())
        val saver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String) =
                Result.success(PhotoSaveResult("content://fake/17", displayName, jpegBytes.size))
        }
        val entered = AtomicReference(CountDownLatch(1))
        val release = AtomicReference(CountDownLatch(1))
        val observedCancelled = AtomicBoolean(false)
        val fakeProvider = object : MultimodalPhotographyProvider {
            override val providerId = "fake-cancel"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal): Result<CloudAnalysisRawResult> {
                cancelSignal.registerHook {
                    observedCancelled.set(true)
                    release.get().countDown()
                }
                entered.get().countDown()
                release.get().await(5, TimeUnit.SECONDS)
                // Even if provider erroneously returns success after cancel, controller MUST ignore it!
                return Result.success(CloudAnalysisRawResult(validAiStrategyJson(preferredIso = 1600), 200, 10L, 90L))
            }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 10L, "OK")
        }
        val cfgStore = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://api.example.com/v1", "vision-v1", 20, true),
            initialApiKey = "sk-test-cancel-key"
        )
        val db = "cancel-test-" + System.nanoTime()
        val store = CameraTasks(context, db)
        val controller = Camera2Controller(
            fakeCharacteristicsProvider(), backend, saver, tasks = store,
            aiModelConfigRepository = cfgStore,
            multimodalProvider = fakeProvider
        ).apply { setRequiresSurfaceTextureForTests(false) }

        try {
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) { controller.uiState.value.previewState == CameraPreviewState.PREVIEWING }

            // 1. Explicit user Cancel
            controller.startAiSceneAnalysis()
            assertTrue(entered.get().await(3, TimeUnit.SECONDS))
            controller.cancelAiSceneAnalysis()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.CANCELLED }
            assertTrue("CancelSignal must fire immediately", observedCancelled.get())
            Thread.sleep(200L)
            assertEquals("Cancelled AI must NEVER mutate shootingMode", ShootingMode.AUTO, controller.uiState.value.controlState.shootingMode)

            // AAP cancellation must abort only the analysis attached to this task.
            val caller = CallerContext("fixture", setOf("camera.write"))
            fun write(name: String, k: String, v: String) = runBlocking {
                val args = buildJsonObject { put(k, v) }
                store.write(ToolExecutionContext(caller, name, args, name, CanonicalJson.sha256Hex(args)))
            }
            write("camera.prepare", "intent", "night lights")
            controller.takeNextTask()
            composeRule.waitUntil(5000) { controller.uiState.value.taskId != null }
            assertEquals("night lights", controller.uiState.value.aiAnalysis.userIntent)
            val task = controller.uiState.value.taskId!!
            entered.set(CountDownLatch(1))
            release.set(CountDownLatch(1))
            observedCancelled.set(false)
            controller.startAiSceneAnalysis()
            assertTrue(entered.get().await(3, TimeUnit.SECONDS))
            write("camera.cancel_task", "taskId", task)
            assertTrue(observedCancelled.get())
            assertEquals(null, controller.uiState.value.taskId)
            assertEquals("", controller.uiState.value.aiAnalysis.userIntent)

            // 2. Background ON_STOP cancels in-flight AI and blocks late auto-apply
            entered.set(CountDownLatch(1))
            release.set(CountDownLatch(1))
            observedCancelled.set(false)
            controller.startAiSceneAnalysis()
            assertTrue(entered.get().await(3, TimeUnit.SECONDS))
            controller.onForegroundStopped()
            composeRule.waitUntil(5_000L) { controller.uiState.value.aiAnalysis.status == AiAnalysisStatus.CANCELLED }
            assertTrue("ON_STOP must fire CancelSignal", observedCancelled.get())
            Thread.sleep(200L)
            assertEquals(ShootingMode.AUTO, controller.uiState.value.controlState.shootingMode)
        } finally {
            release.get().countDown()
            controller.shutdown()
            store.close()
            context.deleteDatabase(db)
        }
    }

    @Test
    fun i18_cloudModelSettingsUiAndRealAndroidKeystoreEncryptionRoundTrip() {
        val secretStore = AndroidKeystoreCameraSecretStore(context)
        val configStore = AiCameraModelConfigStore(context, secretStore)
        val testSecret = "PAOS_CAMERA_TEST_KEY_AESGCM_03"
        try {
            // 1. Real AndroidKeyStore AES-256-GCM encryption + Base URL binding
            configStore.clearApiKey()
            val saved = configStore.saveConfig("https://api.example.com/v1/", "gpt-4o-mini", 30, testSecret)
            assertTrue("Keystore save failed: ${saved.exceptionOrNull()}", saved.isSuccess)
            assertTrue(configStore.currentConfig().isConfigured)

            val creds = configStore.readCredentialsForRequest()
            assertNotNull(creds)
            assertEquals(testSecret, creds!!.apiKey)

            // Raw SharedPreferences MUST NOT contain plaintext API key!
            val rawSecretPrefs = context.getSharedPreferences("paos_camera_cloud_secrets_v1", Context.MODE_PRIVATE)
            val allStoredValues = rawSecretPrefs.all.values.joinToString(" ")
            assertFalse("Plaintext API key must NEVER exist in SharedPreferences", allStoredValues.contains(testSecret))

            // Switching Base URL without supplying a new key MUST clear/invalidate the old bound key!
            configStore.saveConfig("https://other.example.com/v1", "other-model", 25, null).getOrThrow()
            assertFalse(configStore.currentConfig().hasApiKey)
            assertNull(configStore.readCredentialsForRequest())

            // 2. Exercise AiModelSettingsScreen UI (Save + Test Connection + Clear Key)
            var testInvoked = false
            composeRule.setContent {
                val cfg by configStore.configFlow.collectAsState()
                AiModelSettingsScreen(
                    config = cfg,
                    onBack = {},
                    onSaveConfig = configStore::saveConfig,
                    onClearApiKey = configStore::clearApiKey,
                    onTestConnection = { _, model, _, _, cb ->
                        testInvoked = true
                        cb(ConnectionTestResult(true, 200, 42L, "Connected to $model"))
                        CancelSignal()
                    }
                )
            }

            composeRule.onNodeWithTag("screen_ai_model_settings").assertIsDisplayed()
            composeRule.onNodeWithTag("input_ai_api_key").performScrollTo().performTextInput(testSecret)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("btn_ai_save_config").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitUntil(5_000L) { configStore.currentConfig().hasApiKey }
            assertTrue(configStore.currentConfig().hasApiKey)
            composeRule.onNodeWithTag("text_ai_save_feedback").performScrollTo().assertIsDisplayed()

            composeRule.onNodeWithTag("btn_ai_test_connection").performScrollTo().performClick()
            composeRule.waitForIdle()
            assertTrue(testInvoked)
            composeRule.onNodeWithTag("text_ai_connection_result").performScrollTo().assertIsDisplayed()

            composeRule.onNodeWithTag("btn_ai_clear_key").performScrollTo().performClick()
            composeRule.waitUntil(5_000L) { !configStore.currentConfig().hasApiKey }
            assertFalse(configStore.currentConfig().hasApiKey)
        } finally {
            configStore.clearApiKey()
        }
    }

    @Test
    fun i19_inFlightTransitionsKeepThePreviewAndDropObsoleteActionsImmediately() {
        val state = mutableStateOf(CameraUiState(
            hasCameraPermission = true, previewState = CameraPreviewState.PREVIEWING
        ))
        val captures = AtomicInteger()
        composeRule.setContent {
            CameraScreen(
                uiState = state.value,
                displayRotation = 0,
                onRequestPermission = {},
                onOpenAppSettings = {},
                onSurfaceAvailable = {},
                onSurfaceDestroyed = {},
                onSelectCamera = {},
                onSelectLensTarget = {},
                onFlipCamera = {},
                onCapture = {
                    captures.incrementAndGet()
                    state.value = state.value.copy(isCapturing = true)
                },
                onRetry = {},
                onOpenDiagnostics = {},
                onOpenLanguagePicker = {},
                onClearBanner = {}
            )
        }

        val preview = composeRule.onNodeWithTag("camera_preview_surface")
        val previewId = preview.fetchSemanticsNode().id
        val shutter = composeRule.onNodeWithTag("btn_shutter")
        val clock = composeRule.mainClock
        fun nextFrame() {
            clock.advanceTimeByFrame()
            assertEquals(previewId, preview.fetchSemanticsNode().id)
        }

        // Assert during the transitions so retaining the outgoing interactive tree fails the test.
        clock.autoAdvance = false
        try {
            shutter.performTouchInput { down(center) }
            clock.advanceTimeBy(48L)
            shutter.performTouchInput { up() }
            nextFrame()
            assertEquals(1, captures.get())
            shutter.assertIsNotEnabled()

            composeRule.runOnIdle {
                val current = state.value
                state.value = current.copy(
                    isCapturing = false,
                    controlState = current.controlState.copy(shootingMode = ShootingMode.PRO),
                    aiAnalysis = current.aiAnalysis.copy(status = AiAnalysisStatus.UPLOADING_AND_ANALYZING)
                )
            }
            nextFrame()
            shutter.assertIsEnabled()
            composeRule.onNodeWithTag("panel_pro_controls").assertExists()
            composeRule.onNodeWithTag("btn_ai_cancel").assertExists()
            composeRule.onNodeWithTag("btn_ai_analyze").assertDoesNotExist()

            composeRule.runOnIdle {
                val current = state.value
                state.value = current.copy(aiAnalysis = current.aiAnalysis.copy(status = AiAnalysisStatus.APPLIED))
            }
            nextFrame()
            composeRule.onNodeWithTag("ai_result_toolbar").assertExists()
            composeRule.onNodeWithTag("panel_pro_controls").assertDoesNotExist()
            composeRule.onNodeWithTag("btn_ai_cancel").assertDoesNotExist()
            shutter.assertIsEnabled()
        } finally {
            clock.autoAdvance = true
        }
    }
}
