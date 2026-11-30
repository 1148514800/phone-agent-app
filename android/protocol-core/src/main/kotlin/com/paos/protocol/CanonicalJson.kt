package com.paos.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

object CanonicalJson {
    private val compactJson = Json {
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = false
    }

    fun canonicalize(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> {
            val sorted = LinkedHashMap<String, JsonElement>(element.size)
            element.keys.sorted().forEach { key ->
                sorted[key] = canonicalize(element.getValue(key))
            }
            JsonObject(sorted)
        }
        is JsonArray -> JsonArray(element.map { canonicalize(it) })
        is JsonPrimitive, JsonNull -> element
    }

    fun canonicalString(element: JsonElement): String =
        compactJson.encodeToString(JsonElement.serializer(), canonicalize(element))

    fun sha256Hex(element: JsonElement): String {
        val bytes = canonicalString(element).toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
