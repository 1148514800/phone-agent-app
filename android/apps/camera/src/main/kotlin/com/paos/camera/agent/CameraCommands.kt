package com.paos.camera.agent

import com.paos.camera.ai.AiIsoPreference
import com.paos.camera.ai.AiShutterPreference
import com.paos.camera.control.*
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.roundToInt

internal val commandTools = setOf("camera.set_parameters", "camera.apply_policy", "camera.analyze_scene")
enum class Goal { FREEZE_MOTION, REDUCE_NOISE, PROTECT_HIGHLIGHTS, LIFT_SHADOWS, NATURAL_EXPOSURE, NATURAL_COLOR }

private val fields = mapOf("iso" to "autoIso", "shutterNs" to "autoShutter", "ev" to "autoEv",
    "focusDiopters" to "autoFocus", "kelvin" to "whiteBalance")

internal fun validateCommand(tool: String, args: JsonObject) {
    if (tool == "camera.set_parameters" && (args.size <= 1 || fields.any { (key, reset) ->
            reset in args && (key in args || reset.startsWith("auto") && args[reset] != JsonPrimitive(true))
        }) || args["intent"]?.jsonPrimitive?.content?.isBlank() == true)
        throw AapException(AapErrorType.INVALID_ARGUMENTS, "Empty or conflicting settings")
}

internal fun Goal.policy(b: ActiveLensBounds): AiPhotographyPolicy {
    if (this == Goal.NATURAL_COLOR) return AiPhotographyPolicy(wbPreset = WhiteBalancePreset.AUTO,
        wbStrategy = AiWhiteBalanceStrategy.AUTO)
    val step = b.aeCompensationStep
    val amount = if (step != null && step.numerator > 0) (0.5 * step.denominator / step.numerator).roundToInt().coerceAtLeast(1) else 0
    val bias = when (this) {
        Goal.PROTECT_HIGHLIGHTS -> -amount
        Goal.LIFT_SHADOWS -> amount
        else -> 0
    }
    return AiPhotographyPolicy(exposureGoal = ExposureGoal(
        if (this == Goal.FREEZE_MOTION) AiShutterPreference.FAST_FREEZE else AiShutterPreference.AUTO,
        if (this == Goal.REDUCE_NOISE) AiIsoPreference.LOW_NOISE else AiIsoPreference.AUTO
    ), evBiasSteps = b.aeCompensationRange?.let { bias.coerceIn(it.min, it.max) } ?: 0)
}

internal data class Adjustment(val state: CameraControlState, val requested: Set<String>, val skipped: List<String>)

internal fun parameters(current: CameraControlState, args: JsonObject, telemetry: CaptureResultSnapshot?,
                        protected: Set<String>): Adjustment {
    val b = requireNotNull(current.activeBounds)
    var e = current.exposure
    var f = current.focus
    var w = current.whiteBalance
    val skipped = mutableListOf<String>()
    val requested = mutableSetOf<String>()
    for ((key, reset) in fields) {
        val v = args[key]?.jsonPrimitive
        if (v == null && reset !in args) continue
        val part = when (key) {
            "shutterNs" -> "shutter"
            "focusDiopters" -> "focus"
            "kelvin" -> "whiteBalance"
            else -> key
        }
        val locked = when (part) {
            "focus" -> f.mode == ParamControlMode.LOCKED
            "whiteBalance" -> w.mode == ParamControlMode.LOCKED
            "iso" -> e.aeLocked || e.isoMode == ParamControlMode.LOCKED
            "shutter" -> e.aeLocked || e.shutterMode == ParamControlMode.LOCKED
            else -> e.aeLocked
        }
        if (locked || part in protected) {
            skipped.add("$part:locked")
            continue
        }
        val mode = if (v == null) ParamControlMode.AUTO else ParamControlMode.MANUAL
        val ok = when (part) {
            "iso" -> (v == null || b.supportsManualIso && b.isoSensitivityRange?.let { v.int in it.min..it.max } == true)
                .also { if (it) e = e.copy(isoMode = mode, targetIso = v?.int) }
            "shutter" -> (v == null || b.supportsManualShutter && b.exposureTimeRangeNs?.let { v.long in it.min..it.max } == true)
                .also { if (it) e = e.copy(shutterMode = mode, targetShutterNs = v?.long) }
            "focus" -> (v == null || b.supportsManualFocus && v.float <= b.minimumFocusDistanceDiopters)
                .also { if (it) f = FocusControlState(mode, v?.float) }
            "ev" -> {
                val step = b.aeCompensationStep
                val steps = if (v == null || v.double == 0.0) 0.0 else if (step != null && step.numerator > 0)
                    v.double * step.denominator / step.numerator else Double.NaN
                (steps.isFinite() && abs(steps - steps.roundToInt()) < 0.001 &&
                    (steps == 0.0 || b.aeCompensationRange?.let { steps.roundToInt() in it.min..it.max } == true))
                    .also { if (it) e = e.copy(evCompensationSteps = steps.roundToInt()) }
            }
            else -> if (v == null) {
                val preset = WhiteBalancePreset.valueOf(args.getValue(reset).jsonPrimitive.content)
                (preset in b.supportedAwbPresets).also { if (it) w = WhiteBalanceControlState(preset = preset) }
            } else {
                val matrix = telemetry?.colorCorrectionTransform3x3
                (b.supportsManualWhiteBalance && matrix?.size == 9).also {
                    if (it) w = WhiteBalanceControlState(mode, targetApproximateKelvin = v.int,
                        targetGainsRgbg = CameraControlEngine.approximateKelvinToRgbgGains(v.int), targetTransform3x3 = matrix)
                }
            }
        }
        if (ok) requested.add(part) else skipped.add("$part:unsupported")
    }
    return Adjustment(current.copy(shootingMode = ShootingMode.PRO, exposure = e, focus = f, whiteBalance = w), requested, skipped)
}
