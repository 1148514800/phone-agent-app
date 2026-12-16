package com.paos.camera.scanner

import com.paos.camera.model.CameraDeviceReport
import com.paos.camera.model.CameraUnitReport
import com.paos.camera.model.ExposureCapabilities
import com.paos.camera.model.FocusCapabilities
import com.paos.camera.model.InferredLensRole
import com.paos.camera.model.KeyAvailabilityReport
import com.paos.camera.model.LensCharacteristicsInfo
import com.paos.camera.model.OutputStreamCapabilities
import com.paos.camera.model.PhysicalCameraInfo
import com.paos.camera.model.SizeInfo
import com.paos.camera.model.WhiteBalanceCapabilities
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.math.abs

/**
 * Pure-JVM Camera2 capability analyzer, lens/size/orientation selector, auto-3A policy resolver,
 * and JSON report builder. Zero Android runtime dependencies.
 */
object CameraCapabilityEvaluator {

    val reportJson: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    data class DeviceScanResult(
        val report: CameraDeviceReport,
        val rawByCameraId: Map<String, RawCameraCharacteristics>
    )

    /**
     * Scans all accessible camera IDs from [provider] in a single pass, returning BOTH the structured
     * report and cached [RawCameraCharacteristics] to eliminate duplicate Camera2 IPC queries.
     */
    fun scanDeviceWithRaw(
        provider: CameraCharacteristicsProvider,
        appVersion: String,
        generatedAtIso: String = Instant.now().toString()
    ): DeviceScanResult {
        val deviceInfo = provider.deviceBuildInfo()
        val scanErrors = mutableListOf<String>()
        val accessibleIds = try {
            provider.listAccessibleCameraIds()
        } catch (t: Throwable) {
            scanErrors.add("Failed to enumerate cameraIdList: ${t.message ?: t::class.java.simpleName}")
            emptyList()
        }

        val rawMap = linkedMapOf<String, RawCameraCharacteristics>()
        for (id in accessibleIds) {
            rawMap[id] = try {
                provider.readCameraCharacteristics(id)
            } catch (t: Throwable) {
                RawCameraCharacteristics(
                    cameraId = id,
                    queryError = "Characteristics query failed: ${t.message ?: t::class.java.simpleName}"
                )
            }
        }

        val physicalRawCache = linkedMapOf<String, RawCameraCharacteristics>()
        // First pass: evaluate raw capabilities for each top-level accessible camera ID
        val preliminaryUnits = accessibleIds.map { id ->
            val raw = rawMap.getValue(id)
            val physicalInfos = if (raw.queryError == null && raw.physicalCameraIds.isNotEmpty()) {
                raw.physicalCameraIds.distinct().map { physId ->
                    val physRaw = rawMap[physId] ?: physicalRawCache.getOrPut(physId) {
                        try {
                            provider.readCameraCharacteristics(physId)
                        } catch (t: Throwable) {
                            RawCameraCharacteristics(
                                cameraId = physId,
                                queryError = "Physical camera characteristics query failed: ${t.message ?: t::class.java.simpleName}"
                            )
                        }
                    }
                    evaluatePhysicalCamera(physRaw)
                }
            } else {
                emptyList()
            }
            evaluateCameraUnit(raw, physicalInfos)
        }

        // Second pass: infer rear lens roles strictly from real focal lengths & logical flags (never hardcoded IDs)
        val units = assignInferredLensRoles(preliminaryUnits)
        val defaultId = selectDefaultCameraId(units)

        val report = CameraDeviceReport(
            schemaVersion = "1.0",
            appVersion = appVersion,
            generatedAtIso = generatedAtIso,
            device = deviceInfo,
            accessibleCameraCount = units.size,
            defaultCameraId = defaultId,
            cameras = units,
            scanErrors = scanErrors
        )
        return DeviceScanResult(
            report = report,
            rawByCameraId = rawMap + physicalRawCache
        )
    }

    /**
     * Scans all accessible camera IDs from [provider], isolating any per-camera query failure
     * so one unreadable lens never aborts scanning the rest of the device.
     */
    fun scanDevice(
        provider: CameraCharacteristicsProvider,
        appVersion: String,
        generatedAtIso: String = Instant.now().toString()
    ): CameraDeviceReport = scanDeviceWithRaw(provider, appVersion, generatedAtIso).report

