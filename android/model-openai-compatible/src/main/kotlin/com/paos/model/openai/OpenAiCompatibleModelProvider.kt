package com.paos.model.openai

import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudRequestPermit
import com.paos.agent.core.CloudRequestPermitResult
import com.paos.agent.core.CloudRequestPermitState
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingPolicy
import com.paos.agent.core.PermitAwareCloudModelProvider
import com.paos.agent.core.TaskAuthorizationHandle
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

object EndpointUrlNormalizer {
    /**
     * Canonicalizes an API Base URL while preserving case sensitivity in URL path segments!
     * - Lowercases ONLY scheme and host (RFC 3986).
     * - Strips default port (:443 for https, :80 for http).
     * - Preserves exact case of rawPath and trims trailing slashes.
     * - Rejects userinfo (`user:pass@`), query strings, and fragments on API Base URLs.
     */
    fun normalize(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed.trimEnd('/')
        val scheme = uri.scheme?.lowercase() ?: return trimmed.trimEnd('/')
        val host = uri.host?.lowercase() ?: return trimmed.trimEnd('/')
        val port = uri.port
        val defaultPort = when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
        val portPart = if (port > 0 && port != defaultPort) ":$port" else ""
        val hostFormatted = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val pathPart = (uri.rawPath ?: "").trimEnd('/')
        return "$scheme://$hostFormatted$portPart$pathPart"
    }
}

