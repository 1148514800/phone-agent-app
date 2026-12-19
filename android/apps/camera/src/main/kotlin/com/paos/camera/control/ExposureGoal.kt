package com.paos.camera.control

import com.paos.camera.ai.AiIsoPreference
import com.paos.camera.ai.AiShutterPreference
import com.paos.camera.model.CaptureResultSnapshot
import kotlinx.serialization.Serializable
import kotlin.math.*

@Serializable
data class ExposureGoal(
    val shutter: AiShutterPreference,
    val iso: AiIsoPreference,
    val maxShutterNs: Long? = null
) {
    // Keep ISO live under native shutter priority or LocalExposureFeedbackSolver.
    // The baseline already incorporates its own compensation, so apply only the delta.
    fun solve(
        policy: AiPhotographyPolicy, current: ExposureControlState, bounds: ActiveLensBounds,
        ae: CaptureResultSnapshot?, equivalentMm: Double, preserve: Set<String>,
        warnings: MutableList<String>
    ): ExposureControlState {
        if (current.aeLocked) return current
        val keepS = current.shutterMode == ParamControlMode.LOCKED || "shutter" in preserve
        val keepI = current.isoMode == ParamControlMode.LOCKED || "iso" in preserve
        val ev = if ("ev" in preserve || keepS && keepI) current.evCompensationSteps
            else policy.evBiasSteps ?: 0
        val auto = current.copy(
            shutterMode = if (keepS) current.shutterMode else ParamControlMode.AUTO,
            targetShutterNs = current.targetShutterNs.takeIf { keepS },
            isoMode = if (keepI) current.isoMode else ParamControlMode.AUTO,
            targetIso = current.targetIso.takeIf { keepI }, evCompensationSteps = ev
        )
        if (keepS && keepI) return auto
        if (shutter == AiShutterPreference.AUTO && iso == AiIsoPreference.AUTO && maxShutterNs == null &&
            policy.preferredIso == null && policy.preferredShutterNs == null) return auto
        val motion = shutter == AiShutterPreference.FAST_FREEZE ||
            policy.exposurePreference == AiExposurePreference.FREEZE_MOTION
        val quiet = iso == AiIsoPreference.LOW_NOISE || policy.exposurePreference == AiExposurePreference.LOW_NOISE ||
            shutter in listOf(AiShutterPreference.SLOW_BRIGHT, AiShutterPreference.LONG_EXPOSURE)
        if (!motion && !quiet && maxShutterNs == null && policy.preferredShutterNs == null &&
            policy.preferredIso == null && iso != AiIsoPreference.HIGH_SENSITIVITY) return auto
        val sr = bounds.exposureTimeRangeNs
        val ir = bounds.isoSensitivityRange
        if (sr == null || ir == null || !bounds.supportsManualShutter || !bounds.supportsManualIso) {
            warnings.add("nativeAE")
            return auto
        }
        val s = ae?.sensorExposureTimeNs
        val i = ae?.sensorSensitivityIso
        if (s == null || i == null || s <= 0 || i <= 0 || ae.aeMode == "OFF" ||
            ae.aeState in listOf("SEARCHING", "PRECAPTURE", "INACTIVE")) {
            warnings.add("nativeAE")
            return auto
        }
        val product = s.toDouble() * i * compensation(ae, ev, bounds)
        val handLimit = 1e9 / max(30.0, equivalentMm * 1.5)
        val limit = min(maxShutterNs?.toDouble() ?: Double.MAX_VALUE,
            if (motion) min(handLimit, 1e9 / (180 + equivalentMm * 2)) else handLimit)
        val desired = when {
            policy.preferredShutterNs != null -> policy.preferredShutterNs.toDouble()
            motion -> s.toDouble()
            policy.preferredIso != null -> product / policy.preferredIso
            quiet -> min(s * 2.0, product / ir.min)
            iso == AiIsoPreference.HIGH_SENSITIVITY -> s / 2.0
            else -> s.toDouble()
        }.coerceAtMost(limit)
        val lo = max(sr.min.toDouble(), product / ir.max)
        val hi = min(sr.max.toDouble(), product / ir.min)
        if (lo > hi) {
            warnings.add("exposureRange")
            return auto
        }
        if (lo > limit * 3) {
            warnings.add("motionLimit")
            return auto
        }
        val chosen = desired.coerceIn(lo, hi).roundToLong()
        if (chosen > limit * 1.01) warnings.add("motionLimit")
        if (keepS || keepI) {
            val fixedS = auto.targetShutterNs?.toDouble() ?: auto.targetIso?.let { product / it }
            if (fixedS != null && (fixedS > limit || fixedS !in lo..hi)) warnings.add("lockedExposure")
            return auto
        }
        if (shutter == AiShutterPreference.AUTO && maxShutterNs == null && !motion && policy.preferredShutterNs == null) {
            val target = (product / chosen).roundToInt().coerceIn(ir.min, ir.max)
            return auto.copy(isoMode = ParamControlMode.MANUAL, targetIso = target)
        }
        if (abs(ln(chosen.toDouble() / s)) < 0.08 && s <= limit) return auto
        return auto.copy(shutterMode = ParamControlMode.MANUAL, targetShutterNs = chosen)
    }

    companion object {
        fun compensation(ae: CaptureResultSnapshot?, ev: Int, bounds: ActiveLensBounds): Double {
            val step = bounds.aeCompensationStep?.takeIf { it.denominator > 0 }
            val stops = if (step == null) 1.0 / 6 else step.numerator.toDouble() / step.denominator
            return 2.0.pow((ev - (ae?.aeExposureCompensation ?: 0)) * stops)
        }
    }
}