    fun evaluateCameraUnit(
        raw: RawCameraCharacteristics,
        physicalCameras: List<PhysicalCameraInfo> = emptyList()
    ): CameraUnitReport {
        if (!raw.queryError.isNullOrBlank()) {
            return CameraUnitReport(
                cameraId = raw.cameraId,
                isDirectlyOpenable = false,
                queryError = raw.queryError,
                limitations = listOf("Characteristics unavailable: ${raw.queryError}")
            )
        }

        val limitations = mutableListOf<String>()
        val isLogical = Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA in raw.capabilities ||
            raw.physicalCameraIds.isNotEmpty()
        val exposure = evaluateExposure(raw)
        val focus = evaluateFocus(raw)
        val whiteBalance = evaluateWhiteBalance(raw)
        val outputs = evaluateOutputs(raw)
        val keys = evaluateKeys(raw)
        val lens = LensCharacteristicsInfo(
            focalLengthsMm = raw.focalLengthsMm.sorted(),
            apertures = raw.apertures.sorted(),
            filterDensities = raw.filterDensities,
            opticalStabilizationModes = raw.opticalStabilizationModes.map { oisModeName(it) },
            minimumFocusDistanceDiopters = raw.minimumFocusDistanceDiopters,
            zoomRatioRange = raw.zoomRatioRange,
            maxDigitalZoom = raw.maxDigitalZoom,
            inferredRole = InferredLensRole.UNKNOWN
        )

        if (!exposure.supportsManualShutter) {
            limitations.add("Manual shutter unsupported (${exposure.notes.joinToString("; ").ifBlank { "missing MANUAL_SENSOR/keys/range" }})")
        }
        if (!exposure.supportsManualIso) {
            limitations.add("Manual ISO unsupported (${exposure.notes.joinToString("; ").ifBlank { "missing MANUAL_SENSOR/keys/range" }})")
        }
        if (!focus.supportsManualFocus) {
            limitations.add("Manual focus unsupported (${focus.notes.joinToString("; ").ifBlank { "fixed focus or missing AF_OFF/LENS_FOCUS_DISTANCE" }})")
        }
        if (!whiteBalance.supportsManualWhiteBalanceParameters) {
            limitations.add("Full manual white balance parameters unsupported (${whiteBalance.notes.joinToString("; ").ifBlank { "missing MANUAL_POST_PROCESSING or colorCorrection keys" }})")
        }
        if (outputs.jpegSizes.isEmpty()) {
            limitations.add("No standard JPEG output sizes reported.")
        }
        if (!outputs.previewAndJpegCompatible) {
            limitations.add("Preview and JPEG output stream compatibility could not be verified.")
        }

        return CameraUnitReport(
            cameraId = raw.cameraId,
            isDirectlyOpenable = true,
            lensFacing = lensFacingName(raw.lensFacingCode),
            hardwareLevel = hardwareLevelName(raw.hardwareLevelCode),
            sensorOrientation = raw.sensorOrientation ?: 0,
            flashAvailable = raw.flashAvailable == true,
            isLogicalMultiCamera = isLogical,
            physicalCameraIds = raw.physicalCameraIds.distinct(),
            physicalCameras = physicalCameras,
            availableCapabilities = raw.capabilities.sorted().map { capabilityName(it) },
            pixelArraySize = raw.pixelArraySize,
            activeArraySize = raw.activeArraySize,
            sensorPhysicalSizeMm = raw.sensorPhysicalSizeMm,
            exposure = exposure,
            focus = focus,
            whiteBalance = whiteBalance,
            lens = lens,
            outputs = outputs,
            keys = keys,
            queryError = null,
            limitations = limitations
        )
    }

    fun evaluatePhysicalCamera(raw: RawCameraCharacteristics): PhysicalCameraInfo {
        if (!raw.queryError.isNullOrBlank()) {
            return PhysicalCameraInfo(
                physicalCameraId = raw.cameraId,
                queryError = raw.queryError
            )
        }
        val exp = evaluateExposure(raw)
        val foc = evaluateFocus(raw)
        val wb = evaluateWhiteBalance(raw)
        return PhysicalCameraInfo(
            physicalCameraId = raw.cameraId,
            lensFacing = lensFacingName(raw.lensFacingCode),
            hardwareLevel = hardwareLevelName(raw.hardwareLevelCode),
            focalLengthsMm = raw.focalLengthsMm.sorted(),
            apertures = raw.apertures.sorted(),
            minimumFocusDistanceDiopters = raw.minimumFocusDistanceDiopters,
            pixelArraySize = raw.pixelArraySize,
            activeArraySize = raw.activeArraySize,
            sensorPhysicalSizeMm = raw.sensorPhysicalSizeMm,
            supportsManualShutter = exp.supportsManualShutter,
            supportsManualIso = exp.supportsManualIso,
            supportsManualFocus = foc.supportsManualFocus,
            supportsManualWhiteBalanceParameters = wb.supportsManualWhiteBalanceParameters,
            exposureTimeRangeNs = exp.exposureTimeRangeNs,
            isoSensitivityRange = exp.isoSensitivityRange,
            maxFrameDurationNs = raw.maxFrameDurationNs,
            maxAnalogSensitivity = raw.maxAnalogSensitivity,
            aeAvailablePriorityModes = raw.aeAvailablePriorityModes.map { aePriorityModeName(it) },
            focusDistanceCalibration = focusCalibrationName(raw.focusDistanceCalibrationCode),
            jpegSizes = raw.jpegSizes.distinct().sortedByDescending { it.area },
            yuv420888Sizes = raw.yuv420888Sizes.distinct().sortedByDescending { it.area },
            highResolutionJpegSizes = raw.highResolutionJpegSizes.distinct().sortedByDescending { it.area },
            queryError = null
        )
    }

