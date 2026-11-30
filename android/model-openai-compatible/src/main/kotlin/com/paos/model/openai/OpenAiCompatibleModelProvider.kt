package com.paos.model.openai

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolCallSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

@Serializable
data class ModelProviderConfig(
    val providerName: String,
    val baseUrl: String,
    val modelId: String,
    val timeoutMs: Long = 30_000L,
    val maxOutputTokens: Int = 1024,
    val allowInsecureHttpForTests: Boolean = false
) {
    fun normalizedBaseUrl(): String = baseUrl.trim().trimEnd('/')

    fun computeFingerprint(): String {
        val raw = "${normalizedBaseUrl().lowercase()}|${modelId.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun hostLabel(): String = runCatching {
        URI(normalizedBaseUrl()).host ?: normalizedBaseUrl()
    }.getOrDefault(normalizedBaseUrl())

    fun validateEndpointSecurity(): String? {
        val norm = normalizedBaseUrl()
        if (norm.isBlank()) return "API Base URL must not be blank."
        val uri = runCatching { URI(norm) }.getOrNull() ?: return "API Base URL is not a valid URI."
        val scheme = uri.scheme?.lowercase() ?: return "API Base URL missing scheme (https:// required)."
        val host = uri.host?.lowercase() ?: return "API Base URL missing host."

        return when (scheme) {
            "https" -> null
            "http" -> {
                val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
                if (allowInsecureHttpForTests && isLoopback) {
                    null
                } else {
                    "HTTPS is required for cloud model endpoints (insecure HTTP is blocked outside local loopback tests)."
                }
            }
            else -> "Unsupported URL scheme '$scheme'; https:// is required."
        }
    }
}

/**
 * OpenAI-compatible Chat Completions HTTP adapter with strict HTTPS verification,
 * Native Tool Calling support, and 3-stage connection testing.
 *
 * Security guarantees:
 * - Never disables TLS certificate or hostname verification.
 * - Never logs API keys or embeds API keys in error messages/exceptions.
 * - Rejects non-HTTPS endpoints in production.
 * - Never falls back to fragile plain-text JSON tool extraction when native tool calling is unsupported.
 */
