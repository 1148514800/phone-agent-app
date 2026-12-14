package com.paos.camera.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.RawCameraCharacteristics
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class StillCaptureOutput(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val captureMetadata: CaptureResultSnapshot?
)

interface CameraSessionCallbacks {
    fun onPreviewStarted(cameraId: String, previewSize: SizeInfo, jpegSize: SizeInfo)
    fun onPreviewTelemetry(snapshot: CaptureResultSnapshot)
    fun onCameraError(cameraId: String, message: String)
    fun onCameraDisconnected(cameraId: String)
}

/**
 * Replaceable Camera2 hardware session backend so Camera2Controller can run against
 * real Android Camera2 hardware on Xiaomi 15 Pro OR a deterministic FakeCameraBackend in tests.
 */
interface CameraSessionBackend {
    fun openSession(
        cameraId: String,
        rawCharacteristics: RawCameraCharacteristics,
        previewSize: SizeInfo,
        jpegSize: SizeInfo,
        surfaceTexture: SurfaceTexture?,
        callbacks: CameraSessionCallbacks
    )

    fun captureStill(
        jpegOrientation: Int,
        onComplete: (Result<StillCaptureOutput>) -> Unit
    )

    fun closeSession()
    fun shutdown()
}

/**
 * Production Android Camera2 backend.
 * - Executes all Camera2 open/session/capture callbacks on a dedicated HandlerThread (never blocks Main thread).
 * - Guards against stale callbacks using monotonic generation tokens.
 * - Uses automatic 3A modes only (never forces unsupported modes or AE_OFF in v0.1).
 * - Strictly closes every ImageReader Image and releases CameraDevice/Session/ImageReader on switch or background.
 */
