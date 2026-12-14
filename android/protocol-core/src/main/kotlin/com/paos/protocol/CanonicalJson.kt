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

    fun sha256Hex(element: JsonElement): String = sha256Utf8(canonicalString(element))
}

/** Hash the exact UTF-8 bytes, without JSON quoting or locale-dependent formatting. */
fun sha256Utf8(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).lowerHex()

@OptIn(ExperimentalStdlibApi::class)
fun ByteArray.lowerHex(): String = toHexString()
