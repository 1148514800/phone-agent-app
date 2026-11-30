package com.paos.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

object AapCodec {
    val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = false
        prettyPrint = false
    }

    fun parseRequest(rawJson: String): Result<ParsedAapRequest> {
        val byteLen = rawJson.toByteArray(Charsets.UTF_8).size
        if (byteLen > AapConstants.MAX_PAYLOAD_BYTES) {
            return Result.failure(
                AapException(
                    errorType = AapErrorType.PAYLOAD_TOO_LARGE,
                    message = "Request size $byteLen bytes exceeds limit ${AapConstants.MAX_PAYLOAD_BYTES} bytes",
                    details = buildJsonObject {
                        put("sizeBytes", byteLen)
                        put("maxBytes", AapConstants.MAX_PAYLOAD_BYTES)
                    }
                )
            )
        }

        val parsed: JsonElement = try {
            json.parseToJsonElement(rawJson)
        } catch (e: Exception) {
            return Result.failure(
                AapException(
                    errorType = AapErrorType.PARSE_ERROR,
                    message = "Malformed JSON request",
                    cause = e
                )
            )
        }

        if (parsed !is JsonObject) {
            return Result.failure(
                AapException(
                    errorType = AapErrorType.INVALID_REQUEST,
                    message = "AAP v0.1 requires a single JSON-RPC 2.0 request object (batch arrays are not supported)"
                )
            )
        }

        val jsonrpc = (parsed["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (jsonrpc != AapConstants.JSON_RPC_VERSION) {
            return Result.failure(
                AapException(
                    errorType = AapErrorType.INVALID_REQUEST,
                    message = "Field 'jsonrpc' must be exact string '2.0'"
                )
            )
        }

        val idElem = parsed["id"]
        val validId = validateRequestId(idElem)
            ?: return Result.failure(
                AapException(
                    errorType = AapErrorType.INVALID_REQUEST,
                    message = "Field 'id' is required and must be a non-empty string or integer (notifications are not supported)"
                )
            )

        val method = (parsed["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (method.isNullOrBlank()) {
            return Result.failure(
                AapException(
                    errorType = AapErrorType.INVALID_REQUEST,
                    message = "Field 'method' must be a non-empty string"
                )
            )
        }

        val paramsElem = parsed["params"]
        val paramsObj: JsonObject = when (paramsElem) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> paramsElem
            else -> return Result.failure(
                AapException(
                    errorType = AapErrorType.INVALID_REQUEST,
                    message = "Field 'params' must be a JSON object when present"
                )
            )
        }

        return Result.success(ParsedAapRequest(id = validId, method = method, params = paramsObj))
    }

    fun encodeResponse(response: AapResponseEnvelope): String {
        val encoded = json.encodeToString(JsonObject.serializer(), response.toJsonObject())
        val byteLen = encoded.toByteArray(Charsets.UTF_8).size
        if (byteLen > AapConstants.MAX_PAYLOAD_BYTES) {
            val fallback = AapResponseEnvelope.error(
                id = response.id,
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Serialized response exceeded maximum size of ${AapConstants.MAX_PAYLOAD_BYTES} bytes",
                details = buildJsonObject {
                    put("reason", "responseSizeLimitExceeded")
                    put("sizeBytes", byteLen)
                    put("maxBytes", AapConstants.MAX_PAYLOAD_BYTES)
                }
            )
            return json.encodeToString(JsonObject.serializer(), fallback.toJsonObject())
        }
        return encoded
    }

    fun parseResponse(rawJson: String): AapResponseEnvelope {
        val byteLen = rawJson.toByteArray(Charsets.UTF_8).size
        if (byteLen > AapConstants.MAX_PAYLOAD_BYTES) {
            throw AapException(
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Response payload size $byteLen exceeds ${AapConstants.MAX_PAYLOAD_BYTES} bytes"
            )
        }
        val obj = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (e: Exception) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Invalid JSON in AAP response", cause = e)
        }

        val rpc = (obj["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (rpc != AapConstants.JSON_RPC_VERSION) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Response missing jsonrpc=2.0")
        }

        val id = obj["id"] ?: JsonNull
        val resultObj = obj["result"] as? JsonObject
        val errorObj = obj["error"] as? JsonObject

        if ((resultObj == null) == (errorObj == null)) {
            throw AapException(
                AapErrorType.EXECUTION_FAILED,
                "Response must contain strictly one of 'result' or 'error'"
            )
        }

        return if (resultObj != null) {
            AapResponseEnvelope(id = id, result = resultObj, error = null)
        } else {
            val code = (errorObj!!["code"] as? JsonPrimitive)?.intOrNull
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error object missing integer 'code'")
            val message = (errorObj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error object missing string 'message'")
            val dataObj = errorObj["data"] as? JsonObject
            val errorType = (dataObj?.get("errorType") as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: AapErrorType.EXECUTION_FAILED.name
            val retryable = (dataObj?.get("retryable") as? JsonPrimitive)?.booleanOrNull ?: false
            val details = dataObj?.get("details") as? JsonObject
            AapResponseEnvelope(
                id = id,
                result = null,
                error = AapErrorObject(
                    code = code,
                    message = message,
                    data = AapErrorData(errorType = errorType, retryable = retryable, details = details)
                )
            )
        }
    }

    fun buildRequestJson(id: String, method: String, params: JsonObject = JsonObject(emptyMap())): String {
        val obj = buildJsonObject {
            put("jsonrpc", AapConstants.JSON_RPC_VERSION)
            put("id", id)
            put("method", method)
            put("params", params)
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun validateRequestId(elem: JsonElement?): JsonPrimitive? {
        if (elem !is JsonPrimitive || elem is JsonNull) return null
        if (elem.isString) {
            return if (elem.content.isNotEmpty()) elem else null
        }
        return if (JsonSchemaValidator.isStrictJsonInteger(elem)) elem else null
    }
}
