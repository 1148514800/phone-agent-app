package com.paos.phoneagent.localmodel

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.LocalStructuredToolCallParser
import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ParsedLocalModelOutput
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolCallingSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Unified [ModelProvider] backed by the real on-device LiteRT-LM runtime via [LocalModelManager].
 *
 * Security & Architecture invariants:
 * - Zero network calls; all inference happens strictly on-device.
 * - Declares [ToolCallingSupport.STRUCTURED_JSON] and `supportsWriteTools = false` in Phase 3.7.
 * - Parses and strictly validates structured tool calls before returning them to [com.paos.agent.core.AgentRuntime],
 *   which then runs [com.paos.agent.core.JsonSchemaValidator] and [com.paos.agent.core.SecureToolExecutor].
 * - Never executes arbitrary model text as commands.
 */
class LiteRtLocalModelProvider(
    private val localModelManager: LocalModelManager
) : ModelProvider {

    override val providerName: String
        get() = localModelManager.status.value.backendName

    override val modelId: String
        get() = localModelManager.status.value.metadata?.displayName ?: "local-not-installed"

    override val providerFingerprint: String
        get() = localModelManager.status.value.metadata?.let { "local:${it.sha256Prefix}" } ?: "local:none"

    override val endpointHost: String = "on-device"

    override val streamingEnabled: Boolean = true

    override val capabilities: ModelCapabilities
        get() {
            val cfg = localModelManager.status.value.config
            return ModelCapabilities(
                kind = ModelProviderKind.LOCAL,
                toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
                supportsStreaming = true,
                supportsWriteTools = false, // Phase 3.7 restricts on-device tool calling to READ_ONLY tools
                maxContextTokens = cfg.maxContextTokens,
                maxOutputTokens = cfg.maxOutputTokens,
                backendName = localModelManager.status.value.backendName
            )
        }

    override fun availabilityState(): ModelAvailabilityState {
        return localModelManager.status.value.toModelAvailabilityState()
    }

    override suspend fun complete(request: ModelRequest): ModelResult {
        return completeStream(request = request, onTextDelta = {})
    }

    override suspend fun completeStream(
        request: ModelRequest,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        val snap = localModelManager.status.value
        if (snap.metadata == null || snap.state == LocalModelState.NOT_INSTALLED) {
            return ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.MODEL_NOT_READY,
                    message = "No local model is installed. Import a .litertlm model in Settings first."
                )
            )
        }
        if (snap.state == LocalModelState.INCOMPATIBLE) {
            return ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.UNSUPPORTED_CAPABILITY,
                    message = snap.errorMessage ?: "Local model is incompatible with this device."
                )
            )
        }

        val (systemPrompt, userPrompt) = buildCompactPrompts(request)
        val hasTools = request.tools.isNotEmpty()
        val effectiveTimeoutMs = request.timeoutMs.coerceIn(10_000L, 120_000L)

        // When tools are offered, buffer the tiny initial prefix so raw JSON tool calls
        // are NOT streamed directly into the chat bubble before parsing.
        val prefixBuffer = StringBuilder()
        var streamModeDecided = !hasTools
        var suppressStreamingForToolJson = false

        return try {
            val genResult = withTimeout(effectiveTimeoutMs) {
                localModelManager.runInference(
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    maxOutputTokens = request.maxOutputTokens.coerceAtMost(snap.config.maxOutputTokens),
                    temperature = if (hasTools) 0.1 else 0.3
                ) { delta ->
                    if (!hasTools) {
                        onTextDelta(delta)
                    } else if (!streamModeDecided) {
                        prefixBuffer.append(delta)
                        val trimmed = prefixBuffer.toString().trimStart()
                        if (trimmed.isNotEmpty()) {
                            if (trimmed.startsWith("{") || trimmed.startsWith("```")) {
                                suppressStreamingForToolJson = true
                                streamModeDecided = true
                            } else if (trimmed.length >= 6 || trimmed.contains('\n')) {
                                suppressStreamingForToolJson = false
                                streamModeDecided = true
                                onTextDelta(prefixBuffer.toString())
                                prefixBuffer.setLength(0)
                            }
                        }
                    } else if (!suppressStreamingForToolJson) {
                        onTextDelta(delta)
                    }
                }
            }

            val fullText = genResult.text.trim()
            if (hasTools) {
                when (val parsed = LocalStructuredToolCallParser.parse(fullText, request.tools)) {
                    is ParsedLocalModelOutput.ToolCall -> {
                        return ModelResult.Success(
                            assistantText = null,
                            toolCalls = listOf(parsed.spec),
                            finishReason = "tool_calls",
                            usage = TokenUsage(
                                promptTokens = genResult.prefillTokenCount,
                                completionTokens = genResult.decodeTokenCount,
                                totalTokens = if (genResult.prefillTokenCount != null && genResult.decodeTokenCount != null) {
                                    genResult.prefillTokenCount + genResult.decodeTokenCount
                                } else {
                                    null
                                }
                            )
                        )
                    }
                    is ParsedLocalModelOutput.InvalidToolCall -> {
                        return ModelResult.Failure(
                            ModelError(
                                type = ModelErrorType.INVALID_RESPONSE,
                                message = "${parsed.reasonCode}: ${parsed.safeMessage}",
                                retryable = false
                            )
                        )
                    }
                    is ParsedLocalModelOutput.PlainText -> {
                        // If we held back a short buffer that turned out to be plain text, emit it now.
                        if (!streamModeDecided && prefixBuffer.isNotEmpty()) {
                            onTextDelta(prefixBuffer.toString())
                        } else if (suppressStreamingForToolJson && parsed.text.isNotEmpty()) {
                            onTextDelta(parsed.text)
                        }
                        return ModelResult.Success(
                            assistantText = parsed.text,
                            toolCalls = emptyList(),
                            finishReason = "stop",
                            usage = TokenUsage(
                                promptTokens = genResult.prefillTokenCount,
                                completionTokens = genResult.decodeTokenCount,
                                totalTokens = if (genResult.prefillTokenCount != null && genResult.decodeTokenCount != null) {
                                    genResult.prefillTokenCount + genResult.decodeTokenCount
                                } else {
                                    null
                                }
                            )
                        )
                    }
                }
            }

            ModelResult.Success(
                assistantText = fullText,
                toolCalls = emptyList(),
                finishReason = "stop",
                usage = TokenUsage(
                    promptTokens = genResult.prefillTokenCount,
                    completionTokens = genResult.decodeTokenCount,
                    totalTokens = if (genResult.prefillTokenCount != null && genResult.decodeTokenCount != null) {
                        genResult.prefillTokenCount + genResult.decodeTokenCount
                    } else {
                        null
                    }
                )
            )
        } catch (to: TimeoutCancellationException) {
            localModelManager.cancelActiveGeneration()
            ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.TIMEOUT,
                    message = "On-device inference timed out after ${effectiveTimeoutMs} ms.",
                    retryable = false
                )
            )
        } catch (ce: CancellationException) {
            localModelManager.cancelActiveGeneration()
            throw ce
        } catch (e: LocalEngineException) {
            val errorType = when (e.code) {
                LocalEngineErrorCode.NOT_LOADED -> ModelErrorType.MODEL_NOT_READY
                LocalEngineErrorCode.OUT_OF_MEMORY -> ModelErrorType.OUT_OF_MEMORY
                LocalEngineErrorCode.INCOMPATIBLE -> ModelErrorType.UNSUPPORTED_CAPABILITY
                LocalEngineErrorCode.LOAD_FAILED, LocalEngineErrorCode.INFERENCE_FAILED -> ModelErrorType.LOCAL_MODEL_ERROR
            }
            ModelResult.Failure(
                ModelError(
                    type = errorType,
                    message = e.message,
                    retryable = false
                )
            )
        } catch (t: Throwable) {
            ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.LOCAL_MODEL_ERROR,
                    message = "On-device model error: ${t.message?.take(180) ?: t.javaClass.simpleName}",
                    retryable = false
                )
            )
        }
    }

    override suspend fun testConnection(): ConnectionTestReport {
        val result = localModelManager.testModel()
        return ConnectionTestReport(
            networkReachable = true, // On-device does not depend on network
            authValid = true,
            toolCallingSupported = result.success,
            summary = result.message,
            error = if (result.success) null else ModelError(ModelErrorType.LOCAL_MODEL_ERROR, result.message)
        )
    }

    private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun cancelActiveRequest() {
        localModelManager.cancelActiveGeneration()
    }

    override fun releaseResources() {
        releaseScope.launch {
            runCatching { localModelManager.releaseResources() }
        }
    }

    /**
     * Converts an AgentRuntime [ModelRequest] into a compact, context-bounded (systemPrompt, userPrompt)
     * pair tailored for 0.5B–2B on-device models (keeping total prompt well under maxContextTokens).
     */
    internal fun buildCompactPrompts(request: ModelRequest): Pair<String, String> {
        val maxPromptChars = (capabilities.maxContextTokens * 2).coerceIn(1400, 4800)
        val nonSystem = request.messages.filter { it.role != ChatRole.SYSTEM }
        val isPostToolSummaryTurn = nonSystem.lastOrNull()?.role == ChatRole.TOOL

        val systemParts = request.messages
            .filter { it.role == ChatRole.SYSTEM && !it.content.isNullOrBlank() }
            .map { it.content!!.trim() }
        val baseSystem = buildString {
            val primarySystem = systemParts.firstOrNull().orEmpty()
            val runtimeContextBlocks = systemParts.drop(1)
            append(
                "You are PAOS on-device phone assistant. Be accurate, concise, and reply in the user's language. " +
                    "Never invent tool outputs or claim actions you did not perform."
            )
            primarySystem.lines().firstOrNull { it.contains("Current local date/time", ignoreCase = true) }?.let {
                append("\n").append(it.trim())
            }
            for (block in runtimeContextBlocks) {
                append("\n\n").append(block.take(800))
            }
            // Omit bulky tool schema appendix on the final post-tool summarization turn to stay well inside 2048 KV-cache
            if (request.tools.isNotEmpty() && !isPostToolSummaryTurn) {
                append("\n\n")
                append(LocalStructuredToolCallParser.buildToolPromptAppendix(request.tools))
            }
        }

        // Format non-system turns cleanly (keeping recent turns bounded for 0.5B–2B KV-cache budgets)
        val userPrompt = if (nonSystem.size == 1 && nonSystem.first().role == ChatRole.USER) {
            nonSystem.first().content.orEmpty().take(maxPromptChars)
        } else {
            val sb = StringBuilder()
            val recent = nonSystem.takeLast(6)
            for (msg in recent) {
                when (msg.role) {
                    ChatRole.USER -> sb.append("User: ").append(msg.content.orEmpty().trim()).append("\n\n")
                    ChatRole.ASSISTANT -> {
                        if (msg.toolCalls.isNotEmpty()) {
                            val calls = msg.toolCalls.joinToString(", ") { "${it.name}(${it.argumentsJson})" }
                            sb.append("Assistant requested tool: ").append(calls).append("\n\n")
                        } else if (!msg.content.isNullOrBlank()) {
                            sb.append("Assistant: ").append(msg.content!!.trim().take(500)).append("\n\n")
                        }
                    }
                    ChatRole.TOOL -> {
                        val toolLabel = msg.toolName ?: "tool"
                        sb.append("Tool result [").append(toolLabel).append("]: ")
                            .append(msg.content.orEmpty().trim().take(1100))
                            .append("\n\n")
                    }
                    ChatRole.SYSTEM -> Unit
                }
            }
            if (isPostToolSummaryTurn) {
                sb.append("Now answer the user concisely in the user's language based ONLY on the tool result above. Do not output JSON.")
            }
            sb.toString().trim().take(maxPromptChars)
        }

        return baseSystem to userPrompt
    }
}
