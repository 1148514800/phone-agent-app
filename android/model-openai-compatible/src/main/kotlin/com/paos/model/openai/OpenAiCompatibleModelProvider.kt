package com.paos.model.openai

import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudRequestPermit
import com.paos.agent.core.CloudRequestPermitResult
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
import com.paos.protocol.sha256Utf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
    // Both values depend solely on immutable constructor fields. A copy, including a provider
    // switch, gets its own cache. Delegates are not serialized into the persisted config.
    private val canonicalUrl by lazy { EndpointUrlNormalizer.normalize(baseUrl) }
    private val fingerprint by lazy { sha256Utf8("${providerName.trim()}|$canonicalUrl|${modelId.trim()}").take(24) }

    fun normalizedBaseUrl(): String = canonicalUrl

    /**
     * Stable provider fingerprint binding providerName + canonical baseUrl (case-preserving path) + modelId.
     * Changing any of these produces a distinct fingerprint, isolating sessions and cloud egress grants.
     */
    fun computeFingerprint(): String = fingerprint

    fun hostLabel(): String = runCatching {
        URI(canonicalUrl).host ?: canonicalUrl
    }.getOrDefault(canonicalUrl)

    private val endpointError by lazy { checkEndpoint() }
    fun validateEndpointSecurity(): String? = endpointError

    private fun checkEndpoint(): String? {
        val rawTrimmed = baseUrl.trim()
        if (rawTrimmed.isBlank()) return "API Base URL must not be blank."
        val uri = runCatching { URI(rawTrimmed) }.getOrNull() ?: return "API Base URL is not a valid URI."
        if (uri.rawUserInfo != null) return "API Base URL must not contain embedded user credentials."
        if (uri.rawFragment != null) return "API Base URL must not contain a URI fragment."
        if (uri.rawQuery != null) return "API Base URL must not contain query parameters."
        val scheme = uri.scheme?.lowercase() ?: return "API Base URL missing scheme (https:// required)."
        val host = uri.host?.lowercase() ?: return "API Base URL missing host."

        if (uri.port == 0 || uri.port > 65535) return "API Base URL port must be between 1 and 65535."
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

    private val activeRequests = CopyOnWriteArrayList<() -> Unit>()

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
        for (cancel in activeRequests) cancel()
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
        permitSpec: PermitRequestSpec?,
        onTextDelta: ((String) -> Unit)? = null
    ): ModelResult {
        val secError = config.validateEndpointSecurity()
        if (secError != null) {
            return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, secError))
        }
        // Image egress is always a single foreground dispatch, never a probe, SSE or fallback.
        if (request.image != null && (permitSpec == null ||
                permitSpec.requestOrigin != ModelRequestOrigin.FOREGROUND_CHAT ||
                (permitSpec.policy ?: routingPolicy) == null || onTextDelta != null ||
                !config.normalizedBaseUrl().startsWith("https://") || !request.isImageOnly()
            )) return revoked("Image authorization required")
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

        val stream = onTextDelta?.takeIf { config.streamingEnabled }
        // Only explicit rejection of stream=true before any output allows a single fallback.
        // Re-enter the entire authorization path to acquire a fresh permit and credentials.
        return executeHttpPost(request, apiKey, permitSpec, stream) ?: completeInternal(request, permitSpec)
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
        return completeInternal(request = request, permitSpec = null, onTextDelta = onTextDelta)
    }

    override suspend fun completeStreamWithPermit(
        request: ModelRequest,
        taskAuth: TaskAuthorizationHandle,
        requestOrigin: ModelRequestOrigin,
        onTextDelta: (String) -> Unit,
        policy: ModelRoutingPolicy?,
        testHooks: CloudDispatchTestHooks?
    ): ModelResult {
        return completeInternal(
            request = request,
            permitSpec = PermitRequestSpec(taskAuth, requestOrigin, policy ?: routingPolicy, testHooks ?: dispatchTestHooks),
            onTextDelta = onTextDelta
        )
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
                val validToolCall = probeRes.toolCalls.singleOrNull { tc ->
                    tc.id.isNotBlank() && tc.name == "paos_capability_probe" &&
                        json.parseToJsonElement(tc.argumentsJson) == buildJsonObject { put("ping", "ok") }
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

    // Generated serializers write fixed fields directly, avoiding a second object tree
    // for each dispatch. The JSON configuration includes defaults and omits Kotlin nulls.
    // An explicit JsonNull below preserves content:null on assistant tool calls.
    @Serializable
    private class ChatPayload(
        val model: String,
        val messages: List<Message>,
        @SerialName("max_tokens") val maxTokens: Int,
        val stream: Boolean?,
        val tools: List<Tool>?,
        @SerialName("tool_choice") val toolChoice: String?
    )

    @Serializable
    private class Message(
        val role: String,
        val content: JsonElement,
        @SerialName("tool_calls") val toolCalls: List<Call>?,
        @SerialName("tool_call_id") val toolCallId: String?,
        val name: String?
    )

    @Serializable
    private class Call(val id: String, val type: String = "function", val function: CallArguments)

    @Serializable
    private class CallArguments(val name: String, val arguments: String)

    @Serializable
    private class Tool(val type: String = "function", val function: ToolDefinition)

    @Serializable
    private class ToolDefinition(val name: String, val description: String, val parameters: JsonObject)

    private fun ModelRequest.isImageOnly(): Boolean =
        tools.isEmpty() && cloudSendRecheck != null && messages.singleOrNull()?.let {
            it.role == ChatRole.USER && !it.content.isNullOrBlank() && it.toolCalls.isEmpty()
        } == true

    internal fun buildChatCompletionsPayload(request: ModelRequest, stream: Boolean = false): String {
        val image = request.image
        require(image == null || (!stream && request.isImageOnly()))
        val messages = request.messages.map { msg ->
            val toolMessage = msg.role == ChatRole.TOOL
            Message(
                role = msg.role.name.lowercase(),
                content = when {
                    image != null -> JsonArray(listOf(
                        buildJsonObject { put("type", "text"); put("text", msg.content) },
                        buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject {
                                put("url", "data:image/jpeg;base64,${image.takeBase64()}")
                            })
                        }
                    ))
                    msg.content != null -> JsonPrimitive(msg.content)
                    msg.toolCalls.isNotEmpty() -> JsonNull
                    else -> JsonPrimitive("")
                },
                toolCalls = if (msg.role == ChatRole.ASSISTANT && msg.toolCalls.isNotEmpty()) {
                    msg.toolCalls.map { Call(it.id, function = CallArguments(it.name, it.argumentsJson)) }
                } else null,
                toolCallId = if (toolMessage) msg.toolCallId else null,
                name = if (toolMessage) msg.toolName else null
            )
        }
        val tools = request.tools.takeIf { it.isNotEmpty() }?.map {
            Tool(function = ToolDefinition(it.name, it.description, it.parametersSchema))
        }
        val payload = ChatPayload(
            model = modelId,
            messages = messages,
            maxTokens = request.maxOutputTokens.coerceAtMost(config.maxOutputTokens).coerceAtLeast(1),
            stream = if (stream) true else null,
            tools = tools,
            toolChoice = if (tools != null) "auto" else null
        )
        return json.encodeToString(ChatPayload.serializer(), payload)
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

    private class StreamingToolCallAccumulator {
        var id = ""
        val nameBuilder = StringBuilder()
        val argsBuilder = StringBuilder()
    }

    /** A null result requests one fresh, non-streaming dispatch after a pre-output rejection. */
    private suspend fun executeHttpPost(
        request: ModelRequest,
        apiKey: String,
        permitSpec: PermitRequestSpec?,
        onTextDelta: ((String) -> Unit)?
    ): ModelResult? = withContext(Dispatchers.IO) {
        val streaming = onTextDelta != null
        val payload = buildChatCompletionsPayload(request, stream = streaming).toByteArray()
        val timeout = minOf(request.timeoutMs, config.timeoutMs).coerceIn(500L, Int.MAX_VALUE.toLong()).toInt()
        liveDenial()?.let { return@withContext it }

        val hooks = permitSpec?.testHooks ?: dispatchTestHooks
        val policy = permitSpec?.policy ?: routingPolicy
        val permit = if (permitSpec != null && policy != null) {
            hooks?.onAfterInitialCheckBeforeRegister?.invoke()
            when (val res = policy.acquireRequestPermit(permitSpec.taskAuth, permitSpec.requestOrigin, providerFingerprint)) {
                is CloudRequestPermitResult.Denied -> return@withContext ModelResult.Failure(
                    ModelError(
                        if (res.decision.revoked) ModelErrorType.AUTHORIZATION_REVOKED else ModelErrorType.POLICY_BLOCKED,
                        "Cloud model request blocked before registration: ${res.decision.reasonCode}"
                    )
                )
                is CloudRequestPermitResult.Granted -> res.permit
            }
        } else null

        try {
            val url = URL(buildCompletionsUrl())
            val conn = url.openConnection() as HttpURLConnection
            if (url.protocol == "https" && conn !is HttpsURLConnection) {
                return@withContext ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, "Expected HTTPS connection."))
            }
            awaitHttp(conn, permit) { active ->
                val response = ResponseReader(permit, active, onTextDelta, request.tools.isNotEmpty())
                try {
                    conn.instanceFollowRedirects = false
                    conn.requestMethod = "POST"
                    conn.connectTimeout = timeout
                    conn.readTimeout = timeout
                    conn.doOutput = true
                    conn.useCaches = false
                    if (request.image != null) conn.setFixedLengthStreamingMode(payload.size)
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setRequestProperty("Accept", if (streaming) "text/event-stream, application/json" else "application/json")
                    conn.setRequestProperty("Authorization", "Bearer $apiKey")
                    sendRequest(conn, payload, permit, hooks, request.cloudSendRecheck, response)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    response.denial() ?: ModelResult.Failure(when (e) {
                        is SocketTimeoutException -> ModelError(ModelErrorType.TIMEOUT,
                            "HTTP request timed out after ${timeout}ms.", retryable = !response.emitted)
                        is SSLException -> ModelError(ModelErrorType.NETWORK_ERROR, "TLS handshake or certificate verification failed.")
                        is IOException -> ModelError(ModelErrorType.NETWORK_ERROR,
                            "Network I/O error: ${sanitizeErrorMessage(e.message)}", retryable = !response.emitted)
                        else -> ModelError(ModelErrorType.PROVIDER_ERROR, "Unexpected HTTP client failure: ${e.javaClass.simpleName}")
                    })
                }
            }
        } catch (e: IOException) {
            ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, "Failed to prepare HTTP connection: ${e.javaClass.simpleName}"))
        } finally {
            permit?.completeOrRelease()
        }
    }

    // Some HttpURLConnection implementations block disconnect() behind an in-progress read.
    // End delivery immediately. Neither the cancelling thread nor the caller waits for socket cleanup.
    private suspend fun awaitHttp(
        conn: HttpURLConnection,
        permit: CloudRequestPermit?,
        exchange: (active: () -> Boolean) -> ModelResult?
    ): ModelResult? {
        val finished = AtomicBoolean()
        val io = Dispatchers.IO.asExecutor()
        lateinit var abort: () -> Unit
        try {
            return suspendCancellableCoroutine { cont ->
                abort = {
                    if (finished.compareAndSet(false, true)) {
                        io.execute { runCatching { conn.disconnect() } }
                        cont.resume(revoked(permit?.denialOrCancelReason ?: "REQUEST_CANCELLED"))
                    }
                }
                activeRequests.add(abort)
                permit?.attachCancelAction(abort)
                cont.invokeOnCancellation {
                    permit?.cancel("COROUTINE_CANCELLED")
                    abort()
                }
                io.execute {
                    if (finished.get()) return@execute
                    val result = runCatching { exchange { cont.isActive && !finished.get() } }
                    if (finished.compareAndSet(false, true)) {
                        runCatching { conn.disconnect() }
                        cont.resumeWith(result)
                    }
                }
            }
        } finally {
            activeRequests.remove(abort)
        }
    }

    private fun revoked(reason: String) = ModelResult.Failure(
        ModelError(ModelErrorType.AUTHORIZATION_REVOKED, "Cloud request blocked by live policy: $reason")
    )

    private fun liveDenial() = runCatching { preRequestAuthorizationGate?.invoke() }
        .getOrElse { "CLOUD_POLICY_CHECK_FAILED" }?.let(::revoked)

    private fun sendRequest(
        conn: HttpURLConnection,
        body: ByteArray,
        permit: CloudRequestPermit?,
        hooks: CloudDispatchTestHooks?,
        recheck: (() -> String?)?,
        response: ResponseReader
    ): ModelResult? {
        if (permit != null) {
            hooks?.onAfterPermitRegisteredBeforeSend?.invoke(permit)
            hooks?.onBeforeEnterNetworkSend?.invoke(permit)
            if (!permit.tryEnterNetworkSend()) return revoked(permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED_OR_CHANGED")
            hooks?.onAfterEnterNetworkSend?.invoke(permit)
        }
        // Payload disclosure and routing are independently revocable, including during DNS/TLS setup.
        fun sendDenial(): ModelResult.Failure? {
            if (!response.active()) return revoked("COROUTINE_CANCELLED")
            if (!runCatching { recheck?.invoke() == null }.getOrDefault(false)) {
                return revoked("Cloud data authorization revoked before send.")
            }
            return response.denial()
        }

        sendDenial()?.let { return it }
        conn.outputStream.use { out ->
            sendDenial()?.let {
                runCatching { conn.disconnect() }
                return it
            }
            out.write(body)
        }
        return response.read(conn)
    }

    /** Per-dispatch state. Check again after blocking reads before delivering text or a tool result. */
    private inner class ResponseReader(
        val permit: CloudRequestPermit?,
        val active: () -> Boolean,
        val onTextDelta: ((String) -> Unit)?,
        val toolsRequested: Boolean
    ) {
        var emitted = false

        fun denial(): ModelResult.Failure? {
            if (!active()) return revoked("COROUTINE_CANCELLED")
            liveDenial()?.let { return it }
            if (permit?.isStillValid() == false) return revoked(permit.denialOrCancelReason ?: "CLOUD_AUTH_REVOKED")
            return if (active()) null else revoked("COROUTINE_CANCELLED")
        }

        fun read(conn: HttpURLConnection): ModelResult? {
            val status = conn.responseCode
            denial()?.let { return it }
            if (status in 300..399) return parseCompletionResponse(status, "", toolsRequested)
            if (status !in 200..299) {
                val body = conn.errorStream?.boundedReader()?.use { it.readText() }.orEmpty()
                denial()?.let { return it }
                if (onTextDelta != null && status in listOf(400, 404, 422) && isStreamUnsupportedError(body)) return null
                return parseCompletionResponse(status, body, toolsRequested)
            }
            val type = conn.contentType.orEmpty().lowercase()
            val result = conn.inputStream.boundedReader().use { reader ->
                if (onTextDelta == null || ("application/json" in type && "text/event-stream" !in type)) {
                    readJson(reader.readText())
                } else readStream(reader, onTextDelta)
            }
            return denial() ?: result
        }

        private fun readJson(body: String): ModelResult {
            val result = parseCompletionResponse(200, body, toolsRequested)
            denial()?.let { return it }
            if (onTextDelta != null && result is ModelResult.Success && result.toolCalls.isEmpty()) {
                result.assistantText?.takeIf { it.isNotEmpty() }?.let {
                    emitted = true
                    onTextDelta(it)
                }
            }
            return result
        }

        private fun readStream(reader: java.io.BufferedReader, publish: (String) -> Unit): ModelResult {
            val text = StringBuilder()
            val calls = sortedMapOf<Int, StreamingToolCallAccumulator>()
            var finish: String? = null
            var usage: TokenUsage? = null
            var done = false
            var sawChunk = false

            while (true) {
                denial()?.let { return it }
                val line = reader.readLine()?.trim() ?: break
                denial()?.let { return it }
                if (!sawChunk && line.startsWith("{")) return readJson(line + "\n" + reader.readText())
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") {
                    done = true
                    break
                }
                sawChunk = true
                val chunk = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull()
                    ?: return invalid("Malformed JSON chunk in SSE stream.")
                chunk.providerFailure()?.let { return it }
                usage = chunk.tokenUsage() ?: usage
                val choices = chunk["choices"].nonNull() ?: continue
                if (choices !is JsonArray) return invalid("Invalid streaming choices.")
                if (choices.isEmpty()) continue // Final usage-only event.
                val choice = choices.onlyChoice() ?: return invalid("Expected a single choice at index 0.")
                val reason = choice["finish_reason"].nonNull()
                val delta = choice["delta"].nonNull()
                if (finish != null && (reason != null || (delta != null && (delta !is JsonObject || delta.isNotEmpty())))) {
                    return invalid("Unexpected choice after finish_reason.")
                }
                if (reason != null) finish = reason.stringValue() ?: return invalid("Invalid finish_reason.")
                if (delta == null) continue
                if (delta !is JsonObject) return invalid("Invalid streaming delta.")
                // Never expose hidden reasoning fields.
                delta["content"].stringValue()?.takeIf { it.isNotEmpty() }?.let {
                    denial()?.let { failure -> return failure }
                    emitted = true
                    text.append(it)
                    publish(it)
                }
                val parts = delta["tool_calls"].nonNull() ?: continue
                if (parts !is JsonArray) return invalid("Streamed tool_calls must be an array.")
                for (part in parts) {
                    emitted = true
                    if (part !is JsonObject) return invalid("Invalid tool_call delta.")
                    val index = (part["index"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    if (index == null || index !in 0..MAX_TOOL_CALL_INDEX) return invalid("Invalid tool_call index.")
                    if (!calls.getOrPut(index) { StreamingToolCallAccumulator() }.append(part)) {
                        return invalid("Malformed or conflicting tool_call delta at index $index.")
                    }
                }
            }
            if (!sawChunk && done) return invalid("Empty SSE stream.")
            if (!done && finish == null) return ModelResult.Failure(ModelError(
                ModelErrorType.NETWORK_ERROR, "SSE stream ended unexpectedly before completion.", retryable = !emitted
            ))
            val ids = mutableSetOf<String>()
            val tools = calls.map { (index, call) ->
                val name = call.nameBuilder.toString().trim()
                if (call.id.isBlank() || !ids.add(call.id) || name.isEmpty() || call.argsBuilder.isBlank()) {
                    return invalid("Incomplete or duplicate streamed tool_call at index $index.")
                }
                ToolCallSpec(call.id, name, call.argsBuilder.toString())
            }
            validateToolCallCompletionState(finish, tools)?.let { return ModelResult.Failure(it) }
            return ModelResult.Success(text.toString().ifEmpty { null }, tools, usage, finish)
        }
    }

    private fun StreamingToolCallAccumulator.append(part: JsonObject): Boolean {
        part["type"].nonNull()?.let { if (it.stringValue() != "function") return false }
        part["id"].nonNull()?.let {
            val next = it.stringValue()?.trim() ?: return false
            if (next.isNotEmpty()) {
                if (id.isNotEmpty() && id != next) return false
                id = next
            }
        }
        val function = part["function"].nonNull() ?: return true
        if (function !is JsonObject) return false
        function["name"].nonNull()?.let {
            val name = it.stringValue() ?: return false
            if (name.isNotEmpty() && argsBuilder.isNotEmpty()) return false
            nameBuilder.append(name)
        }
        function["arguments"].nonNull()?.let { argsBuilder.append(it.stringValue() ?: return false) }
        return true
    }

    private fun JsonElement?.nonNull() = this?.takeUnless { it is JsonNull }
    private fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun invalid(message: String) = ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, message))

    // Requests never ask for multiple alternatives. Never merge or arbitrarily select tool calls.
    private fun JsonArray.onlyChoice(): JsonObject? {
        val choice = singleOrNull() as? JsonObject ?: return null
        val index = choice["index"].nonNull()
        return choice.takeIf { index == null || index == JsonPrimitive(0) }
    }

    private fun JsonObject.providerFailure(): ModelResult.Failure? {
        val error = this["error"].nonNull() ?: return null
        if (error !is JsonObject) return invalid("Malformed provider error.")
        val message = sanitizeErrorMessage(error["message"].stringValue())
        return ModelResult.Failure(ModelError(ModelErrorType.PROVIDER_ERROR, "Provider error: $message"))
    }

    private fun JsonObject.tokenUsage() = (get("usage") as? JsonObject)?.let {
        TokenUsage(
            promptTokens = (it["prompt_tokens"] as? JsonPrimitive)?.intOrNull,
            completionTokens = (it["completion_tokens"] as? JsonPrimitive)?.intOrNull,
            totalTokens = (it["total_tokens"] as? JsonPrimitive)?.intOrNull
        )
    }

    // Bound the reader itself so even one unterminated SSE line cannot grow without limit.
    private fun java.io.InputStream.boundedReader() = object : java.io.FilterReader(reader(Charsets.UTF_8)) {
        private var remaining = MAX_HTTP_RESPONSE_CHARS
        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, minOf(length, remaining + 1))
            if (count > remaining) throw IOException("HTTP response exceeded maximum allowed size ($MAX_HTTP_RESPONSE_CHARS chars)")
            if (count > 0) remaining -= count
            return count
        }
    }.buffered()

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

        val root = runCatching { json.parseToJsonElement(responseBody) as? JsonObject }.getOrNull()
            ?: return invalid("Provider returned malformed JSON.")
        root.providerFailure()?.let { return it }
        val choice = (root["choices"] as? JsonArray)?.onlyChoice()
            ?: return invalid("Expected a single choice at index 0.")
        val message = choice["message"] as? JsonObject ?: return invalid("Missing assistant message.")
        val finish = choice["finish_reason"].nonNull()?.let {
            it.stringValue() ?: return invalid("Invalid finish_reason.")
        }
        val calls = mutableListOf<ToolCallSpec>()
        val ids = mutableSetOf<String>()
        message["tool_calls"].nonNull()?.let { raw ->
            if (raw !is JsonArray) return invalid("Field 'tool_calls' must be an array.")
            for (call in raw) {
                if (call !is JsonObject) return invalid("Invalid tool_call object.")
                call["type"].nonNull()?.let { if (it.stringValue() != "function") return invalid("Unsupported tool_call type.") }
                val id = call["id"].stringValue()?.trim().orEmpty()
                if (id.isEmpty() || !ids.add(id)) return invalid("Duplicate or blank tool_call id.")
                val fn = call["function"] as? JsonObject ?: return invalid("Missing tool_call function.")
                val name = fn["name"].stringValue()?.trim().orEmpty()
                if (name.isEmpty()) return invalid("Missing tool_call function name.")
                val args = fn["arguments"]
                val arguments = if (args is JsonObject) args.toString() else args.stringValue()
                    ?: return invalid("Missing or invalid function.arguments.")
                calls.add(ToolCallSpec(id, name, arguments))
            }
        }
        validateToolCallCompletionState(finish, calls)?.let { return ModelResult.Failure(it) }
        return ModelResult.Success(message["content"].stringValue(), calls, root.tokenUsage(), finish)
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
