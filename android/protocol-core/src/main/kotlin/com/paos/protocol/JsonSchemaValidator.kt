package com.paos.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

data class SchemaViolation(
    val path: String,
    val message: String
)

/**
 * Enforces the AAP v0.1.1 JSON Schema subset and rejects unsupported constraint keywords.
 *
 * Supported constraint keywords:
 * type, properties, required, additionalProperties (boolean), minLength, maxLength,
 * pattern, minimum, maximum, enum, items, minItems, maxItems.
 * Supported informational annotations: title, description.
 */
object JsonSchemaValidator {

    private val SUPPORTED_KEYWORDS = setOf(
        "type",
        "properties",
        "required",
        "additionalProperties",
        "minLength",
        "maxLength",
        "pattern",
        "minimum",
        "maximum",
        "enum",
        "items",
        "minItems",
        "maxItems",
        "title",
        "description"
    )

    private val VALID_TYPES = setOf(
        "object",
        "string",
        "integer",
        "number",
        "boolean",
        "array",
        "null"
    )

    /**
     * Validates that a schema object uses ONLY supported AAP v0.1.1 keywords and valid shapes.
     */
    fun validateSchemaDefinition(schema: JsonObject, path: String = "$"): List<SchemaViolation> {
        val violations = mutableListOf<SchemaViolation>()
        validateSchemaDefInto(schema, path, violations)
        return violations
    }

    fun requireSupportedSchema(schema: JsonObject, label: String = "schema") {
        val violations = validateSchemaDefinition(schema)
        if (violations.isNotEmpty()) {
            val first = violations.first()
            throw IllegalArgumentException("Unsupported or invalid $label at ${first.path}: ${first.message}")
        }
    }

    fun validate(schema: JsonObject, instance: JsonElement, path: String = "$"): List<SchemaViolation> {
        val schemaErrors = validateSchemaDefinition(schema)
        if (schemaErrors.isNotEmpty()) {
            return schemaErrors.map { SchemaViolation(it.path, "invalid schema: ${it.message}") }
        }
        val violations = mutableListOf<SchemaViolation>()
        validateInto(schema, instance, path, violations)
        return violations
    }

