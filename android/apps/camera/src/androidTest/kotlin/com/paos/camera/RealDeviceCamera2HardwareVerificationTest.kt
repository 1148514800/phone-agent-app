package com.paos.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraPreviewState
import com.paos.camera.capture.PhotoSaveResult
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.RealCamera2Backend
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.scanner.AndroidCameraCharacteristicsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Strictly non-destructive real-hardware Camera2 verification suite for Phase 0.2 (e.g. Xiaomi 15 Pro).
 *
 * Guarantees:
 * - Automatically skipped on emulators (`Assume.assumeTrue(!isEmulator())`) so CI/emulator runs stay deterministic.
 * - Uses an in-memory [PhotoSaver] — writes ZERO files to MediaStore / user gallery and mutates ZERO app data.
 * - Uses an offscreen 1x1 EGL14 pbuffer + SurfaceTexture so preview buffers drain cleanly at full speed.
 * - Logs exact `requested -> submitted -> actual TotalCaptureResult` facts under tag `PAOS_HW_VERIFY`.
 */
@RunWith(AndroidJUnit4::class)
class RealDeviceCamera2HardwareVerificationTest {

    companion object {
        private const val TAG = "PAOS_HW_VERIFY"
    }

    private fun isEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hw = Build.HARDWARE.lowercase()
        return fp.contains("generic") ||
            fp.contains("emulator") ||
            model.contains("emulator") ||
            model.contains("sdk_gphone") ||
            product.contains("sdk_gphone") ||
            product.contains("emulator") ||
            hw.contains("ranchu") ||
            hw.contains("goldfish")
    }

    private class OffscreenEglSurfaceTexture {
        private val glThread = HandlerThread("PaosVerifyGlThread").apply { start() }
        private val glHandler = Handler(glThread.looper)

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var texId: Int = 0
        lateinit var surfaceTexture: SurfaceTexture
            private set

        val framesDrained = AtomicInteger(0)

        fun start() {
            val ready = CountDownLatch(1)
            var failure: Throwable? = null
            glHandler.post {
                try {
                    eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                    val version = IntArray(2)
                    EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

                    val configAttribs = intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_NONE
                    )
                    val configs = arrayOfNulls<EGLConfig>(1)
                    val numConfigs = IntArray(1)
                    EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                    val eglConfig = configs[0] ?: error("No EGL config")

                    val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                    eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

                    val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
                    eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, surfAttribs, 0)
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

                    val textures = IntArray(1)
                    GLES20.glGenTextures(1, textures, 0)
                    texId = textures[0]
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)

                    surfaceTexture = SurfaceTexture(texId).apply {
                        setOnFrameAvailableListener({ st ->
                            runCatching {
                                st.updateTexImage()
                                framesDrained.incrementAndGet()
                            }
                        }, glHandler)
                    }
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    ready.countDown()
                }
            }
            assertTrue("EGL init timed out", ready.await(5, TimeUnit.SECONDS))
            failure?.let { throw it }
        }

        fun release() {
            val done = CountDownLatch(1)
            glHandler.post {
                runCatching {
                    if (::surfaceTexture.isInitialized) {
                        surfaceTexture.setOnFrameAvailableListener(null)
                        surfaceTexture.release()
                    }
                }
                runCatching {
                    if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                }
                runCatching {
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        EGL14.eglMakeCurrent(
                            eglDisplay,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT
                        )
                        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                        EGL14.eglTerminate(eglDisplay)
                    }
                }
                done.countDown()
            }
            done.await(3, TimeUnit.SECONDS)
            glThread.quitSafely()
        }
    }

    private fun waitUntil(timeoutMs: Long = 6000L, pollMs: Long = 80L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(pollMs)
        }
        return predicate()
    }

    private fun waitForFreshTelemetry(
        controller: Camera2Controller,
        settleMs: Long = 900L,
        predicate: (CaptureResultSnapshot) -> Boolean = { true }
    ): CaptureResultSnapshot? {
        Thread.sleep(settleMs)
        val baselineTs = controller.uiState.value.latestTelemetry?.sensorTimestampNs ?: -1L
        waitUntil(timeoutMs = 5000L, pollMs = 100L) {
            val t = controller.uiState.value.latestTelemetry ?: return@waitUntil false
            val tsOk = (t.sensorTimestampNs ?: Long.MAX_VALUE) > baselineTs
            tsOk && predicate(t)
        }
        return controller.uiState.value.latestTelemetry
    }

    @Test
    fun verifyRealHardwareProControlsAndLogicalMultiCamera() {
        Assume.assumeTrue("Skipping real hardware test on emulator", !isEmulator())
        val context: Context = ApplicationProvider.getApplicationContext()
        val hasCameraPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        Assume.assumeTrue("CAMERA permission must be granted on target device", hasCameraPerm)

        Log.i(TAG, "=== START REAL DEVICE VERIFICATION: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT} Build=${Build.DISPLAY} ===")

        // Probe 0: Log SENSOR_INFO_PHYSICAL_SIZE for logical + physical cameras to inspect crop factors
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in cm.cameraIdList) {
            val c = cm.getCameraCharacteristics(id)
            val physSize = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(",")
            val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.toString()
            } else null
            val physIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) c.physicalCameraIds.sorted() else emptyList()
            Log.i(TAG, "[PROBE0_RAW] cam=$id focal=$focal physSize=$physSize zoomRange=$zoom physIds=$physIds")
            for (pid in physIds) {
                runCatching {
                    val pc = cm.getCameraCharacteristics(pid)
                    val pSize = pc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val pFocal = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString(",")
                    val pIso = pc.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                    val pExp = pc.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                    val pMinFocus = pc.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                    val pCalib = pc.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
                    Log.i(TAG, "[PROBE0_PHYS] parent=$id phys=$pid focal=$pFocal physSize=$pSize iso=$pIso exp=$pExp minFocus=$pMinFocus focusCalib=$pCalib")
                }.onFailure { err ->
                    Log.w(TAG, "[PROBE0_PHYS] parent=$id phys=$pid error=${err.message}")
                }
            }
        }

        // In-memory PhotoSaver so ZERO files are written to user gallery!
        val capturedJpegs = mutableListOf<ByteArray>()
        val inMemorySaver = object : PhotoSaver {
            override fun saveJpeg(jpegBytes: ByteArray, displayName: String): Result<PhotoSaveResult> {
                capturedJpegs.add(jpegBytes)
                return Result.success(
                    PhotoSaveResult(
                        uriString = "memory://paos-verify-${capturedJpegs.size}.jpg",
                        displayName = displayName,
                        byteCount = jpegBytes.size
                    )
                )
            }
        }

        val provider = AndroidCameraCharacteristicsProvider(context)
        val backend = RealCamera2Backend(context)
        val controller = Camera2Controller(provider, backend, inMemorySaver)
        val eglSurface = OffscreenEglSurfaceTexture()

        try {
            eglSurface.start()
            controller.onPermissionChanged(granted = true)
            controller.onForegroundStarted()
            controller.onSurfaceAvailable(eglSurface.surfaceTexture)

            val previewReady = waitUntil(timeoutMs = 10_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING &&
                    controller.uiState.value.latestTelemetry != null
            }
            assertTrue(
                "Preview failed to start: state=${controller.uiState.value.previewState} err=${controller.uiState.value.errorMessage}",
                previewReady
            )

            // Probe 1: Rear AUTO baseline
            val report = controller.uiState.value.deviceReport
            assertNotNull("DeviceReport should not be null", report)
            val rearId = controller.uiState.value.selectedCameraId!!
            val autoTargets = controller.uiState.value.controlState.availableLensTargets
            Log.i(TAG, "[PROBE1_TARGETS] rearId=$rearId targets=${autoTargets.joinToString { "${it.targetId}(${it.role}, ${it.labelZoomText}, zoom=${it.zoomRatio}, expPhys=${it.expectedPhysicalCameraId})" }}")

            val autoSnap = waitForFreshTelemetry(controller, settleMs = 1200L)
            assertNotNull("AUTO telemetry must arrive", autoSnap)
            Log.i(
                TAG,
                "[PROBE1_AUTO] cam=$rearId framesDrained=${eglSurface.framesDrained.get()} " +
                    "shutterNs=${autoSnap!!.sensorExposureTimeNs} iso=${autoSnap.sensorSensitivityIso} " +
                    "aeMode=${autoSnap.aeMode} aeState=${autoSnap.aeState} afMode=${autoSnap.afMode} " +
                    "focusD=${autoSnap.lensFocusDistanceDiopters} awbMode=${autoSnap.awbMode} " +
                    "gains=${autoSnap.colorCorrectionGainsRgbg} zoom=${autoSnap.zoomRatio} " +
                    "activePhys=${autoSnap.activePhysicalCameraId}"
            )

            // Probe 2: Rear Full Manual Shutter & ISO (3 distinct points)
            controller.setShootingMode(ShootingMode.PRO)
            val manualPoints = listOf(
                4_000_000L to 200,     // 1/250s, ISO 200
                20_000_000L to 800,    // 1/50s, ISO 800
                500_000_000L to 100    // 0.5s, ISO 100
            )
            for ((reqShutter, reqIso) in manualPoints) {
                controller.setShutterNs(reqShutter)
                controller.setIso(reqIso)
                val snap = waitForFreshTelemetry(
                    controller,
                    settleMs = if (reqShutter >= 100_000_000L) 1800L else 900L
                ) { t ->
                    t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - reqShutter).toDouble() / reqShutter.toDouble() <= 0.15 &&
                        t.sensorSensitivityIso != null && abs(t.sensorSensitivityIso - reqIso).toDouble() / reqIso.toDouble() <= 0.15
                }
                val ver = controller.uiState.value.liveVerification
                val res = controller.uiState.value.resolvedParams
                Log.i(
                    TAG,
                    "[PROBE2_MANUAL] req=(${reqShutter}ns, ISO $reqIso) " +
                        "submitted=(${res?.sensorExposureTimeNs}ns, ISO ${res?.sensorSensitivityIso}, aeMode=${res?.aeMode}, linkage=${res?.exposureLinkageMode}) " +
                        "actual=(${snap?.sensorExposureTimeNs}ns, ISO ${snap?.sensorSensitivityIso}, aeMode=${snap?.aeMode}) " +
                        "status=(S:${ver?.shutter?.status}, I:${ver?.iso?.status})"
                )
            }

            // Probe 3: Shutter-Priority (1/500s locked, ISO Auto) & ISO-Priority (ISO 100 locked, Shutter Auto)
            // First allow the prior 500ms (2fps) long-exposure pipeline buffers to drain back to AUTO (~30fps)
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 1500L) { t ->
                t.aeMode != "OFF" && (t.sensorExposureTimeNs ?: Long.MAX_VALUE) < 200_000_000L
            }

            controller.setShutterNs(2_000_000L) // 1/500s
            controller.toggleShutterLock()
            controller.setIsoAuto()
            val spSnap = waitForFreshTelemetry(controller, settleMs = 1000L) { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 2_000_000L) <= 300_000L
            }
            val spRes = controller.uiState.value.resolvedParams
            val spVer = controller.uiState.value.liveVerification
            Log.i(
                TAG,
                "[PROBE3_SHUTTER_PRIO] linkage=${spRes?.exposureLinkageMode} reqS=2000000ns " +
                    "submitted=(S:${spRes?.sensorExposureTimeNs}ns, I:${spRes?.sensorSensitivityIso}) " +
                    "actual=(S:${spSnap?.sensorExposureTimeNs}ns, I:${spSnap?.sensorSensitivityIso}) " +
                    "status=(S:${spVer?.shutter?.status}, I:${spVer?.iso?.status})"
            )

            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 1000L) { t -> t.aeMode != "OFF" }
            controller.setIso(100)
            controller.toggleIsoLock()
            controller.setShutterAuto()
            val ipSnap = waitForFreshTelemetry(controller, settleMs = 1800L) { t ->
                t.sensorSensitivityIso != null && abs(t.sensorSensitivityIso - 100) <= 15
            }
            val ipRes = controller.uiState.value.resolvedParams
            val ipVer = controller.uiState.value.liveVerification
            Log.i(
                TAG,
                "[PROBE3_ISO_PRIO] linkage=${ipRes?.exposureLinkageMode} reqI=100 " +
                    "submitted=(S:${ipRes?.sensorExposureTimeNs}ns, I:${ipRes?.sensorSensitivityIso}) " +
                    "actual=(S:${ipSnap?.sensorExposureTimeNs}ns, I:${ipSnap?.sensorSensitivityIso}) " +
                    "status=(S:${ipVer?.shutter?.status}, I:${ipVer?.iso?.status})"
            )

            // Probe 4: EV Compensation (+6 and -6 in AUTO exposure)
            controller.resetAllParametersToAuto()
            for (ev in listOf(6, -6, 0)) {
                controller.setEvCompensationSteps(ev)
                val evSnap = waitForFreshTelemetry(controller, settleMs = 800L) { it.aeExposureCompensation == ev }
                val evVer = controller.uiState.value.liveVerification
                Log.i(
                    TAG,
                    "[PROBE4_EV] reqEv=$ev actualEv=${evSnap?.aeExposureCompensation} " +
                        "shutter=${evSnap?.sensorExposureTimeNs} iso=${evSnap?.sensorSensitivityIso} status=${evVer?.evCompensation?.status}"
                )
            }

            // Probe 5: Manual Focus (0.0D infinity vs 4.0D near) + Tap-to-Focus
            controller.resetAllParametersToAuto()
            for (reqFocus in listOf(0.0f, 4.0f)) {
                controller.setFocusDistanceDiopters(reqFocus)
                val focSnap = waitForFreshTelemetry(controller, settleMs = 1000L) { t ->
                    t.lensFocusDistanceDiopters != null && abs(t.lensFocusDistanceDiopters - reqFocus) <= 0.45f
                }
                val focVer = controller.uiState.value.liveVerification
                Log.i(
                    TAG,
                    "[PROBE5_FOCUS] reqD=$reqFocus actualD=${focSnap?.lensFocusDistanceDiopters} " +
                        "afMode=${focSnap?.afMode} afState=${focSnap?.afState} status=${focVer?.focus?.status} note=${focVer?.focus?.note}"
                )
            }
            controller.setFocusAuto()
            controller.tapToFocus(0.5f, 0.5f, 0)
            val tapSnap = waitForFreshTelemetry(controller, settleMs = 1100L)
            Log.i(
                TAG,
                "[PROBE5_TAP_AF] afMode=${tapSnap?.afMode} afState=${tapSnap?.afState} focusD=${tapSnap?.lensFocusDistanceDiopters}"
            )

            // Probe 6: White Balance (DAYLIGHT preset, AWB Lock, Manual Approx Kelvin 3200K & 7000K)
            controller.resetAllParametersToAuto()
            controller.setWhiteBalancePreset(WhiteBalancePreset.DAYLIGHT)
            val wbPresetSnap = waitForFreshTelemetry(controller, settleMs = 900L) { it.awbMode == "DAYLIGHT" }
            Log.i(
                TAG,
                "[PROBE6_WB_PRESET] req=DAYLIGHT actualAwbMode=${wbPresetSnap?.awbMode} " +
                    "gains=${wbPresetSnap?.colorCorrectionGainsRgbg} status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )

            controller.setWhiteBalanceAuto()
            waitForFreshTelemetry(controller, settleMs = 600L)
            controller.toggleWhiteBalanceLock()
            val wbLockSnap = waitForFreshTelemetry(controller, settleMs = 800L) { it.awbLock == true }
            Log.i(
                TAG,
                "[PROBE6_WB_LOCK] actualAwbLock=${wbLockSnap?.awbLock} awbMode=${wbLockSnap?.awbMode} " +
                    "gains=${wbLockSnap?.colorCorrectionGainsRgbg} status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )

            controller.setWhiteBalanceAuto()
            for (kelvin in listOf(3200, 7000)) {
                controller.setWhiteBalanceApproximateKelvin(kelvin)
                val wbManSnap = waitForFreshTelemetry(controller, settleMs = 900L) { it.awbMode == "OFF" }
                val wbRes = controller.uiState.value.resolvedParams
                Log.i(
                    TAG,
                    "[PROBE6_WB_MANUAL] reqK=${kelvin}K submittedGains=${wbRes?.colorCorrectionGainsRgbg} " +
                        "actualAwbMode=${wbManSnap?.awbMode} actualCcMode=${wbManSnap?.colorCorrectionMode} " +
                        "actualGains=${wbManSnap?.colorCorrectionGainsRgbg} " +
                        "status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
                )
            }

            // Probe 7: Logical Multi-Camera Zoom & Optical Lens Switching Sweep + Telephoto ISO Clamping
            controller.resetAllParametersToAuto()
            val zoomRange = controller.uiState.value.controlState.activeBounds?.zoomRatioRange
            val sweepZooms = buildList {
                if (zoomRange != null && zoomRange.min < 0.95f) add(zoomRange.min)
                addAll(listOf(0.6f, 1.0f, 2.0f, 2.9f, 3.0f, 4.9f, 5.0f, 6.0f))
            }.distinct().filter { z -> zoomRange == null || (z >= zoomRange.min - 0.01f && z <= zoomRange.max + 0.01f) }

            var telephotoZoomFound: Float? = null
            for (z in sweepZooms) {
                controller.setZoomRatio(z)
                val zSnap = waitForFreshTelemetry(controller, settleMs = 1100L) { t ->
                    t.zoomRatio != null && abs(t.zoomRatio - z) <= 0.15f
                }
                val boundsNow = controller.uiState.value.controlState.activeBounds
                Log.i(
                    TAG,
                    "[PROBE7_ZOOM_SWEEP] reqZoom=$z actualZoom=${zSnap?.zoomRatio} " +
                        "activePhys=${zSnap?.activePhysicalCameraId} activeIsoRange=${boundsNow?.isoSensitivityRange} " +
                        "lensSwitchMode=${controller.uiState.value.liveVerification?.lensSwitchMode}"
                )
                if (zSnap?.activePhysicalCameraId == "4" && telephotoZoomFound == null) {
                    telephotoZoomFound = z
                }
            }

            // Test Telephoto ISO clamping on real active telephoto lens (if engaged)
            val teleZoom = telephotoZoomFound ?: 5.0f
            controller.setZoomRatio(teleZoom)
            waitForFreshTelemetry(controller, settleMs = 1000L)
            controller.setIso(2000)
            controller.setShutterNs(10_000_000L)
            val teleIsoSnap = waitForFreshTelemetry(controller, settleMs = 1000L)
            val teleRes = controller.uiState.value.resolvedParams
            val teleVer = controller.uiState.value.liveVerification
            Log.i(
                TAG,
                "[PROBE7_TELE_ISO_CLAMP] teleZoom=$teleZoom activePhys=${teleIsoSnap?.activePhysicalCameraId} " +
                    "reqIso=2000 submittedIso=${teleRes?.sensorSensitivityIso} actualIso=${teleIsoSnap?.sensorSensitivityIso} " +
                    "isoClamped=${teleRes?.isoClamped} status=${teleVer?.iso?.status}"
            )

            // Probe 8: Real Full-Resolution JPEG Still Capture (in-memory, zero gallery pollution!)
            controller.setZoomRatio(1.0f)
            controller.setShootingMode(ShootingMode.AUTO)
            waitForFreshTelemetry(controller, settleMs = 900L)
            val prevCountAuto = capturedJpegs.size
            controller.capturePhoto(deviceRotationDegrees = 0)
            val autoCapDone = waitUntil(timeoutMs = 10_000L) {
                !controller.uiState.value.isCapturing &&
                    (capturedJpegs.size > prevCountAuto || controller.uiState.value.lastStatusBanner?.startsWith("SAVE_FAILED") == true)
            }
            assertTrue("AUTO still capture timed out", autoCapDone)
            val autoPhoto = controller.uiState.value.lastCapturedPhoto
            val autoCapVer = controller.uiState.value.lastCaptureVerification
            val autoJpeg = capturedJpegs.lastOrNull()
            Log.i(
                TAG,
                "[PROBE8_STILL_AUTO] banner=${controller.uiState.value.lastStatusBanner} " +
                    "size=${autoPhoto?.width}x${autoPhoto?.height} bytes=${autoJpeg?.size} " +
                    "jpegHeaderValid=${autoJpeg != null && autoJpeg.size > 4 && autoJpeg[0] == 0xFF.toByte() && autoJpeg[1] == 0xD8.toByte()} " +
                    "metaStatus=${autoPhoto?.captureMetadataStatus} ts=${autoPhoto?.sensorTimestampNs} " +
                    "actualS=${autoPhoto?.captureMetadata?.sensorExposureTimeNs} actualI=${autoPhoto?.captureMetadata?.sensorSensitivityIso} " +
                    "ver=${autoCapVer?.compactSummary()}"
            )
            assertNotNull("AUTO photo info must exist", autoPhoto)
            assertEquals("AUTO still metadata must be MATCHED_EXACT", CaptureMetadataStatus.MATCHED_EXACT, autoPhoto!!.captureMetadataStatus)

            // Probe 8b: PRO Full Manual Still Capture (1/100s, ISO 200, DAYLIGHT)
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(10_000_000L)
            controller.setIso(200)
            controller.setWhiteBalancePreset(WhiteBalancePreset.DAYLIGHT)
            waitForFreshTelemetry(controller, settleMs = 1000L)
            val prevCountPro = capturedJpegs.size
            controller.capturePhoto(deviceRotationDegrees = 0)
            val proCapDone = waitUntil(timeoutMs = 10_000L) {
                !controller.uiState.value.isCapturing &&
                    (capturedJpegs.size > prevCountPro || controller.uiState.value.lastStatusBanner?.startsWith("SAVE_FAILED") == true)
            }
            assertTrue("PRO still capture timed out", proCapDone)
            val proPhoto = controller.uiState.value.lastCapturedPhoto
            val proCapVer = controller.uiState.value.lastCaptureVerification
            val proJpeg = capturedJpegs.lastOrNull()
            Log.i(
                TAG,
                "[PROBE8_STILL_PRO] banner=${controller.uiState.value.lastStatusBanner} " +
                    "size=${proPhoto?.width}x${proPhoto?.height} bytes=${proJpeg?.size} " +
                    "metaStatus=${proPhoto?.captureMetadataStatus} ts=${proPhoto?.sensorTimestampNs} " +
                    "actualS=${proPhoto?.captureMetadata?.sensorExposureTimeNs} actualI=${proPhoto?.captureMetadata?.sensorSensitivityIso} " +
                    "actualAwb=${proPhoto?.captureMetadata?.awbMode} " +
                    "ver=${proCapVer?.compactSummary()}"
            )
            assertNotNull("PRO photo info must exist", proPhoto)
            assertEquals("PRO still metadata must be MATCHED_EXACT", CaptureMetadataStatus.MATCHED_EXACT, proPhoto!!.captureMetadataStatus)

            // Probe 9: Front Camera (fixed-focus check + manual exposure + still capture)
            val frontCam = controller.uiState.value.availableCameras.firstOrNull { it.lensFacing == "FRONT" }
            if (frontCam != null) {
                controller.selectCamera(frontCam.cameraId)
                val frontReady = waitUntil(timeoutMs = 10_000L) {
                    controller.uiState.value.selectedCameraId == frontCam.cameraId &&
                        controller.uiState.value.previewState == CameraPreviewState.PREVIEWING &&
                        controller.uiState.value.latestTelemetry != null
                }
                assertTrue("Front camera failed to open", frontReady)
                val frontBounds = controller.uiState.value.controlState.activeBounds
                Log.i(
                    TAG,
                    "[PROBE9_FRONT_BOUNDS] cam=${frontCam.cameraId} supportsManualFocus=${frontBounds?.supportsManualFocus} " +
                        "minFocus=${frontBounds?.minimumFocusDistanceDiopters} isoRange=${frontBounds?.isoSensitivityRange} " +
                        "expRange=${frontBounds?.exposureTimeRangeNs}"
                )
                assertFalse("Xiaomi 15 Pro front camera should report fixed focus (supportsManualFocus=false)", frontBounds?.supportsManualFocus ?: true)

                controller.setShootingMode(ShootingMode.PRO)
                controller.setShutterNs(10_000_000L)
                controller.setIso(200)
                val frontSnap = waitForFreshTelemetry(controller, settleMs = 1000L)
                val frontVer = controller.uiState.value.liveVerification
                Log.i(
                    TAG,
                    "[PROBE9_FRONT_MANUAL] req=(10000000ns, ISO 200) " +
                        "actual=(${frontSnap?.sensorExposureTimeNs}ns, ISO ${frontSnap?.sensorSensitivityIso}) " +
                        "status=(S:${frontVer?.shutter?.status}, I:${frontVer?.iso?.status}, F:${frontVer?.focus?.status})"
                )

                val prevCountFront = capturedJpegs.size
                controller.capturePhoto(deviceRotationDegrees = 0)
                val frontCapDone = waitUntil(timeoutMs = 10_000L) {
                    !controller.uiState.value.isCapturing &&
                        (capturedJpegs.size > prevCountFront || controller.uiState.value.lastStatusBanner?.startsWith("SAVE_FAILED") == true)
                }
                assertTrue("Front still capture timed out", frontCapDone)
                val frontPhoto = controller.uiState.value.lastCapturedPhoto
                Log.i(
                    TAG,
                    "[PROBE9_FRONT_STILL] size=${frontPhoto?.width}x${frontPhoto?.height} " +
                        "metaStatus=${frontPhoto?.captureMetadataStatus} " +
                        "actualS=${frontPhoto?.captureMetadata?.sensorExposureTimeNs} actualI=${frontPhoto?.captureMetadata?.sensorSensitivityIso}"
                )
            }

            Log.i(TAG, "=== COMPLETE REAL DEVICE VERIFICATION PASS (total in-memory JPEGs verified: ${capturedJpegs.size}, gallery untouched) ===")
        } finally {
            controller.shutdown()
            Thread.sleep(300L)
            eglSurface.release()
        }
    }
}
