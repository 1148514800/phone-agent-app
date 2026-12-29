package com.paos.agent.core

import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.protocol.CanonicalJson
import com.paos.protocol.AapConstants
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    @kotlinx.serialization.Transient
    val grantScopeKey: String = "$deviceId|$transportKind|$principalId|$appId"

    val isLocalBinderTransport: Boolean
        get() = (deviceId == "local" || deviceId == "local-android") &&
            (transportKind == "android-binder" || transportKind == "binder")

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
    val outputDataClassification: DataClassification? = null,
    /** Discovery snapshot used only as a compare-and-read constraint at the provider. */
    val appInstanceGeneration: String? = null
) {
    /**
     * Canonical SHA-256 hash of this tool's security-relevant definition (sideEffect, permissions,
     * data classification, idempotency, input/output schemas) used for live drift checks and
     * proactive task authorization pinning.
     */
    fun toolDefinitionHash(): String = traceStage(TraceStage.DEFINITION_HASH) {
        val canonicalObj = buildJsonObject {
            put("aapToolName", aapToolName)
            put("sideEffect", sideEffect.name)
            put("idempotencyRequired", idempotencyRequired)
            put("outputDataClassification", outputDataClassification?.name ?: "UNDECLARED")
            put("requiredPermissions", JsonArray(requiredPermissions.sorted().map { JsonPrimitive(it) }))
            put("inputSchema", inputSchema)
            put("outputSchema", outputSchema)
        }
        return CanonicalJson.sha256Hex(canonicalObj)
    }
}

data class AgentToolCallRequest(
    val trustRef: AgentAppTrustRef,
    val aapToolName: String,
    val arguments: JsonObject,
    val idempotencyKey: String? = null,
    val timeoutMs: Long = AapConstants.DEFAULT_TIMEOUT_MS,
    /**
     * Expected target APP data-lifecycle generation (Phase 3.8.1 P1-01).
     * Propagated end-to-end into the target APP's AapDispatcher so cross-instance writes/replays
     * are rejected BEFORE business execution even if APP data clears mid-flight.
     */
    val expectedAppInstanceGeneration: String? = null,
    /** Security-relevant snapshot verified before approval. Recheck at the final local route. */
    val expectedToolDefinitionHash: String? = null,
    /** Reserved only for live verification in the local gateway. Never added to tools/call. */
    val verificationBudgetMs: Long = 0L,
    /** Fast non-blocking caller/policy recheck evaluated at the final Binder dispatch commit boundary. */
    val preDispatchAuthorize: (() -> String?)? = null,
    /** Invoked strictly when a transport proves cancellation completed before crossing into remote execution. */
    val onConfirmedNotDispatched: (() -> Unit)? = null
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
    BUSINESS_REJECTED,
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
    val errorDetails: JsonObject? = null,
    val durationMs: Long = 0L,
    /** True when the remote tool executed and succeeded, but return data was withheld by cross-device egress policy. */
    val remoteEgressDenied: Boolean = false,
    val remoteEgressMessage: String? = null,
    /** Ephemeral local read lease. Never carried in model input, records or recovery state. */
    val readRouteCurrent: (suspend () -> Boolean)? = null,
    /** Local read consent continuity only. A veto, never a substitute for live authorization. */
    val readGrantCurrent: (() -> Boolean)? = null
) {
    val isSuccess: Boolean get() = status == ToolExecutionStatus.SUCCESS || status == ToolExecutionStatus.REPLAYED
    val isBusinessRejected: Boolean get() = status == ToolExecutionStatus.BUSINESS_REJECTED
    val isOutcomeUncertain: Boolean
        get() = status == ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN || status == ToolExecutionStatus.OUTCOME_UNKNOWN
}

/**
 * Result of checking whether a target app still holds the original business idempotency record
 * before permitting an automatic cross-device safe replay (Phase 3.1 Section 4).
 */
enum class IdempotencyRecordPresence {
    /** Explicitly verified that the target app still holds the business idempotency record for this key. */
    PRESENT,
    /** Explicitly verified that the target app no longer holds the record (e.g., app data was cleared). */
    MISSING,
    /** Target app / transport does not expose an existence probe. */
    UNKNOWN
}

/**
 * Restricted execution-only boundary exposed to Agent Runtime (Phase 1 Section 4.1).
 *
 * Agent Runtime holds ONLY this interface — NEVER PhoneGateway, PermissionStore, or
 * AppIdentityRegistryStore — ensuring the model can never self-grant/revoke permissions,
 * alter app trust bindings, or bypass user confirmation.
 */
interface AgentToolExecutor {
    /** Connection hints only. null requests broad lookup, empty requests none. Never conveys a grant. */
    suspend fun prepareLocalApps(appIds: Set<String>?) = Unit

    /** Opt in only when this executor supports run-scoped, lazy local discovery. */
    val supportsTargetedDiscovery: Boolean get() = false

    /** Local discovery hints only. Never a callable manifest, an app grant, or a remote query. */
    fun localCapabilityHints(): List<LocalCapabilityHint> = emptyList()

    /** Returns ONLY currently connected, conflict-free, and user-authorized tools. */
    suspend fun listAuthorizedTools(): List<AgentCallableTool>

    /** Only true for local transports that enforce the requested generation inside tools/call. */
    val pinsLocalGeneration: Boolean get() = false

    /** Executes a single structured tool request after re-checking identity and permissions. */
    suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult

    /**
     * Optional probe used before automatic replay of a previously confirmed remote write
     * (e.g., after Gateway restart or target app data wipe).
     */
    suspend fun checkIdempotencyRecordPresence(
        trustRef: AgentAppTrustRef,
        aapToolName: String,
        idempotencyKey: String
    ): IdempotencyRecordPresence = IdempotencyRecordPresence.UNKNOWN

    /**
     * Queries the target APP's live persistent data-lifecycle generation UUID (Phase 3.8 Section 3.2 Problem B).
     * Changes immediately whenever the target APP's data is cleared (`pm clear`) or reinstalled,
     * allowing [SecureToolExecutor] to refuse unsafe same-session write replays against a wiped app instance.
     */
    suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? = null
}

/**
 * Optional for composite executors whose remote tools can never be local Binder tools.
 * Return the live authorized local list, applying the same checks as full discovery.
 */
interface LocalBinderToolSource {
    /** Point lookup preserves the same live grant and unique identity checks as enumeration. */
    suspend fun findAuthorizedLocalTool(ref: AgentAppTrustRef, name: String): AgentCallableTool? {
        val tools = listAuthorizedLocalBinderTools()
        return tools.singleOrNull { it.trustRef.grantScopeKey == ref.grantScopeKey && it.aapToolName == name }
    }

    suspend fun listAuthorizedLocalBinderTools(): List<AgentCallableTool>
}
