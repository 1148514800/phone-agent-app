package com.paos.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.math.BigDecimal

data class SchemaViolation(
    val path: String,
    val message: String
)

/**
 * Enforces the AAP v0.1 JSON Schema subset:
 * type, properties, required, additionalProperties, minLength, maxLength, pattern,
 * minimum, maximum, enum, items, minItems, maxItems.
 */
object JsonSchemaValidator {
    fun validate(schema: JsonObject, instance: JsonElement, path: String = "$"): List<SchemaViolation> {
        val violations = mutableListOf<SchemaViolation>()
        validateInto(schema, instance, path, violations)
        return violations
    }

    private fun validateInto(
        schema: JsonObject,
        instance: JsonElement,
        path: String,
        out: MutableList<SchemaViolation>
    ) {
        // 1. type check (string or array of allowed types, e.g. ["integer", "null"])
        val typeElem = schema["type"]
        if (typeElem != null) {
            val allowedTypes = when (typeElem) {
                is JsonPrimitive -> if (typeElem.isString) listOf(typeElem.content) else emptyList()
                is JsonArray -> typeElem.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                else -> emptyList()
            }
            if (allowedTypes.isNotEmpty() && allowedTypes.none { matchesType(it, instance) }) {
                out.add(SchemaViolation(path, "expected type ${allowedTypes.joinToString("|")}"))
                return
            }
        }

        // 2. enum check
        val enumElem = schema["enum"] as? JsonArray
        if (enumElem != null && enumElem.none { it == instance }) {
            out.add(SchemaViolation(path, "value is not in allowed enum"))
            return
        }

        // 3. String constraints
        if (instance is JsonPrimitive && instance.isString) {
            val value = instance.content
            (schema["minLength"] as? JsonPrimitive)?.intOrNull?.let { minLen ->
                if (value.length < minLen) {
                    out.add(SchemaViolation(path, "string length ${value.length} < minLength $minLen"))
                }
            }
            (schema["maxLength"] as? JsonPrimitive)?.intOrNull?.let { maxLen ->
                if (value.length > maxLen) {
                    out.add(SchemaViolation(path, "string length ${value.length} > maxLength $maxLen"))
                }
            }
            (schema["pattern"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { pattern ->
                val regex = Regex(pattern)
                if (!regex.containsMatchIn(value)) {
                    out.add(SchemaViolation(path, "string does not match pattern $pattern"))
                }
            }
        }

        // 4. Number / integer constraints
        if (instance is JsonPrimitive && !instance.isString && instance.booleanOrNull == null && instance !is JsonNull) {
            val numValue = instance.doubleOrNull
            if (numValue != null) {
                (schema["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { min ->
                    if (numValue < min) {
                        out.add(SchemaViolation(path, "value $numValue < minimum $min"))
                    }
                }
                (schema["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { max ->
                    if (numValue > max) {
                        out.add(SchemaViolation(path, "value $numValue > maximum $max"))
                    }
                }
            }
        }

        // 5. Object constraints
        if (instance is JsonObject) {
            val props = schema["properties"] as? JsonObject
            val required = schema["required"] as? JsonArray
            required?.forEach { reqItem ->
                val key = (reqItem as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@forEach
                if (!instance.containsKey(key)) {
                    out.add(SchemaViolation("$path.$key", "required property missing"))
                }
            }

            val allowAdditional = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull ?: true
            for ((key, value) in instance) {
                val propSchema = props?.get(key) as? JsonObject
                if (propSchema != null) {
                    validateInto(propSchema, value, "$path.$key", out)
                } else if (!allowAdditional) {
                    out.add(SchemaViolation("$path.$key", "additional property not allowed"))
                }
            }
        }

        // 6. Array constraints
        if (instance is JsonArray) {
            (schema["minItems"] as? JsonPrimitive)?.intOrNull?.let { minItems ->
                if (instance.size < minItems) {
                    out.add(SchemaViolation(path, "array size ${instance.size} < minItems $minItems"))
                }
            }
            (schema["maxItems"] as? JsonPrimitive)?.intOrNull?.let { maxItems ->
                if (instance.size > maxItems) {
                    out.add(SchemaViolation(path, "array size ${instance.size} > maxItems $maxItems"))
                }
            }
            val itemSchema = schema["items"] as? JsonObject
            if (itemSchema != null) {
                instance.forEachIndexed { index, elem ->
                    validateInto(itemSchema, elem, "$path[$index]", out)
                }
            }
        }
    }

    private fun matchesType(expectedType: String, instance: JsonElement): Boolean = when (expectedType) {
        "object" -> instance is JsonObject
        "array" -> instance is JsonArray
        "null" -> instance is JsonNull
        "string" -> instance is JsonPrimitive && instance.isString
        "boolean" -> instance is JsonPrimitive && !instance.isString && instance.booleanOrNull != null
        "integer" -> isStrictJsonInteger(instance)
        "number" -> instance is JsonPrimitive && !instance.isString && instance.booleanOrNull == null &&
            instance !is JsonNull && instance.doubleOrNull != null
        else -> false
    }

    internal fun isStrictJsonInteger(element: JsonElement): Boolean {
        if (element !is JsonPrimitive || element.isString || element is JsonNull) return false
        if (element.booleanOrNull != null) return false
        if (element.longOrNull != null) return true
        return try {
            val bd = BigDecimal(element.content)
            bd.stripTrailingZeros().scale() <= 0 &&
                bd >= BigDecimal.valueOf(Long.MIN_VALUE) &&
                bd <= BigDecimal.valueOf(Long.MAX_VALUE)
        } catch (_: NumberFormatException) {
            false
        }
    }
}
