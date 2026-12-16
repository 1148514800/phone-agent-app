package com.paos.camera.scanner

import com.paos.camera.model.DeviceBuildInfo
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.FloatSizeInfo
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo

/**
 * Pure Kotlin representation of raw Camera2 CameraCharacteristics fields so every
 * capability evaluation, size selector, orientation helper, and JSON report generator
 * can be rigorously tested on JVM without Android framework mocks.
 */
data class RawCameraCharacteristics(
    val cameraId: String,
    val lensFacingCode: Int? = null,
    val hardwareLevelCode: Int? = null,
    val sensorOrientation: Int? = null,
    val flashAvailable: Boolean? = null,
    val capabilities: Set<Int> = emptySet(),
    val physicalCameraIds: List<String> = emptyList(),
    val pixelArraySize: SizeInfo? = null,
    val activeArraySize: RectInfo? = null,
    val sensorPhysicalSizeMm: FloatSizeInfo? = null,

    // Exposure & ISO
    val exposureTimeRangeNs: LongRangeInfo? = null,
    val isoSensitivityRange: IntRangeInfo? = null,
    val maxFrameDurationNs: Long? = null,
    val maxAnalogSensitivity: Int? = null,
    val postRawSensitivityBoostRange: IntRangeInfo? = null,
    val aeAvailableModes: List<Int> = emptyList(),
    val aeAvailablePriorityModes: List<Int> = emptyList(),
    val aeCompensationRange: IntRangeInfo? = null,
    val aeCompensationStep: RationalInfo? = null,
    val aeLockAvailable: Boolean? = null,
    val maxRegionsAe: Int? = null,

    // Focus
    val afAvailableModes: List<Int> = emptyList(),
    val minimumFocusDistanceDiopters: Float? = null,
    val hyperfocalDistanceDiopters: Float? = null,
    val focusDistanceCalibrationCode: Int? = null,
    val maxRegionsAf: Int? = null,

    // White Balance
    val awbAvailableModes: List<Int> = emptyList(),
    val awbLockAvailable: Boolean? = null,

    // Lens & Zoom
    val focalLengthsMm: List<Float> = emptyList(),
    val apertures: List<Float> = emptyList(),
    val filterDensities: List<Float> = emptyList(),
    val opticalStabilizationModes: List<Int> = emptyList(),
    val zoomRatioRange: FloatRangeInfo? = null,
    val maxDigitalZoom: Float? = null,

    // Outputs
    val jpegSizes: List<SizeInfo> = emptyList(),
    val yuv420888Sizes: List<SizeInfo> = emptyList(),
    val highResolutionJpegSizes: List<SizeInfo> = emptyList(),
    val previewSizes: List<SizeInfo> = emptyList(),
    val maxNumOutputRaw: Int? = null,
    val maxNumOutputProc: Int? = null,
    val maxNumOutputProcStalling: Int? = null,

    // Available keys (canonical key names, e.g., "android.sensor.exposureTime")
    val availableRequestKeyNames: Set<String> = emptySet(),
    val availableResultKeyNames: Set<String> = emptySet(),
    val availableCharacteristicsKeyNames: Set<String> = emptySet(),

    // Non-null when CameraManager.getCameraCharacteristics failed for this ID
    val queryError: String? = null
)

/**
 * Replaceable Camera2 characteristics provider for real Android hardware vs. deterministic tests.
 */
interface CameraCharacteristicsProvider {
    fun deviceBuildInfo(): DeviceBuildInfo
    fun listAccessibleCameraIds(): List<String>
    fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics
}

/**
 * Standard Android CameraMetadata integer constants mirrored in pure Kotlin so JVM tests
 * do not depend on android.jar stub values.
 */
object Camera2Constants {
    // LENS_FACING
    const val LENS_FACING_FRONT = 0
    const val LENS_FACING_BACK = 1
    const val LENS_FACING_EXTERNAL = 2

    // INFO_SUPPORTED_HARDWARE_LEVEL
    const val HARDWARE_LEVEL_LIMITED = 0
    const val HARDWARE_LEVEL_FULL = 1
    const val HARDWARE_LEVEL_LEGACY = 2
    const val HARDWARE_LEVEL_3 = 3
    const val HARDWARE_LEVEL_EXTERNAL = 4

    // REQUEST_AVAILABLE_CAPABILITIES
    const val CAPABILITY_BACKWARD_COMPATIBLE = 0
    const val CAPABILITY_MANUAL_SENSOR = 1
    const val CAPABILITY_MANUAL_POST_PROCESSING = 2
    const val CAPABILITY_RAW = 3
    const val CAPABILITY_PRIVATE_REPROCESSING = 4
    const val CAPABILITY_READ_SENSOR_SETTINGS = 5
    const val CAPABILITY_BURST_CAPTURE = 6
    const val CAPABILITY_YUV_REPROCESSING = 7
    const val CAPABILITY_DEPTH_OUTPUT = 8
    const val CAPABILITY_CONSTRAINED_HIGH_SPEED_VIDEO = 9
    const val CAPABILITY_MOTION_TRACKING = 10
    const val CAPABILITY_LOGICAL_MULTI_CAMERA = 11
    const val CAPABILITY_MONOCHROME = 12
    const val CAPABILITY_SECURE_IMAGE_DATA = 13
    const val CAPABILITY_SYSTEM_CAMERA = 14
    const val CAPABILITY_OFFLINE_PROCESSING = 15
    const val CAPABILITY_ULTRA_HIGH_RESOLUTION_SENSOR = 16
    const val CAPABILITY_REMOSAIC_REPROCESSING = 17
    const val CAPABILITY_DYNAMIC_RANGE_TEN_BIT = 18
    const val CAPABILITY_STREAM_USE_CASE = 19
    const val CAPABILITY_COLOR_SPACE_PROFILES = 20

