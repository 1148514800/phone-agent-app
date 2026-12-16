package com.paos.camera.ai

import com.paos.camera.control.ActiveLensBounds
import com.paos.camera.control.AiExposurePreference
import com.paos.camera.control.AiFocusTarget
import com.paos.camera.control.AiPhotographyPolicy
import com.paos.camera.control.AiWhiteBalanceStrategy
import com.paos.camera.control.NormalizedPoint
import com.paos.camera.control.NormalizedRect
import com.paos.camera.control.WhiteBalancePreset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlin.math.roundToInt

/**
 * Strict parser and safety validator for cloud multimodal photography model outputs
 * (Phase 0.3 Section 6).
 *
 * Security & Reliability guarantees:
 * 1. Parses ONLY strict JSON (stripping optional markdown ```json fences safely).
 * 2. Rejects malformed JSON, missing core fields, invalid enum names, NaN/Infinity,
 *    or out-of-range subject bounding boxes.
 * 3. Strictly FORBIDS lens switching, zoom switching, auto-shutter triggers, or lock overrides:
 *    - Any explicit non-null forbidden directive (`preferredLensRole`, `preferredZoomRatio`,
 *      `switchLens`, `triggerShutter`, `autoCapture`, `unlockParameters`, `overrideLocks`, etc.)
 *      causes rejection (or strict fail-closed refusal) so malicious/hallucinated model output
 *      can NEVER switch lenses, zoom, snap photos, or bypass user locks!
 * 4. Maps validated high-level strategies into an [AiPhotographyPolicy] clamped to [ActiveLensBounds].
 */
object AiStrategyParserValidator {

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val strictJson = Json {
        ignoreUnknownKeys = false
        isLenient = false
        allowTrailingComma = true
    }

    private val FORBIDDEN_ACTION_KEYS = setOf(
        "preferredLensRole",
        "lensRole",
        "switchLens",
        "cameraId",
        "physicalCameraId",
        "preferredZoomRatio",
        "zoomRatio",
        "triggerShutter",
        "autoCapture",
        "capturePhoto",
        "takePhoto",
        "autoShoot",
        "unlockParameters",
        "overrideLocks",
        "disableLocks"
    )

    private const val MAX_TEXT_LENGTH = 260
    private const val MIN_BOX_SIDE = 0.02f

    fun parseAndValidate(
        rawModelText: String,
        bounds: ActiveLensBounds?
    ): Result<AiSceneStrategyResponse> {
        val cleaned = extractJsonObjectText(rawModelText)
            ?: return Result.failure(IllegalArgumentException("Model output did not contain a valid JSON object."))

        val rootObj: JsonObject = try {
            val elem = strictJson.parseToJsonElement(cleaned)
            elem as? JsonObject ?: return Result.failure(IllegalArgumentException("Model output root must be a JSON object."))
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("Malformed JSON from cloud model: ${t.message}", t))
        }

        // 1. Fail-closed rejection of forbidden directives (lens switch / zoom / auto-shutter / lock override)
        for ((key, value) in rootObj) {
            if (key in FORBIDDEN_ACTION_KEYS && !isExplicitlyBenignNullOrFalse(value)) {
                return Result.failure(
                    SecurityException("Disallowed model directive '$key' rejected by local safety validator.")
                )
            }
        }

        val warnings = mutableListOf<String>()

        // 2. Required concise scene description & rationale
        val sceneSummary = readNonBlankString(rootObj, "sceneSummary")?.take(MAX_TEXT_LENGTH)
            ?: return Result.failure(IllegalArgumentException("Missing required field 'sceneSummary'."))
        val primarySubject = readNonBlankString(rootObj, "primarySubject")?.take(MAX_TEXT_LENGTH)
            ?: return Result.failure(IllegalArgumentException("Missing required field 'primarySubject'."))
        val rationale = readNonBlankString(rootObj, "rationale")?.take(MAX_TEXT_LENGTH)
            ?: return Result.failure(IllegalArgumentException("Missing required field 'rationale'."))

