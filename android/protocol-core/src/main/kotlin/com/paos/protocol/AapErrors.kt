package com.paos.protocol

import kotlinx.serialization.json.JsonObject

object AapConstants {
    const val PROTOCOL_VERSION = "0.1"
    const val JSON_RPC_VERSION = "2.0"
    const val MAX_PAYLOAD_BYTES = 65_536 // 64 KiB UTF-8
    const val DEFAULT_TIMEOUT_MS = 5_000L

    const val METHOD_APP_DESCRIBE = "app/describe"
    const val METHOD_TOOLS_LIST = "tools/list"
    const val METHOD_TOOLS_CALL = "tools/call"

    val IDEMPOTENCY_KEY_REGEX = Regex("^[A-Za-z0-9._:-]{8,128}$")
}

enum class AapErrorType(val code: Int, val defaultRetryable: Boolean) {
    PARSE_ERROR(-32700, false),
    INVALID_REQUEST(-32600, false),
    METHOD_NOT_FOUND(-32601, false),
    INVALID_ARGUMENTS(-32602, false),
    TOOL_NOT_FOUND(-32001, false),
    APP_UNAVAILABLE(-32002, true),
    PERMISSION_DENIED(-32003, false),
    UNSUPPORTED_PROTOCOL_VERSION(-32004, false),
    IDEMPOTENCY_CONFLICT(-32005, false),
    EXECUTION_TIMEOUT(-32006, true),
    EXECUTION_FAILED(-32007, false),
    PAYLOAD_TOO_LARGE(-32008, false),
    BUSINESS_REJECTED(-32009, false),
    APP_INSTANCE_CHANGED(-32010, false);

    companion object {
        fun fromNameOrNull(name: String): AapErrorType? = entries.firstOrNull { it.name == name }
    }
}

class AapException(
    val errorType: AapErrorType,
    override val message: String,
    val details: JsonObject? = null,
    val retryable: Boolean = errorType.defaultRetryable,
    cause: Throwable? = null
) : Exception(message, cause)
