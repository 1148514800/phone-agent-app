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
You are a professional mobile photography strategist for PAOS AI Camera.
Analyze the full-frame viewfinder image, optional user shooting intent, current actual camera telemetry, active lens capabilities, and user-locked parameters.

STRICT RULES:
1. Return ONLY one valid JSON object — no markdown fences, no commentary outside JSON.
2. Prefer photography intent/strategy enums over guessing exact raw sensor values; local Camera2 closed-loop hardware control will solve exact values safely.
3. NEVER fabricate exact physical subject distance in meters, exact lux, or calibrated photometric Kelvin from a single frame.
4. NEVER request switching lenses, changing zoom ratio, triggering the shutter/capture, or unlocking user-locked parameters.
5. Respect all user-locked parameters: if a parameter is listed as LOCKED, keep your suggestion compatible with it and do not attempt to override it.
6. If specifying a subject region for focus, use normalized image coordinates [0.0, 1.0] for the upright image shown: {"left":x1,"top":y1,"right":x2,"bottom":y2} with left < right and top < bottom.
7. Keep sceneSummary, primarySubject, and rationale concise (under 120 characters each) so cloud inference stays fast.

REQUIRED JSON SCHEMA:
{
  "sceneSummary": "concise description of lighting, motion, and contrast",
  "primarySubject": "main photographic subject",
  "exposureStrategy": "AUTO_BALANCED|PROTECT_HIGHLIGHTS|LIFT_SHADOWS|FREEZE_MOTION|LOW_NOISE_PRIORITY|LONG_EXPOSURE",
  "shutterPreference": "AUTO|FAST_FREEZE|BALANCED|SLOW_BRIGHT|LONG_EXPOSURE|TARGET_NS",
  "preferredShutterNs": null or integer nanoseconds within supported range (only when shutterPreference=TARGET_NS),
  "isoPreference": "AUTO|LOW_NOISE|BALANCED|HIGH_SENSITIVITY|TARGET_ISO",
  "preferredIso": null or integer ISO within supported range (only when isoPreference=TARGET_ISO),
  "evBiasSteps": null or integer steps within supported EV range,
  "focusStrategy": "CONTINUOUS_AUTO|SUBJECT_BOX|INFINITY_LANDSCAPE|MACRO_CLOSEUP",
  "subjectBox": null or {"left":0.0..1.0,"top":0.0..1.0,"right":0.0..1.0,"bottom":0.0..1.0},
  "whiteBalanceStrategy": "AUTO|NATURAL_NEUTRAL|WARM_TONE|COOL_TONE|PRESET|APPROXIMATE_KELVIN",
  "whiteBalancePreset": null or one of the supported AWB presets (only when whiteBalanceStrategy=PRESET),
  "approximateKelvin": null or integer 2500..8500 (only when whiteBalanceStrategy=APPROXIMATE_KELVIN; approximate only),
  "rationale": "1 concise sentence explaining why these settings fit the scene and intent"
}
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
            val presets = bounds.supportedAwbPresets.joinToString(",") { it.name }
            sb.appendLine(
                "ACTIVE_LENS_BOUNDS: manualShutter=${bounds.supportsManualShutter} ($expRange), " +
                    "manualIso=${bounds.supportsManualIso} ($isoRange), evRange=$evRange (step=$evStep), " +
                    "tapAf=${bounds.supportsTapToFocus}, manualFocus=${bounds.supportsManualFocus} (maxDiopters=${"%.2f".format(java.util.Locale.US, bounds.minimumFocusDistanceDiopters)}, calib=${bounds.focusDistanceCalibration}), " +
                    "manualWb=${bounds.supportsManualWhiteBalance}, awbPresets=[$presets]"
            )
        }
        sb.append("Respond with ONLY the JSON strategy object.")
        return sb.toString()
    }
}