    fun evaluateExposure(raw: RawCameraCharacteristics): ExposureCapabilities {
        val hasManualSensor = Camera2Constants.CAPABILITY_MANUAL_SENSOR in raw.capabilities
        val hasExpKey = Camera2Constants.KEY_SENSOR_EXPOSURE_TIME in raw.availableRequestKeyNames
        val hasIsoKey = Camera2Constants.KEY_SENSOR_SENSITIVITY in raw.availableRequestKeyNames
        val hasAeOff = Camera2Constants.CONTROL_AE_MODE_OFF in raw.aeAvailableModes
        val supportsAe = raw.aeAvailableModes.any {
            it == Camera2Constants.CONTROL_AE_MODE_ON ||
                it == Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH ||
                it == Camera2Constants.CONTROL_AE_MODE_ON_ALWAYS_FLASH ||
                it == Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE
        }
        val validExpRange = raw.exposureTimeRangeNs != null &&
            raw.exposureTimeRangeNs.min > 0L &&
            raw.exposureTimeRangeNs.max >= raw.exposureTimeRangeNs.min
        val validIsoRange = raw.isoSensitivityRange != null &&
            raw.isoSensitivityRange.min > 0 &&
            raw.isoSensitivityRange.max >= raw.isoSensitivityRange.min

        // Strict Camera2 requirement: never assume support if any capability, AE_OFF, key, or range is absent.
        val supportsManualShutter = hasManualSensor && hasAeOff && hasExpKey && validExpRange
        val supportsManualIso = hasManualSensor && hasAeOff && hasIsoKey && validIsoRange

        val notes = mutableListOf<String>()
        if (!hasManualSensor) notes.add("MANUAL_SENSOR capability absent")
        if (!hasAeOff) notes.add("CONTROL_AE_MODE_OFF unavailable")
        if (!hasExpKey) notes.add("SENSOR_EXPOSURE_TIME not in availableRequestKeys")
        if (!validExpRange) notes.add("SENSOR_INFO_EXPOSURE_TIME_RANGE missing or invalid")
        if (!hasIsoKey) notes.add("SENSOR_SENSITIVITY not in availableRequestKeys")
        if (!validIsoRange) notes.add("SENSOR_INFO_SENSITIVITY_RANGE missing or invalid")

        val hasAePriorityKey = Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE in raw.availableRequestKeyNames
        val supportsNativeShutterPrio = supportsAe && hasAePriorityKey && hasExpKey && validExpRange &&
            (Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY in raw.aeAvailablePriorityModes)
        val supportsNativeIsoPrio = supportsAe && hasAePriorityKey && hasIsoKey && validIsoRange &&
            (Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY in raw.aeAvailablePriorityModes)

        return ExposureCapabilities(
            hasManualSensorCapability = hasManualSensor,
            exposureTimeRangeNs = raw.exposureTimeRangeNs,
            isoSensitivityRange = raw.isoSensitivityRange,
            maxFrameDurationNs = raw.maxFrameDurationNs,
            hasSensorExposureTimeRequestKey = hasExpKey,
            hasSensorSensitivityRequestKey = hasIsoKey,
            aeAvailableModes = raw.aeAvailableModes.map { aeModeName(it) },
            aeAvailablePriorityModes = raw.aeAvailablePriorityModes.map { aePriorityModeName(it) },
            aeCompensationRange = raw.aeCompensationRange,
            aeCompensationStep = raw.aeCompensationStep,
            maxAnalogSensitivity = raw.maxAnalogSensitivity,
            postRawSensitivityBoostRange = raw.postRawSensitivityBoostRange,
            supportsAeLock = raw.aeLockAvailable == true,
            supportsAutoExposure = supportsAe,
            supportsManualShutter = supportsManualShutter,
            supportsManualIso = supportsManualIso,
            supportsNativeShutterPriority = supportsNativeShutterPrio,
            supportsNativeIsoPriority = supportsNativeIsoPrio,
            notes = notes
        )
    }

