package com.paos.agent.core

import com.paos.protocol.AapCodec
import com.paos.protocol.CanonicalJson
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

enum class RunState {
    IDLE,
    THINKING,
    WAITING_APPROVAL,
    EXECUTING_TOOL,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class AgentRunLimits(
    val maxModelTurns: Int = 8,
    val maxToolCalls: Int = 12,
    val maxRunActiveDurationMs: Long = 120_000L, // Excludes time paused in WAITING_APPROVAL
    val toolTimeoutMs: Long = 10_000L,
    val modelTimeoutMs: Long = 30_000L,
    val maxOutputTokens: Int = 1024,
    val maxContextMessages: Int = 30,
    val maxContextChars: Int = 48_000,
    val allowDestructiveTools: Boolean = false
)

/**
 * Privacy-safe tool execution record surfaced in chat UI and local runtime history.
 * Never persists private note contents or full raw arguments.
 */
data class ToolExecutionRecord(
    val toolCallId: String,
    val appId: String,
    val appName: String,
    val aapToolName: String,
    val modelAlias: String,
    val sideEffect: SideEffect,
    val argumentKeys: List<String>,
    val status: String,
    val outcomeUncertain: Boolean = false,
    val cloudEgressBlocked: Boolean = false,
    val idempotencyKey: String? = null,
    val durationMs: Long = 0L,
    val timestampIso: String = Instant.now().toString()
)

data class PendingWriteRetry(
    val runId: String,
    val trustRef: AgentAppTrustRef,
    val aapToolName: String,
    val arguments: JsonObject,
    val canonicalArgsHash: String,
    val idempotencyKey: String
)

data class AgentRunStatusSnapshot(
    val runId: String? = null,
    val state: RunState = RunState.IDLE,
    val activeToolName: String? = null,
    val hasUncertainWrite: Boolean = false,
    val statusMessage: String? = null
)

data class AgentRunResult(
    val runId: String,
    val finalState: RunState,
    val assistantMessage: String?,
    val toolRecords: List<ToolExecutionRecord>,
    val errorMessage: String? = null,
    val hasUncertainWrite: Boolean = false,
    val pendingWriteRetry: PendingWriteRetry? = null,
    val totalModelTurns: Int = 0,
    val totalToolCalls: Int = 0,
    val usage: TokenUsage? = null
)

/**
 * Pure Kotlin/JVM, transport- and UI-agnostic Agent Runtime (Phase 1 Sections 7, 8, 10, 11, 13).
 *
 * Security invariants enforced locally in code:
 * - Holds ONLY [AgentToolExecutor] (never Gateway/PermissionStore/IdentityRegistry).
 * - Resolves model tool calls strictly through immutable run-scoped [ToolRegistry].
 * - Validates model JSON arguments against tool `inputSchema` before approval or execution.
 * - Requires cryptographically bound [ApprovalReceipt] for WRITE tools; blocks DESTRUCTIVE tools.
 * - Enforces [CloudEgressStore] + [CloudEgressPrompt] BEFORE any local app data enters a cloud HTTP request.
 * - Generates stable runtime `idempotencyKey`s (never chosen by the model); supports safe same-key retry
 *   for timed-out writes and marks unknown outcomes explicitly (`hasUncertainWrite = true`).
 */
class AgentRuntime(
    private val toolExecutor: AgentToolExecutor,
    private val approvalGate: ApprovalGate,
    private val cloudEgressStore: CloudEgressStore,
    private val cloudEgressPrompt: CloudEgressPrompt = DenyByDefaultEgressPrompt,
    private val limits: AgentRunLimits = AgentRunLimits()
) {
    private val runMutex = Mutex()

    private val _status = MutableStateFlow(AgentRunStatusSnapshot())
    val status: StateFlow<AgentRunStatusSnapshot> = _status.asStateFlow()

    /**
     * Executes a single user turn in the current session.
     * Enforces single active run per runtime instance (never launches conflicting concurrent runs).
     */
    suspend fun executeRun(
        userMessage: String,
        priorMessages: List<ModelMessage>,
        modelProvider: ModelProvider
    ): AgentRunResult {
        if (!runMutex.tryLock()) {
            return AgentRunResult(
                runId = "busy-${UUID.randomUUID().toString().take(8)}",
                finalState = RunState.FAILED,
                assistantMessage = null,
                toolRecords = emptyList(),
                errorMessage = "Another Agent run is already in progress for this session."
            )
        }

        val runId = "run-${UUID.randomUUID().toString().take(12)}"
        val toolRecords = mutableListOf<ToolExecutionRecord>()
        var hasUncertainWrite = false
        var pendingWriteRetry: PendingWriteRetry? = null
        var modelTurns = 0
        var toolCallsExecuted = 0
        var activeElapsedMs = 0L
        var promptTokensSum = 0
        var completionTokensSum = 0
        var hasUsage = false
        var writeInFlightWhenCancelled = false

        try {
            currentCoroutineContext().ensureActive()
            _status.value = AgentRunStatusSnapshot(runId, RunState.THINKING, statusMessage = "Discovering authorized tools...")

            val authorizedTools = toolExecutor.listAuthorizedTools()
            val registry = ToolRegistry.fromAuthorizedTools(authorizedTools)
            val systemPrompt = AgentSystemPrompt.build(
                providerName = modelProvider.providerName,
                modelId = modelProvider.modelId,
                availableTools = registry.registeredTools
            )

            val workingMessages = mutableListOf<ModelMessage>()
            workingMessages.add(ModelMessage(role = ChatRole.SYSTEM, content = systemPrompt))
            workingMessages.addAll(trimHistoryMessages(priorMessages))
            workingMessages.add(ModelMessage(role = ChatRole.USER, content = userMessage.trim()))

            val seenToolCallIdsAcrossRun = mutableSetOf<String>()

            while (modelTurns < limits.maxModelTurns) {
                currentCoroutineContext().ensureActive()
                val remainingRunMs = limits.maxRunActiveDurationMs - activeElapsedMs
                if (remainingRunMs <= 0L) {
                    _status.value = AgentRunStatusSnapshot(
                        runId = runId,
                        state = RunState.FAILED,
                        hasUncertainWrite = hasUncertainWrite,
                        statusMessage = "Run exceeded active timeout (${limits.maxRunActiveDurationMs / 1000}s)"
                    )
                    return AgentRunResult(
                        runId = runId,
                        finalState = RunState.FAILED,
                        assistantMessage = null,
                        toolRecords = toolRecords.toList(),
                        errorMessage = "Agent run timed out after ${limits.maxRunActiveDurationMs / 1000}s of active execution.",
                        hasUncertainWrite = hasUncertainWrite,
                        pendingWriteRetry = pendingWriteRetry,
                        totalModelTurns = modelTurns,
                        totalToolCalls = toolCallsExecuted,
                        usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
                    )
                }

                modelTurns += 1
                _status.value = AgentRunStatusSnapshot(
                    runId = runId,
                    state = RunState.THINKING,
                    hasUncertainWrite = hasUncertainWrite,
                    statusMessage = "Thinking (turn $modelTurns/${limits.maxModelTurns})..."
                )

                val modelTurnTimeout = limits.modelTimeoutMs.coerceAtMost(remainingRunMs)
                val modelStartNs = System.nanoTime()
                val modelResult = try {
                    withTimeout(modelTurnTimeout) {
                        modelProvider.complete(
                            ModelRequest(
                                messages = trimWorkingMessages(workingMessages),
                                tools = registry.toModelDefinitions(),
                                maxOutputTokens = limits.maxOutputTokens,
                                timeoutMs = modelTurnTimeout
                            )
                        )
                    }
                } catch (_: TimeoutCancellationException) {
                    ModelResult.Failure(
                        ModelError(
                            type = ModelErrorType.TIMEOUT,
                            message = "Model request timed out after ${modelTurnTimeout}ms",
                            retryable = true
                        )
                    )
                } finally {
                    activeElapsedMs += elapsedMs(modelStartNs)
                }

                when (modelResult) {
                    is ModelResult.Failure -> {
                        if (modelResult.error.type == ModelErrorType.CANCELLED) {
                            throw CancellationException(modelResult.error.message)
                        }
                        _status.value = AgentRunStatusSnapshot(
                            runId = runId,
                            state = RunState.FAILED,
                            hasUncertainWrite = hasUncertainWrite,
                            statusMessage = modelResult.error.message
                        )
                        return AgentRunResult(
                            runId = runId,
                            finalState = RunState.FAILED,
                            assistantMessage = null,
                            toolRecords = toolRecords.toList(),
                            errorMessage = "${modelResult.error.type}: ${modelResult.error.message}",
                            hasUncertainWrite = hasUncertainWrite,
                            pendingWriteRetry = pendingWriteRetry,
                            totalModelTurns = modelTurns,
                            totalToolCalls = toolCallsExecuted,
                            usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
                        )
                    }
                    is ModelResult.Success -> {
                        modelResult.usage?.let { u ->
                            hasUsage = true
                            promptTokensSum += (u.promptTokens ?: 0)
                            completionTokensSum += (u.completionTokens ?: 0)
                        }

                        // If no tool calls -> run finishes cleanly with assistant response
                        if (modelResult.toolCalls.isEmpty()) {
                            val finalAnswer = modelResult.assistantText?.trim().orEmpty()
                            val answerWithNotice = if (hasUncertainWrite && finalAnswer.isNotBlank()) {
                                "$finalAnswer\n\n[Note: At least one write operation timed out; its remote execution outcome is unknown.]"
                            } else if (finalAnswer.isBlank()) {
                                if (hasUncertainWrite) {
                                    "A write operation timed out and its remote outcome is unknown. Do not blindly repeat the write with a new key."
                                } else {
                                    "(No response content returned by model.)"
                                }
                            } else {
                                finalAnswer
                            }

                            _status.value = AgentRunStatusSnapshot(
                                runId = runId,
                                state = RunState.COMPLETED,
                                hasUncertainWrite = hasUncertainWrite,
                                statusMessage = "Completed"
                            )
                            return AgentRunResult(
                                runId = runId,
                                finalState = RunState.COMPLETED,
                                assistantMessage = answerWithNotice,
                                toolRecords = toolRecords.toList(),
                                hasUncertainWrite = hasUncertainWrite,
                                pendingWriteRetry = pendingWriteRetry,
                                totalModelTurns = modelTurns,
                                totalToolCalls = toolCallsExecuted,
                                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
                            )
                        }

                        // Assistant requested one or more tool calls -> append assistant turn first
                        workingMessages.add(
                            ModelMessage(
                                role = ChatRole.ASSISTANT,
                                content = modelResult.assistantText,
                                toolCalls = modelResult.toolCalls
                            )
                        )

                        // Execute requested tool calls strictly SEQUENTIALLY
                        for (toolCall in modelResult.toolCalls) {
                            currentCoroutineContext().ensureActive()

                            // Guard duplicate toolCall IDs
                            if (toolCall.id.isBlank() || !seenToolCallIdsAcrossRun.add(toolCall.id)) {
                                val errPayload = buildToolErrorPayload(
                                    status = "DUPLICATE_TOOL_CALL_ID",
                                    message = "Duplicate or blank tool_call_id '${toolCall.id}' rejected."
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = errPayload,
                                        toolCallId = toolCall.id.ifBlank { "invalid-id" },
                                        toolName = toolCall.name
                                    )
                                )
                                continue
                            }

                            // Guard max total tool calls per run
                            if (toolCallsExecuted >= limits.maxToolCalls) {
                                val limitMsg = "Maximum tool calls per run (${limits.maxToolCalls}) exceeded."
                                _status.value = AgentRunStatusSnapshot(
                                    runId = runId,
                                    state = RunState.FAILED,
                                    hasUncertainWrite = hasUncertainWrite,
                                    statusMessage = limitMsg
                                )
                                return AgentRunResult(
                                    runId = runId,
                                    finalState = RunState.FAILED,
                                    assistantMessage = null,
                                    toolRecords = toolRecords.toList(),
                                    errorMessage = limitMsg,
                                    hasUncertainWrite = hasUncertainWrite,
                                    pendingWriteRetry = pendingWriteRetry,
                                    totalModelTurns = modelTurns,
                                    totalToolCalls = toolCallsExecuted,
                                    usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
                                )
                            }
                            toolCallsExecuted += 1

                            // 1. Resolve tool strictly from immutable run-scoped registry
                            val reg = registry.resolveByAlias(toolCall.name)
                            if (reg == null) {
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id,
                                        appId = "unregistered",
                                        appName = "Unregistered",
                                        aapToolName = toolCall.name,
                                        modelAlias = toolCall.name,
                                        sideEffect = SideEffect.READ_ONLY,
                                        argumentKeys = emptyList(),
                                        status = "DENIED_UNREGISTERED"
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "TOOL_NOT_REGISTERED",
                                            message = "Tool '${toolCall.name}' is not registered or not authorized."
                                        ),
                                        toolCallId = toolCall.id,
                                        toolName = toolCall.name
                                    )
                                )
                                continue
                            }

                            val tool = reg.tool

                            // 2. Parse & validate model JSON arguments against inputSchema BEFORE approval/IPC
                            val parsedArgs: JsonObject? = try {
                                val elem = AapCodec.json.parseToJsonElement(toolCall.argumentsJson.ifBlank { "{}" })
                                elem as? JsonObject
                            } catch (_: Exception) {
                                null
                            }

                            if (parsedArgs == null) {
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id,
                                        appId = tool.trustRef.appId,
                                        appName = tool.trustRef.appName,
                                        aapToolName = tool.aapToolName,
                                        modelAlias = reg.modelAlias,
                                        sideEffect = tool.sideEffect,
                                        argumentKeys = emptyList(),
                                        status = "INVALID_ARGUMENTS"
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "INVALID_ARGUMENTS",
                                            message = "Tool arguments must be a valid JSON object."
                                        ),
                                        toolCallId = toolCall.id,
                                        toolName = reg.modelAlias
                                    )
                                )
                                continue
                            }

