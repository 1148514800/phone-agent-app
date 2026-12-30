package com.paos.agent.core

import com.paos.protocol.AapCodec
import com.paos.protocol.AapConstants
import com.paos.protocol.JsonSchemaValidator
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonObject

internal fun ToolCallSpec.parseArguments(): JsonObject? =
    if (argumentsJson.isBlank()) null else try {
        AapCodec.json.parseToJsonElement(argumentsJson) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

/** Run-local only. No raw output is retained. */
internal class ReadPin(
    val tool: AgentCallableTool, val args: JsonObject, val index: Int, val route: (suspend () -> Boolean)?
)

/** Each child updates only its own slot. The parent consumes slots in model order after joining. */
internal class PendingRead(
    val call: ToolCallSpec,
    val tool: AgentCallableTool,
    val args: JsonObject
) {
    var started = false
    var outcome: SecureToolExecutionOutcome? = null

    suspend fun execute(
        executor: SecureToolExecutor, caller: TrustedCallerPrincipal, runId: String, sequence: Int,
        limits: AgentRunLimits, deadline: ActiveDeadline, denial: () -> String?,
        onState: ((SecureExecutionPhase, String) -> Unit)? = null
    ) {
        val remaining = deadline.remainingMs()
        val timeout = limits.toolTimeoutMs.coerceAtMost(remaining).coerceAtLeast(1L)
        outcome = executor.execute(SecureToolExecutionRequest(
            caller = caller, runId = runId, trustRef = tool.trustRef, aapToolName = tool.aapToolName,
            modelAlias = call.name, arguments = args, expectedToolDefinition = tool, callSequence = sequence,
            timeoutMs = timeout, approvalTimeoutMs = limits.approvalTimeoutMs, allowDestructive = false,
            verificationBudgetMs = if (tool.trustRef.isLocalBinderTransport && executor.liveToolExecutor.supportsTargetedDiscovery)
                (remaining - timeout).coerceIn(0L, AapConstants.DEFAULT_TIMEOUT_MS) else 0L,
            preDispatchAuthorize = denial,
            onStateChanged = { phase, message ->
                started = true
                onState?.invoke(phase, message)
            }
        ))
    }

    /** A completed or interrupted read that never crossed the evidence gate cannot prove a goal. */
    fun interruptedRecord() = ToolExecutionRecord(
        toolCallId = call.id, appId = tool.trustRef.appId, appName = tool.trustRef.appName,
        aapToolName = tool.aapToolName, modelAlias = call.name, sideEffect = SideEffect.READ_ONLY,
        argumentKeys = args.keys.sorted(), status = outcome?.let { result ->
            result.blockedStatus ?: if (result.isSuccess) "READ_RETURNED_UNUSED" else result.toolResult.status.name
        } ?: if (started) "READ_INTERRUPTED" else "NOT_DISPATCHED",
        durationMs = outcome?.executionDurationMs ?: 0L, cloudEgressBlocked = true,
        deviceId = tool.trustRef.deviceId, deviceName = tool.trustRef.deviceName,
        targetGrantScopeKey = tool.trustRef.grantScopeKey, dataClassification = tool.outputDataClassification
    )
}

/** Reject prefetch as a unit. The normal loop still processes each call, including protocol errors. */
internal fun independentReads(
    calls: List<ToolCallSpec>, seen: Set<String>, registry: ToolRegistry, policy: AgentRunExecutionPolicy
): List<PendingRead> {
    val apps = mutableSetOf<String>()
    return calls.map { call ->
        if (call.id in seen || call.name == CapabilityDemand.DISCOVER_TOOL_NAME) return emptyList()
        val tool = registry.resolveByAlias(call.name)?.tool ?: return emptyList()
        if (tool.sideEffect != SideEffect.READ_ONLY || !tool.trustRef.isLocalBinderTransport ||
            !apps.add(tool.trustRef.grantScopeKey) || !policy.isToolAllowed(tool)) return emptyList()
        val args = call.parseArguments() ?: return emptyList()
        if (JsonSchemaValidator.validate(tool.inputSchema, args).isNotEmpty()) return emptyList()
        PendingRead(call, tool, args)
    }
}

/** Coalesce only a complete same-turn breakdown from a single structured aggregate.
 * No cached reads, approval rechecks, version changes or distinct ranges are merged. */
internal fun compactSummaries(calls: List<ToolCallSpec>, registry: ToolRegistry, goal: String): List<ToolCallSpec> {
    if (calls.size < 2 || calls.any { it.name != calls.first().name }) return calls
    val tool = registry.resolveByAlias(calls.first().name)?.tool ?: return calls
    if (tool.sideEffect != SideEffect.READ_ONLY || !tool.trustRef.isLocalBinderTransport || !tool.suppliesFact()) return calls
    val fields = tool.outputSchema["properties"] as? JsonObject ?: return calls
    val items = (fields["categories"] as? JsonObject)?.get("items") as? JsonObject ?: return calls
    val columns = items["properties"] as? JsonObject ?: return calls
    if (!columns.keys.containsAll(listOf("category","count","total","percent"))) return calls
    val args = calls.map { it.parseArguments() ?: return calls }
    if (args.any { JsonSchemaValidator.validate(tool.inputSchema,it).isNotEmpty() }) return calls
    val root = args.indexOfFirst { "category" !in it }
    if (root < 0 || args.any { it - "category" != args[root] }) return calls
    if (!Regex("分类|全部|breakdown|by category",RegexOption.IGNORE_CASE).containsMatchIn(goal)) return calls
    return listOf(calls[root])
}
