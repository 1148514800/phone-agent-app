package com.paos.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Transport-agnostic abstraction for exchanging AAP v0.1 UTF-8 JSON messages.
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

data class VerifiedClientResponse(
    val envelope: AapResponseEnvelope,
    val rawResponseJson: String,
    internal val matchedTemplate: Boolean = false
)

/**
 * High-level typed AAP v0.1 client over any [AapTransport].
 * Strictly validates response ID, result/error mutual exclusion, field types,
 * protocolVersion, toolName consistency, and schema support.
 * Never crashes callers with uncaught parsing exceptions.
 */
class AapClient(private val transport: AapTransport) {
    /**
     * A comparison template, never a cached answer. Built only after full list validation.
     * Compare all characters, including a fresh UUID in the one known top-level id slot.
     * Any different encoding, fields, error or size fallback takes the strict decoder.
     */
    class ListTemplate internal constructor(
        private val accepted: ToolsListResult,
        private val envelope: AapResponseEnvelope
    ) {
        private val canonical by lazy { AapCodec.encodeResponse(envelope) }

        internal fun match(raw: String, id: JsonPrimitive): AapResponseEnvelope? {
            val prefix = """{"jsonrpc":"2.0","id":""""
            val tail = prefix.length + id.content.length
            val expected = canonical
            if (raw.length != expected.length || !expected.startsWith(prefix) ||
                !expected.startsWith("""","result":{""", tail) || !raw.startsWith(prefix) ||
                !raw.startsWith(id.content, prefix.length) ||
                !raw.regionMatches(tail, expected, tail, expected.length - tail)) return null
            TaskTrace.current()?.record(TraceStage.MANIFEST_HIT, 0)
            return envelope.copy(id = id)
        }

        internal fun applies(appId: String?, version: String, tools: List<ToolDescriptor>?) =
            accepted.appId == appId && accepted.protocolVersion == version && accepted.tools == tools
    }


    suspend fun describe(
        caller: CallerContext,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
        onVerified: ((AppDescribeResult) -> Unit)? = null
    ): AapResponseEnvelope {
        val reqId = "desc-${UUID.randomUUID()}"
        val req = AapCodec.buildRequestJson(
            id = reqId,
            method = AapConstants.METHOD_APP_DESCRIBE,
            params = buildJsonObject { put("protocolVersion", protocolVersion) }
        )
        val env = sendAndValidateEnvelope(req, JsonPrimitive(reqId), caller, timeoutMs, TraceStage.RPC_DESCRIBE).envelope
        if (env.isError) return env

        val decoded = runCatching { decodeDescribe(env) }.getOrElse {
            return protocolViolation(JsonPrimitive(reqId), "Malformed app/describe result: ${it.message}")
        }
        if (decoded.protocolVersion != protocolVersion) {
            return protocolViolation(
                JsonPrimitive(reqId),
                "app/describe protocolVersion mismatch: expected '$protocolVersion', got '${decoded.protocolVersion}'"
            )
        }
        if (decoded.appId.isBlank() || decoded.appName.isBlank() || decoded.appVersion.isBlank()) {
            return protocolViolation(JsonPrimitive(reqId), "app/describe returned blank identity metadata")
        }
        onVerified?.invoke(decoded)
        return env
    }

    suspend fun listTools(
        caller: CallerContext,
        expectedAppId: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
        onVerified: ((ListTemplate) -> Unit)? = null
    ): AapResponseEnvelope {
        return fetchTools(caller, expectedAppId, protocolVersion, timeoutMs, null, onVerified = onVerified)
    }

    /** Revalidate the entire previously accepted list on the same route. Only return a
     * match or failure. No new definitions can enter the catalog through this check. */
    suspend fun confirmTools(
        caller: CallerContext,
        expectedAppId: String,
        acceptedTools: List<ToolDescriptor>,
        timeoutMs: Long,
        template: ListTemplate? = null
    ): AapResponseEnvelope =
        fetchTools(caller, expectedAppId, AapConstants.PROTOCOL_VERSION, timeoutMs, acceptedTools, template)

