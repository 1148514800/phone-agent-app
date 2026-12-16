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
        val supportsZoom = Camera2Constants.KEY_CONTROL_ZOOM_RATIO in raw.availableRequestKeyNames ||
            (zoomRange.max > zoomRange.min + 0.01f)

        val supportsTapAf = (unit.focus?.supportsAutoFocus == true) &&
            (unit.focus.maxAfRegions > 0) &&
            (unit.activeArraySize != null)

        return ActiveLensBounds(
            logicalCameraId = unit.cameraId,
            activePhysicalCameraId = activePhys?.physicalCameraId ?: activePhysicalCameraId,
            supportsManualShutter = supportsShutter,
            supportsManualIso = supportsIso,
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
            supportsZoomRatioControl = supportsZoom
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
        val nextWb = if (!bounds.supportsManualWhiteBalance && wb.mode == ParamControlMode.MANUAL) {
            wb.copy(mode = ParamControlMode.AUTO, preset = validPreset)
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
        val approxK = current.targetApproximateKelvin ?: estimateApproximateKelvinFromGains(gains)
        return current.copy(
            targetGainsRgbg = gains,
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
        displayRotationDegrees: Int = 0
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

        // === AUTO MODE SHORTCUT (strictly automatic 3A + optional zoom/tap-to-focus) ===
        if (state.shootingMode == ShootingMode.AUTO) {
            val tapRect = if (bounds.supportsTapToFocus && state.focus.tapPoint != null && unit.activeArraySize != null) {
                mapPreviewTapToMeteringRect(
                    tap = state.focus.tapPoint,
                    activeArray = unit.activeArraySize,
                    sensorOrientation = unit.sensorOrientation,
                    displayRotationDegrees = displayRotationDegrees,
                    isFrontFacing = unit.lensFacing == "FRONT",
                    zoomRatio = zoomRatio ?: 1.0f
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
                aeLock = if (bounds.supportsAeLock) false else null,
                aeExposureCompensation = if (bounds.aeCompensationRange != null) evStepsAuto else null,
                sensorExposureTimeNs = null,
                sensorSensitivityIso = null,
                sensorFrameDurationNs = null,
                postRawSensitivityBoost = null,
                exposureLinkageMode = "AUTO_AE",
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
                zoomRatio = zoomRatio,
                expectedPhysicalCameraId = selectedTarget?.expectedPhysicalCameraId,
                clampingNotes = notes
            )
        }

        // === 2. PRO MODE: Exposure & ISO (Auto / Locked / Full Manual / Shutter-Priority / ISO-Priority) ===
        val exp = state.exposure
        val shutterControlled = exp.shutterMode != ParamControlMode.AUTO && bounds.supportsManualShutter
        val isoControlled = exp.isoMode != ParamControlMode.AUTO && bounds.supportsManualIso
        val evRange = bounds.aeCompensationRange
        val evSteps = evRange?.let { exp.evCompensationSteps.coerceIn(it.min, it.max) } ?: 0
        val evStepStops = bounds.aeCompensationStep?.let { r ->
            if (r.denominator > 0) r.numerator.toDouble() / r.denominator.toDouble() else (1.0 / 6.0)
        } ?: (1.0 / 6.0)
        val evMultiplier = 2.0.pow(evSteps * evStepStops)

        var aeMode: Int? = auto3A.aeMode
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
                // Full Manual: AE_OFF, submit clamped shutter + ISO + compatible frame duration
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
                aeLock = null
                aeComp = null // EV compensation is inactive when both shutter and ISO are explicitly fixed
                resolvedShutterNs = sClamped
                resolvedIso = iClamped
                linkageMode = "FULL_MANUAL"
            }
            shutterControlled && !isoControlled -> {
                // Shutter-Priority: keep shutter locked, solve ISO locally without letting AE_ON overwrite shutter!
                val sRange = bounds.exposureTimeRangeNs!!
                val iRange = bounds.isoSensitivityRange
                val rawShutter = exp.targetShutterNs ?: baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS
                val sClamped = rawShutter.coerceIn(sRange.min, sRange.max)
                shutterClamped = sClamped != rawShutter
                if (iRange != null && bounds.supportsManualIso) {
                    val baseShutter = (baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS).coerceAtLeast(1L).toDouble()
                    val baseIso = (baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO).coerceAtLeast(1).toDouble()
                    val targetProduct = baseShutter * baseIso * evMultiplier
                    val solvedIsoRaw = (targetProduct / sClamped.toDouble()).roundToInt()
                    val solvedIso = solvedIsoRaw.coerceIn(iRange.min, iRange.max)
                    isoClamped = solvedIso != solvedIsoRaw
                    if (isoClamped) notes.add("Shutter-priority ISO hit lens bound [${iRange.min}, ${iRange.max}]")

                    aeMode = Camera2Constants.CONTROL_AE_MODE_OFF
                    aeLock = null
                    aeComp = null
                    resolvedShutterNs = sClamped
                    resolvedIso = solvedIso
                    linkageMode = "SHUTTER_PRIORITY"
                } else {
                    notes.add("ISO range unavailable for shutter-priority linkage; kept Auto AE.")
                }
            }
            !shutterControlled && isoControlled -> {
                // ISO-Priority: keep ISO locked, solve shutter locally without letting AE_ON overwrite ISO!
                val sRange = bounds.exposureTimeRangeNs
                val iRange = bounds.isoSensitivityRange!!
                val rawIso = exp.targetIso ?: baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO
                val iClamped = rawIso.coerceIn(iRange.min, iRange.max)
                isoClamped = iClamped != rawIso
                if (sRange != null && bounds.supportsManualShutter) {
                    val baseShutter = (baselineAutoTelemetry?.sensorExposureTimeNs ?: DEFAULT_SHUTTER_NS).coerceAtLeast(1L).toDouble()
                    val baseIso = (baselineAutoTelemetry?.sensorSensitivityIso ?: DEFAULT_ISO).coerceAtLeast(1).toDouble()
                    val targetProduct = baseShutter * baseIso * evMultiplier
                    val solvedShutterRaw = (targetProduct / iClamped.toDouble()).roundToLong()
                    val solvedShutter = solvedShutterRaw.coerceIn(sRange.min, sRange.max)
                    shutterClamped = solvedShutter != solvedShutterRaw
                    if (shutterClamped) notes.add("ISO-priority shutter hit lens bound [${sRange.min}, ${sRange.max}] ns")

                    aeMode = Camera2Constants.CONTROL_AE_MODE_OFF
                    aeLock = null
                    aeComp = null
                    resolvedShutterNs = solvedShutter
                    resolvedIso = iClamped
                    linkageMode = "ISO_PRIORITY"
                } else {
                    notes.add("Shutter range unavailable for ISO-priority linkage; kept Auto AE.")
                }
            }
        }

        // Frame duration & digital gain awareness when AE_OFF
        if (aeMode == Camera2Constants.CONTROL_AE_MODE_OFF && resolvedShutterNs != null) {
            val desiredFrameDur = max(resolvedShutterNs, STANDARD_PREVIEW_FRAME_DURATION_NS)
            resolvedFrameDurNs = bounds.maxFrameDurationNs?.let { maxDur ->
                desiredFrameDur.coerceAtMost(maxDur).coerceAtLeast(resolvedShutterNs)
            } ?: desiredFrameDur
            if (resolvedShutterNs > LONG_EXPOSURE_PREVIEW_WARNING_NS) {
                longExpWarn = true
                notes.add("Long exposure (${CameraCapabilityEvaluator.formatExposureDuration(resolvedShutterNs)}) reduces preview FPS.")
            }
            val maxAnalog = bounds.maxAnalogSensitivity
            if (maxAnalog != null && resolvedIso != null && resolvedIso > maxAnalog) {
                digitalGainWarn = true
                notes.add("ISO $resolvedIso exceeds max analog sensitivity $maxAnalog (digital gain active).")
            }
            if (raw.postRawSensitivityBoostRange != null) {
                postRawBoost = 100.coerceIn(raw.postRawSensitivityBoostRange.min, raw.postRawSensitivityBoostRange.max)
            }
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
                if (bounds.supportsTapToFocus && foc.tapPoint != null && unit.activeArraySize != null) {
                    afRect = mapPreviewTapToMeteringRect(
                        tap = foc.tapPoint,
                        activeArray = unit.activeArraySize,
                        sensorOrientation = unit.sensorOrientation,
                        displayRotationDegrees = displayRotationDegrees,
                        isFrontFacing = unit.lensFacing == "FRONT",
                        zoomRatio = zoomRatio ?: 1.0f
                    )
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

        // === 4. PRO MODE: White Balance (Auto / Device Presets / AWB Lock / Manual Gains + Approx Kelvin) ===
        val wb = state.whiteBalance
        var awbMode: Int? = auto3A.awbMode
        var awbLock: Boolean? = if (bounds.supportsAwbLock) false else null
        var ccMode: Int? = null
        var ccGains: List<Float>? = null
        var ccTransform: List<Float>? = null
        var wbApproxKelvin = false
        var wbUnsupported = false

        when (wb.mode) {
            ParamControlMode.AUTO -> {
                val presetCode = awbPresetToCamera2Code(wb.preset)
                awbMode = if (presetCode in raw.awbAvailableModes) presetCode else auto3A.awbMode
                awbLock = if (bounds.supportsAwbLock) false else null
            }
            ParamControlMode.LOCKED -> {
                if (bounds.supportsAwbLock && Camera2Constants.CONTROL_AWB_MODE_AUTO in raw.awbAvailableModes) {
                    // Prefer hardware AWB lock to avoid any color jump
                    awbMode = Camera2Constants.CONTROL_AWB_MODE_AUTO
                    awbLock = true
                } else if (bounds.supportsManualWhiteBalance) {
                    val lockedGains = wb.targetGainsRgbg?.takeIf { it.size == 4 }
                        ?: baselineAutoTelemetry?.colorCorrectionGainsRgbg?.takeIf { it.size == 4 }
                        ?: NEUTRAL_RGBG_GAINS
                    awbMode = Camera2Constants.CONTROL_AWB_MODE_OFF
                    awbLock = null
                    ccMode = Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    ccGains = lockedGains
                    ccTransform = IDENTITY_3X3_TRANSFORM
                } else {
                    wbUnsupported = true
                    notes.add("White balance lock unsupported on active lens.")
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
                        baselineAutoTelemetry?.colorCorrectionGainsRgbg?.size == 4 -> baselineAutoTelemetry.colorCorrectionGainsRgbg
                        else -> NEUTRAL_RGBG_GAINS
                    }
                    awbMode = Camera2Constants.CONTROL_AWB_MODE_OFF
                    awbLock = null
                    ccMode = Camera2Constants.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    ccGains = gains
                    ccTransform = IDENTITY_3X3_TRANSFORM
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
            aeLock = aeLock,
            aeExposureCompensation = aeComp,
            sensorExposureTimeNs = resolvedShutterNs,
            sensorSensitivityIso = resolvedIso,
            sensorFrameDurationNs = resolvedFrameDurNs,
            postRawSensitivityBoost = postRawBoost,
            exposureLinkageMode = linkageMode,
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
            wbIsApproximateKelvin = wbApproxKelvin,
            wbUnsupported = wbUnsupported,
            zoomRatio = zoomRatio,
            expectedPhysicalCameraId = selectedTarget?.expectedPhysicalCameraId,
            clampingNotes = notes
        )
    }

    /**
     * Maps a normalized preview tap coordinate `(x, y)` in `[0, 1]` to a sensor-space [SensorMeteringRect],
     * accounting for display rotation, sensor orientation, front-camera mirroring, and active zoom crop.
     */
    fun mapPreviewTapToMeteringRect(
        tap: NormalizedPoint,
        activeArray: RectInfo,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
        zoomRatio: Float = 1.0f,
        regionFraction: Float = 0.14f
    ): SensorMeteringRect {
        val nx = tap.x.coerceIn(0f, 1f)
        val ny = tap.y.coerceIn(0f, 1f)
        // Account for front preview mirror
        val ux = if (isFrontFacing) (1f - nx) else nx
        val uy = ny

        // Relative clockwise angle from display space to sensor natural orientation
        val angle = (((sensorOrientation - displayRotationDegrees) % 360) + 360) % 360
        val (sx, sy) = when (angle) {
            90 -> uy to (1f - ux)
            180 -> (1f - ux) to (1f - uy)
            270 -> (1f - uy) to ux
            else -> ux to uy
        }

        // Account for digital/zoom crop window centered in activeArray (when zoomRatio > 1.0)
        val effZoom = zoomRatio.coerceAtLeast(1.0f)
        val cropW = (activeArray.width / effZoom).coerceAtLeast(1f)
        val cropH = (activeArray.height / effZoom).coerceAtLeast(1f)
        val cropLeft = activeArray.left + (activeArray.width - cropW) / 2f
        val cropTop = activeArray.top + (activeArray.height - cropH) / 2f

        val centerX = (cropLeft + sx * cropW).roundToInt()
        val centerY = (cropTop + sy * cropH).roundToInt()
        val halfW = ((cropW * regionFraction) / 2f).roundToInt().coerceAtLeast(32)
        val halfH = ((cropH * regionFraction) / 2f).roundToInt().coerceAtLeast(32)

        val left = (centerX - halfW).coerceIn(activeArray.left, (activeArray.right - 2).coerceAtLeast(activeArray.left))
        val top = (centerY - halfH).coerceIn(activeArray.top, (activeArray.bottom - 2).coerceAtLeast(activeArray.top))
        val right = (centerX + halfW).coerceIn((left + 2).coerceAtMost(activeArray.right), activeArray.right)
        val bottom = (centerY + halfH).coerceIn((top + 2).coerceAtMost(activeArray.bottom), activeArray.bottom)

        return SensorMeteringRect(left = left, top = top, right = right, bottom = bottom, weight = 1000)
    }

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
        verifiedAtIso: String = Instant.now().toString()
    ): ControlVerificationSnapshot {
        val bounds = state.activeBounds
        val metaAvailable = actual != null

        // 1. Shutter feedback
        val targetShutterDisp = state.exposure.targetShutterNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "AUTO"
        val subShutterDisp = resolved.sensorExposureTimeNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "AUTO"
        val actShutterDisp = actual?.sensorExposureTimeNs?.let { CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ") } ?: "--"
        val shutterStatus = when {
            state.shootingMode == ShootingMode.AUTO || resolved.sensorExposureTimeNs == null -> {
                if (state.exposure.shutterMode != ParamControlMode.AUTO && bounds?.supportsManualShutter == false) {
                    ParamVerificationStatus.UNSUPPORTED
                } else {
                    ParamVerificationStatus.AUTO_MANAGED
                }
            }
            actual?.sensorExposureTimeNs == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(actual.sensorExposureTimeNs - resolved.sensorExposureTimeNs)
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
        val actIsoDisp = actual?.sensorSensitivityIso?.toString() ?: "--"
        val isoStatus = when {
            state.shootingMode == ShootingMode.AUTO || resolved.sensorSensitivityIso == null -> {
                if (state.exposure.isoMode != ParamControlMode.AUTO && bounds?.supportsManualIso == false) {
                    ParamVerificationStatus.UNSUPPORTED
                } else {
                    ParamVerificationStatus.AUTO_MANAGED
                }
            }
            actual?.sensorSensitivityIso == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(actual.sensorSensitivityIso - resolved.sensorSensitivityIso)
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
        val actFocDisp = actual?.lensFocusDistanceDiopters?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "--"
        val focusStatus = when {
            resolved.focusUnsupported -> ParamVerificationStatus.UNSUPPORTED
            state.shootingMode == ShootingMode.AUTO || resolved.lensFocusDistanceDiopters == null -> ParamVerificationStatus.AUTO_MANAGED
            actual?.lensFocusDistanceDiopters == null -> ParamVerificationStatus.UNVERIFIED
            else -> {
                val diff = abs(actual.lensFocusDistanceDiopters - resolved.lensFocusDistanceDiopters)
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
        val actWbDisp = actual?.colorCorrectionGainsRgbg?.joinToString(",") {
            String.format(java.util.Locale.US, "%.2f", it)
        } ?: actual?.awbMode ?: "--"
        val wbStatus = when {
            resolved.wbUnsupported -> ParamVerificationStatus.UNSUPPORTED
            state.shootingMode == ShootingMode.AUTO -> ParamVerificationStatus.AUTO_MANAGED
            resolved.awbLock == true -> {
                when (actual?.awbLock) {
                    true -> ParamVerificationStatus.APPLIED
                    false -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                    null -> ParamVerificationStatus.UNVERIFIED
                }
            }
            resolved.colorCorrectionGainsRgbg != null -> {
                val actGains = actual?.colorCorrectionGainsRgbg
                if (actGains == null || actGains.size != 4) {
                    ParamVerificationStatus.UNVERIFIED
                } else {
                    val maxDelta = (0..3).maxOf { idx -> abs(actGains[idx] - resolved.colorCorrectionGainsRgbg[idx]) }
                    if (maxDelta <= 0.15f) ParamVerificationStatus.APPLIED else ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
            state.whiteBalance.preset != WhiteBalancePreset.AUTO -> {
                when {
                    actual?.awbMode == null -> ParamVerificationStatus.UNVERIFIED
                    actual.awbMode == state.whiteBalance.preset.awbModeName -> ParamVerificationStatus.APPLIED
                    else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
                }
            }
            else -> ParamVerificationStatus.AUTO_MANAGED
        }

        // 5. EV Compensation feedback
        val evDisp = if (state.exposure.evCompensationSteps == 0) "0" else "%+d".format(state.exposure.evCompensationSteps)
        val evSub = resolved.aeExposureCompensation?.let { if (it == 0) "0" else "%+d".format(it) } ?: "N/A"
        val evAct = actual?.aeExposureCompensation?.let { if (it == 0) "0" else "%+d".format(it) } ?: "--"
        val evStatus = when {
            resolved.aeExposureCompensation == null -> ParamVerificationStatus.AUTO_MANAGED
            actual?.aeExposureCompensation == null -> ParamVerificationStatus.UNVERIFIED
            actual.aeExposureCompensation == resolved.aeExposureCompensation -> ParamVerificationStatus.APPLIED
            else -> ParamVerificationStatus.IGNORED_OR_MISMATCH
        }

        // 6. Optical Physical Lens Switch vs. Digital Zoom verification
        val expectedPhys = resolved.expectedPhysicalCameraId
        val actualPhys = actual?.activePhysicalCameraId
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
            actualZoomRatio = actual?.zoomRatio,
            expectedPhysicalCameraId = expectedPhys,
            actualPhysicalCameraId = actualPhys,
            captureMetadataAvailable = metaAvailable,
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
        baselineTelemetry: CaptureResultSnapshot? = null
    ): AiPolicyApplicationResult {
        val bounds = currentState.activeBounds ?: computeActiveLensBounds(unit, raw, currentState.activePhysicalCameraId)
        val applied = mutableListOf<String>()
        val lockedSkipped = mutableListOf<String>()
        val unsupportedSkipped = mutableListOf<String>()

        var nextState = currentState.copy(
            shootingMode = ShootingMode.PRO,
            lastAiRationale = policy.rationale
        )

        // 1. Lens / Zoom preference (does not override locked 3A params)
        if (policy.preferredLensRole != null) {
            val match = nextState.availableLensTargets.firstOrNull { it.role == policy.preferredLensRole }
            if (match != null) {
                nextState = nextState.copy(
                    selectedLensTargetId = match.targetId,
                    requestedZoomRatio = match.zoomRatio
                )
                applied.add("lens=${match.role.name} (${match.labelZoomText})")
            } else {
                unsupportedSkipped.add("lensRole=${policy.preferredLensRole.name}")
            }
        } else if (policy.preferredZoomRatio != null) {
            val z = policy.preferredZoomRatio.coerceIn(bounds.zoomRatioRange.min, bounds.zoomRatioRange.max)
            nextState = nextState.copy(requestedZoomRatio = z)
            applied.add("zoom=${formatZoomBadge(z)}")
        }

        // 2. Exposure & ISO (strictly respect user LOCKED state!)
        var exp = nextState.exposure
        val shutterLockedByUser = exp.shutterMode == ParamControlMode.LOCKED || exp.aeLocked
        val isoLockedByUser = exp.isoMode == ParamControlMode.LOCKED || exp.aeLocked

        if (policy.preferredShutterNs != null) {
            when {
                shutterLockedByUser -> lockedSkipped.add("shutter")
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
                    else if (bounds.supportsManualShutter && bounds.exposureTimeRangeNs != null) {
                        val fast = 2_000_000L.coerceIn(bounds.exposureTimeRangeNs.min, bounds.exposureTimeRangeNs.max) // 1/500s
                        exp = exp.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = fast)
                        applied.add("exposurePreference=FREEZE_MOTION")
                    }
                }
                AiExposurePreference.LOW_NOISE -> {
                    if (isoLockedByUser) lockedSkipped.add("iso")
                    else if (bounds.supportsManualIso && bounds.isoSensitivityRange != null) {
                        val lowIso = 100.coerceIn(bounds.isoSensitivityRange.min, bounds.isoSensitivityRange.max)
                        exp = exp.copy(isoMode = ParamControlMode.MANUAL, targetIso = lowIso)
                        applied.add("exposurePreference=LOW_NOISE")
                    }
                }
                AiExposurePreference.LONG_EXPOSURE -> {
                    if (shutterLockedByUser) lockedSkipped.add("shutter")
                    else if (bounds.supportsManualShutter && bounds.exposureTimeRangeNs != null) {
                        val slow = 500_000_000L.coerceIn(bounds.exposureTimeRangeNs.min, bounds.exposureTimeRangeNs.max) // 0.5s
                        exp = exp.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = slow)
                        applied.add("exposurePreference=LONG_EXPOSURE")
                    }
                }
                AiExposurePreference.BRIGHTER -> {
                    if (exp.aeLocked) lockedSkipped.add("evBias")
                    else if (bounds.aeCompensationRange != null) {
                        val ev = 4.coerceIn(bounds.aeCompensationRange.min, bounds.aeCompensationRange.max)
                        exp = exp.copy(evCompensationSteps = ev)
                        applied.add("exposurePreference=BRIGHTER")
                    }
                }
                AiExposurePreference.DARKER -> {
                    if (exp.aeLocked) lockedSkipped.add("evBias")
                    else if (bounds.aeCompensationRange != null) {
                        val ev = (-4).coerceIn(bounds.aeCompensationRange.min, bounds.aeCompensationRange.max)
                        exp = exp.copy(evCompensationSteps = ev)
                        applied.add("exposurePreference=DARKER")
                    }
                }
                AiExposurePreference.BALANCED -> {
                    if (!shutterLockedByUser) exp = exp.copy(shutterMode = ParamControlMode.AUTO, targetShutterNs = null)
                    if (!isoLockedByUser) exp = exp.copy(isoMode = ParamControlMode.AUTO, targetIso = null)
                    if (!exp.aeLocked) exp = exp.copy(evCompensationSteps = 0)
                    applied.add("exposurePreference=BALANCED")
                }
            }
        }
        nextState = nextState.copy(exposure = exp)

        // 3. Focus (strictly respect user LOCKED state!)
        var foc = nextState.focus
        if (policy.focusTarget != null) {
            if (foc.mode == ParamControlMode.LOCKED) {
                lockedSkipped.add("focus")
            } else {
                when (policy.focusTarget) {
                    AiFocusTarget.AUTO -> {
                        foc = foc.copy(mode = ParamControlMode.AUTO, targetFocusDistanceDiopters = null, tapPoint = null)
                        applied.add("focus=AUTO")
                    }
                    AiFocusTarget.INFINITY -> {
                        if (bounds.supportsManualFocus) {
                            foc = foc.copy(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = 0f, tapPoint = null)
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
                                tapPoint = null
                            )
                            applied.add("focus=MACRO")
                        } else {
                            unsupportedSkipped.add("focus=MACRO")
                        }
                    }
                    AiFocusTarget.MANUAL_DIOPTERS -> {
                        if (bounds.supportsManualFocus && policy.preferredFocusDiopters != null) {
                            val d = policy.preferredFocusDiopters.coerceIn(0f, bounds.minimumFocusDistanceDiopters)
                            foc = foc.copy(mode = ParamControlMode.MANUAL, targetFocusDistanceDiopters = d, tapPoint = null)
                            applied.add("focus=${String.format(java.util.Locale.US, "%.2f", d)}D")
                        } else {
                            unsupportedSkipped.add("focus=MANUAL_DIOPTERS")
                        }
                    }
                    AiFocusTarget.TAP_POINT -> {
                        if (bounds.supportsTapToFocus && policy.focusPoint != null) {
                            foc = foc.copy(
                                mode = ParamControlMode.AUTO,
                                tapPoint = policy.focusPoint,
                                tapTriggerNonce = foc.tapTriggerNonce + 1L
                            )
                            applied.add("focus=TAP_POINT")
                        } else {
                            unsupportedSkipped.add("focus=TAP_POINT")
                        }
                    }
                }
            }
        }
        nextState = nextState.copy(focus = foc)

        // 4. White Balance (strictly respect user LOCKED state!)
        var wb = nextState.whiteBalance
        if (policy.wbStrategy != null) {
            if (wb.mode == ParamControlMode.LOCKED) {
                lockedSkipped.add("whiteBalance")
            } else {
                when (policy.wbStrategy) {
                    AiWhiteBalanceStrategy.AUTO -> {
                        wb = wb.copy(mode = ParamControlMode.AUTO, preset = WhiteBalancePreset.AUTO, targetApproximateKelvin = null)
                        applied.add("wb=AUTO")
                    }
                    AiWhiteBalanceStrategy.PRESET -> {
                        val p = policy.wbPreset ?: WhiteBalancePreset.AUTO
                        if (p in bounds.supportedAwbPresets) {
                            wb = wb.copy(mode = ParamControlMode.AUTO, preset = p, targetApproximateKelvin = null)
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
                                targetApproximateKelvin = k,
                                targetGainsRgbg = approximateKelvinToRgbgGains(k)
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
