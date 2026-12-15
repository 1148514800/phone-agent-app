package com.paos.camera.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Rational
import android.view.Surface
import com.paos.camera.control.ResolvedCameraRequestParams
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.SizeInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.RawCameraCharacteristics
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

interface CameraSessionCallbacks {
    fun onPreviewStarted(sessionGeneration: Long, cameraId: String, previewSize: SizeInfo, jpegSize: SizeInfo)
    fun onPreviewTelemetry(sessionGeneration: Long, snapshot: CaptureResultSnapshot)
    fun onCameraError(sessionGeneration: Long, cameraId: String, message: String)
    fun onCameraDisconnected(sessionGeneration: Long, cameraId: String)
}

/**
 * Replaceable Camera2 hardware session backend so Camera2Controller can run against
 * real Android Camera2 hardware on Xiaomi 15 Pro OR a deterministic FakeCameraBackend in tests.
 *
 * Phase 0.2 contract:
 * - Every session open returns a monotonic `sessionGeneration` echoed in every callback.
 * - `closeSession()` is strictly asynchronous (ZERO main-thread blocking).
 * - `updateRepeatingRequest()` and `triggerTapToFocus()` update live Pro parameters without recreating session.
 */
interface CameraSessionBackend {
    fun openSession(
        sessionGeneration: Long,
        cameraId: String,
        rawCharacteristics: RawCameraCharacteristics,
        previewSize: SizeInfo,
        jpegSize: SizeInfo,
        initialParams: ResolvedCameraRequestParams,
        surfaceTexture: SurfaceTexture?,
        callbacks: CameraSessionCallbacks
    )

    fun updateRepeatingRequest(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams
    )

    fun triggerTapToFocus(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams
    )

    fun captureStill(
        sessionGeneration: Long,
        jpegOrientation: Int,
        params: ResolvedCameraRequestParams,
        onComplete: (Result<StillCaptureOutput>) -> Unit
    )

    fun closeSessionAsync(sessionGeneration: Long? = null)
    fun shutdown()
}

/**
 * Production Android Camera2 backend (Phase 0.2).
 * - All Camera2 open/reconfigure/capture/close/shutdown work runs FIFO on one dedicated HandlerThread.
 * - ZERO CountDownLatch.await() on Main thread.
 * - Exact `(sessionGeneration, captureId, sensorTimestampNs)` JPEG <-> CaptureResult matching via [StillCaptureCorrelator].
 * - Unified [applyResolvedParams] shared identically by preview repeating requests and TEMPLATE_STILL_CAPTURE.
 */
