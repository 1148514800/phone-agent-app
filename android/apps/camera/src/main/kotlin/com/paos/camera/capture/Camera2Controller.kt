package com.paos.camera.capture

import android.graphics.SurfaceTexture
import com.paos.camera.BuildConfig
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
    val latestTelemetry: CaptureResultSnapshot? = null,
    val lastCapturedPhoto: CapturedPhotoInfo? = null,
    val lastStatusBanner: String? = null,
    val errorMessage: String? = null
) {
    val selectedCamera: CameraUnitReport?
        get() = availableCameras.firstOrNull { it.cameraId == selectedCameraId }
}

/**
 * StateFlow-driven Camera2 controller coordinating:
 * - Camera2 hardware capability scan (background IO dispatcher, never Main thread)
 * - Camera opening, switching, front/rear flipping, background release & foreground restore
 * - Single-flight JPEG still capture + MediaStore save + CaptureResult telemetry retention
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

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var attachedSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var rawCharacteristicsById: Map<String, RawCameraCharacteristics> = emptyMap()

    @Volatile
    private var requiresSurfaceTextureForBackend: Boolean = true

    fun setRequiresSurfaceTextureForTests(required: Boolean) {
        requiresSurfaceTextureForBackend = required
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
            backend.closeSession()
        }
    }

    fun scanCapabilities(autoOpenIfReady: Boolean = false) {
        _uiState.update { prev ->
            prev.copy(
                previewState = if (prev.hasCameraPermission && prev.previewState != CameraPreviewState.PREVIEWING) {
                    CameraPreviewState.SCANNING
                } else {
                    prev.previewState
                },
                errorMessage = null
            )
        }
        scope.launch {
            val report = CameraCapabilityEvaluator.scanDevice(characteristicsProvider, appVersion)
            val rawMap = linkedMapOf<String, RawCameraCharacteristics>()
            for (cam in report.cameras) {
                if (cam.queryError == null) {
                    runCatching { characteristicsProvider.readCameraCharacteristics(cam.cameraId) }
                        .getOrNull()
                        ?.let { rawMap[cam.cameraId] = it }
                }
            }
            rawCharacteristicsById = rawMap

            val openable = report.cameras.filter { it.queryError == null && it.isDirectlyOpenable }
            val currentSelected = _uiState.value.selectedCameraId
            val nextSelected = if (currentSelected != null && openable.any { it.cameraId == currentSelected }) {
                currentSelected
            } else {
                report.defaultCameraId ?: openable.firstOrNull()?.cameraId
            }

            _uiState.update { prev ->
                val nextState = when {
                    !prev.hasCameraPermission -> CameraPreviewState.PERMISSION_REQUIRED
                    openable.isEmpty() -> CameraPreviewState.NO_CAMERA
                    prev.previewState == CameraPreviewState.PREVIEWING && nextSelected == prev.selectedCameraId ->
                        CameraPreviewState.PREVIEWING
                    else -> CameraPreviewState.PAUSED
                }
                prev.copy(
                    deviceReport = report,
                    availableCameras = openable,
                    selectedCameraId = nextSelected,
                    previewState = nextState,
                    errorMessage = if (openable.isEmpty()) report.scanErrors.firstOrNull() else null
                )
            }

            if (autoOpenIfReady && openable.isNotEmpty() && _uiState.value.hasCameraPermission && isForeground) {
                openSelectedCameraIfReady()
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
        isForeground = false
        backend.closeSession()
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
        attachedSurfaceTexture = null
        backend.closeSession()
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
        if (state.selectedCameraId == cameraId && state.previewState == CameraPreviewState.PREVIEWING) return
        if (state.availableCameras.none { it.cameraId == cameraId }) return

        backend.closeSession()
        _uiState.update {
            it.copy(
                selectedCameraId = cameraId,
                latestTelemetry = null,
                errorMessage = null,
                isCapturing = false
            )
        }
        openSelectedCameraIfReady()
    }

    fun flipFrontBack() {
        val state = _uiState.value
        val current = state.selectedCamera ?: return
        val targetFacing = if (current.lensFacing == "FRONT") "BACK" else "FRONT"
        val candidates = state.availableCameras.filter { it.lensFacing == targetFacing }
        if (candidates.isEmpty()) return
        val preferred = CameraCapabilityEvaluator.selectDefaultCameraId(candidates) ?: candidates.first().cameraId
        selectCamera(preferred)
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

        val orientation = CameraCapabilityEvaluator.computeJpegOrientation(
            sensorOrientation = cam.sensorOrientation,
            deviceRotationDegrees = deviceRotationDegrees,
            isFrontFacing = cam.lensFacing == "FRONT"
        )
        _uiState.update {
            it.copy(
                isCapturing = true,
                previewState = CameraPreviewState.CAPTURING,
                lastStatusBanner = null,
                errorMessage = null
            )
        }

        backend.captureStill(orientation) { captureResult ->
            scope.launch {
                captureResult.fold(
                    onSuccess = { output ->
                        val saved = photoSaver.saveJpeg(output.jpegBytes)
                        saved.fold(
                            onSuccess = { photo ->
                                val info = CapturedPhotoInfo(
                                    uriString = photo.uriString,
                                    displayName = photo.displayName,
                                    width = output.width,
                                    height = output.height,
                                    jpegOrientation = output.jpegOrientation,
                                    cameraId = cam.cameraId,
                                    capturedAtIso = Instant.now().toString(),
                                    captureMetadata = output.captureMetadata ?: _uiState.value.latestTelemetry
                                )
                                _uiState.update { prev ->
                                    prev.copy(
                                        isCapturing = false,
                                        previewState = if (isForeground && prev.previewState == CameraPreviewState.CAPTURING) {
                                            CameraPreviewState.PREVIEWING
                                        } else {
                                            prev.previewState
                                        },
                                        lastCapturedPhoto = info,
                                        lastStatusBanner = "SAVED:${photo.displayName}",
                                        errorMessage = null
                                    )
                                }
                            },
                            onFailure = { err ->
                                _uiState.update { prev ->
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
        backend.shutdown()
        scope.cancel()
    }

    private fun openSelectedCameraIfReady() {
        val state = _uiState.value
        if (!isForeground || !state.hasCameraPermission) return
        val surface = attachedSurfaceTexture
        if (requiresSurfaceTextureForBackend && surface == null) return

        val cam = state.selectedCamera ?: run {
            _uiState.update { it.copy(previewState = CameraPreviewState.NO_CAMERA) }
            return
        }
        val raw = rawCharacteristicsById[cam.cameraId] ?: RawCameraCharacteristics(cam.cameraId)
        val jpegSize = cam.outputs?.recommendedStandardJpegSize ?: SizeInfo(1920, 1440)
        val previewSize = cam.outputs?.recommendedPreviewSize ?: SizeInfo(1280, 960)

        _uiState.update {
            it.copy(
                previewState = CameraPreviewState.OPENING,
                activePreviewSize = previewSize,
                activeJpegSize = jpegSize,
                errorMessage = null
            )
        }

        backend.openSession(
            cameraId = cam.cameraId,
            rawCharacteristics = raw,
            previewSize = previewSize,
            jpegSize = jpegSize,
            surfaceTexture = surface,
            callbacks = object : CameraSessionCallbacks {
                override fun onPreviewStarted(cameraId: String, previewSize: SizeInfo, jpegSize: SizeInfo) {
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

                override fun onPreviewTelemetry(snapshot: CaptureResultSnapshot) {
                    _uiState.update { prev -> prev.copy(latestTelemetry = snapshot) }
                }

                override fun onCameraError(cameraId: String, message: String) {
                    _uiState.update { prev ->
                        if (prev.selectedCameraId != cameraId) return@update prev
                        prev.copy(
                            previewState = CameraPreviewState.ERROR,
                            isCapturing = false,
                            errorMessage = message
                        )
                    }
                }

                override fun onCameraDisconnected(cameraId: String) {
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
