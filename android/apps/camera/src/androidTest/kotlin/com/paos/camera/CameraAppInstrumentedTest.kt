package com.paos.camera

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraPreviewState
import com.paos.camera.capture.CameraSessionBackend
import com.paos.camera.capture.CameraSessionCallbacks
import com.paos.camera.capture.MediaStoreDelegate
import com.paos.camera.capture.MediaStorePhotoSaver
import com.paos.camera.capture.PhotoSaveResult
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.StillCaptureOutput
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.DeviceBuildInfo
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCharacteristicsProvider
import com.paos.camera.scanner.CameraReportExporter
import com.paos.camera.scanner.RawCameraCharacteristics
import com.paos.camera.ui.CameraDiagnosticsScreen
import com.paos.camera.ui.CameraScreen
import com.paos.camera.ui.MainActivity
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic Android Instrumented Tests for PAOS AI Camera 0.1.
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

    private fun fakeCharacteristicsProvider(empty: Boolean = false): CameraCharacteristicsProvider =
        object : CameraCharacteristicsProvider {
            override fun deviceBuildInfo(): DeviceBuildInfo = DeviceBuildInfo(
                manufacturer = "FakeOEM",
                brand = "FakeBrand",
                model = "FakeCameraDevice",
                device = "fakedev",
                product = "fakeprod",
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                buildDisplay = "FAKE.BUILD.1",
                buildIncremental = "1001"
            )

            override fun listAccessibleCameraIds(): List<String> =
                if (empty) emptyList() else listOf("fake_rear_0", "fake_tele_2", "fake_front_1")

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
                    physicalCameraIds = listOf("phys_20", "phys_21"),
                    exposureTimeRangeNs = LongRangeInfo(20_000L, 10_000_000_000L),
                    isoSensitivityRange = IntRangeInfo(50, 6400),
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_OFF, Camera2Constants.CONTROL_AE_MODE_ON),
                    afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_OFF, Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
                    minimumFocusDistanceDiopters = 10f,
                    awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_OFF, Camera2Constants.CONTROL_AWB_MODE_AUTO),
                    focalLengthsMm = listOf(6.7f),
                    apertures = listOf(1.44f),
                    jpegSizes = listOf(SizeInfo(4096, 3072), SizeInfo(1920, 1440)),
                    yuv420888Sizes = listOf(SizeInfo(1920, 1440)),
                    highResolutionJpegSizes = listOf(SizeInfo(8192, 6144)),
                    previewSizes = listOf(SizeInfo(1920, 1440), SizeInfo(1280, 960)),
                    availableRequestKeyNames = setOf(
                        Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
                        Camera2Constants.KEY_SENSOR_SENSITIVITY,
                        Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
                        Camera2Constants.KEY_COLOR_CORRECTION_MODE,
                        Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
                        Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM
                    ),
                    availableResultKeyNames = setOf(Camera2Constants.KEY_LENS_FOCUS_DISTANCE)
                )
                "fake_tele_2" -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_BACK,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_FULL,
                    sensorOrientation = 90,
                    capabilities = setOf(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE),
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_ON),
                    afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
                    awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_AUTO),
                    focalLengthsMm = listOf(18.0f),
                    apertures = listOf(2.5f),
                    jpegSizes = listOf(SizeInfo(4000, 3000)),
                    previewSizes = listOf(SizeInfo(1440, 1080))
                )
                "fake_front_1" -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_FRONT,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_LIMITED,
                    sensorOrientation = 270,
                    capabilities = setOf(Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE),
                    aeAvailableModes = listOf(Camera2Constants.CONTROL_AE_MODE_ON),
                    afAvailableModes = listOf(Camera2Constants.CONTROL_AF_MODE_OFF),
                    minimumFocusDistanceDiopters = 0f,
                    awbAvailableModes = listOf(Camera2Constants.CONTROL_AWB_MODE_AUTO),
                    focalLengthsMm = listOf(3.4f),
                    apertures = listOf(2.0f),
                    jpegSizes = listOf(SizeInfo(3264, 2448)),
                    previewSizes = listOf(SizeInfo(1280, 960))
                )
                else -> RawCameraCharacteristics(
                    cameraId = cameraId,
                    lensFacingCode = Camera2Constants.LENS_FACING_BACK,
                    hardwareLevelCode = Camera2Constants.HARDWARE_LEVEL_FULL,
                    focalLengthsMm = listOf(if (cameraId == "phys_20") 2.1f else 18.0f),
                    apertures = listOf(2.2f),
                    jpegSizes = listOf(SizeInfo(4000, 3000))
                )
            }
        }

    private class FakeCameraBackend(
        private val jpegBytes: ByteArray,
        var failOpenError: String? = null
    ) : CameraSessionBackend {
        val openedCameraIds = CopyOnWriteArrayList<String>()
        val closeCount = AtomicInteger(0)
        val captureCount = AtomicInteger(0)
        var lastOrientation: Int = -1
        private var lastCallbacks: CameraSessionCallbacks? = null
        private var currentCamId: String? = null

        override fun openSession(
            cameraId: String,
            rawCharacteristics: RawCameraCharacteristics,
            previewSize: SizeInfo,
            jpegSize: SizeInfo,
            surfaceTexture: SurfaceTexture?,
            callbacks: CameraSessionCallbacks
        ) {
            openedCameraIds.add(cameraId)
            currentCamId = cameraId
            lastCallbacks = callbacks
            val err = failOpenError
            if (err != null) {
                callbacks.onCameraError(cameraId, err)
            } else {
                callbacks.onPreviewStarted(cameraId, previewSize, jpegSize)
                callbacks.onPreviewTelemetry(
                    CaptureResultSnapshot(
                        sensorExposureTimeNs = 10_000_000L,
                        sensorSensitivityIso = 100,
                        lensFocusDistanceDiopters = 1.5f,
                        aeState = "CONVERGED",
                        afState = "PASSIVE_FOCUSED",
                        awbState = "CONVERGED",
                        colorCorrectionGainsRgbg = listOf(1.8f, 1.0f, 1.0f, 1.5f),
                        timestampIso = "2026-12-14T15:00:00Z"
                    )
                )
            }
        }

        override fun captureStill(jpegOrientation: Int, onComplete: (Result<StillCaptureOutput>) -> Unit) {
            captureCount.incrementAndGet()
            lastOrientation = jpegOrientation
            onComplete(
                Result.success(
                    StillCaptureOutput(
                        jpegBytes = jpegBytes,
                        width = 64,
                        height = 48,
                        jpegOrientation = jpegOrientation,
                        captureMetadata = CaptureResultSnapshot(
                            sensorExposureTimeNs = 8_000_000L,
                            sensorSensitivityIso = 125,
                            lensFocusDistanceDiopters = 2.0f,
                            aeState = "CONVERGED",
                            afState = "FOCUSED_LOCKED",
                            awbState = "CONVERGED",
                            timestampIso = "2026-12-14T15:00:01Z"
                        )
                    )
                )
            )
        }

        fun simulateDisconnect() {
            val id = currentCamId ?: return
            lastCallbacks?.onCameraDisconnected(id)
        }

        override fun closeSession() {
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
                    onFlipCamera = controller::flipFrontBack,
                    onCapture = { controller.capturePhoto(0) },
                    onRetry = controller::retryOpen,
                    onOpenDiagnostics = {},
                    onOpenLanguagePicker = {},
                    onClearBanner = controller::clearStatusBanner
                )
            }

            composeRule.onNodeWithTag("card_camera_permission").assertIsDisplayed()
            assertTrue("Backend must NOT open camera while permission denied", backend.openedCameraIds.isEmpty())

            // Re-grant permission via CTA button -> should scan & open default camera!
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
    fun i03_fakeCameraPreviewLensSwitchFlipCaptureAndLifecycleRelease() {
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

            // Switch to telephoto lens -> previous camera session MUST close first
            val closesBeforeSwitch = backend.closeCount.get()
            composeRule.onNodeWithTag("chip_camera_fake_tele_2").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.selectedCameraId == "fake_tele_2" &&
                    controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }
            assertTrue("Old camera session must be closed on lens switch", backend.closeCount.get() > closesBeforeSwitch)

            // Flip to front camera
            composeRule.onNodeWithTag("btn_flip_camera").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.selectedCameraId == "fake_front_1" &&
                    controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }

            // Capture JPEG photo via shutter button
            composeRule.onNodeWithTag("btn_shutter").performClick()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.lastCapturedPhoto != null
            }
            assertEquals(1, backend.captureCount.get())
            assertEquals(1, savedNames.size)
            assertEquals(270, backend.lastOrientation)
            assertEquals(125, controller.uiState.value.lastCapturedPhoto?.captureMetadata?.sensorSensitivityIso)

            // Lifecycle ON_STOP releases camera; ON_START restores preview
            val closesBeforeStop = backend.closeCount.get()
            controller.onForegroundStopped()
            assertEquals(CameraPreviewState.PAUSED, controller.uiState.value.previewState)
            assertTrue("Camera resources must be released on background", backend.closeCount.get() > closesBeforeStop)

            controller.onForegroundStarted()
            composeRule.waitUntil(5_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
            }

            // Camera disconnect error does NOT crash APP and shows explicit error card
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

            // Copy JSON writes valid JSON report to clipboard
            composeRule.onNodeWithTag("btn_copy_report_json").performClick()
            composeRule.waitForIdle()
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            assertTrue("Clipboard must contain JSON schemaVersion", clipText.contains("\"schemaVersion\": \"1.0\""))
            assertTrue("Clipboard must contain fake_rear_0", clipText.contains("\"cameraId\": \"fake_rear_0\""))

            // Share report file writes clean JSON file under cacheDir/reports/ with FileProvider URI
            val report = controller.uiState.value.deviceReport!!
            val file = CameraReportExporter.writeReportFile(context, report)
            assertTrue("Exported JSON file must exist", file.exists() && file.length() > 100L)
            assertTrue(file.readText().contains("\"FakeCameraDevice\""))
            val shareIntent = CameraReportExporter.createShareIntent(context, report, "Share")
            assertNotNull(shareIntent)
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

        // 1. Happy path on API 29+: IS_PENDING=1 -> write bytes -> IS_PENDING=0 -> zero deletes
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
        val okRes = okSaver.saveJpeg(jpeg, "PAOS_TEST_OK.jpg")
        assertTrue("Expected MediaStore save success: ${okRes.exceptionOrNull()}", okRes.isSuccess)
        assertEquals(1, insertedValues.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(MediaStorePhotoSaver.GALLERY_RELATIVE_PATH, insertedValues.single().getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertEquals(0, updatedValues.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertEquals(jpeg.size, writtenBytes.size())
        assertTrue("No delete should occur on successful save", deletedUris.isEmpty())

        // 2. Write failure path: MUST delete incomplete pending MediaStore record!
        val failingDeletes = mutableListOf<Uri>()
        val failDelegate = object : MediaStoreDelegate {
            override fun insert(values: ContentValues): Uri = fakeUri
            override fun openOutputStream(uri: Uri): OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    throw IOException("Simulated disk full")
                }
            }
            override fun update(uri: Uri, values: ContentValues): Int = 1
            override fun delete(uri: Uri): Int {
                failingDeletes.add(uri)
                return 1
            }
        }
        val failSaver = MediaStorePhotoSaver(failDelegate, sdkInt = Build.VERSION_CODES.Q)
        val failRes = failSaver.saveJpeg(jpeg, "PAOS_TEST_FAIL.jpg")
        assertTrue("Expected failure when OutputStream throws", failRes.isFailure)
        assertEquals("Incomplete pending URI MUST be deleted on write failure!", listOf(fakeUri), failingDeletes)

        // 3. Real Android MediaStore round-trip on emulator (insert -> write -> publish -> verify -> clean up)
        val realSaver = MediaStorePhotoSaver(context)
        val realRes = realSaver.saveJpeg(jpeg, "PAOS_E2E_VERIFY_${System.currentTimeMillis()}.jpg")
        assertTrue("Real MediaStore save on emulator failed: ${realRes.exceptionOrNull()}", realRes.isSuccess)
        val realUri = Uri.parse(realRes.getOrThrow().uriString)
        try {
            val readBack = context.contentResolver.openInputStream(realUri)?.use { it.readBytes() }
            assertNotNull("Saved MediaStore photo must be readable", readBack)
            assertEquals(jpeg.size, readBack!!.size)
        } finally {
            // Remove synthetic test photo so emulator gallery stays clean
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
                scenario.onActivity { activity ->
                    AppLocaleManager.applyOption(AppLanguageOption.SIMPLIFIED_CHINESE)
                }
                Thread.sleep(500)
                scenario.onActivity { activity ->
                    assertEquals("PAOS AI 相机", activity.getString(R.string.app_name))
                    assertEquals("相机能力诊断", activity.getString(R.string.camera_diagnostics_title))
                    AppLocaleManager.applyOption(AppLanguageOption.ENGLISH)
                }
                Thread.sleep(500)
                scenario.onActivity { activity ->
                    assertEquals("PAOS AI Camera", activity.getString(R.string.app_name))
                    assertEquals("Camera Diagnostics", activity.getString(R.string.camera_diagnostics_title))
                    AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
                }
            }
        } finally {
            app.resetTestController()
            app.autoRequestCameraPermissionOnLaunch = true
        }
    }
}