    private suspend fun fetchTools(
        caller: CallerContext,
        expectedAppId: String?,
        protocolVersion: String,
        timeoutMs: Long,
        acceptedTools: List<ToolDescriptor>?,
        template: ListTemplate? = null,
        onVerified: ((ListTemplate) -> Unit)? = null
    ): AapResponseEnvelope {
        val reqId = "list-${UUID.randomUUID()}"
        val req = AapCodec.buildRequestJson(
            id = reqId,
            method = AapConstants.METHOD_TOOLS_LIST,
            params = buildJsonObject { put("protocolVersion", protocolVersion) }
        )
        val comparison = template?.takeIf { it.applies(expectedAppId, protocolVersion, acceptedTools) }
        val verified = sendAndValidateEnvelope(req, JsonPrimitive(reqId), caller, timeoutMs, TraceStage.RPC_LIST, comparison)
        val env = verified.envelope
        if (verified.matchedTemplate) return env
        if (env.isError) return env

        val decoded = runCatching { decodeToolsList(env) }.getOrElse {
            return protocolViolation(JsonPrimitive(reqId), "Malformed tools/list result: ${it.message}")
        }
        if (decoded.protocolVersion != protocolVersion) {
            return protocolViolation(
                JsonPrimitive(reqId),
                "tools/list protocolVersion mismatch: expected '$protocolVersion', got '${decoded.protocolVersion}'"
            )
        }
        if (decoded.appId.isBlank()) {
            return protocolViolation(JsonPrimitive(reqId), "tools/list returned blank appId")
        }
        if (expectedAppId != null && decoded.appId != expectedAppId) {
            return protocolViolation(
                JsonPrimitive(reqId),
                "tools/list appId '${decoded.appId}' does not match app/describe appId '$expectedAppId'"
            )
        }
        if (acceptedTools != null) {
            // Equality includes every published tool field and nested input/output schema.
            // A mismatch invalidates this route. New definitions require normal discovery.
            return if (decoded.tools == acceptedTools) env
                else protocolViolation(JsonPrimitive(reqId), "tools/list changed after verification")
        }
        val names = mutableSetOf<String>()
        for (tool in decoded.tools) {
            if (tool.name.isBlank() || !names.add(tool.name)) {
                return protocolViolation(JsonPrimitive(reqId), "Invalid or duplicate tool name '${tool.name}'")
            }
            val inViolations = JsonSchemaValidator.validateSchemaDefinition(tool.inputSchema)
            if (inViolations.isNotEmpty()) {
                return protocolViolation(
                    JsonPrimitive(reqId),
                    "Tool '${tool.name}' declared unsupported inputSchema: ${inViolations.first().message}"
                )
            }
            val outViolations = JsonSchemaValidator.validateSchemaDefinition(tool.outputSchema)
            if (outViolations.isNotEmpty()) {
                return protocolViolation(
                    JsonPrimitive(reqId),
                    "Tool '${tool.name}' declared unsupported outputSchema: ${outViolations.first().message}"
                )
            }
        }
        onVerified?.invoke(ListTemplate(decoded, env))
        return env
    }

    suspend fun callTool(
        caller: CallerContext,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
        expectedAppInstanceGeneration: String? = null
    ): AapResponseEnvelope = callToolDetailed(
        caller = caller,
        toolName = toolName,
        arguments = arguments,
        idempotencyKey = idempotencyKey,
        protocolVersion = protocolVersion,
        timeoutMs = timeoutMs,
        expectedAppInstanceGeneration = expectedAppInstanceGeneration
    ).envelope

