package com.paos.camera.scanner

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import com.paos.camera.BuildConfig
import com.paos.camera.model.CameraDeviceReport
import com.paos.camera.model.DeviceBuildInfo
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.FloatSizeInfo
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.model.SizeInfo

/**
 * Real Android Camera2 CameraCharacteristicsProvider using strictly public Android Camera2 APIs.
 * Zero Xiaomi private APIs, zero hidden APIs, and zero personal identifiers (IMEI/serial/Android ID).
 */
class AndroidCameraCharacteristicsProvider(
    private val context: Context
) : CameraCharacteristicsProvider {

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    override fun deviceBuildInfo(): DeviceBuildInfo = DeviceBuildInfo(
        manufacturer = Build.MANUFACTURER.orEmpty(),
        brand = Build.BRAND.orEmpty(),
        model = Build.MODEL.orEmpty(),
        device = Build.DEVICE.orEmpty(),
        product = Build.PRODUCT.orEmpty(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
        buildDisplay = Build.DISPLAY.orEmpty(),
        buildIncremental = Build.VERSION.INCREMENTAL.orEmpty()
    )

    override fun listAccessibleCameraIds(): List<String> = cameraManager.cameraIdList.toList()

    override fun readCameraCharacteristics(cameraId: String): RawCameraCharacteristics {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val caps = safeGet { chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() }.orEmpty()
        val physIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            safeGet { chars.physicalCameraIds.toList().sorted() }.orEmpty()
        } else {
            emptyList()
        }
        val pixelArray = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) }
            ?.let { SizeInfo(it.width, it.height) }
        val activeArray = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) }
            ?.let { RectInfo(it.left, it.top, it.right, it.bottom) }
        val sensorPhysSize = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) }
            ?.takeIf { it.width > 0f && it.height > 0f }
            ?.let { FloatSizeInfo(it.width, it.height) }

        val expRange = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }
            ?.let { LongRangeInfo(it.lower, it.upper) }
        val isoRange = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }
            ?.let { IntRangeInfo(it.lower, it.upper) }
        val maxFrameDur = safeGet { chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) }
        val maxAnalogIso = safeGet { chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) }
        val postRawBoost = safeGet { chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE) }
            ?.let { IntRangeInfo(it.lower, it.upper) }
        val aeModes = safeGet { chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toList() }.orEmpty()
        val aePriorityModes = readIntListByCharacteristicKeyName(
            chars,
            Camera2Constants.KEY_CONTROL_AE_AVAILABLE_PRIORITY_MODES
        )
        val aeCompRange = safeGet { chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) }
            ?.let { IntRangeInfo(it.lower, it.upper) }
        val aeCompStep = safeGet { chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) }
            ?.let { RationalInfo(it.numerator, it.denominator) }
        val aeLockAvail = safeGet { chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) }
        val maxRegionsAe = safeGet { chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) }

        val afModes = safeGet { chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList() }.orEmpty()
        val minFocus = safeGet { chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) }
        val hyperfocal = safeGet { chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) }
        val focusCalib = safeGet { chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) }
        val maxRegionsAf = safeGet { chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) }

        val awbModes = safeGet { chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList() }.orEmpty()
        val awbLockAvail = safeGet { chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) }

        val focalLengths = safeGet { chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList() }.orEmpty()
        val apertures = safeGet { chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList() }.orEmpty()
        val filterDensities = safeGet { chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FILTER_DENSITIES)?.toList() }.orEmpty()
        val oisModes = safeGet { chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList() }.orEmpty()
        val maxDigitalZoom = safeGet { chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) }
        val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            safeGet { chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) }
                ?.let { FloatRangeInfo(it.lower, it.upper) }
        } else {
            maxDigitalZoom?.takeIf { it >= 1f }?.let { FloatRangeInfo(1.0f, it) }
        }

        val streamMap = safeGet { chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }
        val jpegSizes = safeGet {
            streamMap?.getOutputSizes(ImageFormat.JPEG)?.map { SizeInfo(it.width, it.height) }
        }.orEmpty()
        val yuvSizes = safeGet {
            streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.map { SizeInfo(it.width, it.height) }
        }.orEmpty()
        val highResJpegSizes = safeGet {
            streamMap?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.map { SizeInfo(it.width, it.height) }
        }.orEmpty()
        val previewSizes = safeGet {
            streamMap?.getOutputSizes(SurfaceTexture::class.java)?.map { SizeInfo(it.width, it.height) }
        }.orEmpty()

        val reqKeys = safeGet { chars.availableCaptureRequestKeys.map { it.name }.toSet() }.orEmpty()
        val resKeys = safeGet { chars.availableCaptureResultKeys.map { it.name }.toSet() }.orEmpty()
        val charKeys = safeGet { chars.keys.map { it.name }.toSet() }.orEmpty()

        return RawCameraCharacteristics(
            cameraId = cameraId,
            lensFacingCode = safeGet { chars.get(CameraCharacteristics.LENS_FACING) },
            hardwareLevelCode = safeGet { chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) },
            sensorOrientation = safeGet { chars.get(CameraCharacteristics.SENSOR_ORIENTATION) },
            flashAvailable = safeGet { chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) },
            capabilities = caps,
            physicalCameraIds = physIds,
            pixelArraySize = pixelArray,
            activeArraySize = activeArray,
            sensorPhysicalSizeMm = sensorPhysSize,
            exposureTimeRangeNs = expRange,
            isoSensitivityRange = isoRange,
            maxFrameDurationNs = maxFrameDur,
            maxAnalogSensitivity = maxAnalogIso,
            postRawSensitivityBoostRange = postRawBoost,
            aeAvailableModes = aeModes,
            aeAvailablePriorityModes = aePriorityModes,
            aeCompensationRange = aeCompRange,
            aeCompensationStep = aeCompStep,
            aeLockAvailable = aeLockAvail,
            maxRegionsAe = maxRegionsAe,
            afAvailableModes = afModes,
            minimumFocusDistanceDiopters = minFocus,
            hyperfocalDistanceDiopters = hyperfocal,
            focusDistanceCalibrationCode = focusCalib,
            maxRegionsAf = maxRegionsAf,
            awbAvailableModes = awbModes,
            awbLockAvailable = awbLockAvail,
            focalLengthsMm = focalLengths,
            apertures = apertures,
            filterDensities = filterDensities,
            opticalStabilizationModes = oisModes,
            zoomRatioRange = zoomRatioRange,
            maxDigitalZoom = maxDigitalZoom,
            jpegSizes = jpegSizes,
            yuv420888Sizes = yuvSizes,
            highResolutionJpegSizes = highResJpegSizes,
            previewSizes = previewSizes,
            maxNumOutputRaw = safeGet { chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW) },
            maxNumOutputProc = safeGet { chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC) },
            maxNumOutputProcStalling = safeGet { chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING) },
            availableRequestKeyNames = reqKeys,
            availableResultKeyNames = resKeys,
            availableCharacteristicsKeyNames = charKeys
        )
    }

    private fun readIntListByCharacteristicKeyName(
        chars: CameraCharacteristics,
        keyName: String
    ): List<Int> = safeGet {
        val key = chars.keys.firstOrNull { it.name == keyName } ?: return@safeGet emptyList()
        when (val rawVal = chars.get(key)) {
            is IntArray -> rawVal.toList()
            is ByteArray -> rawVal.map { it.toInt() and 0xFF }
            is Array<*> -> rawVal.mapNotNull { (it as? Number)?.toInt() }
            else -> emptyList()
        }
    }.orEmpty()

    private inline fun <T> safeGet(block: () -> T): T? = try {
        block()
    } catch (_: Throwable) {
        null
    }
}

class CameraCapabilityScanner(
    private val provider: CameraCharacteristicsProvider,
    private val appVersion: String = BuildConfig.VERSION_NAME
) {
    fun scan(): CameraDeviceReport = CameraCapabilityEvaluator.scanDevice(provider, appVersion)
}
