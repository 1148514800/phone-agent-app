package com.paos.camera.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
data class SizeInfo(
    val width: Int,
    val height: Int
) {
    val area: Long get() = width.toLong() * height.toLong()
    val aspectRatio: Double get() = if (height > 0) width.toDouble() / height.toDouble() else 0.0
    val megapixels: Double get() = (area / 100_000.0).roundToInt() / 10.0
    fun label(): String = "${width}x${height}"
}

@Serializable
data class RectInfo(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    fun label(): String = "${width}x${height} [$left,$top,$right,$bottom]"
}

@Serializable
data class LongRangeInfo(
    val min: Long,
    val max: Long
)

@Serializable
data class IntRangeInfo(
    val min: Int,
    val max: Int
)

@Serializable
data class FloatRangeInfo(
    val min: Float,
    val max: Float
)

@Serializable
data class FloatSizeInfo(
    val widthMm: Float,
    val heightMm: Float
)

@Serializable
data class RationalInfo(
    val numerator: Int,
    val denominator: Int
) {
    fun label(): String = "$numerator/$denominator"
}

/**
 * Device identification strictly limited to non-PII Build properties.
 * NEVER includes IMEI, hardware serial number, or Android ID.
 */
@Serializable
data class DeviceBuildInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val product: String,
    val androidRelease: String,
    val sdkInt: Int,
    val buildDisplay: String,
    val buildIncremental: String
)

@Serializable
data class ExposureCapabilities(
    val hasManualSensorCapability: Boolean,
    val exposureTimeRangeNs: LongRangeInfo? = null,
    val isoSensitivityRange: IntRangeInfo? = null,
    val maxFrameDurationNs: Long? = null,
    val hasSensorExposureTimeRequestKey: Boolean,
    val hasSensorSensitivityRequestKey: Boolean,
    val aeAvailableModes: List<String> = emptyList(),
    val aeAvailablePriorityModes: List<String> = emptyList(),
    val aeCompensationRange: IntRangeInfo? = null,
    val aeCompensationStep: RationalInfo? = null,
    val maxAnalogSensitivity: Int? = null,
    val postRawSensitivityBoostRange: IntRangeInfo? = null,
    val supportsAeLock: Boolean = false,
    val supportsAutoExposure: Boolean,
    val supportsManualShutter: Boolean,
    val supportsManualIso: Boolean,
    val supportsNativeShutterPriority: Boolean = false,
    val supportsNativeIsoPriority: Boolean = false,
    val notes: List<String> = emptyList()
)

@Serializable
data class FocusCapabilities(
    val afAvailableModes: List<String> = emptyList(),
    val minimumFocusDistanceDiopters: Float? = null,
    val hyperfocalDistanceDiopters: Float? = null,
    val focusDistanceCalibration: String = "UNKNOWN",
    val maxAfRegions: Int = 0,
    val hasLensFocusDistanceRequestKey: Boolean,
    val hasLensFocusDistanceResultKey: Boolean,
    val supportsAutoFocus: Boolean,
    val supportsContinuousAutoFocus: Boolean,
    val supportsVariableFocusDistance: Boolean,
    val supportsManualFocus: Boolean,
    val notes: List<String> = emptyList()
)

@Serializable
data class WhiteBalanceCapabilities(
    val hasManualPostProcessingCapability: Boolean,
    val awbAvailableModes: List<String> = emptyList(),
    val hasColorCorrectionModeRequestKey: Boolean,
    val hasColorCorrectionGainsRequestKey: Boolean,
    val hasColorCorrectionTransformRequestKey: Boolean,
    val supportsAutoWhiteBalance: Boolean,
    val supportsAwbOff: Boolean,
    val supportsAwbLock: Boolean = false,
    val supportsManualColorCorrection: Boolean,
    val supportsManualWhiteBalanceParameters: Boolean,
    val notes: List<String> = emptyList()
)

@Serializable
enum class InferredLensRole {
    LOGICAL_REAR,
    MAIN,
    ULTRA_WIDE,
    TELEPHOTO,
    FRONT,
    EXTERNAL,
    AUXILIARY,
    UNKNOWN
}

@Serializable
data class LensCharacteristicsInfo(
    val focalLengthsMm: List<Float> = emptyList(),
    val apertures: List<Float> = emptyList(),
    val filterDensities: List<Float> = emptyList(),
    val opticalStabilizationModes: List<String> = emptyList(),
    val minimumFocusDistanceDiopters: Float? = null,
    val zoomRatioRange: FloatRangeInfo? = null,
    val maxDigitalZoom: Float? = null,
    val inferredRole: InferredLensRole = InferredLensRole.UNKNOWN
)

@Serializable
data class OutputStreamCapabilities(
    val jpegSizes: List<SizeInfo> = emptyList(),
    val yuv420888Sizes: List<SizeInfo> = emptyList(),
    val highResolutionJpegSizes: List<SizeInfo> = emptyList(),
    val previewSizes: List<SizeInfo> = emptyList(),
    val maxNumOutputRaw: Int? = null,
    val maxNumOutputProc: Int? = null,
    val maxNumOutputProcStalling: Int? = null,
    val recommendedPreviewSize: SizeInfo? = null,
    val recommendedStandardJpegSize: SizeInfo? = null,
    val previewAndJpegCompatible: Boolean = false,
    val notes: List<String> = emptyList()
)

