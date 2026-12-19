package com.paos.camera.control

import com.paos.camera.model.FloatRangeInfo
import com.paos.camera.model.InferredLensRole
import com.paos.camera.model.IntRangeInfo
import com.paos.camera.model.LongRangeInfo
import com.paos.camera.model.RationalInfo
import com.paos.camera.model.RectInfo
import kotlinx.serialization.Serializable
import com.paos.camera.ai.UserParameterEpochs

@Serializable
enum class ShootingMode {
    AUTO,
    PRO
}

@Serializable
enum class ParamControlMode {
    AUTO,
    MANUAL,
    LOCKED
}

@Serializable
enum class WhiteBalancePreset(val awbModeName: String) {
    AUTO("AUTO"),
    DAYLIGHT("DAYLIGHT"),
    CLOUDY_DAYLIGHT("CLOUDY_DAYLIGHT"),
    SHADE("SHADE"),
    INCANDESCENT("INCANDESCENT"),
    FLUORESCENT("FLUORESCENT"),
    WARM_FLUORESCENT("WARM_FLUORESCENT"),
    TWILIGHT("TWILIGHT")
}

@Serializable
data class NormalizedPoint(
    val x: Float,
    val y: Float
)

@Serializable
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

@Serializable
enum class WhiteBalanceLockSource {
    NONE,
    AUTO_AWB,
    MANUAL_CC,
    PRESET
}

@Serializable
enum class RequestSubmissionState {
    IDLE,
    PENDING,
    CONFIRMED,
    FAILED
}

@Serializable
data class SensorMeteringRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val weight: Int = 1000
)

@Serializable
data class ExposureControlState(
    val shutterMode: ParamControlMode = ParamControlMode.AUTO,
    val targetShutterNs: Long? = null,
    val isoMode: ParamControlMode = ParamControlMode.AUTO,
    val targetIso: Int? = null,
    val evCompensationSteps: Int = 0,
    val aeLocked: Boolean = false
)

@Serializable
data class FocusControlState(
    val mode: ParamControlMode = ParamControlMode.AUTO,
    val targetFocusDistanceDiopters: Float? = null,
    val tapPoint: NormalizedPoint? = null,
    val subjectBox: NormalizedRect? = null,
    val sourceAspect: Float? = null,
    val tapTriggerNonce: Long = 0L
)

@Serializable
data class WhiteBalanceControlState(
    val mode: ParamControlMode = ParamControlMode.AUTO,
    val preset: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val lockSource: WhiteBalanceLockSource = WhiteBalanceLockSource.NONE,
    /** Approximate color temperature target in Kelvin (2500..8500). Always flagged approximate — never calibrated Kelvin. */
    val targetApproximateKelvin: Int? = null,
    /** RGBG channel gains seeded from real CaptureResult or approximate Kelvin curve. */
    val targetGainsRgbg: List<Float>? = null,
    /** Real 3x3 sensor ColorSpaceTransform matrix captured from hardware CaptureResult (9 floats). */
    val targetTransform3x3: List<Float>? = null
)

/**
 * Represents a selectable rear/front lens target on a logical multi-camera or single camera.
 * Discovered dynamically from real focal lengths & zoomRatioRange — NEVER hardcoded physical IDs.
 */
@Serializable
data class LogicalLensTarget(
    val targetId: String,
    val logicalCameraId: String,
    val expectedPhysicalCameraId: String? = null,
    val role: InferredLensRole,
    val focalLengthMm: Float? = null,
    val zoomRatio: Float = 1.0f,
    val labelZoomText: String = "1x",
    val isPhysicalLensTarget: Boolean = false
)

/**
 * Effective hardware bounds for the currently active logical or physical lens.
 * Dynamically re-evaluated whenever switching cameras or when activePhysicalCameraId changes.
 */
@Serializable
data class ActiveLensBounds(
    val logicalCameraId: String,
    val activePhysicalCameraId: String? = null,
    val supportsManualShutter: Boolean = false,
    val supportsManualIso: Boolean = false,
    val supportsNativeShutterPriority: Boolean = false,
    val supportsNativeIsoPriority: Boolean = false,
    val supportsManualFocus: Boolean = false,
    val supportsManualWhiteBalance: Boolean = false,
    val supportsAeLock: Boolean = false,
    val supportsAwbLock: Boolean = false,
    val supportsTapToFocus: Boolean = false,
    val exposureTimeRangeNs: LongRangeInfo? = null,
    val isoSensitivityRange: IntRangeInfo? = null,
    val maxAnalogSensitivity: Int? = null,
    val maxFrameDurationNs: Long? = null,
    val aeCompensationRange: IntRangeInfo? = null,
    val aeCompensationStep: RationalInfo? = null,
    val minimumFocusDistanceDiopters: Float = 0f,
    val focusDistanceCalibration: String = "UNKNOWN",
    val supportedAwbPresets: List<WhiteBalancePreset> = listOf(WhiteBalancePreset.AUTO),
    val zoomRatioRange: FloatRangeInfo = FloatRangeInfo(1.0f, 1.0f),
    val supportsZoomRatioControl: Boolean = false,
    val usesControlZoomRatio: Boolean = false
)