    private fun validateSchemaDefInto(
        schema: JsonObject,
        path: String,
        out: MutableList<SchemaViolation>
    ) {
        for (key in schema.keys) {
            if (key !in SUPPORTED_KEYWORDS) {
                out.add(SchemaViolation("$path.$key", "unsupported JSON Schema keyword '$key' in AAP v0.1.1"))
            }
        }

        schema["type"]?.let { typeElem ->
            when (typeElem) {
                is JsonPrimitive -> {
                    if (!typeElem.isString || typeElem.content !in VALID_TYPES) {
                        out.add(SchemaViolation("$path.type", "invalid schema type '${typeElem.content}'"))
                    }
                }
                is JsonArray -> {
                    if (typeElem.isEmpty()) {
                        out.add(SchemaViolation("$path.type", "type array must not be empty"))
                    }
                    typeElem.forEachIndexed { idx, item ->
                        val str = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (str == null || str !in VALID_TYPES) {
                            out.add(SchemaViolation("$path.type[$idx]", "invalid schema type"))
                        }
                    }
                }
                else -> out.add(SchemaViolation("$path.type", "type must be string or array of strings"))
            }
        }

        schema["additionalProperties"]?.let { ap ->
            if (ap !is JsonPrimitive || ap.isString || ap.booleanOrNull == null) {
                out.add(SchemaViolation("$path.additionalProperties", "additionalProperties must be a boolean in AAP v0.1.1"))
            }
        }

        schema["required"]?.let { req ->
            if (req !is JsonArray || req.any { it !is JsonPrimitive || !it.isString || it.content.isEmpty() }) {
                out.add(SchemaViolation("$path.required", "required must be an array of non-empty strings"))
            }
        }

        schema["properties"]?.let { props ->
            if (props !is JsonObject) {
                out.add(SchemaViolation("$path.properties", "properties must be an object"))
            } else {
                props.forEach { (propKey, propVal) ->
                    if (propVal !is JsonObject) {
                        out.add(SchemaViolation("$path.properties.$propKey", "property schema must be an object"))
                    } else {
                        validateSchemaDefInto(propVal, "$path.properties.$propKey", out)
                    }
                }
            }
        }

        schema["items"]?.let { items ->
            if (items !is JsonObject) {
                out.add(SchemaViolation("$path.items", "items must be a schema object"))
            } else {
                validateSchemaDefInto(items, "$path.items", out)
            }
        }

        val minLength = validateNonNegativeIntKeyword(schema, "minLength", path, out)
        val maxLength = validateNonNegativeIntKeyword(schema, "maxLength", path, out)
        if (minLength != null && maxLength != null && minLength > maxLength) {
            out.add(SchemaViolation(path, "minLength ($minLength) > maxLength ($maxLength)"))
        }

        val minItems = validateNonNegativeIntKeyword(schema, "minItems", path, out)
        val maxItems = validateNonNegativeIntKeyword(schema, "maxItems", path, out)
        if (minItems != null && maxItems != null && minItems > maxItems) {
            out.add(SchemaViolation(path, "minItems ($minItems) > maxItems ($maxItems)"))
        }

        val minNum = schema["minimum"]?.let { elem ->
            AapJsonNumbers.parseStrictFiniteNumber(elem) ?: run {
                out.add(SchemaViolation("$path.minimum", "minimum must be a finite JSON number"))
                null
            }
        }
        val maxNum = schema["maximum"]?.let { elem ->
            AapJsonNumbers.parseStrictFiniteNumber(elem) ?: run {
                out.add(SchemaViolation("$path.maximum", "maximum must be a finite JSON number"))
                null
            }
        }
        if (minNum != null && maxNum != null && minNum > maxNum) {
            out.add(SchemaViolation(path, "minimum ($minNum) > maximum ($maxNum)"))
        }

        schema["pattern"]?.let { pat ->
            val str = (pat as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (str == null) {
                out.add(SchemaViolation("$path.pattern", "pattern must be a string"))
            } else {
                runCatching { Regex(str) }.onFailure {
                    out.add(SchemaViolation("$path.pattern", "invalid regular expression: ${it.message}"))
                }
            }
        }

        schema["enum"]?.let { enumElem ->
            if (enumElem !is JsonArray || enumElem.isEmpty()) {
                out.add(SchemaViolation("$path.enum", "enum must be a non-empty array"))
            }
        }
    }

    private fun validateNonNegativeIntKeyword(
        schema: JsonObject,
        keyword: String,
        path: String,
        out: MutableList<SchemaViolation>
    ): Int? {
        val elem = schema[keyword] ?: return null
        val parsed = AapJsonNumbers.parseStrictInt(elem)
        if (parsed == null || parsed < 0) {
            out.add(SchemaViolation("$path.$keyword", "$keyword must be a non-negative integer"))
            return null
        }
        return parsed
    }

    private fun validateInto(
        schema: JsonObject,
        instance: JsonElement,
        path: String,
        out: MutableList<SchemaViolation>
    ) {
        // 1. type check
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
            AapJsonNumbers.parseStrictInt(schema["minLength"])?.let { minLen ->
                if (value.length < minLen) {
                    out.add(SchemaViolation(path, "string length ${value.length} < minLength $minLen"))
                }
            }
            AapJsonNumbers.parseStrictInt(schema["maxLength"])?.let { maxLen ->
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

        // 4. Number / integer constraints (exact BigDecimal comparison)
        val numValue = AapJsonNumbers.parseStrictFiniteNumber(instance)
        if (numValue != null) {
            AapJsonNumbers.parseStrictFiniteNumber(schema["minimum"])?.let { min ->
                if (numValue < min) {
                    out.add(SchemaViolation(path, "value $numValue < minimum $min"))
                }
            }
            AapJsonNumbers.parseStrictFiniteNumber(schema["maximum"])?.let { max ->
                if (numValue > max) {
                    out.add(SchemaViolation(path, "value $numValue > maximum $max"))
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
            AapJsonNumbers.parseStrictInt(schema["minItems"])?.let { minItems ->
                if (instance.size < minItems) {
                    out.add(SchemaViolation(path, "array size ${instance.size} < minItems $minItems"))
                }
            }
            AapJsonNumbers.parseStrictInt(schema["maxItems"])?.let { maxItems ->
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
        "integer" -> AapJsonNumbers.parseStrictLong(instance) != null
        "number" -> AapJsonNumbers.parseStrictFiniteNumber(instance) != null
        else -> false
    }

    internal fun isStrictJsonInteger(element: JsonElement): Boolean =
        AapJsonNumbers.parseStrictLong(element) != null
}