    fun evaluateFocus(raw: RawCameraCharacteristics): FocusCapabilities {
        val hasAfOff = Camera2Constants.CONTROL_AF_MODE_OFF in raw.afAvailableModes
        val supportsAf = raw.afAvailableModes.any {
            it == Camera2Constants.CONTROL_AF_MODE_AUTO ||
                it == Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                it == Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_VIDEO ||
                it == Camera2Constants.CONTROL_AF_MODE_MACRO
        }
        val supportsContinuousAf = Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE in raw.afAvailableModes
        val hasReqKey = Camera2Constants.KEY_LENS_FOCUS_DISTANCE in raw.availableRequestKeyNames
        val hasResKey = Camera2Constants.KEY_LENS_FOCUS_DISTANCE in raw.availableResultKeyNames
        // Per Android Camera2 docs: LENS_INFO_MINIMUM_FOCUS_DISTANCE == 0f (or null) indicates fixed-focus lens.
        val variableFocus = raw.minimumFocusDistanceDiopters != null && raw.minimumFocusDistanceDiopters > 0f
        val supportsManualFocus = hasAfOff && hasReqKey && variableFocus

        val notes = mutableListOf<String>()
        if (!variableFocus) {
            notes.add(
                if (raw.minimumFocusDistanceDiopters == 0f) "Fixed-focus lens (minimumFocusDistance=0)"
                else "LENS_INFO_MINIMUM_FOCUS_DISTANCE missing"
            )
        }
        if (!hasAfOff) notes.add("CONTROL_AF_MODE_OFF unavailable")
        if (!hasReqKey) notes.add("LENS_FOCUS_DISTANCE not in availableRequestKeys")
        if (!hasResKey) notes.add("LENS_FOCUS_DISTANCE not in availableResultKeys")

        return FocusCapabilities(
            afAvailableModes = raw.afAvailableModes.map { afModeName(it) },
            minimumFocusDistanceDiopters = raw.minimumFocusDistanceDiopters,
            hyperfocalDistanceDiopters = raw.hyperfocalDistanceDiopters,
            focusDistanceCalibration = focusCalibrationName(raw.focusDistanceCalibrationCode),
            maxAfRegions = (raw.maxRegionsAf ?: 0).coerceAtLeast(0),
            hasLensFocusDistanceRequestKey = hasReqKey,
            hasLensFocusDistanceResultKey = hasResKey,
            supportsAutoFocus = supportsAf,
            supportsContinuousAutoFocus = supportsContinuousAf,
            supportsVariableFocusDistance = variableFocus,
            supportsManualFocus = supportsManualFocus,
            notes = notes
        )
    }

    fun evaluateWhiteBalance(raw: RawCameraCharacteristics): WhiteBalanceCapabilities {
        val hasManualPostProc = Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING in raw.capabilities
        val supportsAwb = Camera2Constants.CONTROL_AWB_MODE_AUTO in raw.awbAvailableModes
        val supportsAwbOff = Camera2Constants.CONTROL_AWB_MODE_OFF in raw.awbAvailableModes
        val hasModeKey = Camera2Constants.KEY_COLOR_CORRECTION_MODE in raw.availableRequestKeyNames
        val hasGainsKey = Camera2Constants.KEY_COLOR_CORRECTION_GAINS in raw.availableRequestKeyNames
        val hasTransformKey = Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM in raw.availableRequestKeyNames

        val supportsManualColorCorrection = hasManualPostProc && hasModeKey && hasGainsKey && hasTransformKey
        // Never claim full manual WB just because AWB_OFF exists!
        val supportsManualWbParams = supportsAwbOff && supportsManualColorCorrection

        val notes = mutableListOf<String>()
        if (!hasManualPostProc) notes.add("MANUAL_POST_PROCESSING capability absent")
        if (!supportsAwbOff) notes.add("CONTROL_AWB_MODE_OFF unavailable")
        if (!hasModeKey) notes.add("COLOR_CORRECTION_MODE not in availableRequestKeys")
        if (!hasGainsKey) notes.add("COLOR_CORRECTION_GAINS not in availableRequestKeys")
        if (!hasTransformKey) notes.add("COLOR_CORRECTION_TRANSFORM not in availableRequestKeys")
        if (supportsAwbOff && !supportsManualColorCorrection) {
            notes.add("AWB_OFF present without full manual color-correction keys; manual WB kelvin control NOT guaranteed")
        }

        return WhiteBalanceCapabilities(
            hasManualPostProcessingCapability = hasManualPostProc,
            awbAvailableModes = raw.awbAvailableModes.map { awbModeName(it) },
            hasColorCorrectionModeRequestKey = hasModeKey,
            hasColorCorrectionGainsRequestKey = hasGainsKey,
            hasColorCorrectionTransformRequestKey = hasTransformKey,
            supportsAutoWhiteBalance = supportsAwb,
            supportsAwbOff = supportsAwbOff,
            supportsAwbLock = raw.awbLockAvailable == true,
            supportsManualColorCorrection = supportsManualColorCorrection,
            supportsManualWhiteBalanceParameters = supportsManualWbParams,
            notes = notes
        )
    }

