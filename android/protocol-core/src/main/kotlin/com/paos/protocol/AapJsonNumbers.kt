package com.paos.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigDecimal

/**
 * Unified, strict JSON numeric validation and parsing rules for AAP v0.1.1.
 *
 * Normative rules:
 * - JSON `integer`: MUST be an unquoted JSON number matching `^-?(0|[1-9][0-9]*)$` within signed
 *   64-bit Long range (no decimal point, no exponent notation such as `1e1` or `1.0`).
 * - JSON `number`: MUST be a valid finite JSON number (integer, decimal, or scientific notation)
 *   representable as a finite IEEE-754 Double.
 *
 * Used identically by BOTH [JsonSchemaValidator] and tool argument parsers so an argument that
 * passes schema validation can never be silently replaced by a default value.
 */
object AapJsonNumbers {
    private val STRICT_INTEGER_REGEX = Regex("^-?(0|[1-9][0-9]*)$")
    private val JSON_NUMBER_REGEX = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")

    fun parseStrictLong(element: JsonElement?): Long? {
        if (element !is JsonPrimitive || element.isString || element is JsonNull) return null
        if (element.booleanOrNull != null) return null
        val raw = element.content
        if (!STRICT_INTEGER_REGEX.matches(raw)) return null
        return raw.toLongOrNull()
    }

    fun parseStrictInt(element: JsonElement?): Int? {
        val longVal = parseStrictLong(element) ?: return null
        return if (longVal in Int.MIN_VALUE..Int.MAX_VALUE) longVal.toInt() else null
    }

    fun requireStrictInt(element: JsonElement?, fieldName: String): Int =
        parseStrictInt(element) ?: throw AapException(
            errorType = AapErrorType.INVALID_ARGUMENTS,
            message = "Field '$fieldName' must be a strict 32-bit integer"
        )

    fun parseStrictFiniteNumber(element: JsonElement?): BigDecimal? {
        if (element !is JsonPrimitive || element.isString || element is JsonNull) return null
        if (element.booleanOrNull != null) return null
        val raw = element.content
        if (!JSON_NUMBER_REGEX.matches(raw)) return null
        return try {
            val bd = BigDecimal(raw)
            val d = bd.toDouble()
            if (d.isFinite()) bd else null
        } catch (_: NumberFormatException) {
            null
        }
    }
}