        // 3. Strictly validate strategy enums
        val exposureStrategy = parseEnum<AiExposureStrategyType>(rootObj, "exposureStrategy")
            ?: return Result.failure(IllegalArgumentException("Invalid or missing 'exposureStrategy'."))
        val shutterPref = parseEnum<AiShutterPreference>(rootObj, "shutterPreference")
            ?: return Result.failure(IllegalArgumentException("Invalid or missing 'shutterPreference'."))
        val isoPref = parseEnum<AiIsoPreference>(rootObj, "isoPreference")
            ?: return Result.failure(IllegalArgumentException("Invalid or missing 'isoPreference'."))
        val focusStrategy = parseEnum<AiFocusStrategyType>(rootObj, "focusStrategy")
            ?: return Result.failure(IllegalArgumentException("Invalid or missing 'focusStrategy'."))
        val wbStrategy = parseEnum<AiWbStrategyType>(rootObj, "whiteBalanceStrategy")
            ?: return Result.failure(IllegalArgumentException("Invalid or missing 'whiteBalanceStrategy'."))

        // 4. Optional numeric fields — validate finite numbers and plausible physical limits
        val preferredShutterNsRaw = readOptionalLong(rootObj, "preferredShutterNs")
            .getOrElse { return Result.failure(it) }
        val preferredIsoRaw = readOptionalInt(rootObj, "preferredIso")
            .getOrElse { return Result.failure(it) }
        val evBiasStepsRaw = readOptionalInt(rootObj, "evBiasSteps")
            .getOrElse { return Result.failure(it) }
        val approxKelvinRaw = readOptionalInt(rootObj, "approximateKelvin")
            .getOrElse { return Result.failure(it) }

        if (preferredShutterNsRaw != null && (preferredShutterNsRaw <= 0L || preferredShutterNsRaw > 60_000_000_000L)) {
            return Result.failure(IllegalArgumentException("preferredShutterNs out of sane bounds: $preferredShutterNsRaw"))
        }
        if (preferredIsoRaw != null && (preferredIsoRaw < 10 || preferredIsoRaw > 204_800)) {
            return Result.failure(IllegalArgumentException("preferredIso out of sane bounds: $preferredIsoRaw"))
        }
        if (evBiasStepsRaw != null && (evBiasStepsRaw < -36 || evBiasStepsRaw > 36)) {
            return Result.failure(IllegalArgumentException("evBiasSteps out of sane bounds: $evBiasStepsRaw"))
        }
        if (approxKelvinRaw != null && (approxKelvinRaw < 1500 || approxKelvinRaw > 15000)) {
            return Result.failure(IllegalArgumentException("approximateKelvin out of sane bounds: $approxKelvinRaw"))
        }

        // 5. Optional subjectBox — strict normalized [0, 1] validation
        val subjectBox = parseOptionalSubjectBox(rootObj, "subjectBox")
            .getOrElse { return Result.failure(it) }
        if (focusStrategy == AiFocusStrategyType.SUBJECT_BOX && subjectBox == null) {
            return Result.failure(IllegalArgumentException("focusStrategy=SUBJECT_BOX requires a valid normalized 'subjectBox'."))
        }

        // 6. Optional whiteBalancePreset
        val wbPreset = if (rootObj["whiteBalancePreset"] != null && rootObj["whiteBalancePreset"] !is JsonNull) {
            parseEnum<WhiteBalancePreset>(rootObj, "whiteBalancePreset")
                ?: return Result.failure(IllegalArgumentException("Invalid 'whiteBalancePreset'."))
        } else {
            null
        }
        if (wbStrategy == AiWbStrategyType.PRESET && wbPreset == null) {
            return Result.failure(IllegalArgumentException("whiteBalanceStrategy=PRESET requires a valid 'whiteBalancePreset'."))
        }

        // 7. Translate validated high-level strategy -> AiPhotographyPolicy (NEVER lens/zoom!)
        var mappedShutterNs: Long? = null
        var mappedIso: Int? = null
        var mappedEv: Int? = evBiasStepsRaw?.let { rawEv ->
            val range = bounds?.aeCompensationRange
            if (range != null) {
                val clamped = rawEv.coerceIn(range.min, range.max)
                if (clamped != rawEv) warnings.add("evBias clamped from $rawEv to $clamped")
                clamped
            } else {
                rawEv
            }
        }

