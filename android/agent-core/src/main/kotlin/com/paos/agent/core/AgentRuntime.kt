package com.paos.agent.core

import com.paos.protocol.AapCodec
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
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
    val idempotencyKey: String,
    val operationId: String = "wop-${UUID.randomUUID().toString().take(12)}",
    val argumentKeys: List<String> = arguments.keys.sorted(),
    val state: WriteOperationState = WriteOperationState.OUTCOME_UNKNOWN,
    val timestampIso: String = Instant.now().toString(),
    val approvedSideEffect: SideEffect = SideEffect.WRITE,
    val approvedInputSchema: JsonObject? = null,
    val approvedOutputSchema: JsonObject? = null,
    val approvedDataClassification: DataClassification? = null,
    val idempotencyRequired: Boolean = true
) {
    fun toPersistedSummary(): PersistedPendingWriteSummary = PersistedPendingWriteSummary(
        operationId = operationId,
        appId = trustRef.appId,
        appName = trustRef.appName,
        aapToolName = aapToolName,
        argumentKeys = argumentKeys,
        idempotencyKey = idempotencyKey,
        state = state.name,
        timestampIso = timestampIso
    )
}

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
    val usage: TokenUsage? = null,
    val egressProvenanceUsed: Set<CloudEgressGrantKey> = emptySet(),
    val usedOneTimeEgress: Boolean = false
)

/**
 * Pure Kotlin/JVM, transport- and UI-agnostic Agent Runtime (Phase 1 & Phase 1.1).
 *
 * Security & Reliability invariants enforced locally in code:
 * - Holds ONLY [AgentToolExecutor] (never Gateway/PermissionStore/IdentityRegistry).
 * - Resolves model tool calls strictly through immutable run-scoped [ToolRegistry].
 * - Validates model JSON arguments against tool `inputSchema` before approval or execution.
 * - Requires cryptographically bound [ApprovalReceipt] for WRITE tools; blocks DESTRUCTIVE tools.
 * - Pre-records write operations before IPC; preserves OUTCOME_UNKNOWN on cancel, timeout, or post-send error.
 * - Pauses ALL new writes while an unresolved OUTCOME_UNKNOWN write is pending; prevents model from obtaining
 *   fresh idempotency keys to blindly repeat writes.
 * - Enforces unified AAP DataClassification Cloud Egress policy on BOTH read AND write outputs, and re-checks
 *   egress grants before EVERY outgoing ModelProvider request.
 * - Bounds every model call and tool call by remaining active Run duration budget.
 * - Trims Tool Calling context by complete atomic message groups (never leaving orphaned TOOL messages).
 */