                            val schemaViolations = JsonSchemaValidator.validate(tool.inputSchema, parsedArgs)
                            if (schemaViolations.isNotEmpty()) {
                                val first = schemaViolations.first()
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id,
                                        appId = tool.trustRef.appId,
                                        appName = tool.trustRef.appName,
                                        aapToolName = tool.aapToolName,
                                        modelAlias = reg.modelAlias,
                                        sideEffect = tool.sideEffect,
                                        argumentKeys = parsedArgs.keys.sorted(),
                                        status = "INVALID_ARGUMENTS"
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "INVALID_ARGUMENTS",
                                            message = "Arguments failed schema validation at ${first.path}: ${first.message}"
                                        ),
                                        toolCallId = toolCall.id,
                                        toolName = reg.modelAlias
                                    )
                                )
                                continue
                            }

                            // 3. Enforce side-effect policy (DESTRUCTIVE blocked by default; WRITE requires bound approval)
                            if (tool.sideEffect == SideEffect.DESTRUCTIVE && !limits.allowDestructiveTools) {
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id,
                                        appId = tool.trustRef.appId,
                                        appName = tool.trustRef.appName,
                                        aapToolName = tool.aapToolName,
                                        modelAlias = reg.modelAlias,
                                        sideEffect = tool.sideEffect,
                                        argumentKeys = parsedArgs.keys.sorted(),
                                        status = "DENIED_DESTRUCTIVE_POLICY"
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "DENIED_DESTRUCTIVE_POLICY",
                                            message = "Destructive tools are disabled in Phase 1."
                                        ),
                                        toolCallId = toolCall.id,
                                        toolName = reg.modelAlias
                                    )
                                )
                                continue
                            }

                            val canonicalArgsHash = CanonicalJson.sha256Hex(parsedArgs)

                            if (tool.sideEffect == SideEffect.WRITE || tool.sideEffect == SideEffect.DESTRUCTIVE) {
                                _status.value = AgentRunStatusSnapshot(
                                    runId = runId,
                                    state = RunState.WAITING_APPROVAL,
                                    activeToolName = tool.aapToolName,
                                    hasUncertainWrite = hasUncertainWrite,
                                    statusMessage = "Waiting for user approval: ${tool.aapToolName}"
                                )
                                // Note: time paused in WAITING_APPROVAL is intentionally NOT added to activeElapsedMs!
                                val approvalReq = ApprovalRequest(
                                    runId = runId,
                                    trustRef = tool.trustRef,
                                    aapToolName = tool.aapToolName,
                                    modelAlias = reg.modelAlias,
                                    sideEffect = tool.sideEffect,
                                    arguments = parsedArgs,
                                    canonicalArgsHash = canonicalArgsHash,
                                    impactSummary = "Will execute ${tool.sideEffect.name.lowercase()} operation '${tool.aapToolName}' in ${tool.trustRef.appName}."
                                )
                                val receipt = approvalGate.requestApproval(approvalReq)
                                currentCoroutineContext().ensureActive()

                                val bindingValid = receipt.decision == ApprovalDecision.APPROVED &&
                                    receipt.approvedRunId == runId &&
                                    receipt.approvedTrustScopeKey == tool.trustRef.grantScopeKey &&
                                    receipt.approvedToolName == tool.aapToolName &&
                                    receipt.approvedCanonicalArgsHash == canonicalArgsHash

                                if (!bindingValid) {
                                    val statusLabel = if (receipt.decision == ApprovalDecision.REJECTED) {
                                        "USER_REJECTED"
                                    } else {
                                        "APPROVAL_BINDING_MISMATCH"
                                    }
                                    toolRecords.add(
                                        ToolExecutionRecord(
                                            toolCallId = toolCall.id,
                                            appId = tool.trustRef.appId,
                                            appName = tool.trustRef.appName,
                                            aapToolName = tool.aapToolName,
                                            modelAlias = reg.modelAlias,
                                            sideEffect = tool.sideEffect,
                                            argumentKeys = parsedArgs.keys.sorted(),
                                            status = statusLabel
                                        )
                                    )
                                    workingMessages.add(
                                        ModelMessage(
                                            role = ChatRole.TOOL,
                                            content = buildToolErrorPayload(
                                                status = statusLabel,
                                                message = if (statusLabel == "USER_REJECTED") {
                                                    "User explicitly declined to approve '${tool.aapToolName}'. Do not claim this action succeeded."
                                                } else {
                                                    "Approval receipt did not match exact run, tool identity, or canonical arguments; execution blocked."
                                                }
                                            ),
                                            toolCallId = toolCall.id,
                                            toolName = reg.modelAlias
                                        )
                                    )
                                    continue
                                }
                            }

                            // 4. Generate stable runtime-controlled idempotencyKey for write tools (NEVER from model)
                            val idempotencyKey = if (tool.idempotencyRequired || tool.sideEffect != SideEffect.READ_ONLY) {
                                buildStableIdempotencyKey(runId, toolCallsExecuted, canonicalArgsHash)
                            } else {
                                null
                            }

                            // 5. Execute through restricted AgentToolExecutor (re-verifies identity & permissions!)
                            _status.value = AgentRunStatusSnapshot(
                                runId = runId,
                                state = RunState.EXECUTING_TOOL,
                                activeToolName = tool.aapToolName,
                                hasUncertainWrite = hasUncertainWrite,
                                statusMessage = "Executing ${tool.aapToolName}..."
                            )

                            val toolStartNs = System.nanoTime()
                            val isWriteOp = tool.sideEffect != SideEffect.READ_ONLY
                            if (isWriteOp) writeInFlightWhenCancelled = true
                            val execResult = try {
                                toolExecutor.executeTool(
                                    AgentToolCallRequest(
                                        trustRef = tool.trustRef,
                                        aapToolName = tool.aapToolName,
                                        arguments = parsedArgs,
                                        idempotencyKey = idempotencyKey,
                                        timeoutMs = limits.toolTimeoutMs
                                    )
                                )
                            } finally {
                                if (isWriteOp) writeInFlightWhenCancelled = false
                                activeElapsedMs += elapsedMs(toolStartNs)
                            }

                            if (execResult.isOutcomeUncertain && isWriteOp) {
                                hasUncertainWrite = true
                                if (idempotencyKey != null) {
                                    pendingWriteRetry = PendingWriteRetry(
                                        runId = runId,
                                        trustRef = tool.trustRef,
                                        aapToolName = tool.aapToolName,
                                        arguments = parsedArgs,
                                        canonicalArgsHash = canonicalArgsHash,
                                        idempotencyKey = idempotencyKey
                                    )
                                }
                            }

                            // 6. Enforce Cloud Egress Policy BEFORE any local app data enters the next model request!
                            var cloudEgressBlocked = false
                            val toolMessageContent: String = if (execResult.isSuccess && execResult.output != null) {
                                if (tool.sideEffect == SideEffect.READ_ONLY) {
                                    val requiredScope = CloudEgressClassifier.requiredScopeForReadOutput(execResult.output)
                                    val persistentlyAllowed = cloudEgressStore.isAllowed(
                                        appGrantScopeKey = tool.trustRef.grantScopeKey,
                                        providerFingerprint = modelProvider.providerFingerprint,
                                        scope = requiredScope
                                    )
                                    val allowedToSend = if (persistentlyAllowed) {
                                        true
                                    } else {
                                        _status.value = AgentRunStatusSnapshot(
                                            runId = runId,
                                            state = RunState.WAITING_APPROVAL,
                                            activeToolName = tool.aapToolName,
                                            hasUncertainWrite = hasUncertainWrite,
                                            statusMessage = "Waiting for cloud data egress confirmation..."
                                        )
                                        val egressDecision = cloudEgressPrompt.requestOneTimeEgress(
                                            CloudEgressPromptRequest(
                                                runId = runId,
                                                trustRef = tool.trustRef,
                                                aapToolName = tool.aapToolName,
                                                providerName = modelProvider.providerName,
                                                endpointHost = modelProvider.endpointHost,
                                                dataScope = requiredScope,
                                                outputPreviewSummary = "Fields: ${execResult.output.keys.sorted().joinToString()}"
                                            )
                                        )
                                        currentCoroutineContext().ensureActive()
                                        egressDecision == CloudEgressPromptDecision.ALLOW_ONCE
                                    }

                                    if (allowedToSend) {
                                        CloudEgressClassifier.wrapUntrustedToolOutput(
                                            appId = tool.trustRef.appId,
                                            aapToolName = tool.aapToolName,
                                            output = execResult.output,
                                            replayed = execResult.status == ToolExecutionStatus.REPLAYED
                                        )
                                    } else {
                                        cloudEgressBlocked = true
                                        CloudEgressClassifier.buildEgressDeniedMessage(
                                            appId = tool.trustRef.appId,
                                            dataScope = requiredScope,
                                            providerName = modelProvider.providerName
                                        )
                                    }
                                } else {
                                    // Write confirmation receipt (e.g. noteId, title, createdAt) from user-approved write
                                    CloudEgressClassifier.wrapUntrustedToolOutput(
                                        appId = tool.trustRef.appId,
                                        aapToolName = tool.aapToolName,
                                        output = execResult.output,
                                        replayed = execResult.status == ToolExecutionStatus.REPLAYED
                                    )
                                }
                            } else {
                                buildToolErrorPayload(
                                    status = execResult.status.name,
                                    message = execResult.safeErrorMessage ?: "Tool execution failed (${execResult.errorType ?: execResult.status.name})."
                                )
                            }

                            toolRecords.add(
                                ToolExecutionRecord(
                                    toolCallId = toolCall.id,
                                    appId = tool.trustRef.appId,
                                    appName = tool.trustRef.appName,
                                    aapToolName = tool.aapToolName,
                                    modelAlias = reg.modelAlias,
                                    sideEffect = tool.sideEffect,
                                    argumentKeys = parsedArgs.keys.sorted(),
                                    status = if (cloudEgressBlocked) "CLOUD_EGRESS_DENIED" else execResult.status.name,
                                    outcomeUncertain = execResult.isOutcomeUncertain,
                                    cloudEgressBlocked = cloudEgressBlocked,
                                    idempotencyKey = idempotencyKey,
                                    durationMs = execResult.durationMs
                                )
                            )

                            workingMessages.add(
                                ModelMessage(
                                    role = ChatRole.TOOL,
                                    content = toolMessageContent,
                                    toolCallId = toolCall.id,
                                    toolName = reg.modelAlias
                                )
                            )
                        }
                    }
                }
            }

            // Reached maxModelTurns without a final text response
            val limitMsg = "Maximum model turns (${limits.maxModelTurns}) reached without final answer."
            _status.value = AgentRunStatusSnapshot(
                runId = runId,
                state = RunState.FAILED,
                hasUncertainWrite = hasUncertainWrite,
                statusMessage = limitMsg
            )
            return AgentRunResult(
                runId = runId,
                finalState = RunState.FAILED,
                assistantMessage = null,
                toolRecords = toolRecords.toList(),
                errorMessage = limitMsg,
                hasUncertainWrite = hasUncertainWrite,
                pendingWriteRetry = pendingWriteRetry,
                totalModelTurns = modelTurns,
                totalToolCalls = toolCallsExecuted,
                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
            )
        } catch (e: CancellationException) {
            val uncertain = hasUncertainWrite || writeInFlightWhenCancelled
            _status.value = AgentRunStatusSnapshot(
                runId = runId,
                state = RunState.CANCELLED,
                hasUncertainWrite = uncertain,
                statusMessage = if (uncertain) {
                    "Run cancelled while a write was in flight; remote write outcome is unknown."
                } else {
                    "Run cancelled by user."
                }
            )
            return AgentRunResult(
                runId = runId,
                finalState = RunState.CANCELLED,
                assistantMessage = null,
                toolRecords = toolRecords.toList(),
                errorMessage = if (uncertain) {
                    "Stopped while a write operation was in flight; remote write may still have committed."
                } else {
                    "Cancelled by user."
                },
                hasUncertainWrite = uncertain,
                pendingWriteRetry = pendingWriteRetry,
                totalModelTurns = modelTurns,
                totalToolCalls = toolCallsExecuted,
                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null
            )
        } finally {
            runMutex.unlock()
        }
    }

    /**
     * Explicit user-initiated safe retry for a timed-out write operation.
     * Reuses the EXACT original [PendingWriteRetry.idempotencyKey] and canonical arguments so
     * no duplicate write can occur.
     */
    suspend fun retryTimedOutWriteWithSameKey(retry: PendingWriteRetry): AgentToolCallResult {
        val currentHash = CanonicalJson.sha256Hex(retry.arguments)
        require(currentHash == retry.canonicalArgsHash) {
            "Retry arguments mutated; refusing to reuse idempotencyKey"
        }
        return toolExecutor.executeTool(
            AgentToolCallRequest(
                trustRef = retry.trustRef,
                aapToolName = retry.aapToolName,
                arguments = retry.arguments,
                idempotencyKey = retry.idempotencyKey,
                timeoutMs = limits.toolTimeoutMs
            )
        )
    }

    private fun buildStableIdempotencyKey(runId: String, callSeq: Int, canonicalArgsHash: String): String {
        val safeRun = runId.replace(Regex("[^A-Za-z0-9._:-]"), "").take(16)
        return "paos-${safeRun}-c${callSeq}-${canonicalArgsHash.take(12)}"
    }

    private fun buildToolErrorPayload(status: String, message: String): String {
        val obj = buildJsonObject {
            put("status", status)
            put("message", message)
        }
        return AapCodec.json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun trimHistoryMessages(history: List<ModelMessage>): List<ModelMessage> {
        val filtered = history.filter { it.role == ChatRole.USER || (it.role == ChatRole.ASSISTANT && it.toolCalls.isEmpty()) }
        val bounded = filtered.takeLast(limits.maxContextMessages)
        var chars = 0
        val keptReversed = mutableListOf<ModelMessage>()
        for (msg in bounded.asReversed()) {
            val len = msg.content?.length ?: 0
            if (chars + len > limits.maxContextChars / 2 && keptReversed.isNotEmpty()) break
            chars += len
            keptReversed.add(msg)
        }
        return keptReversed.asReversed()
    }

    private fun trimWorkingMessages(messages: List<ModelMessage>): List<ModelMessage> {
        if (messages.size <= limits.maxContextMessages + 2) return messages
        val system = messages.firstOrNull { it.role == ChatRole.SYSTEM }
        val tail = messages.drop(if (system != null) 1 else 0).takeLast(limits.maxContextMessages)
        return if (system != null) listOf(system) + tail else tail
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L
}