    // CONTROL_MODE
    const val CONTROL_MODE_OFF = 0
    const val CONTROL_MODE_AUTO = 1

    // CONTROL_AE_MODE
    const val CONTROL_AE_MODE_OFF = 0
    const val CONTROL_AE_MODE_ON = 1
    const val CONTROL_AE_MODE_ON_AUTO_FLASH = 2
    const val CONTROL_AE_MODE_ON_ALWAYS_FLASH = 3
    const val CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE = 4
    const val CONTROL_AE_MODE_ON_EXTERNAL_FLASH = 5
    const val CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY = 6

    // CONTROL_AE_PRIORITY_MODE (Android 16 / API 36+)
    const val CONTROL_AE_PRIORITY_MODE_OFF = 0
    const val CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY = 1
    const val CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY = 2

    // CONTROL_AF_MODE
    const val CONTROL_AF_MODE_OFF = 0
    const val CONTROL_AF_MODE_AUTO = 1
    const val CONTROL_AF_MODE_MACRO = 2
    const val CONTROL_AF_MODE_CONTINUOUS_VIDEO = 3
    const val CONTROL_AF_MODE_CONTINUOUS_PICTURE = 4
    const val CONTROL_AF_MODE_EDOF = 5

    // CONTROL_AWB_MODE
    const val CONTROL_AWB_MODE_OFF = 0
    const val CONTROL_AWB_MODE_AUTO = 1
    const val CONTROL_AWB_MODE_INCANDESCENT = 2
    const val CONTROL_AWB_MODE_FLUORESCENT = 3
    const val CONTROL_AWB_MODE_WARM_FLUORESCENT = 4
    const val CONTROL_AWB_MODE_DAYLIGHT = 5
    const val CONTROL_AWB_MODE_CLOUDY_DAYLIGHT = 6
    const val CONTROL_AWB_MODE_TWILIGHT = 7
    const val CONTROL_AWB_MODE_SHADE = 8

    // LENS_INFO_FOCUS_DISTANCE_CALIBRATION
    const val FOCUS_CALIBRATION_UNCALIBRATED = 0
    const val FOCUS_CALIBRATION_APPROXIMATE = 1
    const val FOCUS_CALIBRATION_CALIBRATED = 2

    // COLOR_CORRECTION_MODE
    const val COLOR_CORRECTION_MODE_TRANSFORM_MATRIX = 0
    const val COLOR_CORRECTION_MODE_FAST = 1
    const val COLOR_CORRECTION_MODE_HIGH_QUALITY = 2

    // CONTROL_AF_TRIGGER
    const val CONTROL_AF_TRIGGER_IDLE = 0
    const val CONTROL_AF_TRIGGER_START = 1
    const val CONTROL_AF_TRIGGER_CANCEL = 2

    // LENS_OPTICAL_STABILIZATION_MODE
    const val OIS_MODE_OFF = 0
    const val OIS_MODE_ON = 1

    // Canonical CaptureRequest / CaptureResult / CameraCharacteristics key names
    const val KEY_SENSOR_EXPOSURE_TIME = "android.sensor.exposureTime"
    const val KEY_SENSOR_SENSITIVITY = "android.sensor.sensitivity"
    const val KEY_SENSOR_FRAME_DURATION = "android.sensor.frameDuration"
    const val KEY_CONTROL_AE_MODE = "android.control.aeMode"
    const val KEY_CONTROL_AE_PRIORITY_MODE = "android.control.aePriorityMode"
    const val KEY_CONTROL_AE_AVAILABLE_PRIORITY_MODES = "android.control.aeAvailablePriorityModes"
    const val KEY_CONTROL_AE_EXPOSURE_COMPENSATION = "android.control.aeExposureCompensation"
    const val KEY_CONTROL_AF_MODE = "android.control.afMode"
    const val KEY_LENS_FOCUS_DISTANCE = "android.lens.focusDistance"
    const val KEY_CONTROL_AWB_MODE = "android.control.awbMode"
    const val KEY_COLOR_CORRECTION_MODE = "android.colorCorrection.mode"
    const val KEY_COLOR_CORRECTION_GAINS = "android.colorCorrection.gains"
    const val KEY_COLOR_CORRECTION_TRANSFORM = "android.colorCorrection.transform"
    const val KEY_CONTROL_ZOOM_RATIO = "android.control.zoomRatio"
    const val KEY_SCALER_CROP_REGION = "android.scaler.cropRegion"
    const val KEY_JPEG_ORIENTATION = "android.jpeg.orientation"
}