class AgentRuntime(
    private val toolExecutor: AgentToolExecutor,
    private val approvalGate: ApprovalGate,
    private val cloudEgressStore: CloudEgressStore,
    private val cloudEgressPrompt: CloudEgressPrompt = DenyByDefaultEgressPrompt,
    private val limits: AgentRunLimits = AgentRunLimits(),
    private val pendingWriteJournal: PendingWriteJournal = InMemoryPendingWriteJournal()
) {
    private val runMutex = Mutex()

    private val _status = MutableStateFlow(AgentRunStatusSnapshot())
    val status: StateFlow<AgentRunStatusSnapshot> = _status.asStateFlow()

    private val _unresolvedWrite = MutableStateFlow<PendingWriteRetry?>(null)
    val unresolvedWrite: StateFlow<PendingWriteRetry?> = _unresolvedWrite.asStateFlow()

    /**
     * Unified durable + in-memory unresolved write gate.
     * Loaded from [pendingWriteJournal] on startup so process restart NEVER lifts the write lock.
     */
    private val _unresolvedWriteSummary = MutableStateFlow<PersistedPendingWriteSummary?>(pendingWriteJournal.load())
    val unresolvedWriteSummary: StateFlow<PersistedPendingWriteSummary?> = _unresolvedWriteSummary.asStateFlow()

    fun hasUnresolvedWrite(): Boolean =
        _unresolvedWrite.value != null || _unresolvedWriteSummary.value != null || pendingWriteJournal.load() != null

    /**
     * Explicit user resolution/acknowledgement of an unresolved write operation.
     * Mutually exclusive with active Agent Runs and safe retries (`runMutex`).
     * Never invoked implicitly by normal sendMessage, startNewChat, model switch, or app restart.
     */
    fun dismissUnresolvedWrite(): Boolean {
        if (!runMutex.tryLock()) return false
        return try {
            _unresolvedWrite.value = null
            _unresolvedWriteSummary.value = null
            pendingWriteJournal.clear()
            true
        } finally {
            runMutex.unlock()
        }
    }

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
                errorMessage = "Another Agent run is already in progress for this session.",
                hasUncertainWrite = _unresolvedWrite.value != null,
                pendingWriteRetry = _unresolvedWrite.value
            )
        }

        val runId = "run-${UUID.randomUUID().toString().take(12)}"
        val toolRecords = mutableListOf<ToolExecutionRecord>()
        val persistedOnEntry = pendingWriteJournal.load()
        if (persistedOnEntry != null && _unresolvedWriteSummary.value == null) {
            _unresolvedWriteSummary.value = persistedOnEntry
        }
        var hasUncertainWrite = _unresolvedWrite.value != null || persistedOnEntry != null
        var pendingWriteRetry: PendingWriteRetry? = _unresolvedWrite.value
        var modelTurns = 0
        var toolCallsExecuted = 0
        var activeElapsedMs = 0L
        var promptTokensSum = 0
        var completionTokensSum = 0
        var hasUsage = false
        var activeInFlightWrite: PendingWriteRetry? = null
        var activeInFlightWriteCallId: String? = null
        var activeInFlightWriteAlias: String? = null
        var committedLocalWritePendingEgress: ToolExecutionRecord? = null
        val runPersistentGrantsUsed = mutableSetOf<CloudEgressGrantKey>()
        var runUsedOneTimeEgress = false

        try {
            currentCoroutineContext().ensureActive()
            _status.value = AgentRunStatusSnapshot(
                runId = runId,
                state = RunState.THINKING,
                hasUncertainWrite = hasUncertainWrite,
                statusMessage = "Discovering authorized tools..."
            )

            val authorizedTools = toolExecutor.listAuthorizedTools()
            val registry = ToolRegistry.fromAuthorizedTools(authorizedTools)
            val systemPrompt = AgentSystemPrompt.build(
                providerName = modelProvider.providerName,
                modelId = modelProvider.modelId,
                availableTools = registry.registeredTools
            )

            // Filter prior messages strictly by active providerFingerprint, non-ephemeral one-time scope,
            // and still-valid persistent CloudEgressStore grants.
            val safePrior = filterValidPriorMessages(priorMessages, modelProvider.providerFingerprint)
            safePrior.forEach { msg -> runPersistentGrantsUsed.addAll(msg.egressProvenance) }

            val workingMessages = mutableListOf<ModelMessage>()
            workingMessages.add(ModelMessage(role = ChatRole.SYSTEM, content = systemPrompt))
            workingMessages.addAll(trimHistoryMessages(safePrior))
            workingMessages.add(ModelMessage(role = ChatRole.USER, content = userMessage.trim()))

            val seenToolCallIdsAcrossRun = mutableSetOf<String>()

            while (modelTurns < limits.maxModelTurns) {
                currentCoroutineContext().ensureActive()

                val remainingRunMs = limits.maxRunActiveDurationMs - activeElapsedMs
                if (remainingRunMs <= 0L) {
                    return failWithBudgetTimeout(
                        runId, toolRecords, hasUncertainWrite, pendingWriteRetry,
                        modelTurns, toolCallsExecuted, hasUsage, promptTokensSum, completionTokensSum,
                        runPersistentGrantsUsed, runUsedOneTimeEgress
                    )
                }

                // Re-verify ALL persistent cloud egress grants relied upon in workingMessages BEFORE every model HTTP request!
                val revokedGrant = runPersistentGrantsUsed.firstOrNull { grant ->
                    !cloudEgressStore.isAllowed(grant.appGrantScopeKey, modelProvider.providerFingerprint, grant.dataScope)
                }
                if (revokedGrant != null) {
                    val revokedMsg = "Cloud data egress authorization (${revokedGrant.dataScope.id}) was revoked; aborted model request before transmitting context."
                    _status.value = AgentRunStatusSnapshot(
                        runId = runId,
                        state = RunState.FAILED,
                        hasUncertainWrite = hasUncertainWrite,
                        statusMessage = revokedMsg
                    )
                    return AgentRunResult(
                        runId = runId,
                        finalState = RunState.FAILED,
                        assistantMessage = null,
                        toolRecords = toolRecords.toList(),
                        errorMessage = "CLOUD_EGRESS_REVOKED: $revokedMsg",
                        hasUncertainWrite = hasUncertainWrite,
                        pendingWriteRetry = pendingWriteRetry,
                        totalModelTurns = modelTurns,
                        totalToolCalls = toolCallsExecuted,
                        usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                        egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                        usedOneTimeEgress = runUsedOneTimeEgress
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

                currentCoroutineContext().ensureActive()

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
                            usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                            egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                            usedOneTimeEgress = runUsedOneTimeEgress
                        )
                    }
                    is ModelResult.Success -> {
                        modelResult.usage?.let { u ->
                            hasUsage = true
                            promptTokensSum += (u.promptTokens ?: 0)
                            completionTokensSum += (u.completionTokens ?: 0)
                        }

                        if (modelResult.toolCalls.isEmpty()) {
                            val baseAnswer = modelResult.assistantText?.trim().orEmpty()
                            val truncatedSuffix = if (modelResult.finishReason == "length") {
                                "\n\n[Note: Response was truncated due to max_tokens limit.]"
                            } else {
                                ""
                            }
                            val answerWithNotice = when {
                                hasUncertainWrite && baseAnswer.isNotBlank() ->
                                    "$baseAnswer$truncatedSuffix\n\n[Note: At least one write operation has OUTCOME_UNKNOWN. Use safe same-key retry or verify the target app before creating new writes.]"
                                baseAnswer.isBlank() && hasUncertainWrite ->
                                    "A write operation has OUTCOME_UNKNOWN and may still have committed. Use safe same-key retry or verify the target app."
                                baseAnswer.isBlank() ->
                                    "(No response content returned by model.)"
                                else ->
                                    baseAnswer + truncatedSuffix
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
                                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                                egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                                usedOneTimeEgress = runUsedOneTimeEgress
                            )
                        }

                        // Append assistant tool_calls turn BEFORE matching TOOL results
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

                            // Guard duplicate or blank toolCall IDs
                            if (toolCall.id.isBlank() || !seenToolCallIdsAcrossRun.add(toolCall.id)) {
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id.ifBlank { "invalid-id" },
                                        appId = "protocol",
                                        appName = "Protocol Guard",
                                        aapToolName = toolCall.name,
                                        modelAlias = toolCall.name,
                                        sideEffect = SideEffect.READ_ONLY,
                                        argumentKeys = emptyList(),
                                        status = "DUPLICATE_TOOL_CALL_ID"
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "DUPLICATE_TOOL_CALL_ID",
                                            message = "Duplicate or blank tool_call_id '${toolCall.id}' rejected."
                                        ),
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
                                    usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                                    egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                                    usedOneTimeEgress = runUsedOneTimeEgress
                                )
                            }

                            // Guard overall remaining active Run budget BEFORE every tool call!
                            val remainingBeforeToolMs = limits.maxRunActiveDurationMs - activeElapsedMs
                            if (remainingBeforeToolMs <= 0L) {
                                return failWithBudgetTimeout(
                                    runId, toolRecords, hasUncertainWrite, pendingWriteRetry,
                                    modelTurns, toolCallsExecuted, hasUsage, promptTokensSum, completionTokensSum,
                                    runPersistentGrantsUsed, runUsedOneTimeEgress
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
                            val isWriteOp = tool.sideEffect != SideEffect.READ_ONLY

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

                            // 3. Enforce side-effect policy & pause new writes when an unresolved write is pending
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

                            // CRITICAL DUPLICATE-WRITE & POST-RESTART GUARD (Phase 2 Section 4.1):
                            // Check BOTH in-memory unresolvedWrite AND persisted PendingWriteJournal!
                            // Even after process restart (when original arguments are gone), new writes MUST remain blocked
                            // until the user explicitly resolves the old record — and old journal records are NEVER overwritten.
                            val existingUnresolvedSummary = _unresolvedWrite.value?.toPersistedSummary()
                                ?: pendingWriteRetry?.toPersistedSummary()
                                ?: _unresolvedWriteSummary.value
                                ?: pendingWriteJournal.load()
                            if (isWriteOp && existingUnresolvedSummary != null) {
                                _unresolvedWriteSummary.value = existingUnresolvedSummary
                                hasUncertainWrite = true
                                toolRecords.add(
                                    ToolExecutionRecord(
                                        toolCallId = toolCall.id,
                                        appId = tool.trustRef.appId,
                                        appName = tool.trustRef.appName,
                                        aapToolName = tool.aapToolName,
                                        modelAlias = reg.modelAlias,
                                        sideEffect = tool.sideEffect,
                                        argumentKeys = parsedArgs.keys.sorted(),
                                        status = "WRITE_PAUSED_PENDING_RESOLUTION",
                                        outcomeUncertain = true,
                                        idempotencyKey = existingUnresolvedSummary.idempotencyKey
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(
                                            status = "WRITE_PAUSED_PENDING_RESOLUTION",
                                            message = "New write blocked: an earlier write '${existingUnresolvedSummary.aapToolName}' in '${existingUnresolvedSummary.appName}' has ${existingUnresolvedSummary.state} (key=${existingUnresolvedSummary.idempotencyKey}). Do NOT repeat the write; instruct the user to verify the target app and either Safe Retry (if available) or explicitly Mark Resolved first."
                                        ),
                                        toolCallId = toolCall.id,
                                        toolName = reg.modelAlias
                                    )
                                )
                                continue
                            }

                            val canonicalArgsHash = CanonicalJson.sha256Hex(parsedArgs)

                            if (isWriteOp) {
                                _status.value = AgentRunStatusSnapshot(
                                    runId = runId,
                                    state = RunState.WAITING_APPROVAL,
                                    activeToolName = tool.aapToolName,
                                    hasUncertainWrite = hasUncertainWrite,
                                    statusMessage = "Waiting for user approval: ${tool.aapToolName}"
                                )
                                // Note: time paused in WAITING_APPROVAL is intentionally NOT added to activeElapsedMs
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
                            val idempotencyKey = if (tool.idempotencyRequired || isWriteOp) {
                                buildStableIdempotencyKey(runId, toolCallsExecuted, canonicalArgsHash)
                            } else {
                                null
                            }

                            // 4b. Pre-execution live tool definition consistency check (Phase 2 Section 4.3):
                            // Verify live sideEffect, inputSchema, outputSchema, outputDataClassification, and idempotencyRequired
                            // still match the approved/discovered tool definition before crossing IPC!
                            val liveToolNow = toolExecutor.listAuthorizedTools().firstOrNull {
                                it.trustRef.grantScopeKey == tool.trustRef.grantScopeKey && it.aapToolName == tool.aapToolName
                            }
                            val toolDefinitionMatches = liveToolNow != null &&
                                liveToolNow.sideEffect == tool.sideEffect &&
                                liveToolNow.inputSchema == tool.inputSchema &&
                                liveToolNow.outputSchema == tool.outputSchema &&
                                liveToolNow.outputDataClassification == tool.outputDataClassification &&
                                liveToolNow.idempotencyRequired == tool.idempotencyRequired
                            if (!toolDefinitionMatches) {
                                val reasonStatus = if (liveToolNow == null) "DENIED_PERMISSION" else "TOOL_DEFINITION_CHANGED"
                                val reasonMsg = if (liveToolNow == null) {
                                    "Tool '${tool.aapToolName}' on '${tool.trustRef.appId}' is no longer authorized or connected."
                                } else {
                                    "Live tool definition for '${tool.aapToolName}' changed after approval (sideEffect/schema/classification/idempotency mismatch); execution blocked."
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
                                        status = reasonStatus
                                    )
                                )
                                workingMessages.add(
                                    ModelMessage(
                                        role = ChatRole.TOOL,
                                        content = buildToolErrorPayload(status = reasonStatus, message = reasonMsg),
                                        toolCallId = toolCall.id,
                                        toolName = reg.modelAlias
                                    )
                                )
                                continue
                            }

                            // 5. Re-check remaining budget & durably pre-record write operation BEFORE crossing IPC!
                            val effectiveToolTimeout = limits.toolTimeoutMs
                                .coerceAtMost(limits.maxRunActiveDurationMs - activeElapsedMs)
                                .coerceAtLeast(1L)

                            val preRecordedWrite = if (isWriteOp && idempotencyKey != null) {
                                val op = PendingWriteRetry(
                                    runId = runId,
                                    trustRef = tool.trustRef,
                                    aapToolName = tool.aapToolName,
                                    arguments = parsedArgs,
                                    canonicalArgsHash = canonicalArgsHash,
                                    idempotencyKey = idempotencyKey,
                                    argumentKeys = parsedArgs.keys.sorted(),
                                    state = WriteOperationState.IN_FLIGHT,
                                    approvedSideEffect = tool.sideEffect,
                                    approvedInputSchema = tool.inputSchema,
                                    approvedOutputSchema = tool.outputSchema,
                                    approvedDataClassification = tool.outputDataClassification,
                                    idempotencyRequired = tool.idempotencyRequired
                                )
                                // Persist ONLY privacy-safe metadata before IPC; if journal save fails, REFUSE to dispatch!
                                val summary = op.toPersistedSummary()
                                if (!pendingWriteJournal.save(summary)) {
                                    toolRecords.add(
                                        ToolExecutionRecord(
                                            toolCallId = toolCall.id,
                                            appId = tool.trustRef.appId,
                                            appName = tool.trustRef.appName,
                                            aapToolName = tool.aapToolName,
                                            modelAlias = reg.modelAlias,
                                            sideEffect = tool.sideEffect,
                                            argumentKeys = parsedArgs.keys.sorted(),
                                            status = "JOURNAL_PERSIST_FAILED",
                                            idempotencyKey = idempotencyKey
                                        )
                                    )
                                    workingMessages.add(
                                        ModelMessage(
                                            role = ChatRole.TOOL,
                                            content = buildToolErrorPayload(
                                                status = "JOURNAL_PERSIST_FAILED",
                                                message = "Could not durably record write operation before dispatch; write was NOT executed."
                                            ),
                                            toolCallId = toolCall.id,
                                            toolName = reg.modelAlias
                                        )
                                    )
                                    continue
                                }
                                _unresolvedWriteSummary.value = summary
                                activeInFlightWrite = op
                                activeInFlightWriteCallId = toolCall.id
                                activeInFlightWriteAlias = reg.modelAlias
                                op
                            } else {
                                null
                            }

                            _status.value = AgentRunStatusSnapshot(
                                runId = runId,
                                state = RunState.EXECUTING_TOOL,
                                activeToolName = tool.aapToolName,
                                hasUncertainWrite = hasUncertainWrite,
                                statusMessage = "Executing ${tool.aapToolName}..."
                            )

                            val toolStartNs = System.nanoTime()
                            val execResult = try {
                                withTimeout(effectiveToolTimeout) {
                                    toolExecutor.executeTool(
                                        AgentToolCallRequest(
                                            trustRef = tool.trustRef,
                                            aapToolName = tool.aapToolName,
                                            arguments = parsedArgs,
                                            idempotencyKey = idempotencyKey,
                                            timeoutMs = effectiveToolTimeout
                                        )
                                    )
                                }
                            } catch (_: TimeoutCancellationException) {
                                // Note: activeInFlightWrite is NOT cleared here — handled cleanly below!
                                AgentToolCallResult(
                                    status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                                    errorType = "EXECUTION_TIMEOUT",
                                    safeErrorMessage = "Tool execution timed out after ${effectiveToolTimeout}ms; remote write outcome is unknown.",
                                    durationMs = elapsedMs(toolStartNs)
                                )
                            } finally {
                                // IMPORTANT: Do NOT clear activeInFlightWrite here!
                                // If caller cancelled the coroutine, catch(CancellationException) MUST still see activeInFlightWrite!
                                activeElapsedMs += elapsedMs(toolStartNs)
                            }

                            // Tool returned normally -> transition write operation state explicitly BEFORE cloud egress prompt!
                            if (preRecordedWrite != null) {
                                activeInFlightWrite = null
                                activeInFlightWriteCallId = null
                                activeInFlightWriteAlias = null
                                when {
                                    execResult.isSuccess -> {
                                        _unresolvedWriteSummary.value = null
                                        pendingWriteJournal.clear()
                                        // Phase 2 Section 4.3: Immediately record confirmed local write fact BEFORE waiting
                                        // for Cloud Egress confirmation, so cancelling during egress NEVER loses this write!
                                        committedLocalWritePendingEgress = ToolExecutionRecord(
                                            toolCallId = toolCall.id,
                                            appId = tool.trustRef.appId,
                                            appName = tool.trustRef.appName,
                                            aapToolName = tool.aapToolName,
                                            modelAlias = reg.modelAlias,
                                            sideEffect = tool.sideEffect,
                                            argumentKeys = parsedArgs.keys.sorted(),
                                            status = execResult.status.name,
                                            outcomeUncertain = false,
                                            cloudEgressBlocked = false,
                                            idempotencyKey = idempotencyKey,
                                            durationMs = execResult.durationMs
                                        )
                                    }
                                    execResult.isOutcomeUncertain -> {
                                        val unknownOp = preRecordedWrite.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                                        val unknownSummary = unknownOp.toPersistedSummary()
                                        hasUncertainWrite = true
                                        pendingWriteRetry = unknownOp
                                        _unresolvedWrite.value = unknownOp
                                        _unresolvedWriteSummary.value = unknownSummary
                                        pendingWriteJournal.save(unknownSummary)
                                    }
                                    else -> {
                                        // Definitive pre-commit failure (DENIED_PERMISSION, INVALID_ARGUMENTS, IDEMPOTENCY_CONFLICT, etc.)
                                        _unresolvedWriteSummary.value = null
                                        pendingWriteJournal.clear()
                                    }
                                }
                            }

                            // 6. Enforce UNIFIED DataClassification Cloud Egress Policy on BOTH read AND write outputs!
                            var cloudEgressBlocked = false
                            val toolMessageContent: String = if (execResult.isSuccess && execResult.output != null) {
                                val effectiveClassification = CloudEgressClassifier.effectiveClassification(tool.outputDataClassification)
                                val requiredScope = CloudEgressClassifier.requiredScopeForClassification(effectiveClassification)

                                val allowedToSend = if (requiredScope == null) {
                                    // PUBLIC classification
                                    true
                                } else {
                                    val persistentlyAllowed = cloudEgressStore.isAllowed(
                                        appGrantScopeKey = tool.trustRef.grantScopeKey,
                                        providerFingerprint = modelProvider.providerFingerprint,
                                        scope = requiredScope
                                    )
                                    if (persistentlyAllowed) {
                                        runPersistentGrantsUsed.add(
                                            CloudEgressGrantKey(
                                                appGrantScopeKey = tool.trustRef.grantScopeKey,
                                                providerFingerprint = modelProvider.providerFingerprint,
                                                dataScope = requiredScope
                                            )
                                        )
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
                                                classification = effectiveClassification,
                                                outputPreviewSummary = "Classification: ${effectiveClassification.name.lowercase()} | Fields: ${execResult.output.keys.sorted().joinToString()}"
                                            )
                                        )
                                        currentCoroutineContext().ensureActive()
                                        if (egressDecision == CloudEgressPromptDecision.ALLOW_ONCE) {
                                            runUsedOneTimeEgress = true
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                }

                                if (allowedToSend) {
                                    CloudEgressClassifier.wrapUntrustedToolOutput(
                                        appId = tool.trustRef.appId,
                                        aapToolName = tool.aapToolName,
                                        output = execResult.output,
                                        replayed = execResult.status == ToolExecutionStatus.REPLAYED,
                                        classification = effectiveClassification
                                    )
                                } else {
                                    cloudEgressBlocked = true
                                    CloudEgressClassifier.buildEgressDeniedMessage(
                                        appId = tool.trustRef.appId,
                                        dataScope = requiredScope!!,
                                        providerName = modelProvider.providerName,
                                        writeCommittedLocally = isWriteOp
                                    )
                                }
                            } else {
                                buildToolErrorPayload(
                                    status = if (execResult.isOutcomeUncertain) "OUTCOME_UNKNOWN" else execResult.status.name,
                                    message = execResult.safeErrorMessage ?: "Tool execution failed (${execResult.errorType ?: execResult.status.name})."
                                )
                            }

                            committedLocalWritePendingEgress = null
                            toolRecords.add(
                                ToolExecutionRecord(
                                    toolCallId = toolCall.id,
                                    appId = tool.trustRef.appId,
                                    appName = tool.trustRef.appName,
                                    aapToolName = tool.aapToolName,
                                    modelAlias = reg.modelAlias,
                                    sideEffect = tool.sideEffect,
                                    argumentKeys = parsedArgs.keys.sorted(),
                                    status = when {
                                        cloudEgressBlocked && isWriteOp -> "SUCCESS_EGRESS_DENIED"
                                        cloudEgressBlocked -> "CLOUD_EGRESS_DENIED"
                                        execResult.isOutcomeUncertain -> "OUTCOME_UNKNOWN"
                                        else -> execResult.status.name
                                    },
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
                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                usedOneTimeEgress = runUsedOneTimeEgress
            )
        } catch (_: CancellationException) {
            // Check whether a write operation had ALREADY been dispatched across IPC when cancellation hit!
            val inFlight = activeInFlightWrite
            val committedBeforeCancel = committedLocalWritePendingEgress
            if (committedBeforeCancel != null) {
                // Local write ALREADY succeeded before user cancelled during Cloud Egress prompt!
                // Preserve the confirmed write record honestly (NOT OUTCOME_UNKNOWN!).
                toolRecords.add(committedBeforeCancel.copy(cloudEgressBlocked = true))
                committedLocalWritePendingEgress = null
            }
            if (inFlight != null) {
                val unknownOp = inFlight.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val unknownSummary = unknownOp.toPersistedSummary()
                hasUncertainWrite = true
                pendingWriteRetry = unknownOp
                _unresolvedWrite.value = unknownOp
                _unresolvedWriteSummary.value = unknownSummary
                pendingWriteJournal.save(unknownSummary)
                toolRecords.add(
                    ToolExecutionRecord(
                        toolCallId = activeInFlightWriteCallId ?: "cancelled-write",
                        appId = unknownOp.trustRef.appId,
                        appName = unknownOp.trustRef.appName,
                        aapToolName = unknownOp.aapToolName,
                        modelAlias = activeInFlightWriteAlias ?: unknownOp.aapToolName,
                        sideEffect = SideEffect.WRITE,
                        argumentKeys = unknownOp.argumentKeys,
                        status = "OUTCOME_UNKNOWN",
                        outcomeUncertain = true,
                        idempotencyKey = unknownOp.idempotencyKey
                    )
                )
            }
            val uncertain = hasUncertainWrite
            val cancelMsg = when {
                uncertain ->
                    "Stopped while a write operation was in flight (OUTCOME_UNKNOWN); remote write may still have committed. Use Safe Retry (same idempotencyKey) or verify the target app."
                committedBeforeCancel != null ->
                    "Cancelled during cloud upload approval. Note: local write '${committedBeforeCancel.aapToolName}' in ${committedBeforeCancel.appName} ALREADY SUCCEEDED."
                else ->
                    "Cancelled by user."
            }
            _status.value = AgentRunStatusSnapshot(
                runId = runId,
                state = RunState.CANCELLED,
                hasUncertainWrite = uncertain,
                statusMessage = cancelMsg
            )
            return AgentRunResult(
                runId = runId,
                finalState = RunState.CANCELLED,
                assistantMessage = null,
                toolRecords = toolRecords.toList(),
                errorMessage = cancelMsg,
                hasUncertainWrite = uncertain,
                pendingWriteRetry = pendingWriteRetry,
                totalModelTurns = modelTurns,
                totalToolCalls = toolCallsExecuted,
                usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
                egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
                usedOneTimeEgress = runUsedOneTimeEgress
            )
        } finally {
            runMutex.unlock()
        }
    }

    /**
     * Explicit user-initiated safe retry for an OUTCOME_UNKNOWN write operation.
     * Mutually exclusive with active runs/dismissals via [runMutex].
     * Re-verifies canonical argument hash, persistent idempotency support, live trusted app identity,
     * live permissions, and live tool definition (sideEffect/inputSchema/outputDataClassification),
     * then executes using the EXACT original [PendingWriteRetry.idempotencyKey] so zero duplicate writes occur.
     */
    suspend fun retryTimedOutWriteWithSameKey(retry: PendingWriteRetry): AgentToolCallResult {
        if (!runMutex.tryLock()) {
            return AgentToolCallResult(
                status = ToolExecutionStatus.FAILED,
                errorType = "BUSY",
                safeErrorMessage = "Cannot run safe retry while another Agent run or resolution is in progress."
            )
        }
        return try {
            val currentHash = CanonicalJson.sha256Hex(retry.arguments)
            require(currentHash == retry.canonicalArgsHash) {
                "Retry arguments mutated; refusing to reuse idempotencyKey"
            }

            // Phase 2 Section 4.2: Only allow same-key retry for tools with verified persistent idempotency
            if (!retry.idempotencyRequired) {
                return AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    safeErrorMessage = "Safe retry refused: '${retry.aapToolName}' does not guarantee persistent idempotency. Verify '${retry.trustRef.appName}' manually and mark resolved."
                )
            }

            // Re-verify live authorized tool identity, tool definition, permissions, and inputSchema before retrying
            val liveTools = toolExecutor.listAuthorizedTools()
            val liveTool = liveTools.firstOrNull {
                it.trustRef.grantScopeKey == retry.trustRef.grantScopeKey && it.aapToolName == retry.aapToolName
            } ?: return AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = "PERMISSION_DENIED",
                safeErrorMessage = "Safe retry blocked: '${retry.aapToolName}' on '${retry.trustRef.appId}' is no longer authorized or connected."
            )

            if (!liveTool.idempotencyRequired) {
                return AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "MANUAL_VERIFICATION_REQUIRED",
                    safeErrorMessage = "Safe retry refused: live tool '${liveTool.aapToolName}' no longer declares persistent idempotency. Verify manually."
                )
            }

            val defMatches = liveTool.sideEffect == retry.approvedSideEffect &&
                (retry.approvedInputSchema == null || liveTool.inputSchema == retry.approvedInputSchema) &&
                (retry.approvedOutputSchema == null || liveTool.outputSchema == retry.approvedOutputSchema) &&
                (retry.approvedDataClassification == null || liveTool.outputDataClassification == retry.approvedDataClassification)
            if (!defMatches) {
                return AgentToolCallResult(
                    status = ToolExecutionStatus.FAILED,
                    errorType = "TOOL_DEFINITION_CHANGED",
                    safeErrorMessage = "Safe retry refused: live tool definition changed since original approval. Verify '${liveTool.trustRef.appName}' manually."
                )
            }

            val schemaViolations = JsonSchemaValidator.validate(liveTool.inputSchema, retry.arguments)
            if (schemaViolations.isNotEmpty()) {
                return AgentToolCallResult(
                    status = ToolExecutionStatus.INVALID_ARGUMENTS,
                    errorType = "INVALID_ARGUMENTS",
                    safeErrorMessage = "Safe retry blocked: stored arguments no longer match tool inputSchema (${schemaViolations.first().path})."
                )
            }

            val result = try {
                withTimeout(limits.toolTimeoutMs) {
                    toolExecutor.executeTool(
                        AgentToolCallRequest(
                            trustRef = liveTool.trustRef,
                            aapToolName = liveTool.aapToolName,
                            arguments = retry.arguments,
                            idempotencyKey = retry.idempotencyKey,
                            timeoutMs = limits.toolTimeoutMs
                        )
                    )
                }
            } catch (_: TimeoutCancellationException) {
                AgentToolCallResult(
                    status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                    errorType = "EXECUTION_TIMEOUT",
                    safeErrorMessage = "Safe retry timed out; outcome remains OUTCOME_UNKNOWN. You may retry again with the same key."
                )
            }

            if (result.isSuccess) {
                if (_unresolvedWrite.value?.idempotencyKey == retry.idempotencyKey) {
                    _unresolvedWrite.value = null
                }
                _unresolvedWriteSummary.value = null
                pendingWriteJournal.clear()
            } else if (result.isOutcomeUncertain) {
                val updated = retry.copy(state = WriteOperationState.OUTCOME_UNKNOWN)
                val updatedSummary = updated.toPersistedSummary()
                _unresolvedWrite.value = updated
                _unresolvedWriteSummary.value = updatedSummary
                pendingWriteJournal.save(updatedSummary)
            }
            result
        } finally {
            runMutex.unlock()
        }
    }

    private fun failWithBudgetTimeout(
        runId: String,
        toolRecords: List<ToolExecutionRecord>,
        hasUncertainWrite: Boolean,
        pendingWriteRetry: PendingWriteRetry?,
        modelTurns: Int,
        toolCallsExecuted: Int,
        hasUsage: Boolean,
        promptTokensSum: Int,
        completionTokensSum: Int,
        runPersistentGrantsUsed: Set<CloudEgressGrantKey>,
        runUsedOneTimeEgress: Boolean
    ): AgentRunResult {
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
            usage = if (hasUsage) TokenUsage(promptTokensSum, completionTokensSum, promptTokensSum + completionTokensSum) else null,
            egressProvenanceUsed = runPersistentGrantsUsed.toSet(),
            usedOneTimeEgress = runUsedOneTimeEgress
        )
    }

    private fun filterValidPriorMessages(
        priorMessages: List<ModelMessage>,
        activeProviderFingerprint: String
    ): List<ModelMessage> {
        return priorMessages.filter { msg ->
            // 1. Never carry over messages produced under a different provider / baseUrl / modelId
            if (msg.providerFingerprint != null && msg.providerFingerprint != activeProviderFingerprint) {
                return@filter false
            }
            // 2. One-time ALLOW_ONCE authorization is strictly scoped to that single run — never reused indefinitely
            if (msg.oneTimeEgressScoped) {
                return@filter false
            }
            // 3. Re-verify every persistent cloud egress grant that contributed to this message
            val allGrantsValid = msg.egressProvenance.all { grant ->
                grant.providerFingerprint == activeProviderFingerprint &&
                    cloudEgressStore.isAllowed(grant.appGrantScopeKey, activeProviderFingerprint, grant.dataScope)
            }
            allGrantsValid
        }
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
            val len = estimateMessageChars(msg)
            if (chars + len > limits.maxContextChars / 2 && keptReversed.isNotEmpty()) break
            chars += len
            keptReversed.add(msg)
        }
        return keptReversed.asReversed()
    }

    /**
     * Trims working messages by complete atomic Tool Calling groups while enforcing BOTH
     * [AgentRunLimits.maxContextMessages] and [AgentRunLimits.maxContextChars].
     *
     * Protocol guarantees:
     * - System message (if present) is always preserved at index 0.
     * - An ASSISTANT(tool_calls) message and all its following TOOL responses are kept or dropped atomically.
     * - Never produces an orphaned TOOL message without its owning ASSISTANT(tool_calls).
     */
    internal fun trimWorkingMessages(messages: List<ModelMessage>): List<ModelMessage> {
        if (messages.isEmpty()) return emptyList()
        val systemMsg = messages.firstOrNull { it.role == ChatRole.SYSTEM }
        val nonSystem = messages.filter { it.role != ChatRole.SYSTEM }

        // Partition non-system messages into atomic groups
        val groups = mutableListOf<List<ModelMessage>>()
        var i = 0
        while (i < nonSystem.size) {
            val cur = nonSystem[i]
            when {
                cur.role == ChatRole.ASSISTANT && cur.toolCalls.isNotEmpty() -> {
                    val expectedIds = cur.toolCalls.map { it.id }.toSet()
                    val group = mutableListOf(cur)
                    var j = i + 1
                    while (j < nonSystem.size && nonSystem[j].role == ChatRole.TOOL) {
                        val toolMsg = nonSystem[j]
                        if (toolMsg.toolCallId == null || toolMsg.toolCallId in expectedIds) {
                            group.add(toolMsg)
                        }
                        j++
                    }
                    groups.add(group)
                    i = j
                }
                cur.role == ChatRole.TOOL -> {
                    // Drop any stray orphaned TOOL message
                    i++
                }
                else -> {
                    groups.add(listOf(cur))
                    i++
                }
            }
        }

        val systemChars = systemMsg?.let { estimateMessageChars(it) } ?: 0
        val maxNonSystemMsgs = limits.maxContextMessages.coerceAtLeast(1)
        val maxNonSystemChars = (limits.maxContextChars - systemChars).coerceAtLeast(256)

        val keptGroupsReversed = mutableListOf<List<ModelMessage>>()
        var totalMsgs = 0
        var totalChars = 0

        for (group in groups.asReversed()) {
            val groupSize = group.size
            val groupChars = group.sumOf { estimateMessageChars(it) }
            val fitsCount = totalMsgs + groupSize <= maxNonSystemMsgs
            val fitsChars = totalChars + groupChars <= maxNonSystemChars

            if (fitsCount && fitsChars) {
                keptGroupsReversed.add(group)
                totalMsgs += groupSize
                totalChars += groupChars
            } else if (keptGroupsReversed.isEmpty()) {
                // Always retain the most recent atomic group; truncate oversized individual content if needed
                val budgetPerMsg = (maxNonSystemChars / groupSize).coerceAtLeast(64)
                val boundedGroup = group.map { m ->
                    val content = m.content
                    if (content != null && content.length > budgetPerMsg) {
                        m.copy(content = content.take(budgetPerMsg - 16) + "...[truncated]")
                    } else {
                        m
                    }
                }
                keptGroupsReversed.add(boundedGroup)
                break
            } else {
                break
            }
        }

        val flattened = keptGroupsReversed.asReversed().flatten()
        return if (systemMsg != null) listOf(systemMsg) + flattened else flattened
    }

    private fun estimateMessageChars(msg: ModelMessage): Int {
        val textLen = msg.content?.length ?: 0
        val callsLen = msg.toolCalls.sumOf { it.id.length + it.name.length + it.argumentsJson.length + 16 }
        return textLen + callsLen + 24
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L
}