@Serializable
data class ModelProviderConfig(
    val providerName: String,
    val baseUrl: String,
    val modelId: String,
    val timeoutMs: Long = 30_000L,
    val maxOutputTokens: Int = 1024,
    val allowInsecureHttpForTests: Boolean = false,
    val streamingEnabled: Boolean = true
) {
    /** Canonical Base URL preserving path case sensitivity. */
    fun normalizedBaseUrl(): String = EndpointUrlNormalizer.normalize(baseUrl)

    /**
     * Stable provider fingerprint binding providerName + canonical baseUrl (case-preserving path) + modelId.
     * Changing any of these produces a distinct fingerprint, isolating sessions and cloud egress grants.
     */
    fun computeFingerprint(): String {
        val raw = "${providerName.trim()}|${normalizedBaseUrl()}|${modelId.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun hostLabel(): String = runCatching {
        URI(normalizedBaseUrl()).host ?: normalizedBaseUrl()
    }.getOrDefault(normalizedBaseUrl())

    fun validateEndpointSecurity(): String? {
        val rawTrimmed = baseUrl.trim()
        if (rawTrimmed.isBlank()) return "API Base URL must not be blank."
        val uri = runCatching { URI(rawTrimmed) }.getOrNull() ?: return "API Base URL is not a valid URI."
        if (!uri.rawUserInfo.isNullOrEmpty()) return "API Base URL must not contain embedded user credentials."
        if (!uri.rawFragment.isNullOrEmpty()) return "API Base URL must not contain a URI fragment."
        if (!uri.rawQuery.isNullOrEmpty()) return "API Base URL must not contain query parameters."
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
 * redirect blocking, Native Tool Calling support, and 3-stage connection testing.
 *
 * Security guarantees:
 * - Never disables TLS certificate or hostname verification.
 * - Never auto-follows HTTP redirects (prevents credential or private data forwarding to unverified hosts).
 * - Never logs API keys or embeds API keys in error messages/exceptions.
 * - Rejects non-HTTPS endpoints in production.
 * - Preserves case sensitivity in API URL paths.
 * - Never falls back to fragile plain-text JSON tool extraction when native tool calling is unsupported.
 */
class OpenAiCompatibleModelProvider(
    val config: ModelProviderConfig,
    private val apiKeyProvider: () -> String,
    private val preRequestAuthorizationGate: (() -> String?)? = null,
    private val routingPolicy: ModelRoutingPolicy? = null,
    private val dispatchTestHooks: CloudDispatchTestHooks? = null,
    private val credentialSnapshotProvider: ((expectedRevision: Long?) -> BoundCredentialSnapshot?)? = null
) : PermitAwareCloudModelProvider {

    private data class PermitRequestSpec(
        val taskAuth: TaskAuthorizationHandle,
        val requestOrigin: ModelRequestOrigin,
        val policy: ModelRoutingPolicy?,
        val testHooks: CloudDispatchTestHooks?
    )

    private val activeConnections = CopyOnWriteArrayList<HttpURLConnection>()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    override val providerName: String = config.providerName.ifBlank { "OpenAI-Compatible" }
    override val modelId: String = config.modelId.trim()
    override val providerFingerprint: String = config.computeFingerprint()
    override val endpointHost: String = config.hostLabel()
    override val streamingEnabled: Boolean = config.streamingEnabled
    override val capabilities: ModelCapabilities = ModelCapabilities(
        kind = ModelProviderKind.CLOUD,
        toolCallingSupport = ToolCallingSupport.NATIVE,
        supportsStreaming = config.streamingEnabled,
        supportsWriteTools = true,
        maxContextTokens = 32_768,
        maxOutputTokens = config.maxOutputTokens,
        backendName = "OpenAI-Compatible HTTPS"
    )

    override fun availabilityState(): ModelAvailabilityState {
        return if (modelId.isNotBlank() && config.validateEndpointSecurity() == null && apiKeyProvider().isNotBlank()) {
            ModelAvailabilityState.READY
        } else {
            ModelAvailabilityState.NOT_INSTALLED
        }
    }

    override fun cancelActiveRequest() {
        val snapshot = activeConnections.toList()
        for (conn in snapshot) {
            runCatching { conn.disconnect() }
        }
    }

    override suspend fun complete(request: ModelRequest): ModelResult {
        return completeInternal(request = request, permitSpec = null)
    }

    override suspend fun completeWithPermit(
        request: ModelRequest,
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        policy: ModelRoutingPolicy?,
        testHooks: CloudDispatchTestHooks?
    ): ModelResult {
        return completeInternal(
            request = request,
            permitSpec = PermitRequestSpec(taskAuth, requestOrigin, policy ?: routingPolicy, testHooks ?: dispatchTestHooks)
        )
    }

    private suspend fun completeInternal(
        request: ModelRequest,
        permitSpec: PermitRequestSpec?
    ): ModelResult {
        val secError = config.validateEndpointSecurity()
        if (secError != null) {
            return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, secError))
        }
        // Check authorization BEFORE reading API key if permit-governed
        val effectivePolicy = permitSpec?.policy ?: routingPolicy
        if (permitSpec != null && effectivePolicy != null) {
            val preCheck = permitSpec.taskAuth.evaluateAgainst(
                liveSnapshot = effectivePolicy.currentSnapshot(),
                requestOrigin = permitSpec.requestOrigin,
                expectedProviderFingerprint = providerFingerprint
            )
            if (!preCheck.allowed) {
                return ModelResult.Failure(
                    ModelError(
                        type = if (preCheck.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                        message = "Cloud model request blocked by policy: ${preCheck.reasonCode}",
                        retryable = false
                    )
                )
            }
        }
        val resolvedKey = resolveAuthorizedApiKey(permitSpec)
        val apiKey = when (resolvedKey) {
            is ApiKeyResolution.Error -> return ModelResult.Failure(resolvedKey.error)
            is ApiKeyResolution.Ok -> resolvedKey.apiKey
        }
        if (modelId.isBlank()) {
            return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Model ID is not configured.")
            )
        }

        val payloadJson = buildChatCompletionsPayload(request, stream = false)
        val effectiveTimeoutMs = request.timeoutMs.coerceAtMost(config.timeoutMs).coerceAtLeast(500L)

        val httpOutcome = executeHttpPost(
            url = buildCompletionsUrl(),
            apiKey = apiKey,
            bodyJson = payloadJson,
            timeoutMs = effectiveTimeoutMs,
            cloudSendRecheck = request.cloudSendRecheck,
            permitSpec = permitSpec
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
     * OpenAI-compatible SSE streaming completion (Phase 3.4 Section 3):
     * - Streams incremental `delta.content` chunks via [onTextDelta] (never exposing `reasoning_content`).
     * - Aggregates multi-chunk `delta.tool_calls` by index & id, waiting until full completion before returning.
     * - If the endpoint returns a regular JSON completion body, parses it cleanly.
     * - If the provider explicitly rejects `stream=true` BEFORE producing any output, falls back once to [complete].
     * - Never silently retries once any text or tool chunk has been emitted.
     */
    override suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        return completeStreamInternal(request = request, permitSpec = null, onTextDelta = onTextDelta)
    }

    override suspend fun completeStreamWithPermit(
        request: ModelRequest,
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        onTextDelta: (String) -> Unit,
        policy: ModelRoutingPolicy?,
        testHooks: CloudDispatchTestHooks?
    ): ModelResult {
        return completeStreamInternal(
            request = request,
            permitSpec = PermitRequestSpec(taskAuth, requestOrigin, policy ?: routingPolicy, testHooks ?: dispatchTestHooks),
            onTextDelta = onTextDelta
        )
    }

    private suspend fun completeStreamInternal(
        request: ModelRequest,
        permitSpec: PermitRequestSpec?,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        if (!config.streamingEnabled) {
            return completeInternal(request, permitSpec)
        }
        val secError = config.validateEndpointSecurity()
        if (secError != null) {
            return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, secError))
        }
        val effectivePolicy = permitSpec?.policy ?: routingPolicy
        if (permitSpec != null && effectivePolicy != null) {
            val preCheck = permitSpec.taskAuth.evaluateAgainst(
                liveSnapshot = effectivePolicy.currentSnapshot(),
                requestOrigin = permitSpec.requestOrigin,
                expectedProviderFingerprint = providerFingerprint
            )
            if (!preCheck.allowed) {
                return ModelResult.Failure(
                    ModelError(
                        type = if (preCheck.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                        message = "Cloud model request blocked by policy: ${preCheck.reasonCode}",
                        retryable = false
                    )
                )
            }
        }
        val resolvedKey = resolveAuthorizedApiKey(permitSpec)
        val apiKey = when (resolvedKey) {
            is ApiKeyResolution.Error -> return ModelResult.Failure(resolvedKey.error)
            is ApiKeyResolution.Ok -> resolvedKey.apiKey
        }
        if (modelId.isBlank()) {
            return ModelResult.Failure(
                ModelError(ModelErrorType.INVALID_RESPONSE, "Model ID is not configured.")
            )
        }

        val payloadJson = buildChatCompletionsPayload(request, stream = true)
        val effectiveTimeoutMs = request.timeoutMs.coerceAtMost(config.timeoutMs).coerceAtLeast(500L)

        val streamOutcome = executeStreamingHttpPost(
            url = buildCompletionsUrl(),
            apiKey = apiKey,
            bodyJson = payloadJson,
            timeoutMs = effectiveTimeoutMs,
            toolsWereRequested = request.tools.isNotEmpty(),
            cloudSendRecheck = request.cloudSendRecheck,
            permitSpec = permitSpec,
            onTextDelta = onTextDelta
        )

        return when (streamOutcome) {
            is StreamHttpOutcome.Completed -> streamOutcome.result
            is StreamHttpOutcome.FallbackToNonStreaming -> {
                // Safe fallback ONLY allowed when zero output & zero tool chunks were emitted;
                // MUST acquire a brand-new CloudRequestPermit via completeInternal!
                completeInternal(request, permitSpec)
            }
        }
    }

    /**
     * Three-stage connection & capability test:
     * 1. Network connectivity & TLS reachability
     * 2. API Key authentication verification
     * 3. Native Tool Calling capability verification
     */
    override suspend fun testConnection(): ConnectionTestReport {
        return testConnectionInternal(permitSpec = null)
    }

    override suspend fun testConnectionWithPermit(
        taskAuth: TaskAuthorizationHandle,
        policy: ModelRoutingPolicy?,
        testHooks: CloudDispatchTestHooks?
    ): ConnectionTestReport {
        val effectivePolicy = policy ?: routingPolicy
        val testAuth = if (taskAuth.context.origin == ModelRequestOrigin.CONNECTION_TEST) {
            taskAuth
        } else {
            effectivePolicy?.createTaskAuthorization(
                taskRunId = taskAuth.context.taskRunId,
                origin = ModelRequestOrigin.CONNECTION_TEST,
                providerFingerprintOverride = providerFingerprint
            ) ?: taskAuth
        }
        return testConnectionInternal(
            permitSpec = PermitRequestSpec(testAuth, ModelRequestOrigin.CONNECTION_TEST, effectivePolicy, testHooks ?: dispatchTestHooks)
        )
    }

    private suspend fun testConnectionInternal(permitSpec: PermitRequestSpec?): ConnectionTestReport {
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
        val effectivePolicy = permitSpec?.policy ?: routingPolicy
        if (permitSpec != null && effectivePolicy != null) {
            val preCheck = permitSpec.taskAuth.evaluateAgainst(
                liveSnapshot = effectivePolicy.currentSnapshot(),
                requestOrigin = ModelRequestOrigin.CONNECTION_TEST,
                expectedProviderFingerprint = providerFingerprint
            )
            if (!preCheck.allowed) {
                return ConnectionTestReport(
                    networkReachable = false,
                    authValid = false,
                    toolCallingSupported = false,
                    summary = "Blocked by model routing policy (${preCheck.reasonCode}).",
                    error = ModelError(
                        type = if (preCheck.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                        message = "Cloud connection test blocked: ${preCheck.reasonCode}"
                    )
                )
            }
        }
        val resolvedKey = resolveAuthorizedApiKey(permitSpec)
        if (resolvedKey is ApiKeyResolution.Error) {
            return ConnectionTestReport(
                networkReachable = false,
                authValid = false,
                toolCallingSupported = false,
                summary = resolvedKey.error.message,
                error = resolvedKey.error
            )
        }

        // Stage 1 & 2: Basic chat completion without tools (acquires fresh Permit #1)
        val basicReq = ModelRequest(
            messages = listOf(
                com.paos.agent.core.ModelMessage(role = ChatRole.USER, content = "Reply with OK.")
            ),
            tools = emptyList(),
            maxOutputTokens = 16,
            timeoutMs = config.timeoutMs.coerceAtMost(15_000L)
        )
        when (val basicRes = completeInternal(basicReq, permitSpec)) {
            is ModelResult.Failure -> {
                val err = basicRes.error
                val networkOk = err.httpStatus != null && err.httpStatus !in 300..399
                val authOk = networkOk && err.type != ModelErrorType.AUTH_ERROR
                return ConnectionTestReport(
                    networkReachable = networkOk,
                    authValid = authOk,
                    toolCallingSupported = false,
                    summary = when (err.type) {
                        ModelErrorType.POLICY_BLOCKED, ModelErrorType.AUTHORIZATION_REVOKED ->
                            "Blocked by model routing policy: ${err.message}"
                        ModelErrorType.AUTH_ERROR -> "Network reachable, but authentication failed (HTTP ${err.httpStatus}). Check API Key."
                        ModelErrorType.NETWORK_ERROR, ModelErrorType.TIMEOUT -> "Network connection failed: ${err.message}"
                        else -> "Provider returned error (${err.type}): ${err.message}"
                    },
                    error = err
                )
            }
            is ModelResult.Success -> Unit
        }

        // Stage 3: Native Tool Calling capability probe (acquires fresh Permit #2!)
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

        return when (val probeRes = completeInternal(probeReq, permitSpec)) {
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

    internal fun buildChatCompletionsPayload(request: ModelRequest, stream: Boolean = false): String {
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
            if (stream) {
                put("stream", true)
            }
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

    internal fun buildCompletionsUrl(): String {
        val base = config.normalizedBaseUrl()
        return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
    }

    private sealed class ApiKeyResolution {
        data class Ok(val apiKey: String) : ApiKeyResolution()
        data class Error(val error: ModelError) : ApiKeyResolution()
    }

    /**
     * Atomically resolves the API Key bound to [PermitRequestSpec.taskAuth]'s exact `credentialRevision`
     * (Phase 3.8 Section 3.1). Prevents an older task from ever reading a newly rotated key.
     */
    private fun resolveAuthorizedApiKey(permitSpec: PermitRequestSpec?): ApiKeyResolution {
        val hooks = permitSpec?.testHooks ?: dispatchTestHooks
        hooks?.onBeforeReadCredentialSnapshot?.invoke()

        val snapProvider = credentialSnapshotProvider
        if (snapProvider != null) {
            val expectedRev = permitSpec?.taskAuth?.context?.boundCredentialRevision
            val snap = snapProvider(expectedRev)
            if (snap == null || snap.apiKey.isBlank()) {
                return if (expectedRev != null) {
                    permitSpec?.taskAuth?.markRevoked("CLOUD_CREDENTIAL_CHANGED")
                    ApiKeyResolution.Error(
                        ModelError(
                            type = ModelErrorType.AUTHORIZATION_REVOKED,
                            message = "Cloud credential changed or cleared for '$providerName' (CLOUD_CREDENTIAL_CHANGED).",
                            retryable = false
                        )
                    )
                } else {
                    ApiKeyResolution.Error(
                        ModelError(ModelErrorType.AUTH_ERROR, "API Key is not configured for '$providerName'.")
                    )
                }
            }
            if (expectedRev != null && snap.credentialRevision != expectedRev) {
                permitSpec.taskAuth.markRevoked("CLOUD_CREDENTIAL_CHANGED")
                return ApiKeyResolution.Error(
                    ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud credential revision mismatch for '$providerName' (CLOUD_CREDENTIAL_CHANGED).",
                        retryable = false
                    )
                )
            }
            return ApiKeyResolution.Ok(snap.apiKey.trim())
        }

        val apiKey = apiKeyProvider().trim()
        return if (apiKey.isBlank()) {
            ApiKeyResolution.Error(
                ModelError(ModelErrorType.AUTH_ERROR, "API Key is not configured or credential changed for '$providerName'.")
            )
        } else {
            ApiKeyResolution.Ok(apiKey)
        }
    }

    private sealed class HttpOutcome {
        data class HttpResponse(val statusCode: Int, val body: String) : HttpOutcome()
        data class TransportError(val error: ModelError) : HttpOutcome()
    }

    private sealed class StreamHttpOutcome {
        data class Completed(val result: ModelResult) : StreamHttpOutcome()
        data object FallbackToNonStreaming : StreamHttpOutcome()
    }

    private data class StreamingToolCallAccumulator(
        var id: String = "",
        val nameBuilder: StringBuilder = StringBuilder(),
        val argsBuilder: StringBuilder = StringBuilder(),
        var sawArgumentsField: Boolean = false
    )

    // Routing permits and permission to disclose the payload are independent. Recheck the latter
    // after permit hooks (including on retries), before even opening the connection's output stream.
    private fun sendDenial(permit: CloudRequestPermit?, recheck: (() -> String?)?): ModelError? {
        val allowed = runCatching {
            recheck?.invoke() == null && permit?.isStillValid() != false
        }.getOrDefault(false)
        return if (allowed) null else ModelError(
            ModelErrorType.AUTHORIZATION_REVOKED, "Cloud data authorization revoked before send.", retryable = false
        )
    }

    private suspend fun executeStreamingHttpPost(
        url: String,
        apiKey: String,
        bodyJson: String,
        timeoutMs: Long,
        toolsWereRequested: Boolean,
        cloudSendRecheck: (() -> String?)?,
        permitSpec: PermitRequestSpec? = null,
        onTextDelta: (String) -> Unit
    ): StreamHttpOutcome = withContext(Dispatchers.IO) {
        preRequestAuthorizationGate?.invoke()?.let { denialReason ->
            return@withContext StreamHttpOutcome.Completed(
                ModelResult.Failure(
                    ModelError(
                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                        message = "Cloud model request blocked by live policy: $denialReason",
                        retryable = false
                    )
                )
            )
        }

        var permit: CloudRequestPermit? = null
        val effectivePolicy = permitSpec?.policy ?: routingPolicy
        val effectiveHooks = permitSpec?.testHooks ?: dispatchTestHooks
        if (permitSpec != null && effectivePolicy != null) {
            effectiveHooks?.onAfterInitialCheckBeforeRegister?.invoke()
            when (
                val res = effectivePolicy.acquireRequestPermit(
                    taskAuth = permitSpec.taskAuth,
                    requestOrigin = permitSpec.requestOrigin,
                    expectedProviderFingerprint = providerFingerprint
                )
            ) {
                is CloudRequestPermitResult.Denied -> {
                    return@withContext StreamHttpOutcome.Completed(
                        ModelResult.Failure(
                            ModelError(
                                type = if (res.decision.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                                message = "Cloud model request blocked before registration: ${res.decision.reasonCode}",
                                retryable = false
                            )
                        )
                    )
                }
                is CloudRequestPermitResult.Granted -> {
                    permit = res.permit
                }
            }
        }

        val conn = try {
            (URL(url).openConnection() as HttpURLConnection)
        } catch (t: Throwable) {
            permit?.completeOrRelease()
            return@withContext StreamHttpOutcome.Completed(
                ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, "Failed to prepare HTTP connection: ${t.javaClass.simpleName}"))
            )
        }
        if (url.startsWith("https://") && conn !is HttpsURLConnection) {
            permit?.completeOrRelease()
            return@withContext StreamHttpOutcome.Completed(
                ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, "Expected HttpsURLConnection for HTTPS endpoint."))
            )
        }
        activeConnections.add(conn)
        permit?.attachCancelAction { runCatching { conn.disconnect() } }

        suspendCancellableCoroutine<StreamHttpOutcome> { cont ->
            cont.invokeOnCancellation {
                permit?.cancel("COROUTINE_CANCELLED")
                runCatching { conn.disconnect() }
            }

            var emittedAnyOutput = false
            try {
                // Configure HTTP properties in memory BEFORE linearized network send!
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.connectTimeout = timeoutMs.toInt()
                conn.readTimeout = timeoutMs.toInt()
                conn.doOutput = true
                conn.useCaches = false
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "text/event-stream, application/json")
                conn.setRequestProperty("Authorization", "Bearer $apiKey")

                if (permit != null) {
                    effectiveHooks?.onAfterPermitRegisteredBeforeSend?.invoke(permit)
                    effectiveHooks?.onBeforeEnterNetworkSend?.invoke(permit)
                    if (!permit.tryEnterNetworkSend()) {
                        val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
                        if (cont.isActive) {
                            cont.resume(
                                StreamHttpOutcome.Completed(
                                    ModelResult.Failure(
                                        ModelError(
                                            type = ModelErrorType.AUTHORIZATION_REVOKED,
                                            message = "Streaming cloud request blocked before send: $reason",
                                            retryable = false
                                        )
                                    )
                                )
                            )
                        }
                        return@suspendCancellableCoroutine
                    }
                    effectiveHooks?.onAfterEnterNetworkSend?.invoke(permit)
                } else {
                    preRequestAuthorizationGate?.invoke()?.let { denialReason ->
                        if (cont.isActive) {
                            cont.resume(
                                StreamHttpOutcome.Completed(
                                    ModelResult.Failure(
                                        ModelError(
                                            type = ModelErrorType.AUTHORIZATION_REVOKED,
                                            message = "Cloud model request blocked by live policy: $denialReason",
                                            retryable = false
                                        )
                                    )
                                )
                            )
                        }
                        return@suspendCancellableCoroutine
                    }
                }

                val body = bodyJson.toByteArray(Charsets.UTF_8)
                sendDenial(permit, cloudSendRecheck)?.let { error ->
                    if (cont.isActive) cont.resume(StreamHttpOutcome.Completed(ModelResult.Failure(error)))
                    return@suspendCancellableCoroutine
                }
                if (!cont.isActive) return@suspendCancellableCoroutine
                conn.outputStream.use { out ->
                    // DNS, TLS and connection setup may have blocked since the first check.
                    val denial = sendDenial(permit, cloudSendRecheck)
                    if (denial != null || !cont.isActive) {
                        runCatching { conn.disconnect() }
                        if (denial != null && cont.isActive) cont.resume(StreamHttpOutcome.Completed(ModelResult.Failure(denial)))
                        return@suspendCancellableCoroutine
                    }
                    out.write(body)
                }

                val status = conn.responseCode
                if (status in 300..399) {
                    if (cont.isActive) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        type = ModelErrorType.NETWORK_ERROR,
                                        message = "HTTP redirect (HTTP $status) rejected to prevent forwarding credentials or private requests to an unverified endpoint.",
                                        httpStatus = status,
                                        retryable = false
                                    )
                                )
                            )
                        )
                    }
                    return@suspendCancellableCoroutine
                }

                if (status !in 200..299) {
                    val errBody = readBoundedBody(conn.errorStream)
                    if (status in listOf(400, 404, 422) && !emittedAnyOutput && isStreamUnsupportedError(errBody)) {
                        if (cont.isActive) {
                            cont.resume(StreamHttpOutcome.FallbackToNonStreaming)
                        }
                        return@suspendCancellableCoroutine
                    }
                    val parsedErr = parseCompletionResponse(status, errBody, toolsWereRequested)
                    if (cont.isActive) {
                        cont.resume(StreamHttpOutcome.Completed(parsedErr))
                    }
                    return@suspendCancellableCoroutine
                }

                val contentType = conn.contentType?.lowercase().orEmpty()
                if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                    // Provider returned standard JSON completion instead of SSE
                    val body = readBoundedBody(conn.inputStream)
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    val parsed = parseCompletionResponse(status, body, toolsWereRequested)
                    if (parsed is ModelResult.Success && parsed.toolCalls.isEmpty()) {
                        parsed.assistantText?.takeIf { it.isNotEmpty() }?.let { onTextDelta(it) }
                    }
                    if (cont.isActive) {
                        cont.resume(StreamHttpOutcome.Completed(parsed))
                    }
                    return@suspendCancellableCoroutine
                }

                // Parse SSE stream line-by-line
                val textBuilder = StringBuilder()
                val toolAccumulators = sortedMapOf<Int, StreamingToolCallAccumulator>()
                var finishReason: String? = null
                var usage: TokenUsage? = null
                var receivedDone = false
                var totalChars = 0

                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        if (!cont.isActive) {
                            return@suspendCancellableCoroutine
                        }
                        if (permit != null && !permit.isStillValid()) {
                            val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_MID_STREAM"
                            if (cont.isActive) {
                                cont.resume(
                                    StreamHttpOutcome.Completed(
                                        ModelResult.Failure(
                                            ModelError(
                                                type = ModelErrorType.AUTHORIZATION_REVOKED,
                                                message = "Streaming cloud request aborted by live policy: $reason",
                                                retryable = false
                                            )
                                        )
                                    )
                                )
                            }
                            return@suspendCancellableCoroutine
                        }
                        preRequestAuthorizationGate?.invoke()?.let { denialReason ->
                            if (cont.isActive) {
                                cont.resume(
                                    StreamHttpOutcome.Completed(
                                        ModelResult.Failure(
                                            ModelError(
                                                type = ModelErrorType.AUTHORIZATION_REVOKED,
                                                message = "Streaming cloud request aborted by live policy: $denialReason",
                                                retryable = false
                                            )
                                        )
                                    )
                                )
                            }
                            return@suspendCancellableCoroutine
                        }
                        val line = reader.readLine() ?: break
                        // disconnect() can wait behind a blocking read. Cancellation during that
                        // read must not publish the just-returned chunk, even without a permit.
                        if (!cont.isActive) return@suspendCancellableCoroutine
                        if (permit?.isStillValid() == false) {
                            cont.resume(StreamHttpOutcome.Completed(ModelResult.Failure(
                                ModelError(ModelErrorType.AUTHORIZATION_REVOKED, "Authorization revoked during stream.")
                            )))
                            return@suspendCancellableCoroutine
                        }
                        totalChars += line.length + 1
                        if (totalChars > MAX_HTTP_RESPONSE_CHARS) {
                            throw IOException("SSE stream exceeded maximum allowed size ($MAX_HTTP_RESPONSE_CHARS chars)")
                        }

                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith(":")) continue

                        // Handle rare provider returning raw JSON without SSE prefix despite ambiguous content-type
                        if (!trimmed.startsWith("data:") && !emittedAnyOutput && trimmed.startsWith("{")) {
                            val rest = buildString {
                                append(trimmed)
                                while (true) {
                                    val next = reader.readLine() ?: break
                                    if (!cont.isActive) return@suspendCancellableCoroutine
                                    totalChars += next.length + 1
                                    if (totalChars > MAX_HTTP_RESPONSE_CHARS) {
                                        throw IOException("HTTP response exceeded maximum allowed size")
                                    }
                                    append('\n').append(next)
                                }
                            }
                            if (!cont.isActive) return@suspendCancellableCoroutine
                            val parsed = parseCompletionResponse(status, rest, toolsWereRequested)
                            if (parsed is ModelResult.Success && parsed.toolCalls.isEmpty()) {
                                parsed.assistantText?.takeIf { it.isNotEmpty() }?.let { onTextDelta(it) }
                            }
                            if (cont.isActive) {
                                cont.resume(StreamHttpOutcome.Completed(parsed))
                            }
                            return@suspendCancellableCoroutine
                        }

                        if (!trimmed.startsWith("data:")) continue
                        val dataPayload = trimmed.removePrefix("data:").trim()
                        if (dataPayload.isEmpty()) continue
                        if (dataPayload == "[DONE]") {
                            receivedDone = true
                            break
                        }

                        val chunkObj = try {
                            json.parseToJsonElement(dataPayload).jsonObject
                        } catch (_: Exception) {
                            if (cont.isActive) {
                                cont.resume(
                                    StreamHttpOutcome.Completed(
                                        ModelResult.Failure(
                                            ModelError(ModelErrorType.INVALID_RESPONSE, "Malformed JSON chunk in SSE stream.")
                                        )
                                    )
                                )
                            }
                            return@suspendCancellableCoroutine
                        }

                        // Inline SSE error object from provider
                        val inlineError = chunkObj["error"] as? JsonObject
                        if (inlineError != null) {
                            val errMsg = sanitizeErrorMessage((inlineError["message"] as? JsonPrimitive)?.content)
                            if (cont.isActive) {
                                cont.resume(
                                    StreamHttpOutcome.Completed(
                                        ModelResult.Failure(
                                            ModelError(ModelErrorType.PROVIDER_ERROR, "Streaming provider error: $errMsg")
                                        )
                                    )
                                )
                            }
                            return@suspendCancellableCoroutine
                        }

                        (chunkObj["usage"] as? JsonObject)?.let { u ->
                            usage = TokenUsage(
                                promptTokens = (u["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                                completionTokens = (u["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                                totalTokens = (u["total_tokens"] as? JsonPrimitive)?.intOrNull
                            )
                        }

                        val choices = chunkObj["choices"] as? JsonArray ?: continue
                        val firstChoice = choices.firstOrNull() as? JsonObject ?: continue

                        val chunkFinish = (firstChoice["finish_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (!chunkFinish.isNullOrBlank()) {
                            finishReason = chunkFinish
                        }

                        val delta = firstChoice["delta"] as? JsonObject ?: continue

                        // Explicitly ignore hidden reasoning/thinking fields (e.g. reasoning_content, reasoning)
                        val deltaContent = (delta["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (!deltaContent.isNullOrEmpty()) {
                            if (!cont.isActive) return@suspendCancellableCoroutine
                            emittedAnyOutput = true
                            textBuilder.append(deltaContent)
                            onTextDelta(deltaContent)
                        }

                        val deltaToolCalls = delta["tool_calls"] as? JsonArray
                        if (deltaToolCalls != null) {
                            for (tcElem in deltaToolCalls) {
                                val tcObj = tcElem as? JsonObject
                                if (tcObj == null) {
                                    if (cont.isActive) {
                                        cont.resume(
                                            StreamHttpOutcome.Completed(
                                                ModelResult.Failure(
                                                    ModelError(ModelErrorType.INVALID_RESPONSE, "Malformed non-object tool_call delta in SSE stream.")
                                                )
                                            )
                                        )
                                    }
                                    return@suspendCancellableCoroutine
                                }
                                val idx = (tcObj["index"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                                if (idx == null || idx < 0 || idx > MAX_TOOL_CALL_INDEX) {
                                    if (cont.isActive) {
                                        cont.resume(
                                            StreamHttpOutcome.Completed(
                                                ModelResult.Failure(
                                                    ModelError(ModelErrorType.INVALID_RESPONSE, "Missing or invalid tool_call index '$idx' in SSE stream.")
                                                )
                                            )
                                        )
                                    }
                                    return@suspendCancellableCoroutine
                                }
                                val typeElem = tcObj["type"]
                                if (typeElem != null && typeElem !is JsonNull) {
                                    val typeVal = (typeElem as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    if (typeVal != "function") {
                                        if (cont.isActive) {
                                            cont.resume(
                                                StreamHttpOutcome.Completed(
                                                    ModelResult.Failure(
                                                        ModelError(ModelErrorType.INVALID_RESPONSE, "Unsupported tool_call type '$typeVal' at index $idx.")
                                                    )
                                                )
                                            )
                                        }
                                        return@suspendCancellableCoroutine
                                    }
                                }
                                val acc = toolAccumulators.getOrPut(idx) { StreamingToolCallAccumulator() }
                                val idPart = (tcObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                                if (!idPart.isNullOrEmpty()) {
                                    if (acc.id.isNotBlank() && acc.id != idPart) {
                                        if (cont.isActive) {
                                            cont.resume(
                                                StreamHttpOutcome.Completed(
                                                    ModelResult.Failure(
                                                        ModelError(ModelErrorType.INVALID_RESPONSE, "Conflicting tool_call id for index $idx in SSE stream.")
                                                    )
                                                )
                                            )
                                        }
                                        return@suspendCancellableCoroutine
                                    }
                                    acc.id = idPart
                                    emittedAnyOutput = true
                                }
                                val fnElem = tcObj["function"]
                                if (fnElem != null && fnElem !is JsonNull) {
                                    val fnObj = fnElem as? JsonObject
                                    if (fnObj == null) {
                                        if (cont.isActive) {
                                            cont.resume(
                                                StreamHttpOutcome.Completed(
                                                    ModelResult.Failure(
                                                        ModelError(ModelErrorType.INVALID_RESPONSE, "Invalid non-object function delta at index $idx.")
                                                    )
                                                )
                                            )
                                        }
                                        return@suspendCancellableCoroutine
                                    }
                                    val namePart = (fnObj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                                    if (!namePart.isNullOrEmpty()) {
                                        if (acc.argsBuilder.isNotEmpty()) {
                                            if (cont.isActive) {
                                                cont.resume(
                                                    StreamHttpOutcome.Completed(
                                                        ModelResult.Failure(
                                                            ModelError(ModelErrorType.INVALID_RESPONSE, "Conflicting late function name delta after arguments at index $idx.")
                                                        )
                                                    )
                                                )
                                            }
                                            return@suspendCancellableCoroutine
                                        }
                                        acc.nameBuilder.append(namePart)
                                        emittedAnyOutput = true
                                    }
                                    if (fnObj.containsKey("arguments") && fnObj["arguments"] !is JsonNull) {
                                        val argsElem = fnObj["arguments"]
                                        val argsPart = (argsElem as? JsonPrimitive)?.takeIf { it.isString }?.content
                                        if (argsPart == null) {
                                            if (cont.isActive) {
                                                cont.resume(
                                                    StreamHttpOutcome.Completed(
                                                        ModelResult.Failure(
                                                            ModelError(ModelErrorType.INVALID_RESPONSE, "Streamed tool_call arguments delta must be a string at index $idx.")
                                                        )
                                                    )
                                                )
                                            }
                                            return@suspendCancellableCoroutine
                                        }
                                        acc.sawArgumentsField = true
                                        if (argsPart.isNotEmpty()) {
                                            acc.argsBuilder.append(argsPart)
                                            emittedAnyOutput = true
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (!cont.isActive) return@suspendCancellableCoroutine

                // Detect truncated / dropped SSE stream (EOF without [DONE] AND without finish_reason)
                if (!receivedDone && finishReason == null) {
                    cont.resume(
                        StreamHttpOutcome.Completed(
                            ModelResult.Failure(
                                ModelError(
                                    type = ModelErrorType.NETWORK_ERROR,
                                    message = "SSE stream ended unexpectedly before completion.",
                                    retryable = !emittedAnyOutput
                                )
                            )
                        )
                    )
                    return@suspendCancellableCoroutine
                }

                // Assemble and strictly validate complete tool calls only AFTER stream finished (Phase 3.5 Section 2.1)!
                val assembledToolCalls = mutableListOf<ToolCallSpec>()
                val seenIds = mutableSetOf<String>()
                for ((idx, acc) in toolAccumulators) {
                    val tcId = acc.id.trim()
                    val tcName = acc.nameBuilder.toString().trim()
                    val tcArgs = acc.argsBuilder.toString()
                    if (tcId.isBlank() || !seenIds.add(tcId)) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.INVALID_RESPONSE,
                                        "Incomplete or duplicate streamed tool_call id at index $idx."
                                    )
                                )
                            )
                        )
                        return@suspendCancellableCoroutine
                    }
                    if (tcName.isBlank()) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.INVALID_RESPONSE,
                                        "Incomplete streamed tool_call missing function name at index $idx."
                                    )
                                )
                            )
                        )
                        return@suspendCancellableCoroutine
                    }
                    if (!acc.sawArgumentsField || tcArgs.isBlank()) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.INVALID_RESPONSE,
                                        "Streamed tool_call '$tcName' is missing required JSON arguments at index $idx."
                                    )
                                )
                            )
                        )
                        return@suspendCancellableCoroutine
                    }
                    assembledToolCalls.add(ToolCallSpec(id = tcId, name = tcName, argumentsJson = tcArgs))
                }

                val completionValidationError = validateToolCallCompletionState(
                    finishReason = finishReason,
                    toolCalls = assembledToolCalls
                )
                if (completionValidationError != null) {
                    cont.resume(StreamHttpOutcome.Completed(ModelResult.Failure(completionValidationError)))
                    return@suspendCancellableCoroutine
                }

                cont.resume(
                    StreamHttpOutcome.Completed(
                        ModelResult.Success(
                            assistantText = textBuilder.toString().ifEmpty { null },
                            toolCalls = assembledToolCalls,
                            usage = usage,
                            finishReason = finishReason
                        )
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: SocketTimeoutException) {
                if (cont.isActive) {
                    cont.resume(
                        StreamHttpOutcome.Completed(
                            ModelResult.Failure(
                                ModelError(
                                    ModelErrorType.TIMEOUT,
                                    "Streaming HTTP request timed out after ${timeoutMs}ms.",
                                    retryable = !emittedAnyOutput
                                )
                            )
                        )
                    )
                }
            } catch (_: SSLException) {
                if (cont.isActive) {
                    cont.resume(
                        StreamHttpOutcome.Completed(
                            ModelResult.Failure(
                                ModelError(ModelErrorType.NETWORK_ERROR, "TLS handshake or certificate verification failed.")
                            )
                        )
                    )
                }
            } catch (e: IOException) {
                if (cont.isActive) {
                    val revokedReason = if (permit?.state == CloudRequestPermitState.CANCELLED) {
                        permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_DURING_STREAM"
                    } else {
                        null
                    }
                    if (revokedReason != null) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.AUTHORIZATION_REVOKED,
                                        "Streaming cloud request cancelled due to authorization revocation: $revokedReason",
                                        retryable = false
                                    )
                                )
                            )
                        )
                    } else {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.NETWORK_ERROR,
                                        "Streaming network I/O error: ${sanitizeErrorMessage(e.message)}",
                                        retryable = !emittedAnyOutput
                                    )
                                )
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    val revokedReason = if (permit?.state == CloudRequestPermitState.CANCELLED || permit?.isStillValid() == false) {
                        permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_DURING_STREAM"
                    } else {
                        null
                    }
                    if (revokedReason != null) {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(
                                        ModelErrorType.AUTHORIZATION_REVOKED,
                                        "Streaming cloud request cancelled due to authorization revocation: $revokedReason",
                                        retryable = false
                                    )
                                )
                            )
                        )
                    } else {
                        cont.resume(
                            StreamHttpOutcome.Completed(
                                ModelResult.Failure(
                                    ModelError(ModelErrorType.PROVIDER_ERROR, "Unexpected streaming client failure: ${e::class.simpleName}")
                                )
                            )
                        )
                    }
                }
            } finally {
                permit?.completeOrRelease()
                activeConnections.remove(conn)
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun readBoundedBody(stream: java.io.InputStream?): String =
        stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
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

    private fun isStreamUnsupportedError(responseBody: String): Boolean {
        val lower = extractProviderErrorMessage(responseBody).lowercase()
        return lower.contains("stream") && (
            lower.contains("unsupported") ||
                lower.contains("not support") ||
                lower.contains("does not support") ||
                lower.contains("disabled") ||
                lower.contains("invalid")
            )
    }

    private suspend fun executeHttpPost(
        url: String,
        apiKey: String,
        bodyJson: String,
        timeoutMs: Long,
        cloudSendRecheck: (() -> String?)?,
        permitSpec: PermitRequestSpec? = null
    ): HttpOutcome = withContext(Dispatchers.IO) {
        preRequestAuthorizationGate?.invoke()?.let { denialReason ->
            return@withContext HttpOutcome.TransportError(
                ModelError(
                    type = ModelErrorType.AUTHORIZATION_REVOKED,
                    message = "Cloud model request blocked by live policy: $denialReason",
                    retryable = false
                )
            )
        }

        var permit: CloudRequestPermit? = null
        val effectivePolicy = permitSpec?.policy ?: routingPolicy
        val effectiveHooks = permitSpec?.testHooks ?: dispatchTestHooks
        if (permitSpec != null && effectivePolicy != null) {
            effectiveHooks?.onAfterInitialCheckBeforeRegister?.invoke()
            when (
                val res = effectivePolicy.acquireRequestPermit(
                    taskAuth = permitSpec.taskAuth,
                    requestOrigin = permitSpec.requestOrigin,
                    expectedProviderFingerprint = providerFingerprint
                )
            ) {
                is CloudRequestPermitResult.Denied -> {
                    return@withContext HttpOutcome.TransportError(
                        ModelError(
                            type = if (res.decision.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                            message = "Cloud model request blocked before registration: ${res.decision.reasonCode}",
                            retryable = false
                        )
                    )
                }
                is CloudRequestPermitResult.Granted -> {
                    permit = res.permit
                }
            }
        }

        val conn = try {
            (URL(url).openConnection() as HttpURLConnection)
        } catch (t: Throwable) {
            permit?.completeOrRelease()
            return@withContext HttpOutcome.TransportError(
                ModelError(ModelErrorType.NETWORK_ERROR, "Failed to prepare HTTP connection: ${t.javaClass.simpleName}")
            )
        }
        if (url.startsWith("https://") && conn !is HttpsURLConnection) {
            permit?.completeOrRelease()
            return@withContext HttpOutcome.TransportError(
                ModelError(ModelErrorType.NETWORK_ERROR, "Expected HttpsURLConnection for HTTPS endpoint.")
            )
        }
        activeConnections.add(conn)
        permit?.attachCancelAction { runCatching { conn.disconnect() } }

        suspendCancellableCoroutine<HttpOutcome> { cont ->
            cont.invokeOnCancellation {
                permit?.cancel("COROUTINE_CANCELLED")
                runCatching { conn.disconnect() }
            }

            try {
                // CRITICAL SECURITY SETTING: Never auto-follow HTTP redirects!
                // Configure HTTP properties in memory BEFORE linearized network send!
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.connectTimeout = timeoutMs.toInt()
                conn.readTimeout = timeoutMs.toInt()
                conn.doOutput = true
                conn.useCaches = false
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $apiKey")

                if (permit != null) {
                    effectiveHooks?.onAfterPermitRegisteredBeforeSend?.invoke(permit)
                    effectiveHooks?.onBeforeEnterNetworkSend?.invoke(permit)
                    if (!permit.tryEnterNetworkSend()) {
                        val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED"
                        if (cont.isActive) {
                            cont.resume(
                                HttpOutcome.TransportError(
                                    ModelError(
                                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                                        message = "Cloud model request blocked before send: $reason",
                                        retryable = false
                                    )
                                )
                            )
                        }
                        return@suspendCancellableCoroutine
                    }
                    effectiveHooks?.onAfterEnterNetworkSend?.invoke(permit)
                } else {
                    preRequestAuthorizationGate?.invoke()?.let { denialReason ->
                        if (cont.isActive) {
                            cont.resume(
                                HttpOutcome.TransportError(
                                    ModelError(
                                        type = ModelErrorType.AUTHORIZATION_REVOKED,
                                        message = "Cloud model request blocked by live policy: $denialReason",
                                        retryable = false
                                    )
                                )
                            )
                        }
                        return@suspendCancellableCoroutine
                    }
                }

                val body = bodyJson.toByteArray(Charsets.UTF_8)
                sendDenial(permit, cloudSendRecheck)?.let { error ->
                    if (cont.isActive) cont.resume(HttpOutcome.TransportError(error))
                    return@suspendCancellableCoroutine
                }
                if (!cont.isActive) return@suspendCancellableCoroutine
                conn.outputStream.use { out ->
                    val denial = sendDenial(permit, cloudSendRecheck)
                    if (denial != null || !cont.isActive) {
                        runCatching { conn.disconnect() }
                        if (denial != null && cont.isActive) cont.resume(HttpOutcome.TransportError(denial))
                        return@suspendCancellableCoroutine
                    }
                    out.write(body)
                }

                val status = conn.responseCode
                if (status in 300..399) {
                    if (cont.isActive) {
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(
                                    type = ModelErrorType.NETWORK_ERROR,
                                    message = "HTTP redirect (HTTP $status) rejected to prevent forwarding credentials or private requests to an unverified endpoint.",
                                    httpStatus = status,
                                    retryable = false
                                )
                            )
                        )
                    }
                    return@suspendCancellableCoroutine
                }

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
                    if (permit != null && (permit.state == CloudRequestPermitState.CANCELLED || !permit.isStillValid())) {
                        val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_DURING_REQUEST"
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(
                                    type = ModelErrorType.AUTHORIZATION_REVOKED,
                                    message = "Cloud HTTP request aborted due to authorization change: $reason",
                                    retryable = false
                                )
                            )
                        )
                    } else {
                        cont.resume(HttpOutcome.HttpResponse(status, respBody))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SocketTimeoutException) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.TIMEOUT, "HTTP request timed out after ${timeoutMs}ms.", retryable = true)
                        )
                    )
                }
            } catch (_: SSLException) {
                if (cont.isActive) {
                    cont.resume(
                        HttpOutcome.TransportError(
                            ModelError(ModelErrorType.NETWORK_ERROR, "TLS handshake or certificate verification failed.")
                        )
                    )
                }
            } catch (e: IOException) {
                if (cont.isActive) {
                    if (permit?.state == CloudRequestPermitState.CANCELLED) {
                        val reason = permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_DURING_REQUEST"
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(ModelErrorType.AUTHORIZATION_REVOKED, "Cloud HTTP request cancelled: $reason", retryable = false)
                            )
                        )
                    } else {
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(ModelErrorType.NETWORK_ERROR, "Network I/O error: ${sanitizeErrorMessage(e.message)}", retryable = true)
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    val revokedReason = if (permit?.state == CloudRequestPermitState.CANCELLED || permit?.isStillValid() == false) {
                        permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_DURING_REQUEST"
                    } else {
                        null
                    }
                    if (revokedReason != null) {
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(ModelErrorType.AUTHORIZATION_REVOKED, "Cloud HTTP request cancelled: $revokedReason", retryable = false)
                            )
                        )
                    } else {
                        cont.resume(
                            HttpOutcome.TransportError(
                                ModelError(ModelErrorType.PROVIDER_ERROR, "Unexpected HTTP client failure: ${e::class.simpleName}")
                            )
                        )
                    }
                }
            } finally {
                permit?.completeOrRelease()
                activeConnections.remove(conn)
                runCatching { conn.disconnect() }
            }
        }
    }

    private fun parseCompletionResponse(
        statusCode: Int,
        responseBody: String,
        toolsWereRequested: Boolean
    ): ModelResult {
        if (statusCode in 300..399) {
            return ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.NETWORK_ERROR,
                    message = "HTTP redirect (HTTP $statusCode) rejected.",
                    httpStatus = statusCode,
                    retryable = false
                )
            )
        }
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

        val finishReason = (firstChoice["finish_reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val contentElem = messageObj["content"]
        val assistantText = (contentElem as? JsonPrimitive)?.takeIf { it.isString }?.content

        val toolCalls = mutableListOf<ToolCallSpec>()
        val seenIdsInTurn = mutableSetOf<String>()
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
                val typeElem = tcObj["type"]
                if (typeElem != null && typeElem !is JsonNull) {
                    val typeVal = (typeElem as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (typeVal != "function") {
                        return ModelResult.Failure(
                            ModelError(ModelErrorType.INVALID_RESPONSE, "Unsupported tool_call type '$typeVal' in response.")
                        )
                    }
                }
                val id = (tcObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing string 'id'."))
                if (id.isBlank() || !seenIdsInTurn.add(id)) {
                    return ModelResult.Failure(
                        ModelError(ModelErrorType.INVALID_RESPONSE, "Duplicate or blank tool_call id '$id' in provider response.")
                    )
                }
                val fnObj = tcObj["function"] as? JsonObject
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing object 'function'."))
                val name = (fnObj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                    ?: return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call missing string 'function.name'."))
                if (name.isBlank()) {
                    return ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call has blank 'function.name'."))
                }
                val argsElem = fnObj["arguments"]
                val argsJson = when (argsElem) {
                    is JsonPrimitive -> if (argsElem.isString && argsElem.content.isNotBlank()) {
                        argsElem.content
                    } else {
                        return ModelResult.Failure(
                            ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call 'function.arguments' must be a non-empty JSON object string.")
                        )
                    }
                    is JsonObject -> json.encodeToString(JsonObject.serializer(), argsElem)
                    else -> return ModelResult.Failure(
                        ModelError(ModelErrorType.INVALID_RESPONSE, "tool_call '$name' is missing required 'function.arguments'.")
                    )
                }
                toolCalls.add(ToolCallSpec(id = id, name = name, argumentsJson = argsJson))
            }
        }

        val completionValidationError = validateToolCallCompletionState(
            finishReason = finishReason,
            toolCalls = toolCalls
        )
        if (completionValidationError != null) {
            return ModelResult.Failure(completionValidationError)
        }

        val usageObj = root["usage"] as? JsonObject
        val usage = usageObj?.let {
            TokenUsage(
                promptTokens = (it["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
                completionTokens = (it["completion_tokens"] as? JsonPrimitive)?.intOrNull,
                totalTokens = (it["total_tokens"] as? JsonPrimitive)?.intOrNull
            )
        }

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
        val msg = raw?.trim().orEmpty().take(180)
        // Defense in depth: scrub Bearer tokens, sk- keys, and auth headers if any upstream echoes them
        return msg
            .replace(Regex("Bearer\\s+[A-Za-z0-9._-]+", RegexOption.IGNORE_CASE), "Bearer <redacted>")
            .replace(Regex("(api[_-]?key|x-api-key|authorization)\\s*[:=]\\s*[^\\s,;\"']+", RegexOption.IGNORE_CASE), "$1=<redacted>")
            .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "<redacted-key>")
            .ifBlank { "Unknown provider error" }
    }

    /**
     * Strict Phase 3.5 Section 2.1 validation shared across BOTH streaming and non-streaming completions:
     * - Tool calls are ONLY permitted under explicit supported tool-call finish reasons (`tool_calls`, `function_call`).
     * - Rejects `length`, `content_filter`, null/blank, `stop`, unknown, or contradictory finish reasons.
     * - Rejects missing/blank/non-object JSON arguments on every tool call.
     */
    private fun validateToolCallCompletionState(
        finishReason: String?,
        toolCalls: List<ToolCallSpec>
    ): ModelError? {
        val normalizedFinish = finishReason?.trim()?.lowercase()
        if (toolCalls.isNotEmpty()) {
            if (normalizedFinish == null || normalizedFinish !in ALLOWED_TOOL_CALL_FINISH_REASONS) {
                return ModelError(
                    type = ModelErrorType.INVALID_RESPONSE,
                    message = "Refused to dispatch tool_calls under unsupported or abnormal finish_reason='${finishReason ?: "null"}'."
                )
            }
            for (tc in toolCalls) {
                if (tc.argumentsJson.isBlank()) {
                    return ModelError(
                        type = ModelErrorType.INVALID_RESPONSE,
                        message = "Tool call '${tc.name}' has blank arguments."
                    )
                }
                val parsed = runCatching { json.parseToJsonElement(tc.argumentsJson) }.getOrNull()
                if (parsed !is JsonObject) {
                    return ModelError(
                        type = ModelErrorType.INVALID_RESPONSE,
                        message = "Tool call '${tc.name}' arguments must be a complete JSON object."
                    )
                }
            }
        } else if (normalizedFinish in ALLOWED_TOOL_CALL_FINISH_REASONS) {
            return ModelError(
                type = ModelErrorType.INVALID_RESPONSE,
                message = "Contradictory provider response: finish_reason='$finishReason' with zero tool_calls."
            )
        }
        return null
    }

    companion object {
        private const val MAX_HTTP_RESPONSE_CHARS = 512_000
        private const val MAX_TOOL_CALL_INDEX = 64
        private val ALLOWED_TOOL_CALL_FINISH_REASONS = setOf("tool_calls", "function_call")
    }
}