/**
 * Unified single source of truth for UI, preview repeating request, and final JPEG capture.
 */
@Serializable
data class CameraControlState(
    val shootingMode: ShootingMode = ShootingMode.AUTO,
    val exposure: ExposureControlState = ExposureControlState(),
    val focus: FocusControlState = FocusControlState(),
    val whiteBalance: WhiteBalanceControlState = WhiteBalanceControlState(),
    val requestedZoomRatio: Float = 1.0f,
    val selectedLensTargetId: String? = null,
    val activePhysicalCameraId: String? = null,
    val availableLensTargets: List<LogicalLensTarget> = emptyList(),
    val activeBounds: ActiveLensBounds? = null,
    val lastAiRationale: String? = null
)

/**
 * Exact validated, hardware-clamped Camera2 CaptureRequest parameter bundle generated by
 * [CameraControlEngine.resolveRequestParams]. Shared identically by preview & still capture.
 */
@Serializable
data class ResolvedCameraRequestParams(
    val shootingMode: ShootingMode,
    val controlMode: Int,

    // Exposure & ISO
    val aeMode: Int?,
    val aePriorityMode: Int? = null,
    val aeLock: Boolean?,
    val aeExposureCompensation: Int?,
    val sensorExposureTimeNs: Long?,
    val sensorSensitivityIso: Int?,
    val sensorFrameDurationNs: Long?,
    val postRawSensitivityBoost: Int?,
    val exposureLinkageMode: String, // "AUTO_AE", "AE_LOCKED", "FULL_MANUAL", "NATIVE_SHUTTER_PRIORITY", "NATIVE_ISO_PRIORITY", "SHUTTER_PRIORITY", "ISO_PRIORITY"
    val requiresLumaFeedback: Boolean = false,
    val evBiasStops: Double = 0.0,
    val shutterClamped: Boolean = false,
    val isoClamped: Boolean = false,
    val longExposurePreviewWarning: Boolean = false,
    val digitalGainWarning: Boolean = false,

    // Focus
    val afMode: Int?,
    val lensFocusDistanceDiopters: Float?,
    val afMeteringRect: SensorMeteringRect?,
    val aeMeteringRect: SensorMeteringRect?,
    val afTriggerNonce: Long = 0L,
    val focusClamped: Boolean = false,
    val focusUnsupported: Boolean = false,

    // White Balance & Color Correction
    val awbMode: Int?,
    val awbLock: Boolean?,
    val colorCorrectionMode: Int?,
    val colorCorrectionGainsRgbg: List<Float>?,
    val colorCorrectionTransformMatrix3x3: List<Float>?,
    val wbLockSource: WhiteBalanceLockSource = WhiteBalanceLockSource.NONE,
    val wbIsApproximateKelvin: Boolean = false,
    val wbUnsupported: Boolean = false,

    // Zoom / Logical Multi-Camera
    val zoomRatio: Float?,
    val usesControlZoomRatio: Boolean = false,
    val scalerCropFallbackActive: Boolean = false,
    val scalerCropRegion: RectInfo? = null,
    val expectedPhysicalCameraId: String? = null,

    // Diagnostic notes for UI / verification
    val clampingNotes: List<String> = emptyList()
)

@Serializable
enum class ParamVerificationStatus {
    APPLIED,
    CLAMPED,
    UNVERIFIED,
    IGNORED_OR_MISMATCH,
    UNSUPPORTED,
    AUTO_MANAGED
}

@Serializable
data class ParameterFeedback(
    val parameter: String,
    val targetDisplay: String,
    val submittedDisplay: String,
    val actualDisplay: String,
    val status: ParamVerificationStatus,
    val note: String? = null
)

@Serializable
enum class LensSwitchActualMode {
    OPTICAL_PHYSICAL_CONFIRMED,
    DIGITAL_ZOOM_ONLY,
    SINGLE_LENS,
    UNVERIFIED
}

