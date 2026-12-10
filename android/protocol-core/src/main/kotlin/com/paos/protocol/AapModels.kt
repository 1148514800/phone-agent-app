package com.paos.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Verified caller identity and permission grants established by the transport/gateway layer.
 * Never parsed from untrusted request JSON.
 */
data class CallerContext(
    val callerId: String,
    val grantedPermissions: Set<String>
)

@Serializable
data class AppCapabilities(
    val tools: Boolean = true,
    val idempotentWrites: Boolean = true,
    val maxPayloadBytes: Int = AapConstants.MAX_PAYLOAD_BYTES
)

@Serializable
data class AppDescribeResult(
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val appId: String,
    val appName: String,
    val appVersion: String,
    val supportedProtocolVersions: List<String> = listOf(AapConstants.PROTOCOL_VERSION),
    val capabilities: AppCapabilities = AppCapabilities(),
    /** Stable per-data-lifecycle generation UUID reset whenever the app's private data is cleared or reinstalled. */
    val instanceGeneration: String? = null
)

@Serializable
enum class SideEffect {
    @SerialName("read_only")
    READ_ONLY,

    @SerialName("write")
    WRITE,

    @SerialName("destructive")
    DESTRUCTIVE
}

@Serializable
enum class DataClassification {
    @SerialName("public")
    PUBLIC,

    @SerialName("metadata")
    METADATA,

    @SerialName("private_content")
    PRIVATE_CONTENT,

    @SerialName("sensitive")
    SENSITIVE
}

@Serializable
data class IdempotencySpec(
    val required: Boolean,
    val scope: String = if (required) "caller_and_tool" else "none"
)

@Serializable
data class ToolDescriptor(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject,
    val requiredPermissions: List<String>,
    val sideEffect: SideEffect,
    val idempotency: IdempotencySpec,
    val outputDataClassification: DataClassification? = null
)

@Serializable
data class ToolsListResult(
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val appId: String,
    val tools: List<ToolDescriptor>
)

@Serializable
data class ToolsCallResult(
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val toolName: String,
    val output: JsonObject,
    val replayed: Boolean = false
)

@Serializable
data class AapErrorData(
    val errorType: String,
    val retryable: Boolean,
    val details: JsonObject? = null
)

@Serializable
data class AapErrorObject(
    val code: Int,
    val message: String,
    val data: AapErrorData
)

data class ParsedAapRequest(
    val id: JsonPrimitive,
    val method: String,
    val params: JsonObject
)

data class AapResponseEnvelope(
    val id: JsonElement,
    val result: JsonObject? = null,
    val error: AapErrorObject? = null
) {
    init {
        require((result == null) != (error == null)) {
            "AAP response result and error must be mutually exclusive"
        }
    }

    val isSuccess: Boolean get() = result != null
    val isError: Boolean get() = error != null

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("jsonrpc", AapConstants.JSON_RPC_VERSION)
        put("id", id)
        if (result != null) {
            put("result", result)
        } else if (error != null) {
            put("error", buildJsonObject {
                put("code", error.code)
                put("message", error.message)
                put("data", buildJsonObject {
                    put("errorType", error.data.errorType)
                    put("retryable", error.data.retryable)
                    if (error.data.details != null) {
                        put("details", error.data.details)
                    }
                })
            })
        }
    }

    companion object {
        fun success(id: JsonPrimitive, result: JsonObject): AapResponseEnvelope =
            AapResponseEnvelope(id = id, result = result, error = null)

        fun error(
            id: JsonElement = JsonNull,
            errorType: AapErrorType,
            message: String,
            details: JsonObject? = null,
            retryable: Boolean = errorType.defaultRetryable
        ): AapResponseEnvelope = AapResponseEnvelope(
            id = id,
            result = null,
            error = AapErrorObject(
                code = errorType.code,
                message = message,
                data = AapErrorData(
                    errorType = errorType.name,
                    retryable = retryable,
                    details = details
                )
            )
        )
    }
}