    fun evaluateOutputs(raw: RawCameraCharacteristics): OutputStreamCapabilities {
        val sortedJpeg = raw.jpegSizes.distinct().sortedByDescending { it.area }
        val sortedYuv = raw.yuv420888Sizes.distinct().sortedByDescending { it.area }
        val sortedHighRes = raw.highResolutionJpegSizes.distinct().sortedByDescending { it.area }
        val sortedPreview = raw.previewSizes.distinct().sortedByDescending { it.area }

        val standardJpeg = chooseStandardJpegSize(sortedJpeg)
        val preview = choosePreviewSize(sortedPreview, targetAspectRatio = standardJpeg?.aspectRatio ?: (4.0 / 3.0))
        val procOk = (raw.maxNumOutputProc ?: 1) >= 1
        val stallingOk = (raw.maxNumOutputProcStalling ?: 1) >= 1
        val compatible = standardJpeg != null && preview != null && procOk && stallingOk

        val notes = mutableListOf<String>()
        if (sortedHighRes.isNotEmpty()) {
            notes.add("High-resolution JPEG sizes recorded (${sortedHighRes.size}); standard JPEG selected by default to avoid capture latency.")
        }
        if (!compatible) {
            notes.add("Missing valid preview or standard JPEG output size or stream budget.")
        }

        return OutputStreamCapabilities(
            jpegSizes = sortedJpeg,
            yuv420888Sizes = sortedYuv,
            highResolutionJpegSizes = sortedHighRes,
            previewSizes = sortedPreview,
            maxNumOutputRaw = raw.maxNumOutputRaw,
            maxNumOutputProc = raw.maxNumOutputProc,
            maxNumOutputProcStalling = raw.maxNumOutputProcStalling,
            recommendedPreviewSize = preview,
            recommendedStandardJpegSize = standardJpeg,
            previewAndJpegCompatible = compatible,
            notes = notes
        )
    }

