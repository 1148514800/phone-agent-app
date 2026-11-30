package com.paos.protocol

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Transport-agnostic abstraction for exchanging AAP v0.1 UTF-8 JSON messages.
 * Implementations: InMemoryAapTransport (JVM/testing), BinderAapTransport (Android IPC),
 * and future HTTPS / Relay transports in later phases.
 */
interface AapTransport {
    suspend fun sendRaw(
        requestJson: String,
        caller: CallerContext,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): String
}

class InMemoryAapTransport(
    private val dispatcher: AapDispatcher,
    private val simulatedDelayMs: Long = 0L,
    @Volatile var available: Boolean = true
) : AapTransport {

    override suspend fun sendRaw(
        requestJson: String,
        caller: CallerContext,
        timeoutMs: Long
    ): String {
        if (!available) {
            val id = AapCodec.parseRequest(requestJson).getOrNull()?.id ?: JsonNull
            return AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    id = id,
                    errorType = AapErrorType.APP_UNAVAILABLE,
                    message = "Target app is unavailable"
                )
            )
        }

        return try {
            withTimeout(timeoutMs) {
                if (simulatedDelayMs > 0L) {
                    delay(simulatedDelayMs)
                }
                dispatcher.handleRaw(requestJson, caller)
            }
        } catch (_: TimeoutCancellationException) {
            val id = AapCodec.parseRequest(requestJson).getOrNull()?.id ?: JsonNull
            AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    id = id,
                    errorType = AapErrorType.EXECUTION_TIMEOUT,
                    message = "In-memory transport timed out after ${timeoutMs}ms (remote work may still complete; retry writes with same idempotencyKey)"
                )
            )
        }
    }
}

/**
 * High-level typed AAP v0.1 client over any [AapTransport].
 */
class AapClient(private val transport: AapTransport) {

    suspend fun describe(
        caller: CallerContext,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): AapResponseEnvelope {
        val req = AapCodec.buildRequestJson(
            id = "desc-${UUID.randomUUID()}",
            method = AapConstants.METHOD_APP_DESCRIBE,
            params = buildJsonObject { put("protocolVersion", protocolVersion) }
        )
        return AapCodec.parseResponse(transport.sendRaw(req, caller, timeoutMs))
    }

    suspend fun listTools(
        caller: CallerContext,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): AapResponseEnvelope {
        val req = AapCodec.buildRequestJson(
            id = "list-${UUID.randomUUID()}",
            method = AapConstants.METHOD_TOOLS_LIST,
            params = buildJsonObject { put("protocolVersion", protocolVersion) }
        )
        return AapCodec.parseResponse(transport.sendRaw(req, caller, timeoutMs))
    }

    suspend fun callTool(
        caller: CallerContext,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
    ): AapResponseEnvelope {
        val params = buildJsonObject {
            put("protocolVersion", protocolVersion)
            put("name", toolName)
            put("arguments", arguments)
            if (idempotencyKey != null) {
                put("idempotencyKey", idempotencyKey)
            }
        }
        val req = AapCodec.buildRequestJson(
            id = "call-${UUID.randomUUID()}",
            method = AapConstants.METHOD_TOOLS_CALL,
            params = params
        )
        return AapCodec.parseResponse(transport.sendRaw(req, caller, timeoutMs))
    }

    fun decodeDescribe(envelope: AapResponseEnvelope): AppDescribeResult {
        val result = envelope.result ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Expected success result")
        return AapCodec.json.decodeFromJsonElement(result)
    }

    fun decodeToolsList(envelope: AapResponseEnvelope): ToolsListResult {
        val result = envelope.result ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Expected success result")
        return AapCodec.json.decodeFromJsonElement(result)
    }

    fun decodeToolsCall(envelope: AapResponseEnvelope): ToolsCallResult {
        val result = envelope.result ?: throw AapException(AapErrorType.EXECUTION_FAILED, "Expected success result")
        return AapCodec.json.decodeFromJsonElement(result)
    }
}