    suspend fun callToolDetailed(
        caller: CallerContext,
        toolName: String,
        arguments: JsonObject,
        idempotencyKey: String? = null,
        protocolVersion: String = AapConstants.PROTOCOL_VERSION,
        timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
        expectedAppInstanceGeneration: String? = null
    ): VerifiedClientResponse {
        val reqId = "call-${UUID.randomUUID()}"
        val params = buildJsonObject {
            put("protocolVersion", protocolVersion)
            put("name", toolName)
            put("arguments", arguments)
            if (idempotencyKey != null) {
                put("idempotencyKey", idempotencyKey)
            }
            if (expectedAppInstanceGeneration != null) {
                put("expectedAppInstanceGeneration", expectedAppInstanceGeneration)
            }
        }
        val req = AapCodec.buildRequestJson(
            id = reqId,
            method = AapConstants.METHOD_TOOLS_CALL,
            params = params
        )
        val expectedId = JsonPrimitive(reqId)
        val verified = sendAndValidateEnvelope(req, expectedId, caller, timeoutMs, TraceStage.RPC_CALL)
        val env = verified.envelope
        if (env.isError) return verified

        val resultObj = env.result!!
        val respVersion = (resultObj["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (respVersion != protocolVersion) {
            val err = protocolViolation(
                expectedId,
                "tools/call protocolVersion mismatch: expected '$protocolVersion', got '$respVersion'"
            )
            return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
        }
        val respToolName = (resultObj["toolName"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (respToolName != toolName) {
            val err = protocolViolation(
                expectedId,
                "tools/call toolName mismatch: expected '$toolName', got '$respToolName'"
            )
            return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
        }
        if (resultObj["output"] !is JsonObject) {
            val err = protocolViolation(expectedId, "tools/call response missing JSON object 'output'")
            return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
        }
        val replayedElem = resultObj["replayed"]
        if (replayedElem != null) {
            val isBool = (replayedElem as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != null
            if (!isBool) {
                val err = protocolViolation(expectedId, "tools/call field 'replayed' must be boolean")
                return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
            }
        }

        val decodedCheck = runCatching { decodeToolsCall(env) }
        if (decodedCheck.isFailure) {
            val err = protocolViolation(expectedId, "Malformed tools/call payload: ${decodedCheck.exceptionOrNull()?.message}")
            return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
        }
        return verified
    }

    private suspend fun sendAndValidateEnvelope(
        requestJson: String,
        expectedId: JsonPrimitive,
        caller: CallerContext,
        timeoutMs: Long,
        stage: TraceStage,
        comparison: ListTemplate? = null
    ): VerifiedClientResponse {
        val raw = try {
            val trace = TaskTrace.current()
            if (trace == null) transport.sendRaw(requestJson, caller, timeoutMs)
            else {
                val start = System.nanoTime()
                var response: String? = null
                var result = TraceResult.ERROR
                try {
                    transport.sendRaw(requestJson, caller, timeoutMs).also { response = it; result = TraceResult.OK }
                } catch (e: CancellationException) {
                    result = if (e is TimeoutCancellationException) TraceResult.TIMEOUT else TraceResult.CANCELLED
                    throw e
                } finally {
                    trace.record(stage, System.nanoTime() - start, result,
                        requestJson.toByteArray().size, response?.toByteArray()?.size ?: 0)
                }
            }
        } catch (e: CancellationException) {
            // Never swallow caller coroutine cancellation!
            throw e
        } catch (_: Exception) {
            val err = AapResponseEnvelope.error(
                id = expectedId,
                errorType = AapErrorType.EXECUTION_FAILED,
                message = "Transport error while invoking remote app",
                details = buildJsonObject {
                    put("reason", "transportFailure")
                    put("outcomeUnknown", true)
                }
            )
            return VerifiedClientResponse(err, AapCodec.encodeResponse(err))
        }
        comparison?.match(raw, expectedId)?.let { return VerifiedClientResponse(it, raw, matchedTemplate = true) }
        val env = traceStage(TraceStage.DECODE) { AapCodec.parseResponseSafe(raw, expectedId = expectedId) }
        val effectiveRaw = if (env.isError && raw != AapCodec.encodeResponse(env)) {
            // If parseResponseSafe synthesized an error for a malformed raw response, encode the clean error
            if (runCatching { AapCodec.parseResponse(raw, expectedId) }.isFailure) {
                AapCodec.encodeResponse(env)
            } else {
                raw
            }
        } else {
            raw
        }
        return VerifiedClientResponse(env, effectiveRaw)
    }

    private fun protocolViolation(id: JsonPrimitive, message: String): AapResponseEnvelope =
        AapResponseEnvelope.error(
            id = id,
            errorType = AapErrorType.EXECUTION_FAILED,
            message = message,
            details = buildJsonObject {
                put("reason", "protocolResponseViolation")
                put("outcomeUnknown", true)
            },
            retryable = false
        )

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
