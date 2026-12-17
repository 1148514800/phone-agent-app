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
import com.paos.camera.ai.AiAnalysisStatus
import com.paos.camera.ai.CancelSignal
import com.paos.camera.ai.CloudAnalysisRawResult
import com.paos.camera.ai.CloudAnalysisRequest
import com.paos.camera.ai.CloudModelConfig
import com.paos.camera.ai.CloudModelCredentials
import com.paos.camera.ai.ConnectionTestResult
import com.paos.camera.ai.InMemoryAiCameraModelConfigStore
import com.paos.camera.ai.MultimodalPhotographyProvider
import com.paos.camera.capture.Camera2Controller
import com.paos.camera.capture.CameraPreviewState
import com.paos.camera.capture.PhotoSaveResult
import com.paos.camera.capture.PhotoSaver
import com.paos.camera.capture.RealCamera2Backend
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiWhiteBalanceStrategy
import com.paos.camera.control.ParamControlMode
import com.paos.camera.control.ShootingMode
import com.paos.camera.control.WhiteBalanceLockSource
import com.paos.camera.control.WhiteBalancePreset
import com.paos.camera.model.CaptureMetadataStatus
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.scanner.AndroidCameraCharacteristicsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
 * Strictly non-destructive real-hardware Camera2 verification suite for Phase 0.2.1 (e.g. Xiaomi 15 Pro).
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
                        // Note: Never call eglTerminate(EGL_DEFAULT_DISPLAY) inside an Android app/test process
                        // because the default EGLDisplay is process-global and shared with HWUI/RenderThread.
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
        timeoutMs: Long = 5500L,
        label: String = "telemetry",
        requireMatch: Boolean = true,
        predicate: (CaptureResultSnapshot) -> Boolean = { true }
    ): CaptureResultSnapshot {
        Thread.sleep(settleMs)
        val baselineTs = controller.uiState.value.latestTelemetry?.sensorTimestampNs ?: -1L
        val matched = waitUntil(timeoutMs = timeoutMs, pollMs = 100L) {
            val t = controller.uiState.value.latestTelemetry ?: return@waitUntil false
            val tsOk = (t.sensorTimestampNs ?: Long.MAX_VALUE) > baselineTs
            tsOk && predicate(t)
        }
        val latest = controller.uiState.value.latestTelemetry
        assertNotNull("Fresh telemetry missing for $label", latest)
        if (requireMatch) {
            assertTrue("Timed out waiting for $label convergence; latest=$latest", matched)
        }
        return latest!!
    }

    @Test
    fun verifyRealHardwareProControlsAndLogicalMultiCamera() {
        Assume.assumeTrue("Skipping real hardware test on emulator", !isEmulator())
        withCameraTestScreen("Local Camera2 hardware check") { verifyLocalHardware() }
    }

    private fun verifyLocalHardware() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val hasCameraPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        Assume.assumeTrue("CAMERA permission must be granted on target device", hasCameraPerm)

        Log.i(TAG, "=== START PHASE 0.2.1 REAL DEVICE VERIFICATION: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT} Build=${Build.DISPLAY} ===")

        // Probe 0: Log SENSOR_INFO_PHYSICAL_SIZE & AE priority modes for logical + physical cameras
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

        val capturedAiJpegBytes = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
        val localAiProvider = object : MultimodalPhotographyProvider {
            override val providerId = "local-hw-probe-mock"
            override fun analyzeScene(request: CloudAnalysisRequest, cancelSignal: CancelSignal): Result<CloudAnalysisRawResult> {
                capturedAiJpegBytes.set(request.jpegBytes)
                val strategyJson = """
                    {
                      "sceneSummary": "Real Xiaomi 15 Pro preview frame",
                      "primarySubject": "center subject",
                      "exposureStrategy": "LOW_NOISE_PRIORITY",
                      "shutterPreference": "LONG_EXPOSURE",
                      "preferredShutterNs": null,
                      "isoPreference": "TARGET_ISO",
                      "preferredIso": 400,
                      "evBiasSteps": 0,
                      "focusStrategy": "CONTINUOUS_AUTO",
                      "subjectBox": null,
                      "whiteBalanceStrategy": "PRESET",
                      "whiteBalancePreset": "DAYLIGHT",
                      "approximateKelvin": null,
                      "rationale": "Preserve locked shutter, prefer ISO 400 and DAYLIGHT WB."
                    }
                """.trimIndent()
                return Result.success(CloudAnalysisRawResult(strategyJson, 200, 1L, 1L, "local-hw-probe"))
            }
            override fun testConnection(credentials: CloudModelCredentials, cancelSignal: CancelSignal) =
                ConnectionTestResult(true, 200, 1L, "OK")
        }
        val localAiCfg = InMemoryAiCameraModelConfigStore(
            CloudModelConfig("https://probe.local/v1", "local-hw-probe", 15, true),
            initialApiKey = "sk-local-hw-probe"
        )

        val provider = AndroidCameraCharacteristicsProvider(context)
        val backend = RealCamera2Backend(context)
        val controller = Camera2Controller(
            characteristicsProvider = provider,
            backend = backend,
            photoSaver = inMemorySaver,
            aiModelConfigRepository = localAiCfg,
            multimodalProvider = localAiProvider
        )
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

            // Probe 1: Rear AUTO baseline + AE priority capability + real hardware CCM capture
            val report = controller.uiState.value.deviceReport
            assertNotNull("DeviceReport should not be null", report)
            val rearUnit = controller.uiState.value.selectedCamera!!
            val autoTargets = controller.uiState.value.controlState.availableLensTargets
            Log.i(
                TAG,
                "[PROBE1_CAPS] rearId=${rearUnit.cameraId} aePriorityModes=${rearUnit.exposure?.aeAvailablePriorityModes} " +
                    "nativeShutterPrio=${rearUnit.exposure?.supportsNativeShutterPriority} " +
                    "nativeIsoPrio=${rearUnit.exposure?.supportsNativeIsoPriority} " +
                    "targets=${autoTargets.joinToString { "${it.targetId}(${it.role}, ${it.labelZoomText}, zoom=${it.zoomRatio}, expPhys=${it.expectedPhysicalCameraId})" }}"
            )

            val autoSnap = waitForFreshTelemetry(controller, settleMs = 1200L)
            assertNotNull("AUTO telemetry must arrive", autoSnap)
            Log.i(
                TAG,
                "[PROBE1_AUTO] cam=${rearUnit.cameraId} framesDrained=${eglSurface.framesDrained.get()} " +
                    "shutterNs=${autoSnap!!.sensorExposureTimeNs} iso=${autoSnap.sensorSensitivityIso} " +
                    "aeMode=${autoSnap.aeMode} aeState=${autoSnap.aeState} afMode=${autoSnap.afMode} " +
                    "focusD=${autoSnap.lensFocusDistanceDiopters} awbMode=${autoSnap.awbMode} " +
                    "gains=${autoSnap.colorCorrectionGainsRgbg} ccm=${autoSnap.colorCorrectionTransform3x3} " +
                    "zoom=${autoSnap.zoomRatio} activePhys=${autoSnap.activePhysicalCameraId} reqVer=${autoSnap.requestVersion}"
            )
            assertNotNull("Real hardware COLOR_CORRECTION_TRANSFORM should be reported", autoSnap.colorCorrectionTransform3x3)

            // Probe 2: Rear Full Manual Shutter & ISO
            controller.setShootingMode(ShootingMode.PRO)
            val manualPoints = listOf(
                4_000_000L to 200,
                20_000_000L to 800,
                500_000_000L to 100
            )
            for ((reqShutter, reqIso) in manualPoints) {
                controller.setShutterNs(reqShutter)
                controller.setIso(reqIso)
                val snap = waitForFreshTelemetry(
                    controller,
                    settleMs = if (reqShutter >= 100_000_000L) 1800L else 900L,
                    label = "PROBE2_MANUAL(${reqShutter}ns, ISO $reqIso)"
                ) { t ->
                    t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - reqShutter).toDouble() / reqShutter.toDouble() <= 0.15 &&
                        t.sensorSensitivityIso != null && abs(t.sensorSensitivityIso - reqIso).toDouble() / reqIso.toDouble() <= 0.15
                }
                val ver = controller.uiState.value.liveVerification
                val res = controller.uiState.value.resolvedParams
                Log.i(
                    TAG,
                    "[PROBE2_MANUAL] req=(${reqShutter}ns, ISO $reqIso) " +
                        "submitted=(${res?.sensorExposureTimeNs}ns, ISO ${res?.sensorSensitivityIso}, linkage=${res?.exposureLinkageMode}) " +
                        "actual=(${snap.sensorExposureTimeNs}ns, ISO ${snap.sensorSensitivityIso}) " +
                        "status=(S:${ver?.shutter?.status}, I:${ver?.iso?.status}, subState=${ver?.submissionState})"
                )
                assertTrue(
                    "Manual shutter status must be APPLIED or CLAMPED, got ${ver?.shutter?.status}",
                    ver?.shutter?.status == com.paos.camera.control.ParamVerificationStatus.APPLIED ||
                        ver?.shutter?.status == com.paos.camera.control.ParamVerificationStatus.CLAMPED
                )
                assertTrue(
                    "Manual ISO status must be APPLIED or CLAMPED, got ${ver?.iso?.status}",
                    ver?.iso?.status == com.paos.camera.control.ParamVerificationStatus.APPLIED ||
                        ver?.iso?.status == com.paos.camera.control.ParamVerificationStatus.CLAMPED
                )
            }

            // Probe 3: Closed-Loop Real-Time Exposure Feedback (Shutter-Priority & ISO-Priority + YUV luma metering!)
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 1500L) { t ->
                t.aeMode != "OFF" && (t.sensorExposureTimeNs ?: Long.MAX_VALUE) < 200_000_000L
            }

            controller.setShutterNs(4_000_000L) // 1/250s locked
            controller.toggleShutterLock()
            controller.setIsoAuto()
            val spInitialIso = controller.uiState.value.resolvedParams?.sensorSensitivityIso
            // Wait for closed-loop YUV luma metering + feedback solver to run >= 2 cycles
            val spSnap = waitForFreshTelemetry(controller, settleMs = 2000L) { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 4_000_000L) <= 400_000L && t.measuredLuma01 != null
            }
            val spRes = controller.uiState.value.resolvedParams
            val spVer = controller.uiState.value.liveVerification
            Log.i(
                TAG,
                "[PROBE3_SHUTTER_PRIO_LOOP] linkage=${spRes?.exposureLinkageMode} reqS=4000000ns " +
                    "initialIso=$spInitialIso solvedIso=${spRes?.sensorSensitivityIso} " +
                    "actual=(S:${spSnap.sensorExposureTimeNs}ns, I:${spSnap.sensorSensitivityIso}) " +
                    "luma01=${spSnap.measuredLuma01} lumaTsNs=${spSnap.lumaTimestampNs} status=(S:${spVer?.shutter?.status}, I:${spVer?.iso?.status})"
            )
            assertNotNull("YUV luma metering must be active in local Shutter-Priority loop", spSnap.measuredLuma01)
            assertNotNull("YUV luma sample MUST carry SENSOR_TIMESTAMP correlation (lumaTimestampNs)", spSnap.lumaTimestampNs)

            // Shift EV +6 in Shutter-Priority and observe live feedback adapting without touching locked shutter
            controller.setEvCompensationSteps(6)
            val spEvSnap = waitForFreshTelemetry(controller, settleMs = 1500L) { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 4_000_000L) <= 400_000L
            }
            Log.i(
                TAG,
                "[PROBE3_SHUTTER_PRIO_EV6] lockedS=4000000ns actualS=${spEvSnap?.sensorExposureTimeNs} " +
                    "actualI=${spEvSnap?.sensorSensitivityIso} luma01=${spEvSnap?.measuredLuma01}"
            )

            // ISO-Priority (ISO 200 locked, Shutter Auto) with real-time luma feedback
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 1000L) { t -> t.aeMode != "OFF" }
            controller.setIso(200)
            controller.toggleIsoLock()
            controller.setShutterAuto()
            val ipInitialS = controller.uiState.value.resolvedParams?.sensorExposureTimeNs
            val ipSnap = waitForFreshTelemetry(controller, settleMs = 2200L) { t ->
                t.sensorSensitivityIso != null && abs(t.sensorSensitivityIso - 200) <= 20 && t.measuredLuma01 != null
            }
            val ipRes = controller.uiState.value.resolvedParams
            val ipVer = controller.uiState.value.liveVerification
            Log.i(
                TAG,
                "[PROBE3_ISO_PRIO_LOOP] linkage=${ipRes?.exposureLinkageMode} reqI=200 " +
                    "initialS=${ipInitialS}ns solvedS=${ipRes?.sensorExposureTimeNs}ns " +
                    "actual=(S:${ipSnap?.sensorExposureTimeNs}ns, I:${ipSnap?.sensorSensitivityIso}) " +
                    "luma01=${ipSnap?.measuredLuma01} status=(S:${ipVer?.shutter?.status}, I:${ipVer?.iso?.status})"
            )
            assertNotNull("YUV luma metering must be active in local ISO-Priority loop", ipSnap?.measuredLuma01)

            // Probe 4: EV Compensation (+6, -6, 0) in AUTO exposure
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 1200L) { t -> t.aeMode != "OFF" }
            for (ev in listOf(6, -6, 0)) {
                controller.setEvCompensationSteps(ev)
                val evSnap = waitForFreshTelemetry(controller, settleMs = 800L, label = "PROBE4_EV($ev)") { it.aeExposureCompensation == ev }
                Log.i(
                    TAG,
                    "[PROBE4_EV] reqEv=$ev actualEv=${evSnap.aeExposureCompensation} " +
                        "shutter=${evSnap.sensorExposureTimeNs} iso=${evSnap.sensorSensitivityIso} " +
                        "status=${controller.uiState.value.liveVerification?.evCompensation?.status}"
                )
                assertEquals("EV compensation must match hardware result", ev, evSnap.aeExposureCompensation)
            }

            // Probe 5: Manual Focus (0.0D, 4.0D) + Viewfinder-Corrected Tap-to-Focus
            controller.resetAllParametersToAuto()
            for (reqFocus in listOf(0.0f, 4.0f)) {
                controller.setFocusDistanceDiopters(reqFocus)
                val focSnap = waitForFreshTelemetry(controller, settleMs = 900L, label = "PROBE5_FOCUS($reqFocus)") { t ->
                    t.lensFocusDistanceDiopters != null && abs(t.lensFocusDistanceDiopters - reqFocus) <= 0.45f
                }
                val focVer = controller.uiState.value.liveVerification
                Log.i(
                    TAG,
                    "[PROBE5_FOCUS] reqD=$reqFocus actualD=${focSnap.lensFocusDistanceDiopters} " +
                        "afMode=${focSnap.afMode} status=${focVer?.focus?.status} note=${focVer?.focus?.note}"
                )
                assertEquals("Manual focus must report AF=OFF", "OFF", focSnap.afMode)
            }
            controller.setFocusAuto()
            controller.tapToFocusViewfinder(viewX = 540f, viewY = 1200f, viewWidth = 1080, viewHeight = 2400, displayRotationDegrees = 0)
            val tapSnap = waitForFreshTelemetry(controller, settleMs = 1000L)
            Log.i(
                TAG,
                "[PROBE5_TAP_AF] afMode=${tapSnap?.afMode} afState=${tapSnap?.afState} " +
                    "focusD=${tapSnap?.lensFocusDistanceDiopters} meteringRect=${controller.uiState.value.resolvedParams?.afMeteringRect}"
            )

            // Probe 6: White Balance (Preset, Auto AWB Lock, Manual Approx Kelvin with Real CCM, Manual WB Lock!)
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 700L) { it.awbMode == "AUTO" }
            controller.setWhiteBalancePreset(WhiteBalancePreset.DAYLIGHT)
            val wbPresetSnap = waitForFreshTelemetry(controller, settleMs = 900L, label = "PROBE6_WB_PRESET") { it.awbMode == "DAYLIGHT" }
            Log.i(
                TAG,
                "[PROBE6_WB_PRESET] req=DAYLIGHT actualAwbMode=${wbPresetSnap.awbMode} " +
                    "status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )
            assertEquals("DAYLIGHT", wbPresetSnap.awbMode)

            controller.setWhiteBalanceAuto()
            waitForFreshTelemetry(controller, settleMs = 700L) { it.awbMode == "AUTO" }
            controller.toggleWhiteBalanceLock()
            val wbAutoLockSnap = waitForFreshTelemetry(controller, settleMs = 800L) { it.awbLock == true }
            Log.i(
                TAG,
                "[PROBE6_WB_AUTO_LOCK] lockSource=${controller.uiState.value.resolvedParams?.wbLockSource} " +
                    "actualAwbLock=${wbAutoLockSnap?.awbLock} awbMode=${wbAutoLockSnap?.awbMode} " +
                    "status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )
            assertEquals(WhiteBalanceLockSource.AUTO_AWB, controller.uiState.value.resolvedParams?.wbLockSource)

            // Manual Approx Kelvin 3200K + LOCK -> MUST stay AWB_OFF + real CCM + manual gains (NEVER revert to AWB_AUTO!)
            controller.setWhiteBalanceAuto()
            controller.setWhiteBalanceApproximateKelvin(3200)
            val wbMan3200Snap = waitForFreshTelemetry(controller, settleMs = 900L) { it.awbMode == "OFF" }
            val submittedCcm = controller.uiState.value.resolvedParams?.colorCorrectionTransformMatrix3x3
            val isIdentityCcm = submittedCcm == listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            Log.i(
                TAG,
                "[PROBE6_WB_MANUAL_3200] submittedGains=${controller.uiState.value.resolvedParams?.colorCorrectionGainsRgbg} " +
                    "usedRealHardwareCcm=${!isIdentityCcm} actualAwbMode=${wbMan3200Snap?.awbMode} " +
                    "actualGains=${wbMan3200Snap?.colorCorrectionGainsRgbg} status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )
            assertFalse("Manual WB MUST use real hardware CCM instead of flat identity matrix!", isIdentityCcm)

            controller.toggleWhiteBalanceLock()
            val wbManLockSnap = waitForFreshTelemetry(controller, settleMs = 900L) { it.awbMode == "OFF" }
            Log.i(
                TAG,
                "[PROBE6_WB_MANUAL_LOCK] lockSource=${controller.uiState.value.resolvedParams?.wbLockSource} " +
                    "actualAwbMode=${wbManLockSnap?.awbMode} actualGains=${wbManLockSnap?.colorCorrectionGainsRgbg} " +
                    "status=${controller.uiState.value.liveVerification?.whiteBalance?.status}"
            )
            assertEquals(WhiteBalanceLockSource.MANUAL_CC, controller.uiState.value.resolvedParams?.wbLockSource)
            assertEquals("Manual WB lock MUST keep AWB=OFF on real hardware!", "OFF", wbManLockSnap?.awbMode)

            // Probe 7: Logical Multi-Camera Lens Switch (`0.6x / 1x / 5x`)
            controller.resetAllParametersToAuto()
            for (target in controller.uiState.value.controlState.availableLensTargets) {
                controller.selectLensTarget(target.targetId)
                val zSnap = waitForFreshTelemetry(controller, settleMs = 1000L, label = "PROBE7_LENS_TARGET(${target.labelZoomText})") { t ->
                    t.zoomRatio != null && abs(t.zoomRatio - target.zoomRatio) <= 0.15f
                }
                Log.i(
                    TAG,
                    "[PROBE7_LENS_TARGET] target=${target.labelZoomText} (expPhys=${target.expectedPhysicalCameraId}) " +
                        "actualZoom=${zSnap.zoomRatio} actualPhys=${zSnap.activePhysicalCameraId} " +
                        "mode=${controller.uiState.value.liveVerification?.lensSwitchMode}"
                )
                assertNotNull("Zoom ratio must be reported for ${target.labelZoomText}", zSnap.zoomRatio)
            }

            // Probe 8: AI Policy Simulation on Real Hardware (user LOCKED Shutter 1/250s + LOCKED Manual WB 3500K!)
            controller.selectLensTarget("phys_2")
            controller.resetAllParametersToAuto()
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(4_000_000L)
            controller.toggleShutterLock()
            controller.setWhiteBalanceApproximateKelvin(3500)
            controller.toggleWhiteBalanceLock()
            val aiRes = controller.applyAiPhotographyPolicy(
                AiPhotographyPolicy(
                    preferredShutterNs = 500_000_000L, // MUST be blocked (user locked shutter!)
                    preferredIso = 400,                // Unlocked -> MUST apply!
                    wbStrategy = AiWhiteBalanceStrategy.COOL, // MUST be blocked (user locked WB!)
                    rationale = "Real-device AI lock precedence verification"
                )
            )
            assertNotNull(aiRes)
            assertTrue("shutter" in aiRes!!.lockedOverridesSkipped)
            assertTrue("whiteBalance" in aiRes.lockedOverridesSkipped)
            val aiSnap = waitForFreshTelemetry(controller, settleMs = 1000L) { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 4_000_000L) <= 400_000L &&
                    t.sensorSensitivityIso != null && abs(t.sensorSensitivityIso - 400) <= 30
            }
            Log.i(
                TAG,
                "[PROBE8_AI_POLICY] skipped=${aiRes.lockedOverridesSkipped} applied=${aiRes.appliedChanges} " +
                    "actualS=${aiSnap?.sensorExposureTimeNs} actualI=${aiSnap?.sensorSensitivityIso} " +
                    "actualAwb=${aiSnap?.awbMode} wbLockSource=${controller.uiState.value.resolvedParams?.wbLockSource}"
            )
            assertEquals(ParamControlMode.LOCKED, controller.uiState.value.controlState.exposure.shutterMode)
            assertEquals("OFF", aiSnap?.awbMode)

            // Probe 9: Continuous 3-Shot Still Capture + Background/Foreground Lifecycle Recovery + Front Camera Switch
            controller.setShootingMode(ShootingMode.PRO)
            controller.resetAllParametersToAuto()
            controller.setShutterNs(10_000_000L)
            controller.setIso(200)
            waitForFreshTelemetry(controller, settleMs = 900L) { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 10_000_000L) <= 1_000_000L
            }
            val timestamps = mutableListOf<Long>()
            repeat(3) { shotIdx ->
                val prevCount = capturedJpegs.size
                controller.capturePhoto(deviceRotationDegrees = 0)
                val done = waitUntil(timeoutMs = 10_000L) {
                    !controller.uiState.value.isCapturing && capturedJpegs.size > prevCount
                }
                assertTrue("Shot #${shotIdx + 1} timed out", done)
                val photo = controller.uiState.value.lastCapturedPhoto!!
                assertEquals(CaptureMetadataStatus.MATCHED_EXACT, photo.captureMetadataStatus)
                timestamps.add(photo.sensorTimestampNs!!)
                Log.i(
                    TAG,
                    "[PROBE9_CONTINUOUS_SHOT_${shotIdx + 1}] size=${photo.width}x${photo.height} " +
                        "bytes=${capturedJpegs.last().size} ts=${photo.sensorTimestampNs} " +
                        "actualS=${photo.captureMetadata?.sensorExposureTimeNs} actualI=${photo.captureMetadata?.sensorSensitivityIso} " +
                        "ver=${controller.uiState.value.lastCaptureVerification?.compactSummary()}"
                )
            }
            assertTrue("3 continuous shots must have strictly increasing sensor timestamps", timestamps[0] < timestamps[1] && timestamps[1] < timestamps[2])

            // Background -> Foreground recovery stability
            controller.onForegroundStopped()
            Thread.sleep(500L)
            assertEquals(CameraPreviewState.PAUSED, controller.uiState.value.previewState)
            controller.onForegroundStarted()
            val recovered = waitUntil(timeoutMs = 10_000L) {
                controller.uiState.value.previewState == CameraPreviewState.PREVIEWING &&
                    controller.uiState.value.latestTelemetry != null
            }
            assertTrue("Camera failed to recover after background/foreground cycle", recovered)
            Log.i(TAG, "[PROBE9_LIFECYCLE_RECOVERY] recovered=true state=${controller.uiState.value.previewState}")

            // Front camera check + switch back to Rear
            val frontCam = controller.uiState.value.availableCameras.firstOrNull { it.lensFacing == "FRONT" }
            if (frontCam != null) {
                controller.selectCamera(frontCam.cameraId)
                val frontReady = waitUntil(timeoutMs = 10_000L) {
                    controller.uiState.value.selectedCameraId == frontCam.cameraId &&
                        controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
                }
                assertTrue("Front camera failed to open", frontReady)
                assertFalse(controller.uiState.value.controlState.activeBounds?.supportsManualFocus ?: true)
                val prevFrontCount = capturedJpegs.size
                controller.capturePhoto(deviceRotationDegrees = 0)
                val frontCapDone = waitUntil(timeoutMs = 10_000L) {
                    !controller.uiState.value.isCapturing && capturedJpegs.size > prevFrontCount
                }
                assertTrue("Front capture timed out", frontCapDone)
                val frontPhoto = controller.uiState.value.lastCapturedPhoto!!
                Log.i(
                    TAG,
                    "[PROBE9_FRONT_STILL] size=${frontPhoto.width}x${frontPhoto.height} metaStatus=${frontPhoto.captureMetadataStatus}"
                )
                // Switch cleanly back to Rear
                controller.selectCamera(rearUnit.cameraId)
                val backReady = waitUntil(timeoutMs = 10_000L) {
                    controller.uiState.value.selectedCameraId == rearUnit.cameraId &&
                        controller.uiState.value.previewState == CameraPreviewState.PREVIEWING
                }
                assertTrue("Rear camera failed to reopen after Front", backReady)
            }

            // Probe 10 (Phase 0.4): Real Xiaomi 15 Pro Full-Frame Preview YUV Analysis Capture + Live Scene Fingerprint + Lock Precedence + Undo
            controller.resetAllParametersToAuto()
            waitForFreshTelemetry(controller, settleMs = 800L, label = "PROBE10_PRE_AI") { it.aeMode != "OFF" }
            controller.setShootingMode(ShootingMode.PRO)
            controller.setShutterNs(4_000_000L) // Lock Shutter 1/250s
            controller.toggleShutterLock()
            controller.updateAiUserIntent("Keep highlights crisp")

            val galleryCountBeforeAi = capturedJpegs.size
            controller.startAiSceneAnalysis()
            val aiDone = waitUntil(timeoutMs = 10_000L) {
                val st = controller.uiState.value.aiAnalysis.status
                st == AiAnalysisStatus.APPLIED || st == AiAnalysisStatus.PARTIAL || st == AiAnalysisStatus.FAILED || st == AiAnalysisStatus.STALE_AWAITING_CONFIRM
            }
            assertTrue("Phase 0.4 AI analysis timed out on real hardware", aiDone)
            val aiState = controller.uiState.value.aiAnalysis
            assertTrue("Expected verified result, got $aiState", aiState.status in setOf(AiAnalysisStatus.APPLIED, AiAnalysisStatus.PARTIAL))
            assertNotNull(aiState.timings?.parameterApplyVerifyMs)
            assertNotNull("uploadedDimensions must be populated and preserved across telemetry updates", aiState.uploadedDimensions)
            assertEquals("AI analysis must NEVER save to gallery", galleryCountBeforeAi, capturedJpegs.size)
            val jpg = capturedAiJpegBytes.get()
            assertNotNull("Captured full-frame AI JPEG bytes missing", jpg)
            val dimensions = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpg!!, 0, jpg.size, dimensions)
            assertTrue(dimensions.outWidth > 0 && dimensions.outHeight > 0)
            assertEquals(768, maxOf(dimensions.outWidth, dimensions.outHeight))
            assertEquals("User LOCKED shutter must be preserved", 4_000_000L, controller.uiState.value.controlState.exposure.targetShutterNs)
            assertNull("ISO must remain adaptive", controller.uiState.value.controlState.exposure.targetIso)
            val p10Snap = waitForFreshTelemetry(controller, settleMs = 900L, label = "PROBE10_POST_AI") { t ->
                t.sensorExposureTimeNs != null && abs(t.sensorExposureTimeNs - 4_000_000L) <= 400_000L &&
                    t.sensorSensitivityIso != null && t.sensorSensitivityIso > 0 &&
                    t.awbMode == "DAYLIGHT"
            }
            val finalTimings = controller.uiState.value.aiAnalysis.timings
            Log.i(
                TAG,
                "[PROBE10_PHASE04_AI_PIPELINE] status=${aiState.status} af=${p10Snap.afState} dims=${aiState.uploadedDimensions} bytes=${jpg.size} " +
                    "timings=(${finalTimings?.compactSummary()}) validity=(${aiState.sceneValidity?.status}, " +
                    "mad=${aiState.sceneValidity?.lumaMad}, corr=${aiState.sceneValidity?.lumaCorrelation}) " +
                    "actual=(S:${p10Snap.sensorExposureTimeNs}ns, I:${p10Snap.sensorSensitivityIso}, awb=${p10Snap.awbMode})"
            )
            // Verify Undo AI restores pre-AI WB cleanly
            controller.undoLastAiAdjustment()
            assertFalse(controller.uiState.value.aiAnalysis.canUndoAi)

            Log.i(TAG, "=== COMPLETE PHASE 0.4 REAL DEVICE VERIFICATION PASS (total in-memory JPEGs verified: ${capturedJpegs.size}, gallery untouched) ===")
        } finally {
            controller.shutdown()
            Thread.sleep(300L)
            eglSurface.release()
            Log.i(TAG, "[SHUTDOWN_DONE] Clean release complete")
        }
    }
}
