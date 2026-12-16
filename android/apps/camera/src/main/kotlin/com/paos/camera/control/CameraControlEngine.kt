package com.paos.camera.control

import com.paos.camera.model.CameraUnitReport
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.InferredLensRole
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RectInfo
import com.paos.camera.scanner.Camera2Constants
import com.paos.camera.scanner.CameraCapabilityEvaluator
import com.paos.camera.scanner.RawCameraCharacteristics
import java.time.Instant
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Unified pure-JVM Camera2 parameter control, clamping, exposure linkage, tap-to-focus coordinate
 * mapping, logical multi-camera lens discovery, closed-loop CaptureResult verification, and
 * future Cloud AI policy arbitration engine.
 *
 * Design invariants:
 * 1. Preview and final JPEG still capture ALWAYS call [resolveRequestParams] with the same [CameraControlState].
 * 2. Never hardcodes Xiaomi physical IDs ("2", "3", "4") — discovers roles/zoom dynamically from real characteristics.
 * 3. User-LOCKED parameters ALWAYS take strict precedence over AI policy suggestions.
 * 4. Never claims uncalibrated Kelvin or uncalibrated focus distance as exact physical units.
 */
object CameraControlEngine {

    /** Threshold above which manual shutter slows down viewfinder framerate (> 100ms = < 10fps). */
    const val LONG_EXPOSURE_PREVIEW_WARNING_NS: Long = 100_000_000L
    private const val STANDARD_PREVIEW_FRAME_DURATION_NS: Long = 33_333_333L // ~30fps floor
    private const val DEFAULT_SHUTTER_NS: Long = 10_000_000L // 1/100s fallback
    private const val DEFAULT_ISO: Int = 200
    private val NEUTRAL_RGBG_GAINS: List<Float> = listOf(1.85f, 1.0f, 1.0f, 1.65f)
    private val IDENTITY_3X3_TRANSFORM: List<Float> = listOf(
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    )

    /**
     * Computes effective live hardware bounds for the currently active camera & physical lens.
     * On logical multi-cameras (e.g. Xiaomi 15 Pro Rear ID 0), when [activePhysicalCameraId] is reported
     * (e.g., Telephoto physical ID 4 with ISO max 1119), bounds tighten dynamically to that physical lens!
     */
    fun computeActiveLensBounds(
        unit: CameraUnitReport,
        raw: RawCameraCharacteristics,
        activePhysicalCameraId: String? = null
    ): ActiveLensBounds {
        val activePhys = activePhysicalCameraId?.let { pid ->
            unit.physicalCameras.firstOrNull { it.physicalCameraId == pid && it.queryError == null }
        }
        val expRange = intersectLongRange(unit.exposure?.exposureTimeRangeNs, activePhys?.exposureTimeRangeNs)
        val isoRange = intersectIntRange(unit.exposure?.isoSensitivityRange, activePhys?.isoSensitivityRange)
        val minFocus = activePhys?.minimumFocusDistanceDiopters
            ?: unit.focus?.minimumFocusDistanceDiopters
            ?: 0f
        val focusCalib = activePhys?.focusDistanceCalibration?.takeIf { it != "UNKNOWN" }
            ?: unit.focus?.focusDistanceCalibration
            ?: "UNKNOWN"

        val supportsShutter = (unit.exposure?.supportsManualShutter == true) &&
            (activePhys == null || activePhys.supportsManualShutter) &&
            expRange != null
        val supportsIso = (unit.exposure?.supportsManualIso == true) &&
            (activePhys == null || activePhys.supportsManualIso) &&
            isoRange != null
        val supportsFocus = (unit.focus?.supportsManualFocus == true) &&
            (activePhys == null || activePhys.supportsManualFocus) &&
            minFocus > 0f
        val supportsWb = (unit.whiteBalance?.supportsManualWhiteBalanceParameters == true) &&
            (activePhys == null || activePhys.supportsManualWhiteBalanceParameters)

        val supportedPresets = WhiteBalancePreset.entries.filter { preset ->
            preset == WhiteBalancePreset.AUTO ||
                (unit.whiteBalance?.awbAvailableModes?.contains(preset.awbModeName) == true)
        }.ifEmpty { listOf(WhiteBalancePreset.AUTO) }

        val zoomRange = unit.lens?.zoomRatioRange
            ?: unit.lens?.maxDigitalZoom?.takeIf { it >= 1f }?.let { FloatRangeInfo(1.0f, it) }
            ?: FloatRangeInfo(1.0f, 1.0f)
        val usesControlZoomRatio = Camera2Constants.KEY_CONTROL_ZOOM_RATIO in raw.availableRequestKeyNames
        val supportsZoom = usesControlZoomRatio || (zoomRange.max > zoomRange.min + 0.01f)

        val supportsTapAf = (unit.focus?.supportsAutoFocus == true) &&
            (unit.focus.maxAfRegions > 0) &&
            (unit.activeArraySize != null)

        val supportsNativeShutterPrio = (unit.exposure?.supportsNativeShutterPriority == true) &&
            (activePhys == null || activePhys.aeAvailablePriorityModes.isEmpty() ||
                "SENSOR_EXPOSURE_TIME_PRIORITY" in activePhys.aeAvailablePriorityModes)
        val supportsNativeIsoPrio = (unit.exposure?.supportsNativeIsoPriority == true) &&
            (activePhys == null || activePhys.aeAvailablePriorityModes.isEmpty() ||
                "SENSOR_SENSITIVITY_PRIORITY" in activePhys.aeAvailablePriorityModes)

        return ActiveLensBounds(
            logicalCameraId = unit.cameraId,
            activePhysicalCameraId = activePhys?.physicalCameraId ?: activePhysicalCameraId,
            supportsManualShutter = supportsShutter,
            supportsManualIso = supportsIso,
            supportsNativeShutterPriority = supportsNativeShutterPrio,
            supportsNativeIsoPriority = supportsNativeIsoPrio,
            supportsManualFocus = supportsFocus,
            supportsManualWhiteBalance = supportsWb,
            supportsAeLock = unit.exposure?.supportsAeLock == true,
            supportsAwbLock = unit.whiteBalance?.supportsAwbLock == true,
            supportsTapToFocus = supportsTapAf,
            exposureTimeRangeNs = expRange,
            isoSensitivityRange = isoRange,
            maxAnalogSensitivity = activePhys?.maxAnalogSensitivity ?: unit.exposure?.maxAnalogSensitivity,
            maxFrameDurationNs = activePhys?.maxFrameDurationNs ?: unit.exposure?.maxFrameDurationNs,
            aeCompensationRange = unit.exposure?.aeCompensationRange,
            aeCompensationStep = unit.exposure?.aeCompensationStep,
            minimumFocusDistanceDiopters = minFocus,
            focusDistanceCalibration = focusCalib,
            supportedAwbPresets = supportedPresets,
            zoomRatioRange = zoomRange,
            supportsZoomRatioControl = supportsZoom,
            usesControlZoomRatio = usesControlZoomRatio
        )
    }

