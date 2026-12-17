package com.paos.camera.ai

import com.paos.camera.control.ActiveLensBounds
import com.paos.camera.control.CameraControlState
import com.paos.camera.control.ParamControlMode
import com.paos.camera.model.CaptureResultSnapshot
import com.paos.camera.scanner.CameraCapabilityEvaluator

/**
 * Builds concise, strictly structured system + user prompts for the cloud multimodal
 * photography model (Phase 0.3 Sections 5 & 6).
 *
 * Design rules:
 * - Supplies full-frame scene context, optional user intent, actual observed Camera2 telemetry,
 *   active lens hardware bounds, and explicit user-LOCKED parameters.
 * - Instructs the model to return ONLY compact JSON matching our strict schema.
 * - Explicitly forbids fabricating exact physical distance/lux, switching lenses/zoom,
 *   triggering the shutter, or overriding user locks.
 * - Encourages high-level photography strategies over guessing arbitrary raw sensor numbers.
 */
object AiPhotographyPromptBuilder {

    const val MAX_INTENT_LENGTH = 200

    fun buildSystemPrompt(): String = """
Give ONE compact JSON object for this upright image. Use the intent, scene, subject, lighting, clipping, shadows, subject motion and handheld shake. Balance blur against noise. Prefer native AE, continuous AF and natural AWB for skin and ambient light when uncertain. Never change lens, zoom, locks or trigger capture. No distances, Kelvin, prose or reasoning. Keep each text field under 35 characters in the user's language.
{"sceneSummary":"scene and light","primarySubject":"subject","exposureStrategy":"AUTO_BALANCED","shutterPreference":"AUTO","isoPreference":"AUTO","evBiasSteps":0,"focusStrategy":"CONTINUOUS_AUTO","whiteBalanceStrategy":"AUTO","rationale":"short tradeoff"}
Other choices: exposureStrategy PROTECT_HIGHLIGHTS|LIFT_SHADOWS|FREEZE_MOTION|LOW_NOISE_PRIORITY; shutterPreference FAST_FREEZE|BALANCED|SLOW_BRIGHT; isoPreference LOW_NOISE|BALANCED|HIGH_SENSITIVITY. Optional maxShutterNs (positive motion limit). evBiasSteps in device steps. For clear subjects use SUBJECT_BOX and subjectBox {"left":0.1,"top":0.2,"right":0.4,"bottom":0.6} in normalized image coordinates, using actual bounds. WARM_TONE|COOL_TONE only for explicit tint intent.
""".trimIndent()

    fun buildUserContextText(
        userIntent: String,
        controlState: CameraControlState,
        telemetry: CaptureResultSnapshot?,
        bounds: ActiveLensBounds?,
        cameraId: String,
        activePhysicalCameraId: String?,
        zoomRatio: Float,
        imageWidth: Int,
        imageHeight: Int
    ): String {
        val cleanIntent = userIntent.trim().take(MAX_INTENT_LENGTH)
        val lockedList = buildList {
            if (controlState.exposure.aeLocked) add("AE_LOCKED")
            if (controlState.exposure.shutterMode == ParamControlMode.LOCKED) add("SHUTTER")
            if (controlState.exposure.isoMode == ParamControlMode.LOCKED) add("ISO")
            if (controlState.focus.mode == ParamControlMode.LOCKED) add("FOCUS")
            if (controlState.whiteBalance.mode == ParamControlMode.LOCKED) add("WHITE_BALANCE")
        }

        val sb = StringBuilder()
        sb.appendLine("USER_INTENT: ${if (cleanIntent.isEmpty()) "(none provided — optimize naturally for the visible scene)" else cleanIntent}")
        sb.appendLine("FRAME_INFO: upright=${imageWidth}x${imageHeight}, cameraId=$cameraId, physicalLens=${activePhysicalCameraId ?: "unknown"}, zoom=${"%.2f".format(java.util.Locale.US, zoomRatio)}x, mode=${controlState.shootingMode.name}")
        sb.appendLine("USER_LOCKED_PARAMS: ${if (lockedList.isEmpty()) "NONE" else lockedList.joinToString(", ")}")

        // Actual observed hardware telemetry (strictly real observed values, never guessed)
        if (telemetry != null) {
            val shutterStr = telemetry.sensorExposureTimeNs?.let {
                "${it}ns (${CameraCapabilityEvaluator.formatExposureDuration(it).substringBefore(" ")})"
            } ?: "unknown"
            val isoStr = telemetry.sensorSensitivityIso?.toString() ?: "unknown"
            val evStr = telemetry.aeExposureCompensation?.toString() ?: "unknown"
            val focusStr = telemetry.lensFocusDistanceDiopters?.let { "%.2fD".format(java.util.Locale.US, it) } ?: "unknown"
            sb.appendLine(
                "CURRENT_ACTUAL_TELEMETRY: shutter=$shutterStr, iso=$isoStr, aeMode=${telemetry.aeMode ?: "unknown"}, " +
                    "evSteps=$evStr, afMode=${telemetry.afMode ?: "unknown"}, focus=$focusStr, " +
                    "awbMode=${telemetry.awbMode ?: "unknown"}, measuredLuma01=${telemetry.measuredLuma01?.let { "%.2f".format(java.util.Locale.US, it) } ?: "n/a"}"
            )
        } else {
            sb.appendLine("CURRENT_ACTUAL_TELEMETRY: unavailable")
        }

        // Active lens hardware capability bounds
        if (bounds != null) {
            val expRange = bounds.exposureTimeRangeNs?.let { "${it.min}..${it.max} ns" } ?: "unsupported"
            val isoRange = bounds.isoSensitivityRange?.let { "${it.min}..${it.max}" } ?: "unsupported"
            val evRange = bounds.aeCompensationRange?.let { "${it.min}..${it.max}" } ?: "unsupported"
            val evStep = bounds.aeCompensationStep?.let { "${it.numerator}/${it.denominator} EV" } ?: "unknown"
            sb.appendLine("Limits: shutter=$expRange ISO=$isoRange EV=$evRange ($evStep) AFregion=${bounds.supportsTapToFocus}")
        }
        sb.append("Respond with ONLY the JSON strategy object.")
        return sb.toString()
    }
}