@Serializable
data class KeyAvailabilityReport(
    val requestKeyCount: Int = 0,
    val resultKeyCount: Int = 0,
    val characteristicsKeyCount: Int = 0,
    val keyPresence: Map<String, Boolean> = emptyMap()
)

/**
 * Physical sub-camera attached to a logical multi-camera.
 * Explicitly distinguished from top-level directly openable logical Camera IDs.
 */
@Serializable
data class PhysicalCameraInfo(
    val physicalCameraId: String,
    val lensFacing: String = "UNKNOWN",
    val hardwareLevel: String = "UNKNOWN",
    val focalLengthsMm: List<Float> = emptyList(),
    val apertures: List<Float> = emptyList(),
    val minimumFocusDistanceDiopters: Float? = null,
    val pixelArraySize: SizeInfo? = null,
    val activeArraySize: RectInfo? = null,
    val sensorPhysicalSizeMm: FloatSizeInfo? = null,
    val supportsManualShutter: Boolean = false,
    val supportsManualIso: Boolean = false,
    val supportsManualFocus: Boolean = false,
    val supportsManualWhiteBalanceParameters: Boolean = false,
    val exposureTimeRangeNs: LongRangeInfo? = null,
    val isoSensitivityRange: IntRangeInfo? = null,
    val maxFrameDurationNs: Long? = null,
    val maxAnalogSensitivity: Int? = null,
    val aeAvailablePriorityModes: List<String> = emptyList(),
    val focusDistanceCalibration: String = "UNKNOWN",
    val jpegSizes: List<SizeInfo> = emptyList(),
    val yuv420888Sizes: List<SizeInfo> = emptyList(),
    val highResolutionJpegSizes: List<SizeInfo> = emptyList(),
    val queryError: String? = null
)

@Serializable
data class CameraUnitReport(
    val cameraId: String,
    val isDirectlyOpenable: Boolean = true,
    val lensFacing: String = "UNKNOWN",
    val hardwareLevel: String = "UNKNOWN",
    val sensorOrientation: Int = 0,
    val flashAvailable: Boolean = false,
    val isLogicalMultiCamera: Boolean = false,
    val physicalCameraIds: List<String> = emptyList(),
    val physicalCameras: List<PhysicalCameraInfo> = emptyList(),
    val availableCapabilities: List<String> = emptyList(),
    val pixelArraySize: SizeInfo? = null,
    val activeArraySize: RectInfo? = null,
    val sensorPhysicalSizeMm: FloatSizeInfo? = null,
    val exposure: ExposureCapabilities? = null,
    val focus: FocusCapabilities? = null,
    val whiteBalance: WhiteBalanceCapabilities? = null,
    val lens: LensCharacteristicsInfo? = null,
    val outputs: OutputStreamCapabilities? = null,
    val keys: KeyAvailabilityReport? = null,
    val queryError: String? = null,
    val limitations: List<String> = emptyList()
)

@Serializable
data class CameraDeviceReport(
    val schemaVersion: String = "1.0",
    val appVersion: String,
    val generatedAtIso: String,
    val device: DeviceBuildInfo,
    val accessibleCameraCount: Int,
    val defaultCameraId: String? = null,
    val cameras: List<CameraUnitReport>,
    val scanErrors: List<String> = emptyList()
)

/**
 * Real observed CaptureResult metadata captured during preview or still capture.
 * Includes exact sensor timestamp and active physical camera ID for closed-loop verification.
 */
@Serializable
data class CaptureResultSnapshot(
    val sensorTimestampNs: Long? = null,
    val sensorExposureTimeNs: Long? = null,
    val sensorSensitivityIso: Int? = null,
    val sensorFrameDurationNs: Long? = null,
    val postRawSensitivityBoost: Int? = null,
    val lensFocusDistanceDiopters: Float? = null,
    val aeMode: String? = null,
    val aePriorityMode: String? = null,
    val aeState: String? = null,
    val aeLock: Boolean? = null,
    val aeExposureCompensation: Int? = null,
    val afMode: String? = null,
    val afState: String? = null,
    val awbMode: String? = null,
    val awbState: String? = null,
    val awbLock: Boolean? = null,
    val colorCorrectionMode: String? = null,
    val colorCorrectionGainsRgbg: List<Float>? = null,
    val colorCorrectionTransform3x3: List<Float>? = null,
    val activePhysicalCameraId: String? = null,
    val zoomRatio: Float? = null,
    val requestVersion: Long = 0L,
    val measuredLuma01: Float? = null,
    val lumaTimestampNs: Long? = null,
    val timestampIso: String
)

@Serializable
enum class CaptureMetadataStatus {
    MATCHED_EXACT,
    UNAVAILABLE_TIMEOUT,
    UNAVAILABLE_UNREPORTED
}

data class CapturedPhotoInfo(
    val uriString: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val jpegOrientation: Int,
    val cameraId: String,
    val capturedAtIso: String,
    val captureMetadata: CaptureResultSnapshot? = null,
    val captureMetadataStatus: CaptureMetadataStatus = CaptureMetadataStatus.UNAVAILABLE_UNREPORTED,
    val sensorTimestampNs: Long? = null,
    val verificationSummary: String? = null
)
