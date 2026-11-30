package com.paos.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object AapCodec {
    private val ALLOWED_RESPONSE_KEYS = setOf("jsonrpc", "id", "result", "error")
    private val ALLOWED_ERROR_KEYS = setOf("code", "message", "data")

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

    /**
     * Strictly parses and validates an AAP v0.1 JSON-RPC 2.0 response envelope.
     * Verifies payload size, key whitelist, strict result/error mutual exclusion,
     * strict field types, and (when provided) exact request/response ID matching.
     */
    fun parseResponse(rawJson: String, expectedId: JsonElement? = null): AapResponseEnvelope {
        val byteLen = rawJson.toByteArray(Charsets.UTF_8).size
        if (byteLen > AapConstants.MAX_PAYLOAD_BYTES) {
            throw AapException(
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Response payload size $byteLen exceeds ${AapConstants.MAX_PAYLOAD_BYTES} bytes",
                details = buildJsonObject {
                    put("reason", "responseSizeLimitExceeded")
                    put("sizeBytes", byteLen)
                }
            )
        }

        val parsedElem = try {
            json.parseToJsonElement(rawJson)
        } catch (e: Exception) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Invalid JSON in AAP response", cause = e)
        }
        val obj = parsedElem as? JsonObject
            ?: throw AapException(AapErrorType.EXECUTION_FAILED, "AAP response must be a JSON object")

        val unexpectedKeys = obj.keys - ALLOWED_RESPONSE_KEYS
        if (unexpectedKeys.isNotEmpty()) {
            throw AapException(
                AapErrorType.EXECUTION_FAILED,
                "AAP response contains unexpected envelope field(s): ${unexpectedKeys.joinToString()}"
            )
        }

        val rpc = (obj["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (rpc != AapConstants.JSON_RPC_VERSION) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Response missing exact jsonrpc='2.0'")
        }

        if (!obj.containsKey("id")) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Response missing required 'id' field")
        }
        val id = obj.getValue("id")
        val idIsNull = id is JsonNull
        if (!idIsNull && validateRequestId(id) == null) {
            throw AapException(AapErrorType.EXECUTION_FAILED, "Response 'id' must be non-empty string, integer, or null")
        }

        val hasResultKey = obj.containsKey("result")
        val hasErrorKey = obj.containsKey("error")
        if (hasResultKey == hasErrorKey) {
            throw AapException(
                AapErrorType.EXECUTION_FAILED,
                "Response must contain strictly one of 'result' or 'error'"
            )
        }

        return if (hasResultKey) {
            if (idIsNull) {
                throw AapException(AapErrorType.EXECUTION_FAILED, "Success response cannot have null 'id'")
            }
            if (expectedId != null && id != expectedId) {
                throw AapException(
                    AapErrorType.EXECUTION_FAILED,
                    "Response ID mismatch: expected $expectedId, got $id",
                    details = buildJsonObject { put("reason", "responseIdMismatch") }
                )
            }
            val resultObj = obj["result"] as? JsonObject
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Response 'result' must be a JSON object")
            AapResponseEnvelope(id = id, result = resultObj, error = null)
        } else {
            val errorObj = obj["error"] as? JsonObject
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Response 'error' must be a JSON object")
            val unexpectedErrKeys = errorObj.keys - ALLOWED_ERROR_KEYS
            if (unexpectedErrKeys.isNotEmpty()) {
                throw AapException(
                    AapErrorType.EXECUTION_FAILED,
                    "Error object contains unexpected field(s): ${unexpectedErrKeys.joinToString()}"
                )
            }
            val code = AapJsonNumbers.parseStrictInt(errorObj["code"])
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error object missing strict integer 'code'")
            val message = (errorObj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error object missing string 'message'")
            val dataObj = errorObj["data"] as? JsonObject
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error object missing object 'data'")
            val errorTypeStr = (dataObj["errorType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error data missing string 'errorType'")
            val parsedErrorType = AapErrorType.fromNameOrNull(errorTypeStr)
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Unknown AAP errorType '$errorTypeStr'")
            val codeMatches = (code == parsedErrorType.code) ||
                (parsedErrorType == AapErrorType.EXECUTION_FAILED && code == -32603)
            if (!codeMatches) {
                throw AapException(
                    AapErrorType.EXECUTION_FAILED,
                    "Error code $code does not match errorType '${parsedErrorType.name}' (expected ${parsedErrorType.code})"
                )
            }
            val retryableElem = dataObj["retryable"] as? JsonPrimitive
            val retryable = retryableElem?.takeIf { !it.isString }?.booleanOrNull
                ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Error data missing boolean 'retryable'")
            val detailsElem = dataObj["details"]
            val details = when (detailsElem) {
                null, is JsonNull -> null
                is JsonObject -> detailsElem
                else -> throw AapException(AapErrorType.EXECUTION_FAILED, "Error data 'details' must be a JSON object")
            }

            if (expectedId != null && id != expectedId) {
                val allowNullId = idIsNull && (errorTypeStr == AapErrorType.PARSE_ERROR.name ||
                    errorTypeStr == AapErrorType.INVALID_REQUEST.name ||
                    errorTypeStr == AapErrorType.PAYLOAD_TOO_LARGE.name)
                if (!allowNullId) {
                    throw AapException(
                        AapErrorType.EXECUTION_FAILED,
                        "Error response ID mismatch: expected $expectedId, got $id",
                        details = buildJsonObject { put("reason", "responseIdMismatch") }
                    )
                }
            }

            AapResponseEnvelope(
                id = id,
                result = null,
                error = AapErrorObject(
                    code = code,
                    message = message,
                    data = AapErrorData(errorType = errorTypeStr, retryable = retryable, details = details)
                )
            )
        }
    }

    /**
     * Never throws on malformed/oversized/mismatched responses; returns structured EXECUTION_FAILED.
     */
    fun parseResponseSafe(rawJson: String, expectedId: JsonElement? = null): AapResponseEnvelope {
        return try {
            parseResponse(rawJson, expectedId)
        } catch (e: AapException) {
            val mergedDetails = buildJsonObject {
                e.details?.forEach { (k, v) -> put(k, v) }
                put("outcomeUnknown", true)
                if (e.details?.containsKey("reason") != true) {
                    put("reason", "malformedProtocolResponse")
                }
            }
            AapResponseEnvelope.error(
                id = expectedId ?: JsonNull,
                errorType = e.errorType,
                message = e.message,
                details = mergedDetails,
                retryable = false
            )
        } catch (_: Exception) {
            AapResponseEnvelope.error(
                id = expectedId ?: JsonNull,
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Malformed AAP protocol response",
                details = buildJsonObject {
                    put("reason", "malformedProtocolResponse")
                    put("outcomeUnknown", true)
                },
                retryable = false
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
        return if (AapJsonNumbers.parseStrictLong(elem) != null) elem else null
    }
}