        when (shutterPref) {
            AiShutterPreference.AUTO, AiShutterPreference.BALANCED -> Unit
            AiShutterPreference.FAST_FREEZE -> {
                mappedShutterNs = clampShutter(2_000_000L, bounds, warnings) // 1/500s
            }
            AiShutterPreference.SLOW_BRIGHT -> {
                mappedShutterNs = clampShutter(33_333_333L, bounds, warnings) // 1/30s
            }
            AiShutterPreference.LONG_EXPOSURE -> {
                mappedShutterNs = clampShutter(500_000_000L, bounds, warnings) // 0.5s
            }
            AiShutterPreference.TARGET_NS -> {
                if (preferredShutterNsRaw == null) {
                    return Result.failure(IllegalArgumentException("shutterPreference=TARGET_NS requires 'preferredShutterNs'."))
                }
                mappedShutterNs = clampShutter(preferredShutterNsRaw, bounds, warnings)
            }
        }

        when (isoPref) {
            AiIsoPreference.AUTO, AiIsoPreference.BALANCED -> Unit
            AiIsoPreference.LOW_NOISE -> {
                val target = bounds?.isoSensitivityRange?.min?.coerceAtLeast(50)?.coerceAtMost(100) ?: 100
                mappedIso = clampIso(target, bounds, warnings)
            }
            AiIsoPreference.HIGH_SENSITIVITY -> {
                val maxAnalog = bounds?.maxAnalogSensitivity ?: 1600
                val target = minOf(maxAnalog, 1600)
                mappedIso = clampIso(target, bounds, warnings)
            }
            AiIsoPreference.TARGET_ISO -> {
                if (preferredIsoRaw == null) {
                    return Result.failure(IllegalArgumentException("isoPreference=TARGET_ISO requires 'preferredIso'."))
                }
                mappedIso = clampIso(preferredIsoRaw, bounds, warnings)
            }
        }

        val mappedExposurePref = when (exposureStrategy) {
            AiExposureStrategyType.AUTO_BALANCED -> AiExposurePreference.BALANCED
            AiExposureStrategyType.PROTECT_HIGHLIGHTS -> {
                if (mappedEv == null) mappedEv = clampEv(-4, bounds)
                AiExposurePreference.DARKER
            }
            AiExposureStrategyType.LIFT_SHADOWS -> {
                if (mappedEv == null) mappedEv = clampEv(4, bounds)
                AiExposurePreference.BRIGHTER
            }
            AiExposureStrategyType.FREEZE_MOTION -> AiExposurePreference.FREEZE_MOTION
            AiExposureStrategyType.LOW_NOISE_PRIORITY -> AiExposurePreference.LOW_NOISE
            AiExposureStrategyType.LONG_EXPOSURE -> AiExposurePreference.LONG_EXPOSURE
        }

        // Map Focus strategy
        val mappedFocusTarget: AiFocusTarget
        var mappedFocusPoint: NormalizedPoint? = null
        var mappedFocusBox: NormalizedRect? = null
        when (focusStrategy) {
            AiFocusStrategyType.CONTINUOUS_AUTO -> {
                mappedFocusTarget = AiFocusTarget.AUTO
            }
            AiFocusStrategyType.SUBJECT_BOX -> {
                mappedFocusTarget = AiFocusTarget.TAP_POINT
                mappedFocusBox = subjectBox
                mappedFocusPoint = subjectBox?.let {
                    NormalizedPoint((it.left + it.right) / 2f, (it.top + it.bottom) / 2f)
                }
            }
            AiFocusStrategyType.INFINITY_LANDSCAPE -> {
                mappedFocusTarget = AiFocusTarget.INFINITY
            }
            AiFocusStrategyType.MACRO_CLOSEUP -> {
                mappedFocusTarget = AiFocusTarget.MACRO
            }
        }

