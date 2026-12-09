package com.paos.phoneagent.localmodel

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.LocalContextBudgetManager
import com.paos.agent.core.LocalContextBudgetResult
import com.paos.agent.core.LocalStructuredToolCallParser
import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified [ModelProvider] backed by the real on-device LiteRT-LM runtime via [LocalModelManager].
 *
 * Security & Architecture invariants (Phase 3.7 & Phase 3.7.1):
 * - Zero network calls; all inference happens strictly on-device.
 * - Declares [ToolCallingSupport.STRUCTURED_JSON] and `supportsWriteTools = false`.
 * - Uses priority-based [LocalContextBudgetManager] so essential system rules, current user prompt,
 *   and active atomic tool exchanges are never silently truncated.
 * - Filters candidate tools strictly within the already-authorized `request.tools` list and allows
 *   bounded validation-error correction retries (max 2 turns via AgentRuntime + 1 malformed-JSON retry)
 *   without ever bypassing `JsonSchemaValidator` or `SecureToolExecutor`.
 * - Generation-scoped cancellation guarantees cancelling an old request never aborts a newer request.
 */
class LiteRtLocalModelProvider(
    private val localModelManager: LocalModelManager
) : ModelProvider {

    private val currentGenerationId = AtomicLong(0L)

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
                supportsWriteTools = false,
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

        val latestUserText = request.messages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val candidateTools = LocalStructuredToolCallParser.selectCandidateTools(
            userMessage = latestUserText,
            authorizedTools = request.tools
        )

        val budgetResult = LocalContextBudgetManager.buildBudgetedPrompt(
            request = request,
            maxContextTokens = snap.config.maxContextTokens,
            maxOutputTokensCap = snap.config.maxOutputTokens,
            offeredTools = candidateTools
        )
        val fitted = when (budgetResult) {
            is LocalContextBudgetResult.Exceeded -> {
                return ModelResult.Failure(
                    ModelError(
                        type = ModelErrorType.CONTEXT_LIMIT_EXCEEDED,
                        message = "Prompt exceeds on-device model context budget " +
                            "(estimated ${budgetResult.requiredEssentialTokens} > ${budgetResult.availablePromptTokens} prompt tokens, " +
                            "maxContext=${budgetResult.maxContextTokens}, reservedOutput=${budgetResult.reservedOutputTokens}).",
                        retryable = false
                    )
                )
            }
            is LocalContextBudgetResult.Fitted -> budgetResult
        }

        val hasOfferedTools = candidateTools.isNotEmpty() && !fitted.isPostToolSummaryTurn
        val effectiveTimeoutMs = request.timeoutMs.coerceIn(10_000L, 120_000L)
        val genId = localModelManager.allocateGenerationId()
        currentGenerationId.set(genId)

        return try {
            withTimeout(effectiveTimeoutMs) {
                executeAttemptWithOptionalJsonRepair(
                    systemPrompt = fitted.systemPrompt,
                    userPrompt = fitted.userPrompt,
                    maxOutputTokens = fitted.reservedOutputTokens,
                    hasOfferedTools = hasOfferedTools,
                    allAuthorizedTools = request.tools,
                    generationId = genId,
                    onTextDelta = onTextDelta
                )
            }
        } catch (_: TimeoutCancellationException) {
            localModelManager.cancelActiveGeneration(genId)
            ModelResult.Failure(
                ModelError(
                    type = ModelErrorType.TIMEOUT,
                    message = "On-device inference timed out after ${effectiveTimeoutMs} ms.",
                    retryable = false
                )
            )
        } catch (ce: CancellationException) {
            localModelManager.cancelActiveGeneration(genId)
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
        } finally {
            currentGenerationId.compareAndSet(genId, 0L)
        }
    }

    private suspend fun executeAttemptWithOptionalJsonRepair(
        systemPrompt: String,
        userPrompt: String,
        maxOutputTokens: Int,
        hasOfferedTools: Boolean,
        allAuthorizedTools: List<com.paos.agent.core.ModelToolDefinition>,
        generationId: Long,
        onTextDelta: (String) -> Unit
    ): ModelResult {
        var currentUserPrompt = userPrompt
        var emittedVisibleText = false

        // Up to 1 bounded repair retry ONLY if the model produced a malformed JSON tool call
        // (and ZERO visible text was streamed to the user yet).
        for (attempt in 0..1) {
            val prefixBuffer = StringBuilder()
            var streamModeDecided = !hasOfferedTools
            var suppressStreamingForToolJson = false

            val genResult = localModelManager.runInference(
                systemPrompt = systemPrompt,
                userPrompt = currentUserPrompt,
                maxOutputTokens = maxOutputTokens,
                temperature = if (hasOfferedTools) 0.05 else 0.3,
                generationId = generationId
            ) { delta ->
                if (!hasOfferedTools) {
                    emittedVisibleText = true
                    onTextDelta(delta)
                } else if (!streamModeDecided) {
                    prefixBuffer.append(delta)
                    val trimmed = prefixBuffer.toString().trimStart()
                    if (trimmed.isNotEmpty()) {
                        if (LocalStructuredToolCallParser.looksLikePotentialToolCallPrefix(trimmed)) {
                            suppressStreamingForToolJson = true
                            streamModeDecided = true
                        } else if (trimmed.length >= 6 || trimmed.contains('\n')) {
                            suppressStreamingForToolJson = false
                            streamModeDecided = true
                            emittedVisibleText = true
                            onTextDelta(prefixBuffer.toString())
                            prefixBuffer.setLength(0)
                        }
                    }
                } else if (!suppressStreamingForToolJson) {
                    emittedVisibleText = true
                    onTextDelta(delta)
                }
            }

            // Only report actual token counts when provided by the native engine (never fabricate!)
            val honestUsage = if (genResult.actualPromptTokens != null || genResult.actualOutputTokens != null) {
                TokenUsage(
                    promptTokens = genResult.actualPromptTokens,
                    completionTokens = genResult.actualOutputTokens,
                    totalTokens = if (genResult.actualPromptTokens != null && genResult.actualOutputTokens != null) {
                        genResult.actualPromptTokens + genResult.actualOutputTokens
                    } else {
                        null
                    }
                )
            } else {
                null
            }

            val fullText = genResult.text.trim()
            if (!hasOfferedTools) {
                return ModelResult.Success(
                    assistantText = fullText,
                    toolCalls = emptyList(),
                    finishReason = "stop",
                    usage = honestUsage
                )
            }

            when (val parsed = LocalStructuredToolCallParser.parse(fullText, allAuthorizedTools)) {
                is ParsedLocalModelOutput.ToolCall -> {
                    return ModelResult.Success(
                        assistantText = null,
                        toolCalls = listOf(parsed.spec),
                        finishReason = "tool_calls",
                        usage = honestUsage
                    )
                }
                is ParsedLocalModelOutput.InvalidToolCall -> {
                    if (attempt == 0 && !emittedVisibleText && parsed.reasonCode != "LOCAL_TOOL_NOT_ALLOWED") {
                        currentUserPrompt = "$userPrompt\n\n" +
                            "[FORMAT_CORRECTION] Previous output failed JSON tool format (${parsed.reasonCode}: ${parsed.safeMessage}). " +
                            "Output ONLY a single valid JSON object {\"tool_call\":{\"name\":\"<exact_tool_name>\",\"arguments\":{...}}} with exact schema fields, or reply in plain text."
                        continue
                    }
                    return ModelResult.Failure(
                        ModelError(
                            type = ModelErrorType.INVALID_RESPONSE,
                            message = "${parsed.reasonCode}: ${parsed.safeMessage}",
                            retryable = false
                        )
                    )
                }
                is ParsedLocalModelOutput.PlainText -> {
                    if (!streamModeDecided && prefixBuffer.isNotEmpty()) {
                        onTextDelta(prefixBuffer.toString())
                    } else if (suppressStreamingForToolJson && parsed.text.isNotEmpty()) {
                        onTextDelta(parsed.text)
                    }
                    return ModelResult.Success(
                        assistantText = parsed.text,
                        toolCalls = emptyList(),
                        finishReason = "stop",
                        usage = honestUsage
                    )
                }
            }
        }

        return ModelResult.Failure(
            ModelError(
                type = ModelErrorType.INVALID_RESPONSE,
                message = "LOCAL_TOOL_FORMAT_FAILED: Unable to parse valid tool call after bounded retry.",
                retryable = false
            )
        )
    }

    override suspend fun testConnection(): ConnectionTestReport {
        val result = localModelManager.testModel()
        return ConnectionTestReport(
            networkReachable = true,
            authValid = true,
            toolCallingSupported = result.success,
            summary = result.message,
            error = if (result.success) null else ModelError(ModelErrorType.LOCAL_MODEL_ERROR, result.message)
        )
    }

    private val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun cancelActiveRequest() {
        val id = currentGenerationId.get()
        localModelManager.cancelActiveGeneration(if (id > 0L) id else null)
    }

    override fun releaseResources() {
        releaseScope.launch {
            runCatching { localModelManager.releaseResources() }
        }
    }
}