    /**
     * Dynamically discovers selectable lens targets for a logical multi-camera (or single camera)
     * strictly from real reported focal lengths and zoomRatioRange — ZERO hardcoded Camera IDs!
     */
    fun discoverLogicalLensTargets(
        unit: CameraUnitReport,
        raw: RawCameraCharacteristics
    ): List<LogicalLensTarget> {
        val zoomRange = unit.lens?.zoomRatioRange
            ?: unit.lens?.maxDigitalZoom?.takeIf { it >= 1f }?.let { FloatRangeInfo(1.0f, it) }
            ?: FloatRangeInfo(1.0f, 1.0f)

        val validPhys = unit.physicalCameras.filter { it.queryError == null && it.focalLengthsMm.isNotEmpty() }
        if (!unit.isLogicalMultiCamera || validPhys.size < 2) {
            val singleRole = unit.lens?.inferredRole ?: InferredLensRole.MAIN
            return listOf(
                LogicalLensTarget(
                    targetId = "cam_${unit.cameraId}_1x",
                    logicalCameraId = unit.cameraId,
                    expectedPhysicalCameraId = validPhys.singleOrNull()?.physicalCameraId,
                    role = singleRole,
                    focalLengthMm = unit.lens?.focalLengthsMm?.firstOrNull(),
                    zoomRatio = 1.0f.coerceIn(zoomRange.min, zoomRange.max),
                    labelZoomText = "1x",
                    isPhysicalLensTarget = false
                )
            )
        }

        // Identify main focal length: prefer logical camera's primary focal length, else median of physical focals
        val sortedByFocal = validPhys.sortedBy { it.focalLengthsMm.first() }
        val logicalFocal = unit.lens?.focalLengthsMm?.firstOrNull()
        val mainPhys = if (logicalFocal != null) {
            sortedByFocal.minByOrNull { abs(it.focalLengthsMm.first() - logicalFocal) } ?: sortedByFocal[sortedByFocal.size / 2]
        } else {
            sortedByFocal[sortedByFocal.size / 2]
        }
        val mainFocal = mainPhys.focalLengthsMm.first().coerceAtLeast(0.1f)
        val mainDiag = mainPhys.sensorPhysicalSizeMm
            ?.takeIf { it.widthMm > 0f && it.heightMm > 0f }
            ?.let { hypot(it.widthMm.toDouble(), it.heightMm.toDouble()) }

        val targets = mutableListOf<LogicalLensTarget>()
        for (phys in sortedByFocal) {
            val f = phys.focalLengthsMm.first()
            val physDiag = phys.sensorPhysicalSizeMm
                ?.takeIf { it.widthMm > 0f && it.heightMm > 0f }
                ?.let { hypot(it.widthMm.toDouble(), it.heightMm.toDouble()) }
            // Prefer true 35mm-equivalent optical magnification (accounts for different sensor crop factors
            // across main / ultra-wide / periscope telephoto); fall back to raw focal ratio if unavailable.
            val rawRatio = if (mainDiag != null && physDiag != null && physDiag > 0.0) {
                ((f.toDouble() / physDiag) / (mainFocal.toDouble() / mainDiag)).toFloat()
            } else {
                f / mainFocal
            }
            val role = when {
                phys.physicalCameraId == mainPhys.physicalCameraId -> InferredLensRole.MAIN
                rawRatio < 0.78f -> InferredLensRole.ULTRA_WIDE
                rawRatio > 1.35f -> InferredLensRole.TELEPHOTO
                else -> InferredLensRole.AUXILIARY
            }
            val snappedRatio = when {
                role == InferredLensRole.ULTRA_WIDE && abs(rawRatio - zoomRange.min) <= 0.04f -> zoomRange.min
                role == InferredLensRole.TELEPHOTO && rawRatio >= 1.8f && abs(rawRatio - rawRatio.roundToInt()) <= 0.08f ->
                    rawRatio.roundToInt().toFloat()
                else -> rawRatio
            }
            val targetZoom = when (role) {
                InferredLensRole.MAIN -> 1.0f.coerceIn(zoomRange.min, zoomRange.max)
                InferredLensRole.ULTRA_WIDE -> {
                    if (zoomRange.min < 0.95f) max(zoomRange.min, snappedRatio.coerceAtLeast(zoomRange.min))
                    else zoomRange.min
                }
                InferredLensRole.TELEPHOTO -> snappedRatio.coerceIn(zoomRange.min, zoomRange.max)
                else -> snappedRatio.coerceIn(zoomRange.min, zoomRange.max)
            }
            val displayZoom = formatZoomBadge(targetZoom)
            targets.add(
                LogicalLensTarget(
                    targetId = "phys_${phys.physicalCameraId}",
                    logicalCameraId = unit.cameraId,
                    expectedPhysicalCameraId = phys.physicalCameraId,
                    role = role,
                    focalLengthMm = f,
                    zoomRatio = targetZoom,
                    labelZoomText = displayZoom,
                    isPhysicalLensTarget = true
                )
            )
        }
        return targets.sortedBy { it.zoomRatio }
    }

    /**
     * Re-validates and clamps an existing [CameraControlState] whenever camera/lens switches
     * (e.g. Main -> Telephoto ISO drops from 3188 to 1119; Rear -> Front disables Manual Focus).
     */
    fun clampStateToBounds(
        state: CameraControlState,
        bounds: ActiveLensBounds
    ): CameraControlState {
        val exp = state.exposure
        val clampedShutter = exp.targetShutterNs?.let { ns ->
            bounds.exposureTimeRangeNs?.let { ns.coerceIn(it.min, it.max) }
        }
        val clampedIso = exp.targetIso?.let { iso ->
            bounds.isoSensitivityRange?.let { iso.coerceIn(it.min, it.max) }
        }
        val clampedEv = bounds.aeCompensationRange?.let { exp.evCompensationSteps.coerceIn(it.min, it.max) } ?: 0
        val nextExp = exp.copy(
            shutterMode = if (!bounds.supportsManualShutter && exp.shutterMode != ParamControlMode.AUTO) {
                ParamControlMode.AUTO
            } else {
                exp.shutterMode
            },
            targetShutterNs = clampedShutter,
            isoMode = if (!bounds.supportsManualIso && exp.isoMode != ParamControlMode.AUTO) {
                ParamControlMode.AUTO
            } else {
                exp.isoMode
            },
            targetIso = clampedIso,
            evCompensationSteps = clampedEv,
            aeLocked = exp.aeLocked && (bounds.supportsAeLock || (bounds.supportsManualShutter && bounds.supportsManualIso))
        )

        val foc = state.focus
        val nextFocus = if (!bounds.supportsManualFocus) {
            foc.copy(
                mode = ParamControlMode.AUTO,
                targetFocusDistanceDiopters = null,
                tapPoint = if (bounds.supportsTapToFocus) foc.tapPoint else null
            )
        } else {
            foc.copy(
                targetFocusDistanceDiopters = foc.targetFocusDistanceDiopters?.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
            )
        }

        val wb = state.whiteBalance
        val validPreset = if (wb.preset in bounds.supportedAwbPresets) wb.preset else WhiteBalancePreset.AUTO
        val nextWb = if (!bounds.supportsManualWhiteBalance &&
            (wb.mode == ParamControlMode.MANUAL || (wb.mode == ParamControlMode.LOCKED && wb.lockSource == WhiteBalanceLockSource.MANUAL_CC))
        ) {
            wb.copy(mode = ParamControlMode.AUTO, lockSource = WhiteBalanceLockSource.NONE, preset = validPreset)
        } else {
            wb.copy(
                preset = validPreset,
                targetApproximateKelvin = wb.targetApproximateKelvin?.coerceIn(2500, 8500)
            )
        }

        val clampedZoom = state.requestedZoomRatio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
        return state.copy(
            exposure = nextExp,
            focus = nextFocus,
            whiteBalance = nextWb,
            requestedZoomRatio = clampedZoom,
            activePhysicalCameraId = bounds.activePhysicalCameraId,
            activeBounds = bounds
        )
    }

    /**
     * Smoothly initializes manual shutter/ISO values from real observed [CaptureResultSnapshot]
     * when transitioning from AUTO to PRO/Manual to prevent abrupt brightness jumps.
     */
    fun seedManualExposureFromTelemetry(
        current: ExposureControlState,
        telemetry: CaptureResultSnapshot?,
        bounds: ActiveLensBounds
    ): ExposureControlState {
        val expRange = bounds.exposureTimeRangeNs
        val isoRange = bounds.isoSensitivityRange
        val seededShutter = current.targetShutterNs
            ?: telemetry?.sensorExposureTimeNs
            ?: DEFAULT_SHUTTER_NS
        val seededIso = current.targetIso
            ?: telemetry?.sensorSensitivityIso
            ?: DEFAULT_ISO
        return current.copy(
            targetShutterNs = expRange?.let { seededShutter.coerceIn(it.min, it.max) } ?: seededShutter,
            targetIso = isoRange?.let { seededIso.coerceIn(it.min, it.max) } ?: seededIso
        )
    }