        // Map White Balance strategy
        var mappedApproxK: Int? = null
        val mappedWbStrategy = when (wbStrategy) {
            AiWbStrategyType.AUTO -> AiWhiteBalanceStrategy.AUTO
            AiWbStrategyType.NATURAL_NEUTRAL -> AiWhiteBalanceStrategy.NEUTRAL
            AiWbStrategyType.WARM_TONE -> AiWhiteBalanceStrategy.WARM
            AiWbStrategyType.COOL_TONE -> AiWhiteBalanceStrategy.COOL
            AiWbStrategyType.PRESET -> AiWhiteBalanceStrategy.PRESET
            AiWbStrategyType.APPROXIMATE_KELVIN -> {
                val rawK = approxKelvinRaw ?: 5500
                val clampedK = rawK.coerceIn(2500, 8500)
                if (clampedK != rawK) warnings.add("approximateKelvin clamped from $rawK to $clampedK")
                mappedApproxK = clampedK
                AiWhiteBalanceStrategy.APPROXIMATE_KELVIN
            }
        }

        val policy = AiPhotographyPolicy(
            exposurePreference = mappedExposurePref,
            preferredShutterNs = mappedShutterNs,
            preferredIso = mappedIso,
            evBiasSteps = mappedEv,
            focusTarget = mappedFocusTarget,
            preferredFocusDiopters = null,
            focusPoint = mappedFocusPoint,
            focusSubjectBox = mappedFocusBox,
            wbStrategy = mappedWbStrategy,
            wbPreset = if (wbStrategy == AiWbStrategyType.PRESET) wbPreset else null,
            preferredApproximateKelvin = mappedApproxK,
            preferredLensRole = null, // Phase 0.3 HARD RULE: AI never switches lens!
            preferredZoomRatio = null, // Phase 0.3 HARD RULE: AI never switches zoom!
            rationale = rationale
        )

