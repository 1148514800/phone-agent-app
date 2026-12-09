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
    @Transient val oneTimeMemoryScoped: Boolean = false
)

data class ModelToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject
)

data class ModelRequest(
    val messages: List<ModelMessage>,
    val tools: List<ModelToolDefinition>,
    val maxOutputTokens: Int = 1024,
    val timeoutMs: Long = 30_000L
)

@Serializable
data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null
)

enum class ModelErrorType {
    NETWORK_ERROR,
    AUTH_ERROR,
    RATE_LIMITED,
    TIMEOUT,
    CANCELLED,
    INVALID_RESPONSE,
    TOOL_CALLING_UNSUPPORTED,
    PROVIDER_ERROR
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

    suspend fun complete(request: ModelRequest): ModelResult

    /**
     * Optional streaming completion interface (Phase 3.4 Section 3).
     * Defaults to non-streaming [complete] for full backward compatibility.
     */
    suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult = complete(request)

    suspend fun testConnection(): ConnectionTestReport
}
