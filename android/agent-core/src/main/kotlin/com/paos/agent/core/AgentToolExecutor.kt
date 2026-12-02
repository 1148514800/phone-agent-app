package com.paos.agent.core

import com.paos.protocol.AapConstants
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Minimal read-only identity reference passed through Agent Runtime.
 * Runtime cannot mutate trust pins or permissions using this reference.
 */
@Serializable
data class AgentAppTrustRef(
    val deviceId: String,
    val transportKind: String,
    val principalId: String,
    val appId: String,
    val appName: String,
    val deviceName: String = if (deviceId == "local-android") "Android" else deviceId
) {
    val grantScopeKey: String
        get() = "$deviceId|$transportKind|$principalId|$appId"

    fun displayOrigin(toolName: String): String = "$deviceName / $appName / $toolName"
}

data class AgentCallableTool(
    val trustRef: AgentAppTrustRef,
    val aapToolName: String,
    val description: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject,
    val requiredPermissions: List<String>,
    val sideEffect: SideEffect,
    val idempotencyRequired: Boolean,
    val outputDataClassification: DataClassification? = null
)

data class AgentToolCallRequest(
    val trustRef: AgentAppTrustRef,
    val aapToolName: String,
    val arguments: JsonObject,
    val idempotencyKey: String? = null,
    val timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS
)

enum class WriteOperationState {
    NOT_SENT,
    IN_FLIGHT,
    CONFIRMED_SUCCESS,
    DEFINITELY_FAILED,
    OUTCOME_UNKNOWN
}

enum class ToolExecutionStatus {
    SUCCESS,
    REPLAYED,
    DENIED_PERMISSION,
    DENIED_UNAVAILABLE,
    INVALID_ARGUMENTS,
    IDEMPOTENCY_CONFLICT,
    TIMEOUT_OUTCOME_UNKNOWN,
    OUTCOME_UNKNOWN,
    FAILED
}

data class AgentToolCallResult(
    val status: ToolExecutionStatus,
    val output: JsonObject? = null,
    val errorCode: Int? = null,
    val errorType: String? = null,
    val safeErrorMessage: String? = null,
    val durationMs: Long = 0L
) {
    val isSuccess: Boolean get() = status == ToolExecutionStatus.SUCCESS || status == ToolExecutionStatus.REPLAYED
    val isOutcomeUncertain: Boolean
        get() = status == ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN || status == ToolExecutionStatus.OUTCOME_UNKNOWN
}

/**
 * Restricted execution-only boundary exposed to Agent Runtime (Phase 1 Section 4.1).
 *
 * Agent Runtime holds ONLY this interface — NEVER PhoneGateway, PermissionStore, or
 * AppIdentityRegistryStore — ensuring the model can never self-grant/revoke permissions,
 * alter app trust bindings, or bypass user confirmation.
 */
interface AgentToolExecutor {
    /** Returns ONLY currently connected, conflict-free, and user-authorized tools. */
    suspend fun listAuthorizedTools(): List<AgentCallableTool>

    /** Executes a single structured tool request after re-checking identity and permissions. */
    suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult
}