        return Result.success(
            AiSceneStrategyResponse(
                sceneSummary = sceneSummary,
                primarySubject = primarySubject,
                exposureStrategy = exposureStrategy,
                shutterPreference = shutterPref,
                isoPreference = isoPref,
                evBiasSteps = mappedEv,
                focusStrategy = focusStrategy,
                subjectBox = subjectBox,
                whiteBalanceStrategy = wbStrategy,
                whiteBalancePreset = if (wbStrategy == AiWbStrategyType.PRESET) wbPreset else null,
                approximateKelvin = mappedApproxK,
                rationale = rationale,
                validationWarnings = warnings,
                policy = policy
            )
        )
    }

    private fun clampShutter(valueNs: Long, bounds: ActiveLensBounds?, warnings: MutableList<String>): Long {
        val range = bounds?.exposureTimeRangeNs ?: return valueNs
        val clamped = valueNs.coerceIn(range.min, range.max)
        if (clamped != valueNs) warnings.add("shutter clamped to [${range.min}, ${range.max}] ns")
        return clamped
    }

    private fun clampIso(valueIso: Int, bounds: ActiveLensBounds?, warnings: MutableList<String>): Int {
        val range = bounds?.isoSensitivityRange ?: return valueIso
        val clamped = valueIso.coerceIn(range.min, range.max)
        if (clamped != valueIso) warnings.add("iso clamped to [${range.min}, ${range.max}]")
        return clamped
    }

    private fun clampEv(steps: Int, bounds: ActiveLensBounds?): Int? {
        val range = bounds?.aeCompensationRange ?: return null
        return steps.coerceIn(range.min, range.max)
    }

    private fun isExplicitlyBenignNullOrFalse(elem: JsonElement): Boolean {
        if (elem is JsonNull) return true
        if (elem is JsonPrimitive && !elem.isString) {
            return elem.booleanOrNull == false
        }
        return false
    }

    private fun extractJsonObjectText(raw: String): String? {
        // 1. Strip hidden reasoning blocks like <think>...</think> if a model emits them inline
        val withoutThink = raw
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .trim()
        if (withoutThink.isEmpty()) return null

        // 2. Prefer explicit ```json ... ``` fenced block if present
        val fenceRegex = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val fencedMatches = fenceRegex.findAll(withoutThink).toList()
        for (match in fencedMatches.asReversed()) {
            val candidate = findLastBalancedJsonObject(match.groupValues[1])
            if (candidate != null) return candidate
        }

        // 3. Otherwise scan balanced top-level { ... } objects (last to first)
        return findLastBalancedJsonObject(withoutThink)
    }

    private fun findLastBalancedJsonObject(text: String): String? {
        val candidates = mutableListOf<String>()
        var depth = 0
        var startIdx = -1
        var inString = false
        var escaped = false

        for (i in text.indices) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) startIdx = i
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && startIdx >= 0) {
                            candidates.add(text.substring(startIdx, i + 1))
                            startIdx = -1
                        }
                    }
                }
            }
        }
        return candidates.lastOrNull()
    }

    private fun readNonBlankString(obj: JsonObject, key: String): String? {
        val elem = obj[key] as? JsonPrimitive ?: return null
        if (!elem.isString) return null
        return elem.content.trim().takeIf { it.isNotEmpty() }
    }

    private inline fun <reified T : Enum<T>> parseEnum(obj: JsonObject, key: String): T? {
        val raw = readNonBlankString(obj, key)?.uppercase() ?: return null
        return enumValues<T>().firstOrNull { it.name == raw }
    }

    private fun readOptionalLong(obj: JsonObject, key: String): Result<Long?> {
        val elem = obj[key] ?: return Result.success(null)
        if (elem is JsonNull) return Result.success(null)
        val prim = elem as? JsonPrimitive ?: return Result.failure(IllegalArgumentException("Field '$key' must be a number or null."))
        if (prim.isString) return Result.failure(IllegalArgumentException("Field '$key' must be numeric, not string."))
        val asLong = prim.longOrNull
        if (asLong != null) return Result.success(asLong)
        val asDouble = prim.doubleOrNull
            ?: return Result.failure(IllegalArgumentException("Field '$key' is not a valid number."))
        if (!asDouble.isFinite()) return Result.failure(IllegalArgumentException("Field '$key' must be finite."))
        return Result.success(asDouble.toLong())
    }

    private fun readOptionalInt(obj: JsonObject, key: String): Result<Int?> {
        val elem = obj[key] ?: return Result.success(null)
        if (elem is JsonNull) return Result.success(null)
        val prim = elem as? JsonPrimitive ?: return Result.failure(IllegalArgumentException("Field '$key' must be an integer or null."))
        if (prim.isString) return Result.failure(IllegalArgumentException("Field '$key' must be numeric, not string."))
        val asInt = prim.intOrNull
        if (asInt != null) return Result.success(asInt)
        val asDouble = prim.doubleOrNull
            ?: return Result.failure(IllegalArgumentException("Field '$key' is not a valid integer."))
        if (!asDouble.isFinite()) return Result.failure(IllegalArgumentException("Field '$key' must be finite."))
        return Result.success(asDouble.roundToInt())
    }

    private fun parseOptionalSubjectBox(obj: JsonObject, key: String): Result<NormalizedRect?> {
        val elem = obj[key] ?: return Result.success(null)
        if (elem is JsonNull) return Result.success(null)
        val boxObj = try {
            elem.jsonObject
        } catch (_: Throwable) {
            return Result.failure(IllegalArgumentException("Field '$key' must be an object with left/top/right/bottom."))
        }
        fun readCoord(name: String): Float? {
            val p = boxObj[name] as? JsonPrimitive ?: return null
            if (p.isString) return null
            val d = p.doubleOrNull ?: return null
            if (!d.isFinite()) return null
            return d.toFloat()
        }
        val left = readCoord("left") ?: return Result.failure(IllegalArgumentException("Invalid subjectBox.left"))
        val top = readCoord("top") ?: return Result.failure(IllegalArgumentException("Invalid subjectBox.top"))
        val right = readCoord("right") ?: return Result.failure(IllegalArgumentException("Invalid subjectBox.right"))
        val bottom = readCoord("bottom") ?: return Result.failure(IllegalArgumentException("Invalid subjectBox.bottom"))

        if (left < 0f || top < 0f || right > 1f || bottom > 1f) {
            return Result.failure(IllegalArgumentException("subjectBox coordinates must lie within [0.0, 1.0]."))
        }
        if (right - left < MIN_BOX_SIDE || bottom - top < MIN_BOX_SIDE) {
            return Result.failure(IllegalArgumentException("subjectBox width/height must be >= $MIN_BOX_SIDE and strictly ordered."))
        }
        return Result.success(NormalizedRect(left = left, top = top, right = right, bottom = bottom))
    }
}