    fun evaluateKeys(raw: RawCameraCharacteristics): KeyAvailabilityReport {
        val trackedRequestKeys = listOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_SENSOR_FRAME_DURATION,
            Camera2Constants.KEY_CONTROL_AE_MODE,
            Camera2Constants.KEY_CONTROL_AE_EXPOSURE_COMPENSATION,
            Camera2Constants.KEY_CONTROL_AF_MODE,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_CONTROL_AWB_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_MODE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS,
            Camera2Constants.KEY_COLOR_CORRECTION_TRANSFORM,
            Camera2Constants.KEY_CONTROL_ZOOM_RATIO,
            Camera2Constants.KEY_SCALER_CROP_REGION,
            Camera2Constants.KEY_JPEG_ORIENTATION
        )
        val trackedResultKeys = listOf(
            Camera2Constants.KEY_SENSOR_EXPOSURE_TIME,
            Camera2Constants.KEY_SENSOR_SENSITIVITY,
            Camera2Constants.KEY_LENS_FOCUS_DISTANCE,
            Camera2Constants.KEY_COLOR_CORRECTION_GAINS
        )
        val map = linkedMapOf<String, Boolean>()
        for (k in trackedRequestKeys) {
            map["request:$k"] = k in raw.availableRequestKeyNames
        }
        for (k in trackedResultKeys) {
            map["result:$k"] = k in raw.availableResultKeyNames
        }
        return KeyAvailabilityReport(
            requestKeyCount = raw.availableRequestKeyNames.size,
            resultKeyCount = raw.availableResultKeyNames.size,
            characteristicsKeyCount = raw.availableCharacteristicsKeyNames.size,
            keyPresence = map
        )
    }

    /**
     * Infers descriptive lens roles ONLY from actual lensFacing, logical flag, and focal lengths.
     * Never hardcodes Camera IDs like "0", "1", "2".
     */
    fun assignInferredLensRoles(units: List<CameraUnitReport>): List<CameraUnitReport> {
        val rearFocalValues = units
            .filter { it.lensFacing == "BACK" && it.queryError == null }
            .mapNotNull { it.lens?.focalLengthsMm?.firstOrNull() }
            .sorted()
        val medianRearFocal = if (rearFocalValues.isNotEmpty()) {
            rearFocalValues[rearFocalValues.size / 2]
        } else {
            null
        }

        return units.map { unit ->
            val lens = unit.lens ?: return@map unit
            val role = when (unit.lensFacing) {
                "FRONT" -> InferredLensRole.FRONT
                "EXTERNAL" -> InferredLensRole.EXTERNAL
                "BACK" -> {
                    val primaryFocal = lens.focalLengthsMm.firstOrNull()
                    when {
                        unit.isLogicalMultiCamera -> InferredLensRole.LOGICAL_REAR
                        rearFocalValues.size <= 1 || medianRearFocal == null || primaryFocal == null -> InferredLensRole.MAIN
                        primaryFocal < medianRearFocal * 0.75f -> InferredLensRole.ULTRA_WIDE
                        primaryFocal > medianRearFocal * 1.45f -> InferredLensRole.TELEPHOTO
                        else -> InferredLensRole.MAIN
                    }
                }
                else -> InferredLensRole.UNKNOWN
            }
            unit.copy(lens = lens.copy(inferredRole = role))
        }
    }

    /**
     * Selects the best default camera for still photography strictly from capabilities — NEVER hardcoded IDs.
     * Priority:
     * 1. Valid openable BACK camera with preview+JPEG compatibility.
     * 2. Logical multi-camera preferred for primary rear photography, then highest hardware level,
     *    then main focal length, then highest standard JPEG resolution.
     * 3. Fallback to any openable BACK camera, then FRONT/EXTERNAL camera.
     */
    fun selectDefaultCameraId(units: List<CameraUnitReport>): String? {
        val valid = units.filter { it.queryError == null && it.isDirectlyOpenable }
        if (valid.isEmpty()) return null

        fun score(u: CameraUnitReport): Long {
            var s = 0L
            if (u.lensFacing == "BACK") s += 1_000_000_000L
            if (u.outputs?.previewAndJpegCompatible == true) s += 500_000_000L
            if (u.isLogicalMultiCamera) s += 100_000_000L
            if (u.lens?.inferredRole == InferredLensRole.MAIN || u.lens?.inferredRole == InferredLensRole.LOGICAL_REAR) {
                s += 50_000_000L
            }
            s += hardwareLevelRank(u.hardwareLevel) * 10_000_000L
            if (u.exposure?.supportsAutoExposure == true) s += 2_000_000L
            val maxJpegArea = u.outputs?.recommendedStandardJpegSize?.area ?: 0L
            s += (maxJpegArea / 10_000L).coerceAtMost(1_000_000L)
            return s
        }

        return valid.maxByOrNull { score(it) }?.cameraId
    }

    /**
     * Chooses a high-resolution STANDARD JPEG size (preferring 4:3 still photo aspect ratio).
     * Intentionally ignores highResolutionJpegSizes to avoid heavy multi-frame / slow capture latency.
     */
    fun chooseStandardJpegSize(jpegSizes: List<SizeInfo>): SizeInfo? {
        val valid = jpegSizes.filter { it.width > 0 && it.height > 0 }
        if (valid.isEmpty()) return null
        val targetAspect = 4.0 / 3.0
        val fourByThree = valid.filter { abs(it.aspectRatio - targetAspect) <= 0.06 }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else valid
        return pool.maxByOrNull { it.area }
    }

    /**
     * Chooses an optimal preview size bounded to [maxWidth]x[maxHeight] whose aspect ratio closely matches [targetAspectRatio].
     */
    fun choosePreviewSize(
        previewSizes: List<SizeInfo>,
        targetAspectRatio: Double = 4.0 / 3.0,
        maxWidth: Int = 1920,
        maxHeight: Int = 1440
    ): SizeInfo? {
        val valid = previewSizes.filter { it.width > 0 && it.height > 0 }
        if (valid.isEmpty()) return null

        val bounded = valid.filter { it.width <= maxWidth && it.height <= maxHeight }
            .ifEmpty { valid }

        val aspectMatched = bounded.filter { abs(it.aspectRatio - targetAspectRatio) <= 0.08 }
        return if (aspectMatched.isNotEmpty()) {
            aspectMatched.maxByOrNull { it.area }
        } else {
            bounded.minWithOrNull(
                compareBy<SizeInfo> { abs(it.aspectRatio - targetAspectRatio) }
                    .thenByDescending { it.area }
            )
        }
    }

    /**
     * Computes Camera2 JPEG_ORIENTATION in degrees (0, 90, 180, 270) from sensor orientation,
     * device display/physical rotation degrees (0, 90, 180, 270), and lens facing.
     */
    fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceRotationDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        val normalizedSensor = ((sensorOrientation % 360) + 360) % 360
        val normalizedDevice = ((deviceRotationDegrees % 360) + 360) % 360
        val sign = if (isFrontFacing) -1 else 1
        return (normalizedSensor + normalizedDevice * sign + 360) % 360
    }

    /**
     * Resolves safe automatic 3A modes for v0.1 preview & capture without EVER forcing unsupported modes
     * or switching AE to OFF.
     */
    data class Auto3ASelection(
        val controlMode: Int = Camera2Constants.CONTROL_MODE_AUTO,
        val aeMode: Int?,
        val afMode: Int?,
        val awbMode: Int?
    )

    fun resolveAuto3AModes(raw: RawCameraCharacteristics): Auto3ASelection {
        val aeMode = when {
            Camera2Constants.CONTROL_AE_MODE_ON in raw.aeAvailableModes -> Camera2Constants.CONTROL_AE_MODE_ON
            Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH in raw.aeAvailableModes -> Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH
            else -> raw.aeAvailableModes.firstOrNull { it != Camera2Constants.CONTROL_AE_MODE_OFF }
        }
        val afMode = when {
            Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE in raw.afAvailableModes -> Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            Camera2Constants.CONTROL_AF_MODE_AUTO in raw.afAvailableModes -> Camera2Constants.CONTROL_AF_MODE_AUTO
            Camera2Constants.CONTROL_AF_MODE_OFF in raw.afAvailableModes -> Camera2Constants.CONTROL_AF_MODE_OFF
            else -> raw.afAvailableModes.firstOrNull()
        }
        val awbMode = when {
            Camera2Constants.CONTROL_AWB_MODE_AUTO in raw.awbAvailableModes -> Camera2Constants.CONTROL_AWB_MODE_AUTO
            else -> raw.awbAvailableModes.firstOrNull { it != Camera2Constants.CONTROL_AWB_MODE_OFF }
        }
        return Auto3ASelection(
            controlMode = Camera2Constants.CONTROL_MODE_AUTO,
            aeMode = aeMode,
            afMode = afMode,
            awbMode = awbMode
        )
    }

    fun toPrettyJson(report: CameraDeviceReport): String = reportJson.encodeToString(report)

    fun lensFacingName(code: Int?): String = when (code) {
        Camera2Constants.LENS_FACING_FRONT -> "FRONT"
        Camera2Constants.LENS_FACING_BACK -> "BACK"
        Camera2Constants.LENS_FACING_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    fun hardwareLevelName(code: Int?): String = when (code) {
        Camera2Constants.HARDWARE_LEVEL_LEGACY -> "LEGACY"
        Camera2Constants.HARDWARE_LEVEL_LIMITED -> "LIMITED"
        Camera2Constants.HARDWARE_LEVEL_FULL -> "FULL"
        Camera2Constants.HARDWARE_LEVEL_3 -> "LEVEL_3"
        Camera2Constants.HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    fun hardwareLevelRank(level: String): Int = when (level) {
        "LEVEL_3" -> 5
        "FULL" -> 4
        "LIMITED" -> 3
        "EXTERNAL" -> 2
        "LEGACY" -> 1
        else -> 0
    }

    fun capabilityName(code: Int): String = when (code) {
        Camera2Constants.CAPABILITY_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        Camera2Constants.CAPABILITY_MANUAL_SENSOR -> "MANUAL_SENSOR"
        Camera2Constants.CAPABILITY_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        Camera2Constants.CAPABILITY_RAW -> "RAW"
        Camera2Constants.CAPABILITY_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        Camera2Constants.CAPABILITY_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        Camera2Constants.CAPABILITY_BURST_CAPTURE -> "BURST_CAPTURE"
        Camera2Constants.CAPABILITY_YUV_REPROCESSING -> "YUV_REPROCESSING"
        Camera2Constants.CAPABILITY_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        Camera2Constants.CAPABILITY_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        Camera2Constants.CAPABILITY_MOTION_TRACKING -> "MOTION_TRACKING"
        Camera2Constants.CAPABILITY_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        Camera2Constants.CAPABILITY_MONOCHROME -> "MONOCHROME"
        Camera2Constants.CAPABILITY_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        Camera2Constants.CAPABILITY_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
        Camera2Constants.CAPABILITY_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
        Camera2Constants.CAPABILITY_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        Camera2Constants.CAPABILITY_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
        Camera2Constants.CAPABILITY_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
        Camera2Constants.CAPABILITY_STREAM_USE_CASE -> "STREAM_USE_CASE"
        Camera2Constants.CAPABILITY_COLOR_SPACE_PROFILES -> "COLOR_SPACE_PROFILES"
        else -> "CAPABILITY_$code"
    }

    fun aeModeName(code: Int): String = when (code) {
        Camera2Constants.CONTROL_AE_MODE_OFF -> "OFF"
        Camera2Constants.CONTROL_AE_MODE_ON -> "ON"
        Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH -> "ON_AUTO_FLASH"
        Camera2Constants.CONTROL_AE_MODE_ON_ALWAYS_FLASH -> "ON_ALWAYS_FLASH"
        Camera2Constants.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE -> "ON_AUTO_FLASH_REDEYE"
        Camera2Constants.CONTROL_AE_MODE_ON_EXTERNAL_FLASH -> "ON_EXTERNAL_FLASH"
        Camera2Constants.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY -> "ON_LOW_LIGHT_BOOST"
        else -> "AE_$code"
    }

    fun aePriorityModeName(code: Int): String = when (code) {
        Camera2Constants.CONTROL_AE_PRIORITY_MODE_OFF -> "OFF"
        Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY -> "SENSOR_SENSITIVITY_PRIORITY"
        Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY -> "SENSOR_EXPOSURE_TIME_PRIORITY"
        else -> "AE_PRIORITY_$code"
    }

    fun afModeName(code: Int): String = when (code) {
        Camera2Constants.CONTROL_AF_MODE_OFF -> "OFF"
        Camera2Constants.CONTROL_AF_MODE_AUTO -> "AUTO"
        Camera2Constants.CONTROL_AF_MODE_MACRO -> "MACRO"
        Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "CONTINUOUS_VIDEO"
        Camera2Constants.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "CONTINUOUS_PICTURE"
        Camera2Constants.CONTROL_AF_MODE_EDOF -> "EDOF"
        else -> "AF_$code"
    }

    fun awbModeName(code: Int): String = when (code) {
        Camera2Constants.CONTROL_AWB_MODE_OFF -> "OFF"
        Camera2Constants.CONTROL_AWB_MODE_AUTO -> "AUTO"
        Camera2Constants.CONTROL_AWB_MODE_INCANDESCENT -> "INCANDESCENT"
        Camera2Constants.CONTROL_AWB_MODE_FLUORESCENT -> "FLUORESCENT"
        Camera2Constants.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "WARM_FLUORESCENT"
        Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT -> "DAYLIGHT"
        Camera2Constants.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "CLOUDY_DAYLIGHT"
        Camera2Constants.CONTROL_AWB_MODE_TWILIGHT -> "TWILIGHT"
        Camera2Constants.CONTROL_AWB_MODE_SHADE -> "SHADE"
        else -> "AWB_$code"
    }

    fun oisModeName(code: Int): String = when (code) {
        Camera2Constants.OIS_MODE_OFF -> "OFF"
        Camera2Constants.OIS_MODE_ON -> "ON"
        else -> "OIS_$code"
    }

    fun focusCalibrationName(code: Int?): String = when (code) {
        Camera2Constants.FOCUS_CALIBRATION_UNCALIBRATED -> "UNCALIBRATED"
        Camera2Constants.FOCUS_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
        Camera2Constants.FOCUS_CALIBRATION_CALIBRATED -> "CALIBRATED"
        else -> "UNKNOWN"
    }

    fun formatExposureDuration(ns: Long): String {
        if (ns <= 0L) return "${ns}ns"
        val seconds = ns / 1_000_000_000.0
        return if (seconds >= 0.5) {
            String.format(java.util.Locale.US, "%.2fs", seconds)
        } else {
            val denom = (1_000_000_000.0 / ns).toLong().coerceAtLeast(1L)
            "1/${denom}s (${String.format(java.util.Locale.US, "%.2f", ns / 1_000_000.0)}ms)"
        }
    }
}