@Serializable
data class ControlVerificationSnapshot(
    val shutter: ParameterFeedback,
    val iso: ParameterFeedback,
    val focus: ParameterFeedback,
    val whiteBalance: ParameterFeedback,
    val evCompensation: ParameterFeedback,
    val lensSwitchMode: LensSwitchActualMode,
    val requestedZoomRatio: Float,
    val actualZoomRatio: Float? = null,
    val expectedPhysicalCameraId: String? = null,
    val actualPhysicalCameraId: String? = null,
    val captureMetadataAvailable: Boolean,
    val requestVersion: Long = 0L,
    val submissionState: RequestSubmissionState = RequestSubmissionState.CONFIRMED,
    val submissionError: String? = null,
    val verifiedAtIso: String
) {
    fun compactSummaryWithEv() = compactSummary() + " EV:" + evCompensation.status.name

    fun compactSummary(): String =
        "S:${shutter.status.name} I:${iso.status.name} F:${focus.status.name} WB:${whiteBalance.status.name} Lens:${lensSwitchMode.name}"
}

// === Section 10: Reserved Structured Photography Policy Interface for Future Cloud Multimodal AI ===

@Serializable
enum class AiExposurePreference {
    BALANCED,
    BRIGHTER,
    DARKER,
    FREEZE_MOTION,
    LOW_NOISE,
    LONG_EXPOSURE
}

@Serializable
enum class AiFocusTarget {
    AUTO,
    INFINITY,
    MACRO,
    TAP_POINT,
    MANUAL_DIOPTERS
}

@Serializable
enum class AiWhiteBalanceStrategy {
    AUTO,
    WARM,
    NEUTRAL,
    COOL,
    PRESET,
    APPROXIMATE_KELVIN
}

/**
 * Structured photography strategy contract reserved for future cloud multimodal AI integration.
 * Local [CameraControlEngine.applyAiPolicy] validates every field against live lens capabilities
 * and enforces strict precedence: user-LOCKED parameters are NEVER overwritten by AI.
 */
@Serializable
data class AiPhotographyPolicy(
    val exposureGoal: ExposureGoal? = null,
    val exposurePreference: AiExposurePreference? = null,
    val preferredShutterNs: Long? = null,
    val preferredIso: Int? = null,
    val evBiasSteps: Int? = null,
    val focusTarget: AiFocusTarget? = null,
    val preferredFocusDiopters: Float? = null,
    val focusPoint: NormalizedPoint? = null,
    val focusSubjectBox: NormalizedRect? = null,
    val sourceAspect: Float? = null,
    val wbStrategy: AiWhiteBalanceStrategy? = null,
    val wbPreset: WhiteBalancePreset? = null,
    val preferredApproximateKelvin: Int? = null,
    val preferredLensRole: InferredLensRole? = null,
    val preferredZoomRatio: Float? = null,
    val rationale: String? = null
)

@Serializable
data class AiPolicyApplicationResult(
    val updatedState: CameraControlState,
    val appliedChanges: List<String> = emptyList(),
    val lockedOverridesSkipped: List<String> = emptyList(),
    val userEditedAfterStartSkipped: List<String> = emptyList(),
    val unsupportedSkipped: List<String> = emptyList()
)

internal fun CameraControlState.restoreUnedited(
    current: CameraControlState, before: UserParameterEpochs, after: UserParameterEpochs
): CameraControlState {
    val s = after.shutterEpoch != before.shutterEpoch
    val i = after.isoEpoch != before.isoEpoch
    val ev = after.evEpoch != before.evEpoch
    val f = after.focusEpoch != before.focusEpoch
    val wb = after.whiteBalanceEpoch != before.whiteBalanceEpoch
    val live = current.exposure
    return copy(
        shootingMode = if (s || i || ev || f || wb) current.shootingMode else shootingMode,
        exposure = exposure.copy(
            shutterMode = if (s) live.shutterMode else exposure.shutterMode,
            targetShutterNs = if (s) live.targetShutterNs else exposure.targetShutterNs,
            isoMode = if (i) live.isoMode else exposure.isoMode,
            targetIso = if (i) live.targetIso else exposure.targetIso,
            aeLocked = if (s && i) live.aeLocked else exposure.aeLocked,
            evCompensationSteps = if (ev) live.evCompensationSteps else exposure.evCompensationSteps),
        focus = if (f) current.focus else focus,
        whiteBalance = if (wb) current.whiteBalance else whiteBalance
    )
}
