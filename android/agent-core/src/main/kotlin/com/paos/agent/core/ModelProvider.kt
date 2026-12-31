package com.paos.agent.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

@Serializable
enum class ChatRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL
}

@Serializable
data class ToolCallSpec(
    val id: String,
    val name: String,
    val argumentsJson: String
)

@Serializable
data class ModelMessage(
    val role: ChatRole,
    val content: String? = null,
    val toolCalls: List<ToolCallSpec> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    @Transient val providerFingerprint: String? = null,
    @Transient val egressProvenance: Set<CloudEgressGrantKey> = emptySet(),
    @Transient val oneTimeEgressScoped: Boolean = false,
    @Transient val memoryProvenance: Set<String> = emptySet(),
    @Transient val oneTimeMemoryScoped: Boolean = false,
    /** A revoke/regrant must not resurrect an earlier run's derived context. */
    @Transient val grantEpoch: Long? = null
)

data class ModelToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject
)

/** Ephemeral, single-use JPEG. It is deliberately absent from serializable messages and AAP. */
class SingleUseJpeg(jpeg: ByteArray) {
    init {
        require(jpeg.size in 4..(2 * 1024 * 1024) &&
            jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte() &&
            jpeg[jpeg.size - 2] == 0xff.toByte() && jpeg.last() == 0xd9.toByte())
    }
    private val data = java.util.concurrent.atomic.AtomicReference<ByteArray?>(jpeg.copyOf())
    fun takeBase64(): String {
        val bytes = checkNotNull(data.getAndSet(null)) { "Image already consumed" }
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }
    override fun toString() = "SingleUseJpeg(redacted)"
}

data class ModelRequest(
    val messages: List<ModelMessage>,
    val tools: List<ModelToolDefinition>,
    val maxOutputTokens: Int = 1024,
    val timeoutMs: Long = 30_000L,
    val image: SingleUseJpeg? = null,
    /** Revalidate this exact run's data immediately before every network send, including retries. */
    val cloudSendRecheck: (() -> String?)? = null
)

@Serializable
data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null
)

enum class ModelProviderKind {
    CLOUD,
    LOCAL
}

enum class ToolCallingSupport {
    NATIVE,
    STRUCTURED_JSON,
    NONE
}

enum class ModelAvailabilityState {
    READY,
    NOT_CONFIGURED,
    NOT_INSTALLED,
    LOADING,
    INCOMPATIBLE,
    FAILED,
    OFFLINE
}

/**
 * Declares factual runtime capabilities of a [ModelProvider] so [HybridModelRouter] and
 * [AgentRuntime] never assume unsupported features (Phase 3.7 Section 6).
 */
data class ModelCapabilities(
    val kind: ModelProviderKind,
    val supportsStreaming: Boolean,
    val toolCallingSupport: ToolCallingSupport,
    val maxContextTokens: Int,
    val maxOutputTokens: Int,
    val supportsWriteTools: Boolean = (kind == ModelProviderKind.CLOUD),
    val backendName: String = if (kind == ModelProviderKind.CLOUD) "HTTPS/OpenAI" else "On-Device"
)

enum class ModelErrorType {
    NETWORK_ERROR,
    AUTH_ERROR,
    RATE_LIMITED,
    TIMEOUT,
    CANCELLED,
    INVALID_RESPONSE,
    TOOL_CALLING_UNSUPPORTED,
    PROVIDER_ERROR,
    LOCAL_MODEL_ERROR,
    MODEL_NOT_READY,
    OUT_OF_MEMORY,
    UNSUPPORTED_CAPABILITY,
    POLICY_BLOCKED,
    AUTHORIZATION_REVOKED,
    CONTEXT_LIMIT_EXCEEDED
}

data class ModelError(
    val type: ModelErrorType,
    val message: String,
    val httpStatus: Int? = null,
    val retryable: Boolean = false
)

sealed class ModelResult {
    data class Success(
        val assistantText: String?,
        val toolCalls: List<ToolCallSpec>,
        val usage: TokenUsage? = null,
        val finishReason: String? = if (toolCalls.isEmpty()) "stop" else "tool_calls"
    ) : ModelResult()

    data class Failure(val error: ModelError) : ModelResult()
}

data class ConnectionTestReport(
    val networkReachable: Boolean,
    val authValid: Boolean,
    val toolCallingSupported: Boolean,
    val summary: String,
    val error: ModelError? = null
) {
    val fullyReady: Boolean get() = networkReachable && authValid && toolCallingSupported
}

/**
 * Pluggable LLM provider abstraction.
 * Keeps AgentRuntime decoupled from HTTP transport, vendor formats, and credentials.
 */
interface ModelProvider {
    val providerName: String
    val modelId: String
    val providerFingerprint: String
    val endpointHost: String
    val streamingEnabled: Boolean get() = false

    val capabilities: ModelCapabilities
        get() = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = streamingEnabled,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 32_768,
            maxOutputTokens = 1024,
            supportsWriteTools = true,
            backendName = "HTTPS/OpenAI"
        )

    fun availabilityState(): ModelAvailabilityState = ModelAvailabilityState.READY

    suspend fun complete(request: ModelRequest): ModelResult

    /**
     * Optional streaming completion interface (Phase 3.4 Section 3).
     * Defaults to non-streaming [complete] for full backward compatibility.
     */
    suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult = complete(request)

    /** Best-effort immediate cancellation of an in-flight inference/request (Phase 3.7 Section 6). */
    fun cancelActiveRequest() {}

    /** Releases native/network resources when unloaded or lifecycle ends (Phase 3.7 Section 6). */
    fun releaseResources() {}

    suspend fun testConnection(): ConnectionTestReport
}