    fun seedManualFocusFromTelemetry(
        current: FocusControlState,
        telemetry: CaptureResultSnapshot?,
        bounds: ActiveLensBounds
    ): FocusControlState {
        if (!bounds.supportsManualFocus) return current.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null)
        val seeded = current.targetFocusDistanceDiopters
            ?: telemetry?.lensFocusDistanceDiopters
            ?: (bounds.minimumFocusDistanceDiopters * 0.25f)
        return current.copy(
            targetFocusDistanceDiopters = seeded.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
        )
    }

    fun seedManualWhiteBalanceFromTelemetry(
        current: WhiteBalanceControlState,
        telemetry: CaptureResultSnapshot?
    ): WhiteBalanceControlState {
        val gains = current.targetGainsRgbg?.takeIf { it.size == 4 }
            ?: telemetry?.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }
            ?: NEUTRAL_RGBG_GAINS
        val transform = current.targetTransform3x3?.takeIf { it.size == 9 }
            ?: telemetry?.colorCorrectionTransform3x3?.takeIf { it.size == 9 }
        val approxK = current.targetApproximateKelvin ?: estimateApproximateKelvinFromGains(gains)
        return current.copy(
            targetGainsRgbg = gains,
            targetTransform3x3 = transform,
            targetApproximateKelvin = approxK.coerceIn(2500, 8500)
        )
    }

    /**
     * Unified resolver converting [CameraControlState] + active lens characteristics into exact,
     * validated [ResolvedCameraRequestParams] applied identically to BOTH preview and final JPEG capture!
     */
    fun resolveRequestParams(
        state: CameraControlState,
        raw: RawCameraCharacteristics,
        unit: CameraUnitReport,
        baselineAutoTelemetry: CaptureResultSnapshot?,
        displayRotationDegrees: Int = 0,
        feedbackSolvedShutterNs: Long? = null,
        feedbackSolvedIso: Int? = null,
        lastAutoWbTransform3x3: List<Float>? = null,
        lastAutoWbGainsRgbg: List<Float>? = null
    ): ResolvedCameraRequestParams {
        val bounds = state.activeBounds ?: computeActiveLensBounds(unit, raw, state.activePhysicalCameraId)
        val auto3A = CameraCapabilityEvaluator.resolveAuto3AModes(raw)
        val notes = mutableListOf<String>()

        // === 1. Zoom & Logical Lens Target ===
        val selectedTarget = state.availableLensTargets.firstOrNull { it.targetId == state.selectedLensTargetId }
        val zoomRatio = if (bounds.supportsZoomRatioControl) {
            state.requestedZoomRatio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
        } else {
            null
        }
        val usesControlZoomRatio = bounds.usesControlZoomRatio
        val scalerCropFallbackActive = zoomRatio != null && !usesControlZoomRatio && zoomRatio > 1.001f
        val scalerCropRegion = if (scalerCropFallbackActive && unit.activeArraySize != null) {
            CameraCoordinateMapper.computeScalerCropRegion(unit.activeArraySize, zoomRatio!!)
        } else {
            null
        }

        // === AUTO MODE SHORTCUT (strictly automatic 3A + optional zoom/tap-to-focus) ===
        if (state.shootingMode == ShootingMode.AUTO) {
            val tapRect = if (bounds.supportsTapToFocus && state.focus.tapPoint != null && unit.activeArraySize != null) {
                CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
                    imagePoint = state.focus.tapPoint,
                    activeArray = unit.activeArraySize,
                    sensorOrientation = unit.sensorOrientation,
                    displayRotationDegrees = displayRotationDegrees,
                    isFrontFacing = unit.lensFacing == "FRONT",
                    usesControlZoomRatio = usesControlZoomRatio,
                    zoomRatio = zoomRatio ?: 1.0f,
                    scalerCropRegion = scalerCropRegion
                )
            } else {
                null
            }
            val afModeAuto = if (tapRect != null && Camera2Constants.CONTROL_AF_MODE_AUTO in raw.afAvailableModes) {
                Camera2Constants.CONTROL_AF_MODE_AUTO
            } else {
                auto3A.afMode
            }
            val evStepsAuto = bounds.aeCompensationRange?.let { state.exposure.evCompensationSteps.coerceIn(it.min, it.max) } ?: 0
            return ResolvedCameraRequestParams(
                shootingMode = ShootingMode.AUTO,
                controlMode = Camera2Constants.CONTROL_MODE_AUTO,
                aeMode = auto3A.aeMode,
                aePriorityMode = if (Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE in raw.availableRequestKeyNames) {
                    Camera2Constants.CONTROL_AE_PRIORITY_MODE_OFF
                } else null,
                aeLock = if (bounds.supportsAeLock) false else null,
                aeExposureCompensation = if (bounds.aeCompensationRange != null) evStepsAuto else null,
                sensorExposureTimeNs = null,
                sensorSensitivityIso = null,
                sensorFrameDurationNs = null,
                postRawSensitivityBoost = null,
                exposureLinkageMode = "AUTO_AE",
                requiresLumaFeedback = false,
                evBiasStops = 0.0,
                afMode = afModeAuto,
                lensFocusDistanceDiopters = null,
                afMeteringRect = tapRect,
                aeMeteringRect = if ((raw.maxRegionsAe ?: 0) > 0) tapRect else null,
                afTriggerNonce = if (tapRect != null) state.focus.tapTriggerNonce else 0L,
                awbMode = auto3A.awbMode,
                awbLock = if (bounds.supportsAwbLock) false else null,
                colorCorrectionMode = null,
                colorCorrectionGainsRgbg = null,
                colorCorrectionTransformMatrix3x3 = null,
                wbLockSource = WhiteBalanceLockSource.NONE,
                zoomRatio = zoomRatio,
                usesControlZoomRatio = usesControlZoomRatio,
                scalerCropFallbackActive = scalerCropFallbackActive,
                scalerCropRegion = scalerCropRegion,
                expectedPhysicalCameraId = selectedTarget?.expectedPhysicalCameraId,
                clampingNotes = notes
            )
        }

        // === 2. PRO MODE: Exposure & ISO (Auto / Locked / Full Manual / Native or Closed-Loop Priority) ===
        val exp = state.exposure
        val shutterControlled = exp.shutterMode != ParamControlMode.AUTO && bounds.supportsManualShutter
        val isoControlled = exp.isoMode != ParamControlMode.AUTO && bounds.supportsManualIso
        val evRange = bounds.aeCompensationRange
        val evSteps = evRange?.let { exp.evCompensationSteps.coerceIn(it.min, it.max) } ?: 0
        val evStepStops = bounds.aeCompensationStep?.let { r ->
            if (r.denominator > 0) r.numerator.toDouble() / r.denominator.toDouble() else (1.0 / 6.0)
        } ?: (1.0 / 6.0)
        val evBiasStops = evSteps * evStepStops
        val evMultiplier = 2.0.pow(evBiasStops)

        var aeMode: Int? = auto3A.aeMode
        var aePriorityMode: Int? = if (Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE in raw.availableRequestKeyNames) {
            Camera2Constants.CONTROL_AE_PRIORITY_MODE_OFF
        } else null
        var aeLock: Boolean? = if (bounds.supportsAeLock) false else null
        var aeComp: Int? = if (evRange != null) evSteps else null
        var resolvedShutterNs: Long? = null
        var resolvedIso: Int? = null
        var resolvedFrameDurNs: Long? = null
        var postRawBoost: Int? = null
        var shutterClamped = false
        var isoClamped = false
        var longExpWarn = false
        var digitalGainWarn = false
        var requiresLumaFeedback = false
        var linkageMode = "AUTO_AE"

        if (exp.shutterMode != ParamControlMode.AUTO && !bounds.supportsManualShutter) {
            notes.add("Manual shutter unsupported on active lens; fell back to Auto AE.")
        }
        if (exp.isoMode != ParamControlMode.AUTO && !bounds.supportsManualIso) {
            notes.add("Manual ISO unsupported on active lens; fell back to Auto AE.")
        }

        when {
            !shutterControlled && !isoControlled -> {
                if (exp.aeLocked && bounds.supportsAeLock) {
                    aeLock = true
                    linkageMode = "AE_LOCKED"
                } else {
                    linkageMode = "AUTO_AE"
                }
            }
            shutterControlled && isoControlled -> {
                val sRange = bounds.exposureTimeRangeNs!!
                val iRange = bounds.isoSensitivityRange!!
                val rawShutter = exp.targetShutterNs ?: baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS
                val rawIso = exp.targetIso ?: baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO
                val sClamped = rawShutter.coerceIn(sRange.min, sRange.max)
                val iClamped = rawIso.coerceIn(iRange.min, iRange.max)
                shutterClamped = sClamped != rawShutter
                isoClamped = iClamped != rawIso
                if (shutterClamped) notes.add("Shutter clamped to [${sRange.min}, ${sRange.max}] ns")
                if (isoClamped) notes.add("ISO clamped to [${iRange.min}, ${iRange.max}]")

                aeMode = Camera2Constants.CONTROL_AE_MODE_OFF
                aePriorityMode = if (Camera2Constants.KEY_CONTROL_AE_PRIORITY_MODE in raw.availableRequestKeyNames) {
                    Camera2Constants.CONTROL_AE_PRIORITY_MODE_OFF
                } else null
                aeLock = null
                aeComp = null
                resolvedShutterNs = sClamped
                resolvedIso = iClamped
                linkageMode = "FULL_MANUAL"
            }
            shutterControlled && !isoControlled -> {
                val sRange = bounds.exposureTimeRangeNs!!
                val iRange = bounds.isoSensitivityRange
                val rawShutter = exp.targetShutterNs ?: baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS
                val sClamped = rawShutter.coerceIn(sRange.min, sRange.max)
                shutterClamped = sClamped != rawShutter
                if (bounds.supportsNativeShutterPriority) {
                    aeMode = auto3A.aeMode ?: Camera2Constants.CONTROL_AE_MODE_ON
                    aePriorityMode = Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY
                    aeLock = if (bounds.supportsAeLock) false else null
                    aeComp = if (evRange != null) evSteps else null
                    resolvedShutterNs = sClamped
                    resolvedIso = null
                    requiresLumaFeedback = false
                    linkageMode = "NATIVE_SHUTTER_PRIORITY"
                } else if (iRange != null && bounds.supportsManualIso) {
                    val solvedIsoRaw = if (feedbackSolvedIso != null) {
                        feedbackSolvedIso
                    } else {
                        val baseShutter = (baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS).coerceAtLeast(1L).toDouble()
                        val baseIso = (baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO).coerceAtLeast(1).toDouble()
                        val targetProduct = baseShutter * baseIso * evMultiplier
                        (targetProduct / sClamped.toDouble()).roundToInt()
                    }
                    val solvedIso = solvedIsoRaw.coerceIn(iRange.min, iRange.max)
                    isoClamped = solvedIso != solvedIsoRaw
                    if (isoClamped) notes.add("Shutter-priority ISO hit lens bound [${iRange.min}, ${iRange.max}]")

                    aeMode = Camera2Constants.CONTROL_AE_MODE_OFF
                    aeLock = null
                    aeComp = null
                    resolvedShutterNs = sClamped
                    resolvedIso = solvedIso
                    requiresLumaFeedback = true
                    linkageMode = "SHUTTER_PRIORITY"
                } else {
                    notes.add("ISO range unavailable for shutter-priority linkage; kept Auto AE.")
                }
            }
            !shutterControlled && isoControlled -> {
                val sRange = bounds.exposureTimeRangeNs
                val iRange = bounds.isoSensitivityRange!!
                val rawIso = exp.targetIso ?: baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO
                val iClamped = rawIso.coerceIn(iRange.min, iRange.max)
                isoClamped = iClamped != rawIso
                if (bounds.supportsNativeIsoPriority) {
                    aeMode = auto3A.aeMode ?: Camera2Constants.CONTROL_AE_MODE_ON
                    aePriorityMode = Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY
                    aeLock = if (bounds.supportsAeLock) false else null
                    aeComp = if (evRange != null) evSteps else null
                    resolvedShutterNs = null
                    resolvedIso = iClamped
                    requiresLumaFeedback = false
                    linkageMode = "NATIVE_ISO_PRIORITY"
                } else if (sRange != null && bounds.supportsManualShutter) {
                    val solvedShutterRaw = if (feedbackSolvedShutterNs != null) {
                        feedbackSolvedShutterNs
                    } else {
                        val baseShutter = (baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS).coerceAtLeast(1L).toDouble()
                        val baseIso = (baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO).coerceAtLeast(1).toDouble()
                        val targetProduct = baseShutter * baseIso * evMultiplier
                        (targetProduct / iClamped.toDouble()).roundToLong()
                    }
                    val solvedShutter = solvedShutterRaw.coerceIn(sRange.min, sRange.max)
                    shutterClamped = solvedShutter != solvedShutterRaw
                    if (shutterClamped) notes.add("ISO-priority shutter hit lens bound [${sRange.min}, ${sRange.max}] ns")

                    aeMode = Camera2Constants.CONTROL_AE_MODE_OFF
                    aeLock = null
                    aeComp = null
                    resolvedShutterNs = solvedShutter
                    resolvedIso = iClamped
                    requiresLumaFeedback = true
                    linkageMode = "ISO_PRIORITY"
                } else {
                    notes.add("Shutter range unavailable for ISO-priority linkage; kept Auto AE.")
                }
            }
        }

        // Frame duration & digital gain awareness
        if ((aeMode == Camera2Constants.CONTROL_AE_MODE_OFF ||
                aePriorityMode == Camera2Constants.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY) &&
            resolvedShutterNs != null
        ) {
            if (aeMode == Camera2Constants.CONTROL_AE_MODE_OFF) {
                val desiredFrameDur = max(resolvedShutterNs, STANDARD_PREVIEW_FRAME_DURATION_NS)
                resolvedFrameDurNs = bounds.maxFrameDurationNs?.let { maxDur ->
                    desiredFrameDur.coerceAtMost(maxDur).coerceAtLeast(resolvedShutterNs)
                } ?: desiredFrameDur
            }
            if (resolvedShutterNs > LONG_EXPOSURE_PREVIEW_WARNING_NS) {
                longExpWarn = true
                notes.add("Long exposure (${CameraCapabilityEvaluator.formatExposureDuration(resolvedShutterNs)}) reduces preview FPS.")
            }
        }
        if (resolvedIso != null) {
            val maxAnalog = bounds.maxAnalogSensitivity
            if (maxAnalog != null && resolvedIso > maxAnalog) {
                digitalGainWarn = true
                notes.add("ISO $resolvedIso exceeds max analog sensitivity $maxAnalog (digital gain active).")
            }
        }
        if (aeMode == Camera2Constants.CONTROL_AE_MODE_OFF && raw.postRawSensitivityBoostRange != null) {
            postRawBoost = 100.coerceIn(raw.postRawSensitivityBoostRange.min, raw.postRawSensitivityBoostRange.max)
        }

        // === 3. PRO MODE: Focus (Continuous AF / Tap-to-Focus / Manual Focus / Focus Lock) ===
        val foc = state.focus
        var afMode: Int? = auto3A.afMode
        var focusDist: Float? = null
        var afRect: SensorMeteringRect? = null
        var aeRect: SensorMeteringRect? = null
        var afTriggerNonce = 0L
        var focusClamped = false
        var focusUnsupported = false

        when (foc.mode) {
            ParamControlMode.MANUAL, ParamControlMode.LOCKED -> {
                if (bounds.supportsManualFocus) {
                    val rawDist = foc.targetFocusDistanceDiopters
                        ?: baselineAutoTelemetry?.lensFocusDistanceDiopters
                        ?: 0f
                    val clampedDist = rawDist.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
                    focusClamped = abs(clampedDist - rawDist) > 1e-4f
                    if (focusClamped) {
                        notes.add("Focus distance clamped to [0.0, ${bounds.minimumFocusDistanceDiopters}] D")
                    }
                    afMode = Camera2Constants.CONTROL_AF_MODE_OFF
                    focusDist = clampedDist
                } else {
                    focusUnsupported = true
                    afMode = auto3A.afMode
                    notes.add("Manual/locked focus unsupported on fixed-focus lens.")
                }
            }
            ParamControlMode.AUTO -> {
                if (bounds.supportsTapToFocus && (foc.subjectBox != null || foc.tapPoint != null) && unit.activeArraySize != null) {
                    afRect = if (foc.subjectBox != null) {
                        CameraCoordinateMapper.imageNormalizedBoxToMeteringRect(
                            subjectBox = foc.subjectBox,
                            activeArray = unit.activeArraySize,
                            sensorOrientation = unit.sensorOrientation,
                            displayRotationDegrees = displayRotationDegrees,
                            isFrontFacing = unit.lensFacing == "FRONT",
                            usesControlZoomRatio = usesControlZoomRatio,
                            zoomRatio = zoomRatio ?: 1.0f,
                            scalerCropRegion = scalerCropRegion
                        )
                    } else {
                        CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
                            imagePoint = foc.tapPoint!!,
                            activeArray = unit.activeArraySize,
                            sensorOrientation = unit.sensorOrientation,
                            displayRotationDegrees = displayRotationDegrees,
                            isFrontFacing = unit.lensFacing == "FRONT",
                            usesControlZoomRatio = usesControlZoomRatio,
                            zoomRatio = zoomRatio ?: 1.0f,
                            scalerCropRegion = scalerCropRegion
                        )
                    }
                    if (aeMode != Camera2Constants.CONTROL_AE_MODE_OFF && (raw.maxRegionsAe ?: 0) > 0) {
                        aeRect = afRect
                    }
                    afMode = if (Camera2Constants.CONTROL_AF_MODE_AUTO in raw.afAvailableModes) {
                        Camera2Constants.CONTROL_AF_MODE_AUTO
                    } else {
                        auto3A.afMode
                    }
                    afTriggerNonce = foc.tapTriggerNonce
                } else {
                    afMode = auto3A.afMode
                }
            }
        }

        // === 4. PRO MODE: White Balance (Auto / Presets / Auto-AWB Lock / Manual-CC Lock / Manual Gains + Real CCM) ===
        val wb = state.whiteBalance
        var awbMode: Int? = auto3A.awbMode
        var awbLock: Boolean? = if (bounds.supportsAwbLock) false else null
        var ccMode: Int? = null
        var ccGains: List<Float>? = null
        var ccTransform: List<Float>? = null
        var resolvedWbLockSource = WhiteBalanceLockSource.NONE
        var wbApproxKelvin = false
        var wbUnsupported = false

        val hardwareCcm = wb.targetTransform3x3?.takeIf { it.size == 9 }
            ?: lastAutoWbTransform3x3?.takeIf { it.size == 9 }
            ?: baselineAutoTelemetry?.colorCorrectionTransform3x3?.takeIf { it.size == 9 }
            ?: IDENTITY_3X3_TRANSFORM

        when (wb.mode) {
            ParamControlMode.AUTO -> {
                val presetCode = awbPresetToCamera2Code(wb.preset)
                awbMode = if (presetCode in raw.awbAvailableModes) presetCode else auto3A.awbMode
                awbLock = if (bounds.supportsAwbLock) false else null
            }
            ParamControlMode.LOCKED -> {
                val effectiveSource = when {
                    wb.lockSource != WhiteBalanceLockSource.NONE -> wb.lockSource
                    wb.targetApproximateKelvin != null -> WhiteBalanceLockSource.MANUAL_CC
                    wb.preset != WhiteBalancePreset.AUTO -> WhiteBalanceLockSource.PRESET
                    else -> WhiteBalanceLockSource.AUTO_AWB
                }
                resolvedWbLockSource = effectiveSource
                when (effectiveSource) {
                    WhiteBalanceLockSource.MANUAL_CC -> {
                        if (bounds.supportsManualWhiteBalance) {
                            val lockedGains = when {
                                wb.targetGainsRgbg?.size == 4 -> wb.targetGainsRgbg
                                wb.targetApproximateKelvin != null -> approximateKelvinToRgbgGains(wb.targetApproximateKelvin.coerceIn(2500, 8500))
                                lastAutoWbGainsRgbg?.size == 4 -> lastAutoWbGainsRgbg
                                baselineAutoTelemetry?.colorCorrectionGainsRgbg?.size == 4 -> baselineAutoTelemetry.colorCorrectionGainsRgbg
                                else -> NEUTRAL_RGBG_GAINS
                            }
                            wbApproxKelvin = wb.targetApproximateKelvin != null
                            awbMode = Camera2Constants.CONTROL_AWB_MODE_OFF
                            awbLock = null
                            ccMode = Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                            ccGains = lockedGains
                            ccTransform = hardwareCcm
                        } else {
                            wbUnsupported = true
                            notes.add("Manual white balance lock unsupported on active lens.")
                        }
                    }
                    WhiteBalanceLockSource.PRESET -> {
                        val presetCode = awbPresetToCamera2Code(wb.preset)
                        awbMode = if (presetCode in raw.awbAvailableModes) presetCode else auto3A.awbMode
                        awbLock = if (bounds.supportsAwbLock) true else null
                    }
                    WhiteBalanceLockSource.AUTO_AWB, WhiteBalanceLockSource.NONE -> {
                        if (bounds.supportsAwbLock && Camera2Constants.CONTROL_AWB_MODE_AUTO in raw.awbAvailableModes) {
                            awbMode = Camera2Constants.CONTROL_AWB_MODE_AUTO
                            awbLock = true
                        } else if (bounds.supportsManualWhiteBalance) {
                            val lockedGains = lastAutoWbGainsRgbg?.takeIf { it.size == 4 }
                                ?: baselineAutoTelemetry?.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }
                                ?: wb.targetGainsRgbg?.takeIf { it.size == 4 }
                                ?: NEUTRAL_RGBG_GAINS
                            resolvedWbLockSource = WhiteBalanceLockSource.MANUAL_CC
                            awbMode = Camera2Constants.CONTROL_AWB_MODE_OFF
                            awbLock = null
                            ccMode = Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                            ccGains = lockedGains
                            ccTransform = hardwareCcm
                        } else {
                            wbUnsupported = true
                            notes.add("White balance lock unsupported on active lens.")
                        }
                    }
                }
            }
            ParamControlMode.MANUAL -> {
                if (bounds.supportsManualWhiteBalance) {
                    val gains = when {
                        wb.targetApproximateKelvin != null -> {
                            wbApproxKelvin = true
                            approximateKelvinToRgbgGains(wb.targetApproximateKelvin.coerceIn(2500, 8500))
                        }
                        wb.targetGainsRgbg?.size == 4 -> wb.targetGainsRgbg
                        lastAutoWbGainsRgbg?.size == 4 -> lastAutoWbGainsRgbg
                        baselineAutoTelemetry?.colorCorrectionGainsRgbg?.size == 4 -> baselineAutoTelemetry.colorCorrectionGainsRgbg
                        else -> NEUTRAL_RGBG_GAINS
                    }
                    awbMode = Camera2Constants.CONTROL_AWB_MODE_OFF
                    awbLock = null
                    ccMode = Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    ccGains = gains
                    ccTransform = hardwareCcm
                } else {
                    wbUnsupported = true
                    notes.add("Manual white balance unsupported; falling back to AWB.")
                }
            }
        }

        return ResolvedCameraRequestParams(
            shootingMode = ShootingMode.PRO,
            controlMode = Camera2Constants.CONTROL_MODE_AUTO,
            aeMode = aeMode,
            aePriorityMode = aePriorityMode,
            aeLock = aeLock,
            aeExposureCompensation = aeComp,
            sensorExposureTimeNs = resolvedShutterNs,
            sensorSensitivityIso = resolvedIso,
            sensorFrameDurationNs = resolvedFrameDurNs,
            postRawSensitivityBoost = postRawBoost,
            exposureLinkageMode = linkageMode,
            requiresLumaFeedback = requiresLumaFeedback,
            evBiasStops = evBiasStops,
            shutterClamped = shutterClamped,
            isoClamped = isoClamped,
            longExposurePreviewWarning = longExpWarn,
            digitalGainWarning = digitalGainWarn,
            afMode = afMode,
            lensFocusDistanceDiopters = focusDist,
            afMeteringRect = afRect,
            aeMeteringRect = aeRect,
            afTriggerNonce = afTriggerNonce,
            focusClamped = focusClamped,
            focusUnsupported = focusUnsupported,
            awbMode = awbMode,
            awbLock = awbLock,
            colorCorrectionMode = ccMode,
            colorCorrectionGainsRgbg = ccGains,
            colorCorrectionTransformMatrix3x3 = ccTransform,
            wbLockSource = resolvedWbLockSource,
            wbIsApproximateKelvin = wbApproxKelvin,
            wbUnsupported = wbUnsupported,
            zoomRatio = zoomRatio,
            usesControlZoomRatio = usesControlZoomRatio,
            scalerCropFallbackActive = scalerCropFallbackActive,
            scalerCropRegion = scalerCropRegion,
            expectedPhysicalCameraId = selectedTarget?.expectedPhysicalCameraId,
            clampingNotes = notes
        )
    }

    /**
     * Maps a normalized preview tap coordinate `(x, y)` in `[0, 1]` to a sensor-space [SensorMeteringRect],
     * delegating to [CameraCoordinateMapper] so `CONTROL_ZOOM_RATIO` never double-crops zoom.
     */
    fun mapPreviewTapToMeteringRect(
        tap: NormalizedPoint,
        activeArray: RectInfo,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        zoomRatio: Float = 1.0f,
        regionFraction: Float = 0.14f,
        usesControlZoomRatio: Boolean = true
    ): SensorMeteringRect = CameraCoordinateMapper.imageNormalizedPointToMeteringRect(
        imagePoint = tap,
        activeArray = activeArray,
        sensorOrientation = sensorOrientation,
        displayRotationDegrees = displayRotationDegrees,
        isFrontFacing = isFrontFacing,
        usesControlZoomRatio = usesControlZoomRatio,
        zoomRatio = zoomRatio,
        regionFraction = regionFraction
    )

    /**
     * Approximate Kelvin (2500K–8500K) to Camera2 RGBG channel gains curve.
     * Explicitly uncalibrated — anchored to daylight ~5500K neutral gains so shifting warmer/cooler
     * produces smooth, predictable color adjustments without claiming calibrated photometric Kelvin.
     */
    fun approximateKelvinToRgbgGains(kelvin: Int): List<Float> {
        val k = kelvin.coerceIn(2500, 8500).toFloat()
        // Normalized offset around 5500K daylight neutral
        val t = (k - 5500f) / 3000f // approx [-1.0 .. +1.0]
        // Higher Kelvin setting in camera WB = warmer compensation (boost R, reduce B)
        val rGain = (1.85f + t * 0.75f).coerceIn(1.0f, 3.2f)
        val bGain = (1.65f - t * 0.65f).coerceIn(0.85f, 3.0f)
        return listOf(
            (rGain * 100f).roundToInt() / 100f,
            1.0f,
            1.0f,
            (bGain * 100f).roundToInt() / 100f
        )
    }

    fun estimateApproximateKelvinFromGains(gainsRgbg: List<Float>): Int {
        if (gainsRgbg.size < 4) return 5500
        val r = gainsRgbg[0].coerceAtLeast(0.1f)
        val b = gainsRgbg[3].coerceAtLeast(0.1f)
        val ratio = r / b // neutral ~ 1.85 / 1.65 = 1.12
        val approx = 5500.0 + ln(ratio / 1.12) * 2800.0
        return approx.roundToInt().coerceIn(2500, 8500)
    }

    /**
     * Section 7 Closed-Loop Verification:
     * Compares user target -> submitted CaptureRequest -> real CaptureResult snapshot,
     * allowing realistic hardware quantization tolerances and NEVER fabricating verification when metadata is null.
     */
    fun verifyAgainstCaptureResult(
        state: CameraControlState,
        resolved: ResolvedCameraRequestParams,
        actual: CaptureResultSnapshot?,
        expectedRequestVersion: Long = 0L,
        submissionState: RequestSubmissionState = RequestSubmissionState.CONFIRMED,
        submissionError: String? = null,
        verifiedAtIso: String = Instant.now().toString()
    ): ControlVerificationSnapshot {
        val bounds = state.activeBounds
        val isFailed = submissionState == RequestSubmissionState.FAILED
        val isStaleForVersion = !isFailed &&
            expectedRequestVersion > 0L &&
            (actual == null || (actual.requestVersion > 0L && actual.requestVersion < expectedRequestVersion) || submissionState == RequestSubmissionState.PENDING)
        val effectiveActual = if (isFailed || isStaleForVersion) null else actual
        val effectiveSubmissionState = when {
            isFailed -> RequestSubmissionState.FAILED
            isStaleForVersion -> RequestSubmissionState.PENDING
            actual == null -> RequestSubmissionState.PENDING
            else -> RequestSubmissionState.CONFIRMED
        }
        val metaAvailable = effectiveActual != null

        // 1. Shutter feedback
        val targetShutterDisp = state.exposure.targetShutterNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "AUTO"
        val subShutterDisp = resolved.sensorExposureTimeNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "AUTO"
        val actShutterDisp = effectiveActual?.sensorExposureTimeNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "--"
        val shutterStatus = when {
            isFailed && resolved.sensorExposureTimeNs != null -> ParamVerificationStatus.UNVERIFIED
            state.shootingMode == ShootingMode.AUTO || resolved.sensorExposureTimeNs == null -> {
                if (state.exposure.shutterMode != ParamControlMode.AUTO && bounds?.supportsManualShutter == false) {
                    ParamVerificationStatus.UNSUPPORTED
                } else {
                    ParamVerificationStatus.AUTO_MANAGED
                }
            }
            effectiveActual?.sensorExposureTimeNs == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(effectiveActual.sensorExposureTimeNs - resolved.sensorExposureTimeNs)
                val tol = max((resolved.sensorExposureTimeNs * 0.06).roundToLong(), 60_000L)
                when {
                    diff <= tol && resolved.shutterClamped -> ParamVerificationStatus.CLAMPED
                    diff <= tol -> ParamVerificationStatus.APPLIED
                    else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
        }

        // 2. ISO feedback
        val targetIsoDisp = state.exposure.targetIso?.toString() ?: "AUTO"
        val subIsoDisp = resolved.sensorSensitivityIso?.toString() ?: "AUTO"
        val actIsoDisp = effectiveActual?.sensorSensitivityIso?.toString() ?: "--"
        val isoStatus = when {
            isFailed && resolved.sensorSensitivityIso != null -> ParamVerificationStatus.UNVERIFIED
            state.shootingMode == ShootingMode.AUTO || resolved.sensorSensitivityIso == null -> {
                if (state.exposure.isoMode != ParamControlMode.AUTO && bounds?.supportsManualIso == false) {
                    ParamVerificationStatus.UNSUPPORTED
                } else {
                    ParamVerificationStatus.AUTO_MANAGED
                }
            }
            effectiveActual?.sensorSensitivityIso == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(effectiveActual.sensorSensitivityIso - resolved.sensorSensitivityIso)
                val tol = max((resolved.sensorSensitivityIso * 0.06).roundToInt(), 5)
                when {
                    diff <= tol && resolved.isoClamped -> ParamVerificationStatus.CLAMPED
                    diff <= tol -> ParamVerificationStatus.APPLIED
                    else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
        }

        // 3. Focus feedback (explicitly notes calibration level!)
        val calibNote = bounds?.focusDistanceCalibration?.let { "calibration=$it" }
        val targetFocDisp = state.focus.targetFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "AUTO"
        val subFocDisp = resolved.lensFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "AUTO"
        val actFocDisp = effectiveActual?.lensFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "--"
        val focusStatus = when {
            resolved.focusUnsupported -> ParamVerificationStatus.UNSUPPORTED
            isFailed && resolved.lensFocusDistanceDiopters != null -> ParamVerificationStatus.UNVERIFIED
            state.shootingMode == ShootingMode.AUTO || resolved.lensFocusDistanceDiopters == null -> ParamVerificationStatus.AUTO_MANAGED
            effectiveActual?.lensFocusDistanceDiopters == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(effectiveActual.lensFocusDistanceDiopters - resolved.lensFocusDistanceDiopters)
                val tol = max(resolved.lensFocusDistanceDiopters * 0.08f, 0.2f)
                when {
                    diff <= tol && resolved.focusClamped -> ParamVerificationStatus.CLAMPED
                    diff <= tol -> ParamVerificationStatus.APPLIED
                    else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
        }

        // 4. White Balance feedback
        val targetWbDisp = when {
            state.shootingMode == ShootingMode.AUTO -> "AUTO"
            state.whiteBalance.mode == ParamControlMode.LOCKED && resolved.wbLockSource == WhiteBalanceLockSource.MANUAL_CC ->
                state.whiteBalance.targetApproximateKelvin?.let { "LOCK ~${it}K" } ?: "LOCK MANUAL"
            state.whiteBalance.mode == ParamControlMode.LOCKED -> "LOCKED"
            state.whiteBalance.mode == ParamControlMode.MANUAL && state.whiteBalance.targetApproximateKelvin != null ->
                "~${state.whiteBalance.targetApproximateKelvin}K (approx)"
            state.whiteBalance.mode == ParamControlMode.MANUAL -> "MANUAL"
            else -> state.whiteBalance.preset.name
        }
        val subWbDisp = when {
            resolved.colorCorrectionGainsRgbg != null ->
                resolved.colorCorrectionGainsRgbg.joinToString(",") { String.format(java.util.Locale.US, "%.2f", it) }
            resolved.awbLock == true -> "AWB_LOCK"
            else -> resolved.awbMode?.let { CameraCapabilityEvaluator.awbModeName(it) } ?: "AUTO"
        }
        val actWbDisp = effectiveActual?.colorCorrectionGainsRgbg?.joinToString(",") {
            String.format(java.util.Locale.US, "%.2f", it)
        } ?: effectiveActual?.awbMode ?: "--"
        val wbStatus = when {
            resolved.wbUnsupported -> ParamVerificationStatus.UNSUPPORTED
            isFailed -> ParamVerificationStatus.UNVERIFIED
            state.shootingMode == ShootingMode.AUTO -> ParamVerificationStatus.AUTO_MANAGED
            resolved.colorCorrectionGainsRgbg != null -> {
                val actGains = effectiveActual?.colorCorrectionGainsRgbg
                if (actGains == null || actGains.size != 4) {
                    ParamVerificationStatus.UNVERIFIED
                } else {
                    val maxDelta = (0..3).maxOf { idx -> abs(actGains[idx] - resolved.colorCorrectionGainsRgbg[idx]) }
                    if (maxDelta <= 0.15f && (effectiveActual.awbMode == null || effectiveActual.awbMode == "OFF")) {
                        ParamVerificationStatus.APPLIED
                    } else {
                        ParamVerificationStatus.IGNORED_OR_MISMATCH
                    }
                }
            }
            resolved.awbLock == true -> {
                when (effectiveActual?.awbLock) {
                    true -> ParamVerificationStatus.APPLIED
                    false -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                    null -> ParamVerificationStatus.UNVERIFIED
                }
            }
            state.whiteBalance.preset != WhiteBalancePreset.AUTO -> {
                when {
                    effectiveActual?.awbMode == null -> ParamVerificationStatus.UNVERIFIED
                    effectiveActual.awbMode == state.whiteBalance.preset.awbModeName -> ParamVerificationStatus.APPLIED
                    else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
            else -> ParamVerificationStatus.AUTO_MANAGED
        }

        // 5. EV Compensation feedback
        val evDisp = if (state.exposure.evCompensationSteps == 0) "0" else "%+d".format(state.exposure.evCompensationSteps)
        val evSub = resolved.aeExposureCompensation?.let { if (it == 0) "0" else "%+d".format(it) } ?: "N/A"
        val evAct = effectiveActual?.aeExposureCompensation?.let { if (it == 0) "0" else "%+d".format(it) } ?: "--"
        val evStatus = when {
            isFailed && resolved.aeExposureCompensation != null -> ParamVerificationStatus.UNVERIFIED
            resolved.aeExposureCompensation == null -> ParamVerificationStatus.AUTO_MANAGED
            effectiveActual?.aeExposureCompensation == null -> ParamVerificationStatus.UNVERIFIED
            effectiveActual.aeExposureCompensation == resolved.aeExposureCompensation -> ParamVerificationStatus.APPLIED
            else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
        }

        // 6. Optical Physical Lens Switch vs. Digital Zoom verification
        val expectedPhys = resolved.expectedPhysicalCameraId
        val actualPhys = effectiveActual?.activePhysicalCameraId
        val lensMode = when {
            state.availableLensTargets.size <= 1 -> LensSwitchActualMode.SINGLE_LENS
            expectedPhys != null && actualPhys != null && actualPhys == expectedPhys ->
                LensSwitchActualMode.OPTICAL_PHYSICAL_CONFIRMED
            expectedPhys != null && actualPhys != null && actualPhys != expectedPhys ->
                LensSwitchActualMode.DIGITAL_ZOOM_ONLY
            else -> LensSwitchActualMode.UNVERIFIED
        }

        return ControlVerificationSnapshot(
            shutter = ParameterFeedback("shutter", targetShutterDisp, subShutterDisp, actShutterDisp, shutterStatus, resolved.exposureLinkageMode),
            iso = ParameterFeedback("iso", targetIsoDisp, subIsoDisp, actIsoDisp, isoStatus, if (resolved.digitalGainWarning) "digital_gain_active" else null),
            focus = ParameterFeedback("focus", targetFocDisp, subFocDisp, actFocDisp, focusStatus, calibNote),
            whiteBalance = ParameterFeedback("whiteBalance", targetWbDisp, subWbDisp, actWbDisp, wbStatus, if (resolved.wbIsApproximateKelvin) "approximate_uncalibrated_kelvin" else null),
            evCompensation = ParameterFeedback("ev", evDisp, evSub, evAct, evStatus),
            lensSwitchMode = lensMode,
            requestedZoomRatio = resolved.zoomRatio ?: 1.0f,
            actualZoomRatio = effectiveActual?.zoomRatio,
            expectedPhysicalCameraId = expectedPhys,
            actualPhysicalCameraId = actualPhys,
            captureMetadataAvailable = metaAvailable,
            requestVersion = expectedRequestVersion,
            submissionState = effectiveSubmissionState,
            submissionError = submissionError,
            verifiedAtIso = verifiedAtIso
        )
    }

    /**
     * Section 10: Applies a structured [AiPhotographyPolicy] through the unified local controller.
     * HARD INVARIANT: Any parameter currently set to [ParamControlMode.LOCKED] by the user
     * is NEVER overwritten by AI and is explicitly logged in `lockedOverridesSkipped`.
     */
    fun applyAiPolicy(
        currentState: CameraControlState,
        policy: AiPhotographyPolicy,
        unit: CameraUnitReport,
        raw: RawCameraCharacteristics,
        baselineTelemetry: CaptureResultSnapshot? = null,
        forbidLensAndZoomChanges: Boolean = false,
        userModifiedSinceStart: Set<String> = emptySet()
    ): AiPolicyApplicationResult {
        var bounds = currentState.activeBounds ?: computeActiveLensBounds(unit, raw, currentState.activePhysicalCameraId)
        val applied = mutableListOf<String>()
        val lockedSkipped = mutableListOf<String>()
        val userEditedSkipped = mutableListOf<String>()
        val unsupportedSkipped = mutableListOf<String>()

        var nextState = currentState.copy(
            shootingMode = ShootingMode.PRO,
            lastAiRationale = policy.rationale
        )

        // 1. Lens / Zoom preference (Phase 0.3 forbids AI lens/zoom switching!)
        if (!forbidLensAndZoomChanges) {
            if (policy.preferredLensRole != null) {
                val match = nextState.availableLensTargets.firstOrNull { it.role == policy.preferredLensRole }
                if (match != null) {
                    bounds = computeActiveLensBounds(unit, raw, match.expectedPhysicalCameraId)
                    nextState = nextState.copy(
                        selectedLensTargetId = match.targetId,
                        requestedZoomRatio = match.zoomRatio,
                        activePhysicalCameraId = match.expectedPhysicalCameraId,
                        activeBounds = bounds
                    )
                    applied.add("lens=${match.role.name} (${match.labelZoomText})")
                } else {
                    unsupportedSkipped.add("lensRole=${policy.preferredLensRole.name}")
                }
            } else if (policy.preferredZoomRatio != null) {
                val z = policy.preferredZoomRatio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
                val nearest = nextState.availableLensTargets.minByOrNull { abs(it.zoomRatio - z) }
                val matchedTarget = nearest?.takeIf { abs(it.zoomRatio - z) <= 0.15f }
                if (matchedTarget != null) {
                    bounds = computeActiveLensBounds(unit, raw, matchedTarget.expectedPhysicalCameraId)
                }
                nextState = nextState.copy(
                    requestedZoomRatio = z,
                    selectedLensTargetId = matchedTarget?.targetId ?: nextState.selectedLensTargetId,
                    activePhysicalCameraId = matchedTarget?.expectedPhysicalCameraId ?: nextState.activePhysicalCameraId,
                    activeBounds = bounds
                )
                applied.add("zoom=${formatZoomBadge(z)}")
            }
        } else {
            if (policy.preferredLensRole != null) unsupportedSkipped.add("lensSwitchForbidden")
            if (policy.preferredZoomRatio != null) unsupportedSkipped.add("zoomChangeForbidden")
        }

        // 2. Exposure & ISO (strictly respect user LOCKED state AND mid-flight user edits!)
        var exp = nextState.exposure
        val shutterLockedByUser = exp.shutterMode == ParamControlMode.LOCKED || exp.aeLocked
        val isoLockedByUser = exp.isoMode == ParamControlMode.LOCKED || exp.aeLocked
        val shutterEditedByUser = "shutter" in userModifiedSinceStart
        val isoEditedByUser = "iso" in userModifiedSinceStart
        val evEditedByUser = "ev" in userModifiedSinceStart

        if (policy.preferredShutterNs != null) {
            when {
                shutterLockedByUser -> lockedSkipped.add("shutter")
                shutterEditedByUser -> userEditedSkipped.add("shutter")
                !bounds.supportsManualShutter || bounds.exposureTimeRangeNs == null -> unsupportedSkipped.add("shutter")
                else -> {
                    val clamped = policy.preferredShutterNs.coerceIn(bounds.exposureTimeRangeNs.min, bounds.exposureTimeRangeNs.max)
                    exp = exp.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = clamped)
                    applied.add("shutter=${CameraCapabilityEvaluator.formatExposureDuration(clamped).substringBefore(" ")}")
                }
            }
        }
        if (policy.preferredIso != null) {
            when {
                isoLockedByUser -> lockedSkipped.add("iso")
                isoEditedByUser -> userEditedSkipped.add("iso")
                !bounds.supportsManualIso || bounds.isoSensitivityRange == null -> unsupportedSkipped.add("iso")
                else -> {
                    val clamped = policy.preferredIso.coerceIn(bounds.isoSensitivityRange.min, bounds.isoSensitivityRange.max)
                    exp = exp.copy(isoMode = ParamControlMode.MANUAL, targetIso = clamped)
                    applied.add("iso=$clamped")
                }
            }
        }
        if (policy.evBiasSteps != null) {
            if (exp.aeLocked || (shutterLockedByUser && isoLockedByUser)) {
                lockedSkipped.add("evBias")
            } else if (evEditedByUser) {
                userEditedSkipped.add("evBias")
            } else if (bounds.aeCompensationRange != null) {
                val ev = policy.evBiasSteps.coerceIn(bounds.aeCompensationRange.min, bounds.aeCompensationRange.max)
                exp = exp.copy(evCompensationSteps = ev)
                applied.add("ev=$ev")
            } else {
                unsupportedSkipped.add("evBias")
            }
        }
        if (policy.exposurePreference != null && policy.preferredShutterNs == null && policy.preferredIso == null) {
            when (policy.exposurePreference) {
                AiExposurePreference.FREEZE_MOTION -> {
                    if (shutterLockedByUser) lockedSkipped.add("shutter")
                    else if (shutterEditedByUser) userEditedSkipped.add("shutter")
                    else if (bounds.supportsManualShutter && bounds.exposureTimeRangeNs != null) {
                        val fast = 2_000_000L.coerceIn(bounds.exposureTimeRangeNs.min, bounds.exposureTimeRangeNs.max) // 1/500s
                        exp = exp.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = fast)
                        applied.add("exposurePreference=FREEZE_MOTION")
                    }
                }
                AiExposurePreference.LOW_NOISE -> {
                    if (isoLockedByUser) lockedSkipped.add("iso")
                    else if (isoEditedByUser) userEditedSkipped.add("iso")
                    else if (bounds.supportsManualIso && bounds.isoSensitivityRange != null) {
                        val lowIso = 100.coerceIn(bounds.isoSensitivityRange.min, bounds.isoSensitivityRange.max)
                        exp = exp.copy(isoMode = ParamControlMode.MANUAL, targetIso = lowIso)
                        applied.add("exposurePreference=LOW_NOISE")
                    }
                }
                AiExposurePreference.LONG_EXPOSURE -> {
                    if (shutterLockedByUser) lockedSkipped.add("shutter")
                    else if (shutterEditedByUser) userEditedSkipped.add("shutter")
                    else if (bounds.supportsManualShutter && bounds.exposureTimeRangeNs != null) {
                        val slow = 500_000_000L.coerceIn(bounds.exposureTimeRangeNs.min, bounds.exposureTimeRangeNs.max) // 0.5s
                        exp = exp.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = slow)
                        applied.add("exposurePreference=LONG_EXPOSURE")
                    }
                }
                AiExposurePreference.BRIGHTER -> {
                    if (exp.aeLocked || (shutterLockedByUser && isoLockedByUser)) lockedSkipped.add("evBias")
                    else if (evEditedByUser) userEditedSkipped.add("evBias")
                    else if (bounds.aeCompensationRange != null) {
                        val ev = 4.coerceIn(bounds.aeCompensationRange.min, bounds.aeCompensationRange.max)
                        exp = exp.copy(evCompensationSteps = ev)
                        applied.add("exposurePreference=BRIGHTER")
                    }
                }
                AiExposurePreference.DARKER -> {
                    if (exp.aeLocked || (shutterLockedByUser && isoLockedByUser)) lockedSkipped.add("evBias")
                    else if (evEditedByUser) userEditedSkipped.add("evBias")
                    else if (bounds.aeCompensationRange != null) {
                        val ev = (-4).coerceIn(bounds.aeCompensationRange.min, bounds.aeCompensationRange.max)
                        exp = exp.copy(evCompensationSteps = ev)
                        applied.add("exposurePreference=DARKER")
                    }
                }
                AiExposurePreference.BALANCED -> {
                    if (!shutterLockedByUser && !shutterEditedByUser) exp = exp.copy(shutterMode = ParamControlMode.AUTO, targetShutterNs = null)
                    else if (shutterEditedByUser) userEditedSkipped.add("shutter")
                    if (!isoLockedByUser && !isoEditedByUser) exp = exp.copy(isoMode = ParamControlMode.AUTO, targetIso = null)
                    else if (isoEditedByUser) userEditedSkipped.add("iso")
                    if (!exp.aeLocked && !evEditedByUser) exp = exp.copy(evCompensationSteps = 0)
                    else if (evEditedByUser) userEditedSkipped.add("evBias")
                    applied.add("exposurePreference=BALANCED")
                }
            }
        }
        nextState = nextState.copy(exposure = exp)

        // 3. Focus (strictly respect user LOCKED state AND mid-flight user edits!)
        var foc = nextState.focus
        val focusEditedByUser = "focus" in userModifiedSinceStart
        if (policy.focusTarget != null) {
            if (foc.mode == ParamControlMode.LOCKED) {
                lockedSkipped.add("focus")
            } else if (focusEditedByUser) {
                userEditedSkipped.add("focus")
            } else {
                when (policy.focusTarget) {
                    AiFocusTarget.AUTO -> {
                        foc = foc.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null, tapPoint = null, subjectBox = null)
                        applied.add("focus=AUTO")
                    }
                    AiFocusTarget.INFINITY -> {
                        if (bounds.supportsManualFocus) {
                            foc = foc.copy(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = 0f, tapPoint = null, subjectBox = null)
                            applied.add("focus=INFINITY")
                        } else {
                            unsupportedSkipped.add("focus=INFINITY")
                        }
                    }
                    AiFocusTarget.MACRO -> {
                        if (bounds.supportsManualFocus) {
                            foc = foc.copy(
                                mode = ParamControlMode.MANUAL,
                                targetFocusDistanceDiopters = bounds.minimumFocusDistanceDiopters,
                                tapPoint = null,
                                subjectBox = null
                            )
                            applied.add("focus=MACRO")
                        } else {
                            unsupportedSkipped.add("focus=MACRO")
                        }
                    }
                    AiFocusTarget.MANUAL_DIOPTERS -> {
                        if (bounds.supportsManualFocus && policy.preferredFocusDiopters != null) {
                            val d = policy.preferredFocusDiopters.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
                            foc = foc.copy(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = d, tapPoint = null, subjectBox = null)
                            applied.add("focus=${String.format(java.util.Locale.US, "%.2f", d)}D")
                        } else {
                            unsupportedSkipped.add("focus=MANUAL_DIOPTERS")
                        }
                    }
                    AiFocusTarget.TAP_POINT -> {
                        val resolvedPoint = policy.focusPoint ?: policy.focusSubjectBox?.let { box ->
                            NormalizedPoint(
                                x = ((box.left + box.right) / 2f).coerceIn(0f, 1f),
                                y = ((box.top + box.bottom) / 2f).coerceIn(0f, 1f)
                            )
                        }
                        if (bounds.supportsTapToFocus && resolvedPoint != null) {
                            foc = foc.copy(
                                mode = ParamControlMode.AUTO,
                                tapPoint = resolvedPoint,
                                subjectBox = policy.focusSubjectBox,
                                tapTriggerNonce = foc.tapTriggerNonce + 1L
                            )
                            applied.add(if (policy.focusSubjectBox != null) "focus=SUBJECT_BOX" else "focus=TAP_POINT")
                        } else {
                            unsupportedSkipped.add("focus=TAP_POINT")
                        }
                    }
                }
            }
        }
        nextState = nextState.copy(focus = foc)

        // 4. White Balance (strictly respect user LOCKED state AND mid-flight user edits!)
        var wb = nextState.whiteBalance
        val wbEditedByUser = "whiteBalance" in userModifiedSinceStart
        if (policy.wbStrategy != null) {
            if (wb.mode == ParamControlMode.LOCKED) {
                lockedSkipped.add("whiteBalance")
            } else if (wbEditedByUser) {
                userEditedSkipped.add("whiteBalance")
            } else {
                when (policy.wbStrategy) {
                    AiWhiteBalanceStrategy.AUTO -> {
                        wb = wb.copy(mode = ParamControlMode.AUTO, lockSource = WhiteBalanceLockSource.NONE, preset = WhiteBalancePreset.AUTO, targetApproximateKelvin = null)
                        applied.add("wb=AUTO")
                    }
                    AiWhiteBalanceStrategy.PRESET -> {
                        val p = policy.wbPreset ?: WhiteBalancePreset.AUTO
                        if (p in bounds.supportedAwbPresets) {
                            wb = wb.copy(mode = ParamControlMode.AUTO, lockSource = WhiteBalanceLockSource.NONE, preset = p, targetApproximateKelvin = null)
                            applied.add("wb=PRESET(${p.name})")
                        } else {
                            unsupportedSkipped.add("wbPreset=${p.name}")
                        }
                    }
                    AiWhiteBalanceStrategy.WARM, AiWhiteBalanceStrategy.NEUTRAL, AiWhiteBalanceStrategy.COOL, AiWhiteBalanceStrategy.APPROXIMATE_KELVIN -> {
                        if (bounds.supportsManualWhiteBalance) {
                            val k = when (policy.wbStrategy) {
                                AiWhiteBalanceStrategy.WARM -> 6500
                                AiWhiteBalanceStrategy.NEUTRAL -> 5500
                                AiWhiteBalanceStrategy.COOL -> 4200
                                AiWhiteBalanceStrategy.APPROXIMATE_KELVIN -> (policy.preferredApproximateKelvin ?: 5500).coerceIn(2500, 8500)
                                else -> 5500
                            }
                            wb = wb.copy(
                                mode = ParamControlMode.MANUAL,
                                lockSource = WhiteBalanceLockSource.NONE,
                                targetApproximateKelvin = k,
                                targetGainsRgbg = approximateKelvinToRgbgGains(k),
                                targetTransform3x3 = wb.targetTransform3x3 ?: baselineTelemetry?.colorCorrectionTransform3x3
                            )
                            applied.add("wb=~${k}K")
                        } else {
                            unsupportedSkipped.add("wb=${policy.wbStrategy.name}")
                        }
                    }
                }
            }
        }
        nextState = nextState.copy(whiteBalance = wb)

        // Final clamp against live bounds
        val finalState = clampStateToBounds(nextState, bounds)
        return AiPolicyApplicationResult(
            updatedState = finalState,
            appliedChanges = applied,
            lockedOverridesSkipped = lockedSkipped,
            userEditedAfterStartSkipped = userEditedSkipped,
            unsupportedSkipped = unsupportedSkipped
        )
    }

    fun awbPresetToCamera2Code(preset: WhiteBalancePreset): Int = when (preset) {
        WhiteBalancePreset.AUTO -> Camera2Constants.CONTROL_AWB_MODE_AUTO
        WhiteBalancePreset.DAYLIGHT -> Camera2Constants.CONTROL_AWB_MODE_DAYLIGHT
        WhiteBalancePreset.CLOUDY_DAYLIGHT -> Camera2Constants.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        WhiteBalancePreset.SHADE -> Camera2Constants.CONTROL_AWB_MODE_SHADE
        WhiteBalancePreset.INCANDESCENT -> Camera2Constants.CONTROL_AWB_MODE_INCANDESCENT
        WhiteBalancePreset.FLUORESCENT -> Camera2Constants.CONTROL_AWB_MODE_FLUORESCENT
        WhiteBalancePreset.WARM_FLUORESCENT -> Camera2Constants.CONTROL_AWB_MODE_WARM_FLUORESCENT
        WhiteBalancePreset.TWILIGHT -> Camera2Constants.CONTROL_AWB_MODE_TWILIGHT
    }

    fun formatZoomBadge(ratio: Float): String {
        val rounded = (ratio * 10f).roundToInt() / 10f
        return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
            "${rounded.roundToInt()}x"
        } else {
            String.format(java.util.Locale.US, "%.1fx", rounded)
        }
    }

    private fun intersectLongRange(a: LongRangeInfo?, b: LongRangeInfo?): LongRangeInfo? {
        if (a == null) return b
        if (b == null) return a
        val lo = max(a.min, b.min)
        val hi = min(a.max, b.max)
        return if (hi >= lo) LongRangeInfo(lo, hi) else b
    }

    private fun intersectIntRange(a: IntRangeInfo?, b: IntRangeInfo?): IntRangeInfo? {
        if (a == null) return b
        if (b == null) return a
        val lo = max(a.min, b.min)
        val hi = min(a.max, b.max)
        return if (hi >= lo) IntRangeInfo(lo, hi) else b
    }
}