class OpenAiCompatibleModelProvider(
    val config: ModelProviderConfig,
    private val apiKeyProvider: () -> String
) : ModelProvider {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    override val providerName: String = config.providerName.ifBlank { "OpenAI-Compatible" }
    override val modelId: String = config.modelId.trim()
    override val providerFingerprint: String = config.computeFingerprint()
    override val endpointHost: String = config.hostLabel()

    override suspend fun complete(request: ModelRequest): ModelResult {
        val secError = config.validateEndpointSecurity()
        if (secError != null) {
            return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, secError))
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            return ModelResult.Failure(
                ModelError(ModelErrorType.AUTH_ERROR, "API Key is not configured for '$providerName'.")
            )
        }
        if (modelId.isBlank()) {
            return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Model ID is not configured.")
            )
        }

        val payloadJson = buildChatCompletionsPayload(request)
        val effectiveTimeoutMs = request.timeoutMs.coerceAtMost(config.timeoutMs).coerceAtLeast(500L)

        val httpOutcome = executeHttpPost(
            url = buildCompletionsUrl(),
            apiKey = apiKey,
            bodyJson = payloadJson,
            timeoutMs = effectiveTimeoutMs
        )

        return when (httpOutcome) {
            is HttpOutcome.TransportError -> ModelResult.Failure(httpOutcome.error)
            is HttpOutcome.HttpResponse -> parseCompletionResponse(
                statusCode = httpOutcome.statusCode,
                responseBody = httpOutcome.body,
                toolsWereRequested = request.tools.isNotEmpty()
            )
        }
    }

    /**
     * Three-stage connection & capability test:
     * 1. Network connectivity & TLS reachability
     * 2. API Key authentication verification
     * 3. Native Tool Calling capability verification
     */
    override suspend fun testConnection(): ConnectionTestReport {
        val secError = config.validateEndpointSecurity()
        if (secError != null) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = secError,
                error = ModelError(ModelErrorType.NETWORK_ERROR, secError)
            )
        }
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isBlank()) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = "API Key is missing.",
                error = ModelError(ModelErrorType.AUTH_ERROR, "API Key is missing.")
            )
        }

        // Stage 1 & 2: Basic chat completion without tools
        val basicReq = ModelRequest(
            messages = listOf(
                com.paos.agent.core.ModelMessage(role = ChatRole.USER, content = "Reply with OK.")
            ),
            tools = emptyList(),
            maxOutputTokens = 16,
            timeoutMs = config.timeoutMs.coerceAtMost(15_000L)
        )
        when (val basicRes = complete(basicReq)) {
            is ModelResult.Failure -> {
                val err = basicRes.error
                val networkOk = err.httpStatus != null
                val authOk = networkOk && err.type != ModelErrorType.AUTH_ERROR
                return ConnectionTestReport(
                    networkReachable = networkOk,
                    authValid = authOk,
                    toolCallingSupported = false,
                    summary = when (err.type) {
                        ModelErrorType.AUTH_ERROR -> "Network reachable, but authentication failed (HTTP ${err.httpStatus}). Check API Key."
                        ModelErrorType.NETWORK_ERROR, ModelErrorType.TIMEOUT -> "Network connection failed: ${err.message}"
                        else -> "Provider returned error (${err.type}): ${err.message}"
                    },
                    error = err
                )
            }
            is ModelResult.Success -> Unit
        }

        // Stage 3: Native Tool Calling capability probe
        val probeTool = com.paos.agent.core.ModelToolDefinition(
            name = "paos_capability_probe",
            description = "Connectivity capability probe. Call this tool with ping='ok'.",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("ping"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("ping", buildJsonObject { put("type", "string") })
                })
            }
        )
        val probeReq = ModelRequest(
            messages = listOf(
                com.paos.agent.core.ModelMessage(
                    role = ChatRole.SYSTEM,
                    content = "You MUST invoke the paos_capability_probe function tool with ping='ok'. Do not reply with plain text."
                ),
                com.paos.agent.core.ModelMessage(
                    role = ChatRole.USER,
                    content = "Run the paos_capability_probe tool now."
                )
            ),
            tools = listOf(probeTool),
            maxOutputTokens = 64,
            timeoutMs = config.timeoutMs.coerceAtMost(20_000L)
        )

        return when (val probeRes = complete(probeReq)) {
            is ModelResult.Failure -> {
                ConnectionTestReport(
                    networkReachable = true,
                    authValid = true,
                    toolCallingSupported = false,
                    summary = "Connected & authenticated, but Native Tool Calling failed: ${probeRes.error.message}",
                    error = probeRes.error
                )
            }
            is ModelResult.Success -> {
                val validToolCall = probeRes.toolCalls.firstOrNull { tc ->
                    tc.id.isNotBlank() && tc.name == "paos_capability_probe" &&
                        runCatching { json.parseToJsonElement(tc.argumentsJson) is JsonObject }.getOrDefault(false)
                }
                if (validToolCall != null) {
                    ConnectionTestReport(
                        networkReachable = true,
                        authValid = true,
                        toolCallingSupported = true,
                        summary = "Connected, authenticated, and Native Tool Calling verified on '$modelId'."
                    )
                } else {
                    ConnectionTestReport(
                        networkReachable = true,
                        authValid = true,
                        toolCallingSupported = false,
                        summary = "Connected & authenticated, but '$modelId' did not return a valid native tool_call. Models without Native Tool Calling are not supported in Phase 1.",
                        error = ModelError(
                            type = ModelErrorType.TOOL_CALLING_UNSUPPORTED,
                            message = "Model did not emit a valid native tool_calls response."
                        )
                    )
                }
            }
        }
    }

    internal fun buildChatCompletionsPayload(request: ModelRequest): String {
        val messagesArr = JsonArray(request.messages.map { msg ->
            buildJsonObject {
                put("role", msg.role.name.lowercase())
                if (msg.content != null) {
                    put("content", msg.content)
                } else if (msg.toolCalls.isNotEmpty()) {
                    put("content", JsonNull)
                } else {
                    put("content", "")
                }
                if (msg.role == ChatRole.ASSISTANT && msg.toolCalls.isNotEmpty()) {
                    put("tool_calls", JsonArray(msg.toolCalls.map { tc ->
                        buildJsonObject {
                            put("id", tc.id)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tc.name)
                                put("arguments", tc.argumentsJson)
                            })
                        }
                    }))
                }
                if (msg.role == ChatRole.TOOL) {
                    msg.toolCallId?.let { put("tool_call_id", it) }
                    msg.toolName?.let { put("name", it) }
                }
            }
        })

        val root = buildJsonObject {
            put("model", modelId)
            put("messages", messagesArr)
            put("max_tokens", request.maxOutputTokens.coerceAtMost(config.maxOutputTokens).coerceAtLeast(1))
            if (request.tools.isNotEmpty()) {
                put("tools", JsonArray(request.tools.map { tool ->
                    buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("parameters", tool.parametersSchema)
                        })
                    }
                }))
                put("tool_choice", "auto")
            }
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }

    private fun buildCompletionsUrl(): String {
        val base = config.normalizedBaseUrl()
        return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
    }

    private sealed class HttpOutcome {
        data class HttpResponse(val statusCode: Int, val body: String) : HttpOutcome()
        data class TransportError(val error: ModelError) : HttpOutcome()
    }

    private suspend fun executeHttpPost(
        url: String,
        apiKey: String,
        bodyJson: String,
        timeoutMs: Long
    ): HttpOutcome = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection)
        if (url.startsWith("https://") && conn !is HttpsURLConnection) {
            return@withContext HttpOutcome.TransportError(
                ModelError(ModelErrorType.NETWORK_ERROR, "Expected HttpsURLConnection for HTTPS endpoint.")
            )
        }

        suspendCancellableCoroutine<HttpOutcome> { cont ->
            cont.invokeOnCancellation {
                runCatching { conn.disconnect() }
            }

            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = timeoutMs.toInt()
                conn.readTimeout = timeoutMs.toInt()
                conn.doOutput = true
                conn.useCaches = false
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $apiKey")

                conn.outputStream.use { out ->
                    out.write(bodyJson.toByteArray(Charsets.UTF_8))
                }

                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val respBody = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val buf = CharArray(8192)
                    val sb = StringBuilder()
                    var total = 0
                    while (true) {
                        val read = reader.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_HTTP_RESPONSE_CHARS) {
                            throw IOException("HTTP response exceeded maximum allowed size ($MAX_HTTP_RESPONSE_CHARS chars)")
                        }
                        sb.append(buf, 0, read)
                    }
                    sb.toString()
                }.orEmpty()

                if (cont.isActive) {
                    cont.resume(HttpOutcome.HttpResponse(status, respBody))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SocketTimeoutException) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.TIMEOUT, "HTTP request timed out after ${timeoutMs}ms.", retryable = true)
                        )
                    )
                }
            } catch (e: SSLException) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.NETWORK_ERROR, "TLS handshake or certificate verification failed.")
                        )
                    )
                }
            } catch (e: IOException) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.NETWORK_ERROR, "Network I/O error: ${sanitizeErrorMessage(e.message)}", retryable = true)
                        )
                    )
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.PROVIDER_ERROR, "Unexpected HTTP client failure: ${e::class.simpleName}")
                        )
                    )
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun parseCompletionResponse(
        statusCode: Int,
        responseBody: String,
        toolsWereRequested: Boolean
    ): ModelResult {
        if (statusCode == 401 || statusCode == 403) {
            return ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.AUTH_ERROR,
                    message = "Authentication rejected by provider (HTTP $statusCode).",
                    httpStatus = statusCode,
                    retryable = false
                )
            )
        }
        if (statusCode == 429) {
            return ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.RATE_LIMITED,
                    message = "Provider rate limit exceeded (HTTP 429).",
                    httpStatus = statusCode,
                    retryable = true
                )
            )
        }
        if (statusCode !in 200..299) {
            val apiMsg = extractProviderErrorMessage(responseBody)
            val lower = apiMsg.lowercase()
            val isToolUnsupported = toolsWereRequested && statusCode in listOf(400, 422) &&
                (lower.contains("tool") || lower.contains("function")) &&
                (lower.contains("not support") || lower.contains("unsupported") || lower.contains("invalid"))
            return ModelResult.Failure(
                ModelError(
                    type = if (isToolUnsupported) ModelErrorType.TOOL_CALLING_UNSUPPORTED else ModelErrorType.PROVIDER_ERROR,
                    message = if (isToolUnsupported) {
                        "Selected model/provider does not support Native Tool Calling: $apiMsg"
                    } else {
                        "Provider HTTP $statusCode: $apiMsg"
                    },
                    httpStatus = statusCode,
                    retryable = statusCode >= 500
                )
            )
        }

        val root = try {
            json.parseToJsonElement(responseBody).jsonObject
        } catch (_: Exception) {
            return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Provider returned malformed JSON.")
            )
        }

        val choices = root["choices"] as? JsonArray
        val firstChoice = choices?.firstOrNull() as? JsonObject
            ?: return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Provider response missing 'choices[0]'.")
            )
        val messageObj = firstChoice["message"] as? JsonObject
            ?: return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Provider response missing 'choices[0].message'.")
            )

        val contentElem = messageObj["content"]
        val assistantText = (contentElem as? JsonPrimitive)?.takeIf { it.isString }?.content

        val toolCalls = mutableListOf<ToolCallSpec>()
        val rawToolCalls = messageObj["tool_calls"]
        if (rawToolCalls != null && rawToolCalls !is JsonNull) {
            val arr = rawToolCalls as? JsonArray
                ?: return ModelResult.Failure(
                    ModelError(ModelErrorType.INVALID_RESPONSE, "Field 'tool_calls' must be a JSON array.")
                )
            for (item in arr) {
                val tcObj = item as? JsonObject ?: return ModelResult.Failure(
                    ModelError(ModelErrorType.INVALID_RESPONSE, "Invalid tool_call object in response.")
                )
                val id = (tcObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing string 'id'."))
                val fnObj = tcObj["function"] as? JsonObject
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing object 'function'."))
                val name = (fnObj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing string 'function.name'."))
                val argsElem = fnObj["arguments"]
                val argsJson = when (argsElem) {
                    is JsonPrimitive -> if (argsElem.isString) argsElem.content else return ModelResult.Failure(
                        ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call 'function.arguments' must be JSON string.")
                    )
                    is JsonObject -> json.encodeToString(JsonObject.serializer(), argsElem)
                    else -> "{}"
                }
                toolCalls.add(ToolCallSpec(id = id, name = name, argumentsJson = argsJson))
            }
        }

        val usageObj = root["usage"] as? JsonObject
        val usage = usageObj?.let {
            TokenUsage(
                promptTokens = (it["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                completionTokens = (it["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                totalTokens = (it["total_tokens"] as? JsonPrimitive)?.intOrNull
            )
        }
        val finishReason = (firstChoice["finish_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content

        return ModelResult.Success(
            assistantText = assistantText,
            toolCalls = toolCalls,
            usage = usage,
            finishReason = finishReason
        )
    }

    private fun extractProviderErrorMessage(body: String): String {
        val parsed = runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            val errObj = obj["error"] as? JsonObject
            (errObj?.get("message") as? JsonPrimitive)?.content
        }.getOrNull()
        return sanitizeErrorMessage(parsed ?: body.take(200))
    }

    private fun sanitizeErrorMessage(raw: String?): String {
        val msg = raw?.trim().orEmpty().take(240)
        // Defense in depth: scrub Bearer tokens if any upstream echoes headers
        return msg.replace(Regex("Bearer\\s+[A-Za-z0-9._-]+", RegexOption.IGNORE_CASE), "Bearer <redacted>")
            .ifBlank { "Unknown provider error" }
    }

    companion object {
        private const val MAX_HTTP_RESPONSE_CHARS = 512_000
    }
}