class RealCamera2Backend(
    context: Context
) : CameraSessionBackend {

    private data class CaptureTag(
        val sessionGeneration: Long,
        val captureId: Long
    )

    private val appContext = context.applicationContext
    private val cameraManager: CameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val stateLock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private val latestGeneration = AtomicLong(0L)
    private val captureIdCounter = AtomicLong(0L)
    private val correlator = StillCaptureCorrelator()
    private val completionCallbacks = ConcurrentHashMap<Long, (Result<StillCaptureOutput>) -> Unit>()

    private var activeGen: Long = 0L
    private var activeCameraId: String? = null
    private var activeRaw: RawCameraCharacteristics? = null
    private var activePreviewSize: SizeInfo? = null
    private var activeJpegSize: SizeInfo? = null
    private var activeParams: ResolvedCameraRequestParams? = null
    private var activeCameraDevice: CameraDevice? = null
    private var activeCaptureSession: CameraCaptureSession? = null
    private var activePreviewSurface: Surface? = null
    private var activeImageReader: ImageReader? = null
    private var activeCallbacks: CameraSessionCallbacks? = null

    private val lastTelemetryEmitMs = AtomicLong(0L)
    private val captureInFlight = AtomicBoolean(false)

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
        sessionGeneration: Long,
        cameraId: String,
        rawCharacteristics: RawCameraCharacteristics,
        previewSize: SizeInfo,
        jpegSize: SizeInfo,
        initialParams: ResolvedCameraRequestParams,
        surfaceTexture: SurfaceTexture?,
        callbacks: CameraSessionCallbacks
    ) {
        latestGeneration.set(sessionGeneration)
        val handler = ensureHandler()
        handler.post {
            if (latestGeneration.get() != sessionGeneration) return@post
            closeResourcesInternal()

            if (surfaceTexture == null) {
                callbacks.onCameraError(sessionGeneration, cameraId, "Preview surface is not ready.")
                return@post
            }

            synchronized(stateLock) {
                activeGen = sessionGeneration
                activeCameraId = cameraId
                activeRaw = rawCharacteristics
                activePreviewSize = previewSize
                activeJpegSize = jpegSize
                activeParams = initialParams
                activeCallbacks = callbacks
            }

            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (latestGeneration.get() != sessionGeneration) {
                                runCatching { camera.close() }
                                return
                            }
                            synchronized(stateLock) {
                                activeCameraDevice = camera
                            }
                            createCaptureSessionInternal(
                                sessionGen = sessionGeneration,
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
                            if (latestGeneration.get() != sessionGeneration) return
                            closeResourcesInternal()
                            callbacks.onCameraDisconnected(sessionGeneration, cameraId)
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            if (latestGeneration.get() != sessionGeneration) return
                            closeResourcesInternal()
                            callbacks.onCameraError(sessionGeneration, cameraId, cameraDeviceErrorDescription(error))
                        }
                    },
                    handler
                )
            } catch (se: SecurityException) {
                closeResourcesInternal()
                callbacks.onCameraError(sessionGeneration, cameraId, "Camera permission denied: ${se.message}")
            } catch (cae: CameraAccessException) {
                closeResourcesInternal()
                callbacks.onCameraError(sessionGeneration, cameraId, "Camera access failed (${cae.reason}): ${cae.message}")
            } catch (t: Throwable) {
                closeResourcesInternal()
                callbacks.onCameraError(sessionGeneration, cameraId, "Failed to open camera $cameraId: ${t.message}")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSessionInternal(
        sessionGen: Long,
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

                    val imgTimestampNs: Long
                    val bytes: ByteArray
                    try {
                        imgTimestampNs = image.timestamp
                        val buffer = image.planes[0].buffer
                        bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } finally {
                        // ALWAYS close Image immediately to prevent ImageReader starvation
                        runCatching { image.close() }
                    }

                    if (latestGeneration.get() != sessionGen) return@setOnImageAvailableListener
                    val resolved = correlator.onImageAvailable(sessionGen, imgTimestampNs, bytes)
                    if (resolved != null) {
                        deliverCaptureResult(resolved.captureId, Result.success(resolved))
                    }
                }, handler)
            }

            synchronized(stateLock) {
                if (latestGeneration.get() != sessionGen) {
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
                        if (latestGeneration.get() != sessionGen) {
                            runCatching { session.close() }
                            return
                        }
                        val paramsToApply: ResolvedCameraRequestParams?
                        synchronized(stateLock) {
                            activeCaptureSession = session
                            paramsToApply = activeParams
                        }
                        if (paramsToApply == null) return
                        try {
                            submitRepeatingPreviewInternal(
                                sessionGen = sessionGen,
                                camera = camera,
                                session = session,
                                previewSurface = previewSurface,
                                raw = raw,
                                params = paramsToApply,
                                callbacks = callbacks,
                                handler = handler
                            )
                            callbacks.onPreviewStarted(sessionGen, cameraId, previewSize, jpegSize)
                        } catch (t: Throwable) {
                            callbacks.onCameraError(sessionGen, cameraId, "Failed to start preview: ${t.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (latestGeneration.get() != sessionGen) return
                        callbacks.onCameraError(sessionGen, cameraId, "Camera capture session configuration failed.")
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            closeResourcesInternal()
            callbacks.onCameraError(sessionGen, cameraId, "Session setup failed: ${t.message}")
        }
    }

    override fun updateRepeatingRequest(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams
    ) {
        val handler = synchronized(stateLock) { workerHandler } ?: return
        handler.post {
            if (latestGeneration.get() != sessionGeneration) return@post
            val camera: CameraDevice?
            val session: CameraCaptureSession?
            val surface: Surface?
            val raw: RawCameraCharacteristics?
            val callbacks: CameraSessionCallbacks?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) return@post
                activeParams = params
                camera = activeCameraDevice
                session = activeCaptureSession
                surface = activePreviewSurface
                raw = activeRaw
                callbacks = activeCallbacks
            }
            if (camera == null || session == null || surface == null || raw == null || callbacks == null) return@post
            runCatching {
                submitRepeatingPreviewInternal(
                    sessionGen = sessionGeneration,
                    camera = camera,
                    session = session,
                    previewSurface = surface,
                    raw = raw,
                    params = params,
                    callbacks = callbacks,
                    handler = handler
                )
            }.onFailure { err ->
                callbacks.onCameraError(sessionGeneration, activeCameraId.orEmpty(), "Preview update failed: ${err.message}")
            }
        }
    }

    override fun triggerTapToFocus(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams
    ) {
        val handler = synchronized(stateLock) { workerHandler } ?: return
        handler.post {
            if (latestGeneration.get() != sessionGeneration) return@post
            val camera: CameraDevice?
            val session: CameraCaptureSession?
            val surface: Surface?
            val raw: RawCameraCharacteristics?
            val callbacks: CameraSessionCallbacks?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) return@post
                activeParams = params
                camera = activeCameraDevice
                session = activeCaptureSession
                surface = activePreviewSurface
                raw = activeRaw
                callbacks = activeCallbacks
            }
            if (camera == null || session == null || surface == null || raw == null || callbacks == null) return@post
            runCatching {
                // 1. Update repeating preview request with AF/AE metering regions (AF_TRIGGER = IDLE)
                submitRepeatingPreviewInternal(
                    sessionGen = sessionGeneration,
                    camera = camera,
                    session = session,
                    previewSurface = surface,
                    raw = raw,
                    params = params,
                    callbacks = callbacks,
                    handler = handler
                )
                // 2. Submit single-shot AF_TRIGGER_START
                val triggerBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    applyResolvedParams(this, params, raw)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                session.capture(triggerBuilder.build(), null, handler)
            }
        }
    }

    private fun submitRepeatingPreviewInternal(
        sessionGen: Long,
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewSurface: Surface,
        raw: RawCameraCharacteristics,
        params: ResolvedCameraRequestParams,
        callbacks: CameraSessionCallbacks,
        handler: Handler
    ) {
        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            applyResolvedParams(this, params, raw)
            set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }
        session.setRepeatingRequest(
            reqBuilder.build(),
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (latestGeneration.get() != sessionGen) return
                    val now = System.currentTimeMillis()
                    val prev = lastTelemetryEmitMs.get()
                    if (now - prev >= 250L && lastTelemetryEmitMs.compareAndSet(prev, now)) {
                        callbacks.onPreviewTelemetry(sessionGen, extractCaptureSnapshot(result))
                    }
                }
            },
            handler
        )
    }

    override fun captureStill(
        sessionGeneration: Long,
        jpegOrientation: Int,
        params: ResolvedCameraRequestParams,
        onComplete: (Result<StillCaptureOutput>) -> Unit
    ) {
        if (!captureInFlight.compareAndSet(false, true)) {
            onComplete(Result.failure(IllegalStateException("Capture already in progress.")))
            return
        }
        val handler = ensureHandler()
        handler.post {
            if (latestGeneration.get() != sessionGeneration) {
                captureInFlight.set(false)
                onComplete(Result.failure(IllegalStateException("Camera session changed before capture started.")))
                return@post
            }

            val device: CameraDevice?
            val session: CameraCaptureSession?
            val reader: ImageReader?
            val raw: RawCameraCharacteristics?
            val jpegSize: SizeInfo?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) {
                    captureInFlight.set(false)
                    onComplete(Result.failure(IllegalStateException("Stale camera session generation.")))
                    return@post
                }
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

            val captureId = captureIdCounter.incrementAndGet()
            completionCallbacks[captureId] = onComplete
            correlator.registerCapture(
                captureId = captureId,
                sessionGeneration = sessionGeneration,
                width = jpegSize.width,
                height = jpegSize.height,
                jpegOrientation = jpegOrientation
            )

            // Timeout scales slightly with long shutter speeds (at least 8s, up to shutter + 8s)
            val timeoutMs = ((params.sensorExposureTimeNs ?: 0L) / 1_000_000L + 8_000L).coerceIn(8_000L, 40_000L)
            handler.postDelayed({
                val timedOut = correlator.onTimeout(captureId)
                if (timedOut != null) {
                    deliverCaptureResult(captureId, timedOut)
                }
            }, timeoutMs)

            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyResolvedParams(this, params, raw)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    setTag(CaptureTag(sessionGeneration, captureId))
                }
                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            timestamp: Long,
                            frameNumber: Long
                        ) {
                            val tag = request.tag as? CaptureTag ?: return
                            if (latestGeneration.get() != tag.sessionGeneration) return
                            val resolved = correlator.onCaptureStarted(tag.sessionGeneration, tag.captureId, timestamp)
                            if (resolved != null) {
                                deliverCaptureResult(resolved.captureId, Result.success(resolved))
                            }
                        }

                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val tag = request.tag as? CaptureTag ?: return
                            if (latestGeneration.get() != tag.sessionGeneration) return
                            val snap = extractCaptureSnapshot(result)
                            val resolved = correlator.onCaptureCompleted(
                                sessionGeneration = tag.sessionGeneration,
                                captureId = tag.captureId,
                                sensorTimestampNs = snap.sensorTimestampNs,
                                snapshot = snap
                            )
                            if (resolved != null) {
                                deliverCaptureResult(resolved.captureId, Result.success(resolved))
                            }
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            val tag = request.tag as? CaptureTag ?: return
                            if (correlator.failCapture(tag.captureId)) {
                                deliverCaptureResult(
                                    tag.captureId,
                                    Result.failure(IllegalStateException("Capture failed (reason=${failure.reason})."))
                                )
                            }
                        }
                    },
                    handler
                )
            } catch (t: Throwable) {
                if (correlator.failCapture(captureId)) {
                    deliverCaptureResult(captureId, Result.failure(t))
                }
            }
        }
    }

    private fun deliverCaptureResult(captureId: Long, result: Result<StillCaptureOutput>) {
        val cb = completionCallbacks.remove(captureId) ?: return
        captureInFlight.set(false)
        cb(result)
    }

    /**
     * Strictly asynchronous session close — ZERO main-thread blocking!
     * Increments/advances generation immediately so late callbacks are rejected synchronously,
     * then closes CameraCaptureSession, CameraDevice, ImageReader, and Surface FIFO on workerHandler.
     */
    override fun closeSessionAsync(sessionGeneration: Long?) {
        if (sessionGeneration != null) {
            latestGeneration.updateAndGet { cur -> maxOf(cur, sessionGeneration) }
        } else {
            latestGeneration.incrementAndGet()
        }
        val handler = synchronized(stateLock) { workerHandler }
        if (handler != null && workerThread?.isAlive == true) {
            handler.post { closeResourcesInternal() }
        } else {
            closeResourcesInternal()
        }
    }

    override fun shutdown() {
        latestGeneration.incrementAndGet()
        val handler: Handler?
        val threadToQuit: HandlerThread?
        synchronized(stateLock) {
            handler = workerHandler
            threadToQuit = workerThread
            workerHandler = null
            workerThread = null
        }
        if (handler != null && threadToQuit?.isAlive == true) {
            handler.post {
                closeResourcesInternal()
                threadToQuit.quitSafely()
            }
        } else {
            closeResourcesInternal()
            threadToQuit?.quitSafely()
        }
    }

    private fun closeResourcesInternal() {
        val cancelledIds = correlator.clearAll()
        for (cid in cancelledIds) {
            deliverCaptureResult(cid, Result.failure(IllegalStateException("Camera session closed during capture.")))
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

    private fun applyResolvedParams(
        builder: CaptureRequest.Builder,
        params: ResolvedCameraRequestParams,
        raw: RawCameraCharacteristics
    ) {
        runCatching { builder.set(CaptureRequest.CONTROL_MODE, params.controlMode) }

        // Exposure & ISO
        params.aeMode?.let { mode ->
            runCatching { builder.set(CaptureRequest.CONTROL_AE_MODE, mode) }
        }
        params.aeLock?.let { lock ->
            if (raw.aeLockAvailable == true) {
                runCatching { builder.set(CaptureRequest.CONTROL_AE_LOCK, lock) }
            }
        }
        params.aeExposureCompensation?.let { ev ->
            if (raw.aeCompensationRange != null) {
                runCatching { builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev) }
            }
        }
        if (params.aeMode == Camera2Constants.CONTROL_AE_MODE_OFF) {
            params.sensorExposureTimeNs?.let { ns ->
                runCatching { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns) }
            }
            params.sensorSensitivityIso?.let { iso ->
                runCatching { builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso) }
            }
            params.sensorFrameDurationNs?.let { dur ->
                runCatching { builder.set(CaptureRequest.SENSOR_FRAME_DURATION, dur) }
            }
            params.postRawSensitivityBoost?.let { boost ->
                runCatching { builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost) }
            }
        }

        // Focus & Metering Regions
        params.afMode?.let { mode ->
            runCatching { builder.set(CaptureRequest.CONTROL_AF_MODE, mode) }
        }
        if (params.afMode == Camera2Constants.CONTROL_AF_MODE_OFF) {
            params.lensFocusDistanceDiopters?.let { dist ->
                runCatching { builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, dist) }
            }
        }
        params.afMeteringRect?.let { r ->
            if ((raw.maxRegionsAf ?: 0) > 0) {
                val mr = MeteringRectangle(r.left, r.top, (r.right - r.left).coerceAtLeast(1), (r.bottom - r.top).coerceAtLeast(1), r.weight)
                runCatching { builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr)) }
            }
        }
        params.aeMeteringRect?.let { r ->
            if ((raw.maxRegionsAe ?: 0) > 0 && params.aeMode != Camera2Constants.CONTROL_AE_MODE_OFF) {
                val mr = MeteringRectangle(r.left, r.top, (r.right - r.left).coerceAtLeast(1), (r.bottom - r.top).coerceAtLeast(1), r.weight)
                runCatching { builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr)) }
            }
        }

        // White Balance & Color Correction
        params.awbMode?.let { mode ->
            runCatching { builder.set(CaptureRequest.CONTROL_AWB_MODE, mode) }
        }
        params.awbLock?.let { lock ->
            if (raw.awbLockAvailable == true) {
                runCatching { builder.set(CaptureRequest.CONTROL_AWB_LOCK, lock) }
            }
        }
        params.colorCorrectionMode?.let { ccMode ->
            runCatching { builder.set(CaptureRequest.COLOR_CORRECTION_MODE, ccMode) }
        }
        params.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }?.let { g ->
            runCatching {
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[2], g[3]))
            }
        }
        params.colorCorrectionTransformMatrix3x3?.takeIf { it.size == 9 }?.let { m ->
            runCatching {
                val rationals = Array(9) { idx -> Rational((m[idx] * 1000f).roundToInt(), 1000) }
                builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, ColorSpaceTransform(rationals))
            }
        }

        // Zoom Ratio (API 30+ CONTROL_ZOOM_RATIO; API 26–29 SCALER_CROP_REGION fallback for zoom >= 1.0)
        params.zoomRatio?.let { ratio ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                Camera2Constants.KEY_CONTROL_ZOOM_RATIO in raw.availableRequestKeyNames
            ) {
                runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio) }
            } else if (ratio >= 1.0f && raw.activeArraySize != null) {
                val active = raw.activeArraySize
                val cropW = (active.width / ratio).roundToInt().coerceAtLeast(2)
                val cropH = (active.height / ratio).roundToInt().coerceAtLeast(2)
                val left = active.left + (active.width - cropW) / 2
                val top = active.top + (active.height - cropH) / 2
                runCatching { builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH)) }
            }
        }
    }

    private fun extractCaptureSnapshot(result: TotalCaptureResult): CaptureResultSnapshot {
        val gains = runCatching { result.get(CaptureResult.COLOR_CORRECTION_GAINS) }.getOrNull()?.let { g ->
            listOf(g.red, g.greenEven, g.greenOdd, g.blue)
        }
        val activePhys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) }.getOrNull()
        } else {
            null
        }
        val zoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { result.get(CaptureResult.CONTROL_ZOOM_RATIO) }.getOrNull()
        } else {
            null
        }
        return CaptureResultSnapshot(
            sensorTimestampNs = runCatching { result.get(CaptureResult.SENSOR_TIMESTAMP) }.getOrNull(),
            sensorExposureTimeNs = runCatching { result.get(CaptureResult.SENSOR_EXPOSURE_TIME) }.getOrNull(),
            sensorSensitivityIso = runCatching { result.get(CaptureResult.SENSOR_SENSITIVITY) }.getOrNull(),
            sensorFrameDurationNs = runCatching { result.get(CaptureResult.SENSOR_FRAME_DURATION) }.getOrNull(),
            postRawSensitivityBoost = runCatching { result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) }.getOrNull(),
            lensFocusDistanceDiopters = runCatching { result.get(CaptureResult.LENS_FOCUS_DISTANCE) }.getOrNull(),
            aeMode = runCatching { result.get(CaptureResult.CONTROL_AE_MODE) }.getOrNull()?.let { CameraCapabilityEvaluator.aeModeName(it) },
            aeState = aeStateName(runCatching { result.get(CaptureResult.CONTROL_AE_STATE) }.getOrNull()),
            aeLock = runCatching { result.get(CaptureResult.CONTROL_AE_LOCK) }.getOrNull(),
            aeExposureCompensation = runCatching { result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) }.getOrNull(),
            afMode = runCatching { result.get(CaptureResult.CONTROL_AF_MODE) }.getOrNull()?.let { CameraCapabilityEvaluator.afModeName(it) },
            afState = afStateName(runCatching { result.get(CaptureResult.CONTROL_AF_STATE) }.getOrNull()),
            awbMode = runCatching { result.get(CaptureResult.CONTROL_AWB_MODE) }.getOrNull()?.let { CameraCapabilityEvaluator.awbModeName(it) },
            awbState = awbStateName(runCatching { result.get(CaptureResult.CONTROL_AWB_STATE) }.getOrNull()),
            awbLock = runCatching { result.get(CaptureResult.CONTROL_AWB_LOCK) }.getOrNull(),
            colorCorrectionMode = colorCorrectionModeName(runCatching { result.get(CaptureResult.COLOR_CORRECTION_MODE) }.getOrNull()),
            colorCorrectionGainsRgbg = gains,
            activePhysicalCameraId = activePhys,
            zoomRatio = zoomRatio,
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

        fun colorCorrectionModeName(code: Int?): String? = when (code) {
            null -> null
            CaptureResult.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX -> "TRANSFORM_MATRIX"
            CaptureResult.COLOR_CORRECTION_MODE_FAST -> "FAST"
            CaptureResult.COLOR_CORRECTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
            else -> "CC_MODE_$code"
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
