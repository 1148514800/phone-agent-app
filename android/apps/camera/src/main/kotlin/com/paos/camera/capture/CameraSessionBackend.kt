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
import com.paos.camera.ai.AnalysisFrameProcessor
import com.paos.camera.ai.CapturedAnalysisFrame
import com.paos.camera.ai.SceneFingerprint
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
import kotlin.math.abs
import kotlin.math.roundToInt

interface CameraSessionCallbacks {
    fun onPreviewStarted(sessionGeneration: Long, cameraId: String, previewSize: SizeInfo, jpegSize: SizeInfo)
    fun onPreviewTelemetry(sessionGeneration: Long, snapshot: CaptureResultSnapshot)
    fun onRequestUpdateFailed(sessionGeneration: Long, requestVersion: Long, message: String) {}
    fun onCameraError(sessionGeneration: Long, cameraId: String, message: String)
    fun onCameraDisconnected(sessionGeneration: Long, cameraId: String)
}

/**
 * Replaceable Camera2 hardware session backend so Camera2Controller can run against
 * real Android Camera2 hardware on Xiaomi 15 Pro OR a deterministic FakeCameraBackend in tests.
 *
 * Phase 0.2.1 contract:
 * - Every session open carries a monotonic `sessionGeneration` echoed in every callback.
 * - Every parameter update carries a monotonic `requestVersion` tagged onto the repeating CaptureRequest
 *   and echoed in [CaptureResultSnapshot.requestVersion] so stale frames never verify new parameters.
 * - High-frequency `updateRepeatingRequest` calls coalesce to the latest parameters with zero queue buildup.
 * - `closeSessionAsync()` is strictly asynchronous (ZERO main-thread blocking).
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
        callbacks: CameraSessionCallbacks,
        requestVersion: Long = 0L
    )

    fun updateRepeatingRequest(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams,
        requestVersion: Long = 0L
    )

    fun triggerTapToFocus(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams,
        requestVersion: Long = 0L
    )

    fun captureStill(
        sessionGeneration: Long,
        jpegOrientation: Int,
        params: ResolvedCameraRequestParams,
        onComplete: (Result<StillCaptureOutput>) -> Unit
    )

    /**
     * Phase 0.3: Captures ONE full-frame preview-resolution upright JPEG + 16x12 SceneFingerprint
     * strictly in memory (zero MediaStore writes, zero Camera2 session rebuild) on explicit user click.
     */
    fun captureAnalysisFrame(
        sessionGeneration: Long,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        zoomRatio: Float,
        activePhysicalCameraId: String?,
        analysisId: Long,
        maxLongEdgePx: Int = AnalysisFrameProcessor.DEFAULT_MAX_LONG_EDGE_PX,
        jpegQuality: Int = AnalysisFrameProcessor.DEFAULT_JPEG_QUALITY,
        onComplete: (Result<CapturedAnalysisFrame>) -> Unit
    ) {
        onComplete(Result.failure(UnsupportedOperationException("Analysis frame capture not supported by this backend.")))
    }

    /**
     * Phase 0.3: Lightweight single-frame 16x12 upright Y-plane scene fingerprint captured right before
     * auto-applying an async cloud strategy to detect major framing/scene changes (pure math, <1ms).
     */
    fun captureLiveSceneFingerprint(
        sessionGeneration: Long,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        onComplete: (SceneFingerprint?) -> Unit
    ) {
        onComplete(null)
    }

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

    private data class PreviewRequestTag(
        val sessionGeneration: Long,
        val requestVersion: Long
    )

    private data class PendingRepeatingUpdate(
        val sessionGeneration: Long,
        val requestVersion: Long,
        val params: ResolvedCameraRequestParams
    )

    private data class LumaSample(
        val sensorTimestampNs: Long,
        val luma01: Float,
        val sampledAtMs: Long
    )

    private data class PendingAnalysisCapture(
        val sessionGeneration: Long,
        val cameraId: String,
        val sensorOrientation: Int,
        val displayRotationDegrees: Int,
        val isFrontFacing: Boolean,
        val zoomRatio: Float,
        val activePhysicalCameraId: String?,
        val analysisId: Long,
        val maxLongEdgePx: Int,
        val jpegQuality: Int,
        val requestedAtNano: Long,
        val onComplete: (Result<CapturedAnalysisFrame>) -> Unit
    ) {
        var result: CaptureResultSnapshot? = null
        val frames = linkedMapOf<Long, AnalysisPixels>()
    }

    private data class AnalysisPixels(val data: ByteArray, val w: Int, val h: Int, val fp: SceneFingerprint,
        val nano: Long, val wall: Long)

    // Both callbacks run on the camera handler. Pair by SENSOR_TIMESTAMP in either arrival order.
    private fun matchAnalysis(p: PendingAnalysisCapture) {
        val metadata = p.result ?: return
        val timestamp = metadata.sensorTimestampNs ?: return
        val pixels = p.frames[timestamp] ?: return
        synchronized(lumaLock) {
            if (pendingAnalysisCapture !== p) return
            pendingAnalysisCapture = null
        }
        p.frames.clear()
        java.util.concurrent.ForkJoinPool.commonPool().execute {
            p.onComplete(runCatching {
                check(latestGeneration.get() == p.sessionGeneration)
                val jpeg = AnalysisFrameProcessor.encodeNv21(pixels.data, pixels.w, pixels.h, pixels.fp,
                    p.sensorOrientation, p.displayRotationDegrees, p.isFrontFacing, p.maxLongEdgePx, p.jpegQuality)
                CapturedAnalysisFrame(jpeg.jpegBytes, jpeg.imageWidth, jpeg.imageHeight, pixels.w, pixels.h,
                    jpeg.jpegQuality, p.sessionGeneration, p.cameraId, metadata.activePhysicalCameraId,
                    metadata.zoomRatio ?: p.zoomRatio, p.sensorOrientation, p.displayRotationDegrees,
                    p.isFrontFacing, timestamp, pixels.wall, metadata, pixels.fp,
                    (pixels.nano - p.requestedAtNano) / 1_000_000, (System.nanoTime() - pixels.nano) / 1_000_000,
                    analysisId = p.analysisId)
            })
        }
    }

    private data class PendingFingerprintCapture(
        val sessionGeneration: Long,
        val sensorOrientation: Int,
        val displayRotationDegrees: Int,
        val isFrontFacing: Boolean,
        val onComplete: (SceneFingerprint?) -> Unit,
        var timestamp: Long? = null,
        val frames: MutableMap<Long, SceneFingerprint> = linkedMapOf()
    )

    // Image and result callbacks share the worker handler but may arrive in either order.
    private fun matchFingerprint(p: PendingFingerprintCapture) {
        val fp = p.frames[p.timestamp ?: return] ?: return
        synchronized(lumaLock) {
            if (pendingFingerprintCapture !== p) return
            pendingFingerprintCapture = null
        }
        p.onComplete(fp)
    }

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
    private var activeRequestVersion: Long = 0L
    private var activeCameraDevice: CameraDevice? = null
    private var activeCaptureSession: CameraCaptureSession? = null
    private var activePreviewSurface: Surface? = null
    private var activeImageReader: ImageReader? = null
    private var activeLumaImageReader: ImageReader? = null
    private var activeCallbacks: CameraSessionCallbacks? = null
    private var cachedAePriorityRequestKey: CaptureRequest.Key<Int>? = null
    private var cachedAePriorityResultKey: CaptureResult.Key<Int>? = null

    private var pendingRepeatingUpdate: PendingRepeatingUpdate? = null
    private val repeatingDrainScheduled = AtomicBoolean(false)

    private val lumaLock = Any()
    private val lumaRing = ArrayDeque<LumaSample>(10)
    private var pendingAnalysisCapture: PendingAnalysisCapture? = null
    private var pendingFingerprintCapture: PendingFingerprintCapture? = null
    private val lastLumaSampleMs = AtomicLong(0L)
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
        callbacks: CameraSessionCallbacks,
        requestVersion: Long
    ) {
        // Monotonic update: never allow a preempted older openSession() call to overwrite a newer sessionGeneration!
        val acceptedGen = latestGeneration.updateAndGet { cur -> maxOf(cur, sessionGeneration) }
        if (acceptedGen != sessionGeneration) return
        val handler = ensureHandler()
        handler.post {
            if (latestGeneration.get() != sessionGeneration) return@post
            closeResourcesInternal()

            if (surfaceTexture == null) {
                callbacks.onCameraError(sessionGeneration, cameraId, "Preview surface is not ready.")
                return@post
            }

            // Look up standard API 36+ AE priority keys once per opened session (zero per-frame IPC)
            val aePriorityKeys = lookupAePriorityKeys(cameraId)

            synchronized(stateLock) {
                activeGen = sessionGeneration
                activeCameraId = cameraId
                activeRaw = rawCharacteristics
                activePreviewSize = previewSize
                activeJpegSize = jpegSize
                activeParams = initialParams
                activeRequestVersion = requestVersion
                activeCallbacks = callbacks
                cachedAePriorityRequestKey = aePriorityKeys.first
                cachedAePriorityResultKey = aePriorityKeys.second
                pendingRepeatingUpdate = null
            }
            synchronized(lumaLock) {
                lumaRing.clear()
                pendingAnalysisCapture = null
                pendingFingerprintCapture = null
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

            // Phase 0.3: Full-aspect-ratio preview-resolution YUV_420_888 ImageReader shared cleanly by:
            // (1) on-demand single-shot AI full-frame capture (768px Q82 upright JPEG, zero session rebuild!)
            // (2) fast <0.3ms live 16x12 scene fingerprint check before applying async AI strategy
            // (3) zero-allocation 64-byte strided luma feedback correlated by SENSOR_TIMESTAMP!
            val analysisYuvSize = AnalysisFrameProcessor.selectAnalysisYuvSize(raw, previewSize)
            val lumaReader = if (analysisYuvSize != null && (raw.maxNumOutputProc ?: 0) >= 2) {
                runCatching {
                    ImageReader.newInstance(
                        analysisYuvSize.width,
                        analysisYuvSize.height,
                        ImageFormat.YUV_420_888,
                        3
                    ).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = try {
                                if (pendingAnalysisCapture != null || pendingFingerprintCapture != null)
                                    reader.acquireNextImage() else reader.acquireLatestImage()
                            } catch (_: Throwable) {
                                null
                            } ?: return@setOnImageAvailableListener
                            try {
                                if (latestGeneration.get() != sessionGen) return@setOnImageAvailableListener
                                val frameTsNs = img.timestamp
                                val yPlane = img.planes[0]

                                val pending = synchronized(lumaLock) { pendingAnalysisCapture }
                                if (pending != null && pending.sessionGeneration == sessionGen && frameTsNs > 0 &&
                                    (pending.result == null || pending.result?.sensorTimestampNs == frameTsNs)) {
                                    val nano = System.nanoTime()
                                    val fp = AnalysisFrameProcessor.computeSceneFingerprintFromYPlane(
                                        yPlane.buffer, img.width, img.height, yPlane.rowStride, yPlane.pixelStride,
                                        pending.sensorOrientation, pending.displayRotationDegrees, pending.isFrontFacing)
                                    if (fp != null) {
                                        if (pending.frames.size >= 3) pending.frames.remove(pending.frames.keys.first())
                                        pending.frames[frameTsNs] = AnalysisPixels(AnalysisFrameProcessor.yuv420888ToNv21(img),
                                            img.width, img.height, fp, nano, System.currentTimeMillis())
                                        matchAnalysis(pending)
                                    }
                                }

                                // 2. Serve pending lightweight live scene-fingerprint check (<0.3ms, zero Bitmap!)
                                val pendingFp = synchronized(lumaLock) {
                                    pendingFingerprintCapture?.takeIf { it.sessionGeneration == sessionGen }
                                }
                                if (pendingFp != null) {
                                    val fp = runCatching {
                                        AnalysisFrameProcessor.computeSceneFingerprintFromYPlane(
                                            yBuf = yPlane.buffer,
                                            width = img.width,
                                            height = img.height,
                                            rowStride = yPlane.rowStride,
                                            pixelStride = yPlane.pixelStride,
                                            sensorOrientation = pendingFp.sensorOrientation,
                                            displayRotationDegrees = pendingFp.displayRotationDegrees,
                                            isFrontFacing = pendingFp.isFrontFacing
                                        )
                                    }.getOrNull()
                                    if (fp != null && frameTsNs > 0) {
                                        val frames = pendingFp.frames
                                        if (frames.size >= 4) frames.remove(frames.keys.first())
                                        frames[frameTsNs] = fp
                                        matchFingerprint(pendingFp)
                                    }
                                }

                                // 3. Zero-allocation 64-byte center-weighted luma sample tagged with frame SENSOR_TIMESTAMP
                                val now = System.currentTimeMillis()
                                val prev = lastLumaSampleMs.get()
                                if (now - prev >= 120L && lastLumaSampleMs.compareAndSet(prev, now)) {
                                    val luma = AnalysisFrameProcessor.sampleCenterWeightedLuma01FromBuffer(
                                        yBuf = yPlane.buffer,
                                        width = img.width,
                                        height = img.height,
                                        rowStride = yPlane.rowStride,
                                        pixelStride = yPlane.pixelStride
                                    )
                                    if (luma != null) {
                                        recordLumaSample(LumaSample(frameTsNs, luma, now))
                                    }
                                }
                            } catch (_: Throwable) {
                                // Ignore transient frame read failure
                            } finally {
                                runCatching { img.close() }
                            }
                        }, handler)
                    }
                }.getOrNull()
            } else {
                null
            }

            synchronized(stateLock) {
                if (latestGeneration.get() != sessionGen) {
                    runCatching { previewSurface.release() }
                    runCatching { imageReader.close() }
                    runCatching { lumaReader?.close() }
                    return
                }
                activePreviewSurface = previewSurface
                activeImageReader = imageReader
                activeLumaImageReader = lumaReader
            }

            val outputSurfaces = buildList {
                add(previewSurface)
                add(imageReader.surface)
                if (lumaReader != null) add(lumaReader.surface)
            }

            camera.createCaptureSession(
                outputSurfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (latestGeneration.get() != sessionGen) {
                            runCatching { session.close() }
                            return
                        }
                        val paramsToApply: ResolvedCameraRequestParams?
                        val reqVer: Long
                        synchronized(stateLock) {
                            activeCaptureSession = session
                            paramsToApply = activeParams
                            reqVer = activeRequestVersion
                        }
                        if (paramsToApply == null) return
                        try {
                            submitRepeatingPreviewInternal(
                                sessionGen = sessionGen,
                                requestVersion = reqVer,
                                camera = camera,
                                session = session,
                                previewSurface = previewSurface,
                                lumaSurface = lumaReader?.surface,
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
        params: ResolvedCameraRequestParams,
        requestVersion: Long
    ) {
        val handler: Handler
        synchronized(stateLock) {
            handler = workerHandler ?: return
            pendingRepeatingUpdate = PendingRepeatingUpdate(sessionGeneration, requestVersion, params)
        }
        // Coalesce rapid slider updates so only the latest parameter bundle hits Camera2 HAL (zero queue backlog!)
        if (!repeatingDrainScheduled.compareAndSet(false, true)) return
        handler.post {
            repeatingDrainScheduled.set(false)
            val update: PendingRepeatingUpdate?
            val camera: CameraDevice?
            val session: CameraCaptureSession?
            val surface: Surface?
            val lumaSurface: Surface?
            val raw: RawCameraCharacteristics?
            val callbacks: CameraSessionCallbacks?
            synchronized(stateLock) {
                update = pendingRepeatingUpdate
                pendingRepeatingUpdate = null
                if (update == null || latestGeneration.get() != update.sessionGeneration || activeGen != update.sessionGeneration) {
                    return@post
                }
                activeParams = update.params
                activeRequestVersion = update.requestVersion
                camera = activeCameraDevice
                session = activeCaptureSession
                surface = activePreviewSurface
                lumaSurface = activeLumaImageReader?.surface
                raw = activeRaw
                callbacks = activeCallbacks
            }
            val u = update ?: return@post
            if (camera == null || session == null || surface == null || raw == null || callbacks == null) {
                return@post
            }
            runCatching {
                submitRepeatingPreviewInternal(
                    sessionGen = u.sessionGeneration,
                    requestVersion = u.requestVersion,
                    camera = camera,
                    session = session,
                    previewSurface = surface,
                    lumaSurface = lumaSurface,
                    raw = raw,
                    params = u.params,
                    callbacks = callbacks,
                    handler = handler
                )
            }.onFailure { err ->
                callbacks.onRequestUpdateFailed(
                    u.sessionGeneration,
                    u.requestVersion,
                    "Preview update failed: ${err.message ?: err::class.java.simpleName}"
                )
            }
        }
    }

    override fun triggerTapToFocus(
        sessionGeneration: Long,
        params: ResolvedCameraRequestParams,
        requestVersion: Long
    ) {
        val handler = synchronized(stateLock) { workerHandler } ?: return
        handler.post {
            if (latestGeneration.get() != sessionGeneration) return@post
            val camera: CameraDevice?
            val session: CameraCaptureSession?
            val surface: Surface?
            val lumaSurface: Surface?
            val raw: RawCameraCharacteristics?
            val callbacks: CameraSessionCallbacks?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) return@post
                activeParams = params
                activeRequestVersion = requestVersion
                pendingRepeatingUpdate = null
                camera = activeCameraDevice
                session = activeCaptureSession
                surface = activePreviewSurface
                lumaSurface = activeLumaImageReader?.surface
                raw = activeRaw
                callbacks = activeCallbacks
            }
            if (camera == null || session == null || surface == null || raw == null || callbacks == null) return@post
            runCatching {
                // 1. Update repeating preview request with AF/AE metering regions (AF_TRIGGER = IDLE)
                submitRepeatingPreviewInternal(
                    sessionGen = sessionGeneration,
                    requestVersion = requestVersion,
                    camera = camera,
                    session = session,
                    previewSurface = surface,
                    lumaSurface = lumaSurface,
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
                    setTag(PreviewRequestTag(sessionGeneration, requestVersion))
                }
                session.capture(triggerBuilder.build(), null, handler)
            }.onFailure { err ->
                callbacks.onRequestUpdateFailed(
                    sessionGeneration,
                    requestVersion,
                    "Tap-to-focus failed: ${err.message ?: err::class.java.simpleName}"
                )
            }
        }
    }

    private fun submitRepeatingPreviewInternal(
        sessionGen: Long,
        requestVersion: Long,
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewSurface: Surface,
        lumaSurface: Surface?,
        raw: RawCameraCharacteristics,
        params: ResolvedCameraRequestParams,
        callbacks: CameraSessionCallbacks,
        handler: Handler
    ) {
        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            if (params.requiresLumaFeedback && lumaSurface != null) {
                addTarget(lumaSurface)
            }
            applyResolvedParams(this, params, raw)
            set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            setTag(PreviewRequestTag(sessionGen, requestVersion))
        }
        lastTelemetryEmitMs.set(0L)
        val submittedAt = android.os.SystemClock.elapsedRealtime()
        session.setRepeatingRequest(
            reqBuilder.build(),
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (latestGeneration.get() != sessionGen) return
                    val tag = request.tag as? PreviewRequestTag
                    val reqVer = tag?.requestVersion ?: requestVersion
                    if (reqVer != activeRequestVersion) return
                    val now = System.currentTimeMillis()
                    val prev = lastTelemetryEmitMs.get()
                    // Catch early AF/AE convergence, then return to the normal preview rate.
                    val minInterval = when {
                        android.os.SystemClock.elapsedRealtime() - submittedAt < 500 -> 65L
                        params.requiresLumaFeedback -> 180L
                        else -> 220L
                    }
                    if (now - prev >= minInterval && lastTelemetryEmitMs.compareAndSet(prev, now)) {
                        val resultTsNs = runCatching { result.get(CaptureResult.SENSOR_TIMESTAMP) }.getOrNull()
                        val matchedLuma = if (params.requiresLumaFeedback) {
                            matchLumaSampleForTimestamp(resultTsNs, now)
                        } else {
                            null
                        }
                        val snap = extractCaptureSnapshot(
                            result = result,
                            requestVersion = reqVer,
                            measuredLuma01 = matchedLuma?.luma01,
                            lumaTimestampNs = matchedLuma?.sensorTimestampNs
                        )
                        callbacks.onPreviewTelemetry(sessionGen, snap)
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
        val handler = ensureHandler()
        val requestedAtNano = System.nanoTime()
        handler.post {
            if (latestGeneration.get() != sessionGeneration) {
                onComplete(Result.failure(IllegalStateException("Camera session changed before analysis frame capture.")))
                return@post
            }
            val device: CameraDevice?
            val session: CameraCaptureSession?
            val previewSurface: Surface?
            val yuvSurface: Surface?
            val raw: RawCameraCharacteristics?
            val params: ResolvedCameraRequestParams?
            val cameraId: String?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) {
                    onComplete(Result.failure(IllegalStateException("Stale camera session generation.")))
                    return@post
                }
                device = activeCameraDevice
                session = activeCaptureSession
                previewSurface = activePreviewSurface
                yuvSurface = activeLumaImageReader?.surface
                raw = activeRaw
                params = activeParams
                cameraId = activeCameraId
            }
            if (device == null || session == null || previewSurface == null || yuvSurface == null || raw == null || params == null || cameraId == null) {
                onComplete(Result.failure(IllegalStateException("Preview analysis stream is not ready.")))
                return@post
            }

            val pending = PendingAnalysisCapture(
                sessionGeneration = sessionGeneration,
                cameraId = cameraId,
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = displayRotationDegrees,
                isFrontFacing = isFrontFacing,
                zoomRatio = zoomRatio,
                activePhysicalCameraId = activePhysicalCameraId,
                analysisId = analysisId,
                maxLongEdgePx = maxLongEdgePx,
                jpegQuality = jpegQuality,
                requestedAtNano = requestedAtNano,
                onComplete = onComplete
            )
            val replaced = synchronized(lumaLock) {
                val prev = pendingAnalysisCapture
                pendingAnalysisCapture = pending
                prev
            }
            replaced?.onComplete?.invoke(Result.failure(IllegalStateException("Superseded by newer AI analysis capture.")))

            handler.postDelayed({
                val timedOut = synchronized(lumaLock) {
                    if (pendingAnalysisCapture === pending) {
                        pendingAnalysisCapture = null
                        pending
                    } else {
                        null
                    }
                }
                timedOut?.onComplete?.invoke(Result.failure(IllegalStateException("Timed out waiting for analysis preview frame.")))
            }, 2500L)

            try {
                // Single-shot TEMPLATE_PREVIEW targeting preview + YUV analysis reader -> ZERO session rebuild, ZERO still stall!
                val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    addTarget(yuvSurface)
                    applyResolvedParams(this, params, raw)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                }
                reqBuilder.setTag(analysisId)
                val version = activeRequestVersion
                session.capture(reqBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        if (request.tag != analysisId || latestGeneration.get() != sessionGeneration ||
                            synchronized(lumaLock) { pendingAnalysisCapture !== pending }) return
                        pending.result = extractCaptureSnapshot(result, version)
                        matchAnalysis(pending)
                    }
                }, handler)
            } catch (t: Throwable) {
                val cleared = synchronized(lumaLock) {
                    if (pendingAnalysisCapture === pending) {
                        pendingAnalysisCapture = null
                        true
                    } else {
                        false
                    }
                }
                if (cleared) {
                    onComplete(Result.failure(t))
                }
            }
        }
    }

    override fun captureLiveSceneFingerprint(
        sessionGeneration: Long,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        onComplete: (SceneFingerprint?) -> Unit
    ) {
        val handler = synchronized(stateLock) { workerHandler } ?: run {
            onComplete(null)
            return
        }
        handler.post {
            if (latestGeneration.get() != sessionGeneration) {
                onComplete(null)
                return@post
            }
            val device: CameraDevice?
            val session: CameraCaptureSession?
            val previewSurface: Surface?
            val yuvSurface: Surface?
            val raw: RawCameraCharacteristics?
            val params: ResolvedCameraRequestParams?
            synchronized(stateLock) {
                if (activeGen != sessionGeneration) {
                    onComplete(null)
                    return@post
                }
                device = activeCameraDevice
                session = activeCaptureSession
                previewSurface = activePreviewSurface
                yuvSurface = activeLumaImageReader?.surface
                raw = activeRaw
                params = activeParams
            }
            if (device == null || session == null || previewSurface == null || yuvSurface == null || raw == null || params == null) {
                onComplete(null)
                return@post
            }

            val pending = PendingFingerprintCapture(
                sessionGeneration = sessionGeneration,
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = displayRotationDegrees,
                isFrontFacing = isFrontFacing,
                onComplete = onComplete
            )
            val replaced = synchronized(lumaLock) {
                val prev = pendingFingerprintCapture
                pendingFingerprintCapture = pending
                prev
            }
            replaced?.onComplete?.invoke(null)

            handler.postDelayed({
                val timedOut = synchronized(lumaLock) {
                    if (pendingFingerprintCapture === pending) {
                        pendingFingerprintCapture = null
                        pending
                    } else {
                        null
                    }
                }
                timedOut?.onComplete?.invoke(null)
            }, 900L)

            try {
                val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    addTarget(yuvSurface)
                    applyResolvedParams(this, params, raw)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                }
                session.capture(reqBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest,
                        result: TotalCaptureResult) {
                        pending.timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
                        matchFingerprint(pending)
                    }
                }, handler)
            } catch (_: Throwable) {
                val cleared = synchronized(lumaLock) {
                    if (pendingFingerprintCapture === pending) {
                        pendingFingerprintCapture = null
                        true
                    } else {
                        false
                    }
                }
                if (cleared) onComplete(null)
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
        val lumaReader: ImageReader?
        val surface: Surface?
        synchronized(stateLock) {
            session = activeCaptureSession
            device = activeCameraDevice
            reader = activeImageReader
            lumaReader = activeLumaImageReader
            surface = activePreviewSurface
            activeCaptureSession = null
            activeCameraDevice = null
            activeImageReader = null
            activeLumaImageReader = null
            activePreviewSurface = null
            pendingRepeatingUpdate = null
            cachedAePriorityRequestKey = null
            cachedAePriorityResultKey = null
        }
        val droppedAnalysis: PendingAnalysisCapture?
        val droppedFp: PendingFingerprintCapture?
        synchronized(lumaLock) {
            lumaRing.clear()
            droppedAnalysis = pendingAnalysisCapture
            pendingAnalysisCapture = null
            droppedFp = pendingFingerprintCapture
            pendingFingerprintCapture = null
        }
        droppedAnalysis?.onComplete?.invoke(Result.failure(IllegalStateException("Camera session closed during analysis capture.")))
        droppedFp?.onComplete?.invoke(null)
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { lumaReader?.close() }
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
        val aePrioKey = synchronized(stateLock) { cachedAePriorityRequestKey }
        if (aePrioKey != null && params.aePriorityMode != null) {
            runCatching { builder.set(aePrioKey, params.aePriorityMode) }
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
        } else if (params.aePriorityMode == Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY) {
            params.sensorExposureTimeNs?.let { ns ->
                runCatching { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns) }
            }
        } else if (params.aePriorityMode == Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY) {
            params.sensorSensitivityIso?.let { iso ->
                runCatching { builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso) }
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

        // Zoom Ratio (API 30+ CONTROL_ZOOM_RATIO; API 26–29 SCALER_CROP_REGION exact shared rect)
        params.zoomRatio?.let { ratio ->
            if (params.usesControlZoomRatio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio) }
            } else if (params.scalerCropFallbackActive && params.scalerCropRegion != null) {
                val r = params.scalerCropRegion
                runCatching { builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(r.left, r.top, r.right, r.bottom)) }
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

    @Suppress("UNCHECKED_CAST")
    private fun lookupAePriorityKeys(cameraId: String): Pair<CaptureRequest.Key<Int>?, CaptureResult.Key<Int>?> {
        return runCatching {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val reqKey = chars.availableCaptureRequestKeys
                .firstOrNull { it.name == Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE } as? CaptureRequest.Key<Int>
            val resKey = chars.availableCaptureResultKeys
                .firstOrNull { it.name == Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE } as? CaptureResult.Key<Int>
            reqKey to resKey
        }.getOrDefault(null to null)
    }

    private fun recordLumaSample(sample: LumaSample) {
        synchronized(lumaLock) {
            if (lumaRing.size >= 8) {
                lumaRing.removeFirst()
            }
            lumaRing.addLast(sample)
        }
    }

    /**
     * Correlates a TotalCaptureResult's SENSOR_TIMESTAMP with the closest YUV luma sample
     * within <= 250ms (preferring exact timestamp match). Returns null if no recent sample exists.
     */
    private fun matchLumaSampleForTimestamp(resultTimestampNs: Long?, nowMs: Long): LumaSample? {
        synchronized(lumaLock) {
            if (lumaRing.isEmpty()) return null
            if (resultTimestampNs != null && resultTimestampNs > 0L) {
                val exact = lumaRing.lastOrNull { it.sensorTimestampNs == resultTimestampNs }
                if (exact != null) return exact
                val nearest = lumaRing.minByOrNull { abs(it.sensorTimestampNs - resultTimestampNs) }
                if (nearest != null && abs(nearest.sensorTimestampNs - resultTimestampNs) <= 250_000_000L) {
                    return nearest
                }
            }
            return lumaRing.lastOrNull { nowMs - it.sampledAtMs <= 350L }
        }
    }

    private fun extractCaptureSnapshot(
        result: TotalCaptureResult,
        requestVersion: Long = 0L,
        measuredLuma01: Float? = null,
        lumaTimestampNs: Long? = null
    ): CaptureResultSnapshot {
        val gains = runCatching { result.get(CaptureResult.COLOR_CORRECTION_GAINS) }.getOrNull()?.let { g ->
            listOf(g.red, g.greenEven, g.greenOdd, g.blue)
        }
        val transform3x3 = runCatching { result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) }.getOrNull()?.let { ccm ->
            val elems = ArrayList<Float>(9)
            for (row in 0 until 3) {
                for (col in 0 until 3) {
                    val r = ccm.getElement(col, row)
                    val value = if (r.denominator != 0) r.numerator.toFloat() / r.denominator.toFloat() else 0f
                    elems.add(value)
                }
            }
            elems
        }
        val aePrioKey = synchronized(stateLock) { cachedAePriorityResultKey }
        val aePriorityName = aePrioKey?.let { key ->
            runCatching { result.get(key) }.getOrNull()?.let { CameraCapabilityEvaluator.aePriorityModeName(it) }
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
            aePriorityMode = aePriorityName,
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
            colorCorrectionTransform3x3 = transform3x3,
            activePhysicalCameraId = activePhys,
            zoomRatio = zoomRatio,
            requestVersion = requestVersion,
            measuredLuma01 = measuredLuma01,
            lumaTimestampNs = lumaTimestampNs,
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
