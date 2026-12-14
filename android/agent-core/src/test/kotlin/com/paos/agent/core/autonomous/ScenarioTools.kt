package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonObject

/** Keep the exact input/output schemas and trust identity supplied by each scenario. */
internal fun scenarioTool(
    trust: AgentAppTrustRef,
    name: String,
    description: String,
    effect: SideEffect,
    input: JsonObject,
    output: JsonObject,
    classification: DataClassification = if (effect == SideEffect.READ_ONLY) DataClassification.PRIVATE_CONTENT else DataClassification.METADATA,
    idempotent: Boolean = effect != SideEffect.READ_ONLY
): AgentCallableTool {
    val permission = if (effect == SideEffect.READ_ONLY) "read" else "write"
    return AgentCallableTool(
        trustRef = trust,
        aapToolName = name,
        description = description,
        sideEffect = effect,
        inputSchema = input,
        outputSchema = output,
        requiredPermissions = listOf("${name.substringBefore('.')}.$permission"),
        outputDataClassification = classification,
        idempotencyRequired = idempotent
    )
}