class RealCamera2Backend(
    context: Context
) : CameraSessionBackend {

    private val appContext = context.applicationContext
    private val cameraManager: CameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val stateLock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private val generation = AtomicLong(0L)
    private var activeCameraId: String? = null
    private var activeRaw: RawCameraCharacteristics? = null
    private var activePreviewSize: SizeInfo? = null
    private var activeJpegSize: SizeInfo? = null
    private var activeCameraDevice: CameraDevice? = null
    private var activeCaptureSession: CameraCaptureSession? = null
    private var activePreviewSurface: Surface? = null
    private var activeImageReader: ImageReader? = null
    private var activeCallbacks: CameraSessionCallbacks? = null

    private val lastTelemetryEmitMs = AtomicLong(0L)
    private val captureInFlight = AtomicBoolean(false)
    private val pendingCapture = AtomicReference<PendingStillCapture?>(null)

    private class PendingStillCapture(
        val width: Int,
        val height: Int,
        val jpegOrientation: Int,
        val onComplete: (Result<StillCaptureOutput>) -> Unit
    ) {
        val finished = AtomicBoolean(false)
        val jpegBytes = AtomicReference<ByteArray?>(null)
        val metadata = AtomicReference<CaptureResultSnapshot?>(null)
        val metaReceived = AtomicBoolean(false)
    }

    private fun ensureHandler(): Handler {
        synchronized(stateLock) {
            val existing = workerHandler
            if (existing != null && workerThread?.isAlive == true) {
                return existing
            }
            val thread = HandlerThread("PaosCamera2Thread").apply { start() }
            val handler = Handler(thread.looper)
            workerThread = thread
            workerHandler = handler
            return handler
        }
    }

    @SuppressLint("MissingPermission")
    override fun openSession(
        cameraId: String,
        rawCharacteristics: RawCameraCharacteristics,
        previewSize: SizeInfo,
        jpegSize: SizeInfo,
        surfaceTexture: SurfaceTexture?,
        callbacks: CameraSessionCallbacks
    ) {
        val myGen = generation.incrementAndGet()
        val handler = ensureHandler()
        handler.post {
            if (generation.get() != myGen) return@post
            closeResourcesInternal()

            if (surfaceTexture == null) {
                callbacks.onCameraError(cameraId, "Preview surface is not ready.")
                return@post
            }

            synchronized(stateLock) {
                activeCameraId = cameraId
                activeRaw = rawCharacteristics
                activePreviewSize = previewSize
                activeJpegSize = jpegSize
                activeCallbacks = callbacks
            }

            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (generation.get() != myGen) {
                                runCatching { camera.close() }
                                return
                            }
                            synchronized(stateLock) {
                                activeCameraDevice = camera
                            }
                            createCaptureSessionInternal(
                                myGen = myGen,
                                camera = camera,
                                cameraId = cameraId,
                                raw = rawCharacteristics,
                                previewSize = previewSize,
                                jpegSize = jpegSize,
                                surfaceTexture = surfaceTexture,
                                callbacks = callbacks,
                                handler = handler
                            )
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            runCatching { camera.close() }
                            if (generation.get() != myGen) return
                            closeResourcesInternal()
                            callbacks.onCameraDisconnected(cameraId)
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            if (generation.get() != myGen) return
                            closeResourcesInternal()
                            callbacks.onCameraError(cameraId, cameraDeviceErrorDescription(error))
                        }
                    },
                    handler
                )
            } catch (se: SecurityException) {
                closeResourcesInternal()
                callbacks.onCameraError(cameraId, "Camera permission denied: ${se.message}")
            } catch (cae: CameraAccessException) {
                closeResourcesInternal()
                callbacks.onCameraError(cameraId, "Camera access failed (${cae.reason}): ${cae.message}")
            } catch (t: Throwable) {
                closeResourcesInternal()
                callbacks.onCameraError(cameraId, "Failed to open camera $cameraId: ${t.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSessionInternal(
        myGen: Long,
        camera: CameraDevice,
        cameraId: String,
        raw: RawCameraCharacteristics,
        previewSize: SizeInfo,
        jpegSize: SizeInfo,
        surfaceTexture: SurfaceTexture,
        callbacks: CameraSessionCallbacks,
        handler: Handler
    ) {
        try {
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(surfaceTexture)
            val imageReader = ImageReader.newInstance(
                jpegSize.width,
                jpegSize.height,
                ImageFormat.JPEG,
                2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = try {
                        reader.acquireLatestImage()
                    } catch (_: Throwable) {
                        null
                    } ?: return@setOnImageAvailableListener
                    val bytes = try {
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } finally {
                        // Mandatory: ALWAYS close Image immediately to prevent ImageReader starvation
                        runCatching { image.close() }
                    }
                    val req = pendingCapture.get() ?: return@setOnImageAvailableListener
                    req.jpegBytes.set(bytes)
                    tryCompletePendingCapture(req, forceWithoutMeta = false)
                }, handler)
            }

            synchronized(stateLock) {
                if (generation.get() != myGen) {
                    runCatching { previewSurface.release() }
                    runCatching { imageReader.close() }
                    return
                }
                activePreviewSurface = previewSurface
                activeImageReader = imageReader
            }

            camera.createCaptureSession(
                listOf(previewSurface, imageReader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (generation.get() != myGen) {
                            runCatching { session.close() }
                            return
                        }
                        synchronized(stateLock) {
                            activeCaptureSession = session
                        }
                        try {
                            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                applySafeAuto3A(this, raw)
                            }
                            session.setRepeatingRequest(
                                reqBuilder.build(),
                                object : CameraCaptureSession.CaptureCallback() {
                                    override fun onCaptureCompleted(
                                        session: CameraCaptureSession,
                                        request: CaptureRequest,
                                        result: TotalCaptureResult
                                    ) {
                                        if (generation.get() != myGen) return
                                        val now = System.currentTimeMillis()
                                        val prev = lastTelemetryEmitMs.get()
                                        if (now - prev >= 500L && lastTelemetryEmitMs.compareAndSet(prev, now)) {
                                            callbacks.onPreviewTelemetry(extractCaptureSnapshot(result))
                                        }
                                    }
                                },
                                handler
                            )
                            callbacks.onPreviewStarted(cameraId, previewSize, jpegSize)
                        } catch (t: Throwable) {
                            callbacks.onCameraError(cameraId, "Failed to start preview: ${t.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (generation.get() != myGen) return
                        callbacks.onCameraError(cameraId, "Camera capture session configuration failed.")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            closeResourcesInternal()
            callbacks.onCameraError(cameraId, "Session setup failed: ${t.message}")
        }
    }

    override fun captureStill(
        jpegOrientation: Int,
        onComplete: (Result<StillCaptureOutput>) -> Unit
    ) {
        if (!captureInFlight.compareAndSet(false, true)) {
            onComplete(Result.failure(IllegalStateException("Capture already in progress.")))
            return
        }
        val handler = ensureHandler()
        handler.post {
            val device: CameraDevice?
            val session: CameraCaptureSession?
            val reader: ImageReader?
            val raw: RawCameraCharacteristics?
            val jpegSize: SizeInfo?
            synchronized(stateLock) {
                device = activeCameraDevice
                session = activeCaptureSession
                reader = activeImageReader
                raw = activeRaw
                jpegSize = activeJpegSize
            }
            if (device == null || session == null || reader == null || raw == null || jpegSize == null) {
                captureInFlight.set(false)
                onComplete(Result.failure(IllegalStateException("Camera session is not ready for capture.")))
                return@post
            }

            val req = PendingStillCapture(
                width = jpegSize.width,
                height = jpegSize.height,
                jpegOrientation = jpegOrientation,
                onComplete = onComplete
            )
            pendingCapture.set(req)

            // Bounded fallback timeout so capture cannot wedge UI if HAL drops either callback
            handler.postDelayed({
                if (!req.finished.get()) {
                    if (req.jpegBytes.get() != null) {
                        tryCompletePendingCapture(req, forceWithoutMeta = true)
                    } else {
                        failPendingCapture(req, IllegalStateException("Still capture timed out waiting for JPEG image."))
                    }
                }
            }, 8_000L)

            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applySafeAuto3A(this, raw)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                }
                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            req.metadata.set(extractCaptureSnapshot(result))
                            req.metaReceived.set(true)
                            tryCompletePendingCapture(req, forceWithoutMeta = false)
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            failPendingCapture(
                                req,
                                IllegalStateException("Capture failed (reason=${failure.reason}).")
                            )
                        }
                    },
                    handler
                )
            } catch (t: Throwable) {
                failPendingCapture(req, t)
            }
        }
    }

    private fun tryCompletePendingCapture(req: PendingStillCapture, forceWithoutMeta: Boolean) {
        val bytes = req.jpegBytes.get() ?: return
        if (!forceWithoutMeta && !req.metaReceived.get()) return
        if (!req.finished.compareAndSet(false, true)) return
        pendingCapture.compareAndSet(req, null)
        captureInFlight.set(false)
        req.onComplete(
            Result.success(
                StillCaptureOutput(
                    jpegBytes = bytes,
                    width = req.width,
                    height = req.height,
                    jpegOrientation = req.jpegOrientation,
                    captureMetadata = req.metadata.get()
                )
            )
        )
    }

    private fun failPendingCapture(req: PendingStillCapture, error: Throwable) {
        if (!req.finished.compareAndSet(false, true)) return
        pendingCapture.compareAndSet(req, null)
        captureInFlight.set(false)
        req.onComplete(Result.failure(error))
    }

    override fun closeSession() {
        generation.incrementAndGet()
        val handler = synchronized(stateLock) { workerHandler }
        if (handler != null && workerThread?.isAlive == true) {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                closeResourcesInternal()
                latch.countDown()
            }
            if (posted) {
                runCatching { latch.await(1500L, TimeUnit.MILLISECONDS) }
            } else {
                closeResourcesInternal()
            }
        } else {
            closeResourcesInternal()
        }
    }

    override fun shutdown() {
        closeSession()
        val threadToQuit: HandlerThread?
        synchronized(stateLock) {
            threadToQuit = workerThread
            workerThread = null
            workerHandler = null
        }
        threadToQuit?.quitSafely()
    }

    private fun closeResourcesInternal() {
        pendingCapture.getAndSet(null)?.let { pending ->
            failPendingCapture(pending, IllegalStateException("Camera session closed during capture."))
        }
        captureInFlight.set(false)
        val session: CameraCaptureSession?
        val device: CameraDevice?
        val reader: ImageReader?
        val surface: Surface?
        synchronized(stateLock) {
            session = activeCaptureSession
            device = activeCameraDevice
            reader = activeImageReader
            surface = activePreviewSurface
            activeCaptureSession = null
            activeCameraDevice = null
            activeImageReader = null
            activePreviewSurface = null
        }
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { surface?.release() }
    }

    private fun applySafeAuto3A(builder: CaptureRequest.Builder, raw: RawCameraCharacteristics) {
        val auto = CameraCapabilityEvaluator.resolveAuto3AModes(raw)
        runCatching { builder.set(CaptureRequest.CONTROL_MODE, auto.controlMode) }
        auto.aeMode?.let { mode -> runCatching { builder.set(CaptureRequest.CONTROL_AE_MODE, mode) } }
        auto.afMode?.let { mode -> runCatching { builder.set(CaptureRequest.CONTROL_AF_MODE, mode) } }
        auto.awbMode?.let { mode -> runCatching { builder.set(CaptureRequest.CONTROL_AWB_MODE, mode) } }
    }

    private fun extractCaptureSnapshot(result: TotalCaptureResult): CaptureResultSnapshot {
        val gains = runCatching { result.get(CaptureResult.COLOR_CORRECTION_GAINS) }.getOrNull()?.let { g ->
            listOf(g.red, g.greenEven, g.greenOdd, g.blue)
        }
        return CaptureResultSnapshot(
            sensorExposureTimeNs = runCatching { result.get(CaptureResult.SENSOR_EXPOSURE_TIME) }.getOrNull(),
            sensorSensitivityIso = runCatching { result.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull(),
            lensFocusDistanceDiopters = runCatching { result.get(CaptureResult.LENS_FOCUS_DISTANCE) }.getOrNull(),
            aeState = aeStateName(runCatching { result.get(CaptureResult.CONTROL_AE_STATE) }.getOrNull()),
            afState = afStateName(runCatching { result.get(CaptureResult.CONTROL_AF_STATE) }.getOrNull()),
            awbState = awbStateName(runCatching { result.get(CaptureResult.CONTROL_AWB_STATE) }.getOrNull()),
            colorCorrectionGainsRgbg = gains,
            timestampIso = Instant.now().toString()
        )
    }

    companion object {
        fun aeStateName(code: Int?): String? = when (code) {
            null -> null
            CaptureResult.CONTROL_AE_STATE_INACTIVE -> "INACTIVE"
            CaptureResult.CONTROL_AE_STATE_SEARCHING -> "SEARCHING"
            CaptureResult.CONTROL_AE_STATE_CONVERGED -> "CONVERGED"
            CaptureResult.CONTROL_AE_STATE_LOCKED -> "LOCKED"
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "FLASH_REQUIRED"
            CaptureResult.CONTROL_AE_STATE_PRECAPTURE -> "PRECAPTURE"
            else -> "AE_STATE_$code"
        }

        fun afStateName(code: Int?): String? = when (code) {
            null -> null
            CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
            else -> "AF_STATE_$code"
        }

        fun awbStateName(code: Int?): String? = when (code) {
            null -> null
            CaptureResult.CONTROL_AWB_STATE_INACTIVE -> "INACTIVE"
            CaptureResult.CONTROL_AWB_STATE_SEARCHING -> "SEARCHING"
            CaptureResult.CONTROL_AWB_STATE_CONVERGED -> "CONVERGED"
            CaptureResult.CONTROL_AWB_STATE_LOCKED -> "LOCKED"
            else -> "AWB_STATE_$code"
        }

        fun cameraDeviceErrorDescription(errorCode: Int): String = when (errorCode) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "Camera is already in use by another app."
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "Maximum number of open cameras reached."
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "Camera is disabled by device policy."
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "Camera device encountered a fatal hardware error."
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "Android camera service encountered an error."
            else -> "Camera error ($errorCode)."
        }
    }
}
