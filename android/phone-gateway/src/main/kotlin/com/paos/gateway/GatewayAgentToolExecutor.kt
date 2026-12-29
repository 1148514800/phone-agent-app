package com.paos.gateway

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.LocalBinderToolSource
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.AapErrorType
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Restricted execution-only adapter exposing ONLY authorized, connected, conflict-free tools
 * to [com.paos.agent.core.AgentRuntime] (Phase 1 Section 4.1 & Phase 1.1 Sections 1, 3).
 *
 * AgentRuntime receives only [AgentToolExecutor] and never holds [PhoneGateway],
 * [PermissionStore], or [AppIdentityRegistryStore].
 */
class GatewayAgentToolExecutor(
    private val gateway: PhoneGateway
) : AgentToolExecutor, LocalBinderToolSource {

    override suspend fun listAuthorizedLocalBinderTools() = listAuthorizedTools()

    override val supportsTargetedDiscovery: Boolean get() = true

    override val pinsLocalGeneration = true

    override suspend fun findAuthorizedLocalTool(ref: AgentAppTrustRef, name: String): AgentCallableTool? {
        val app = gateway.connectedApp(ref.appId, ref.grantScopeKey) ?: return null
        val tool = app.tools.singleOrNull { it.name == name } ?: return null
        return if (gateway.effectiveGrantsFor(app.identity).containsAll(tool.requiredPermissions))
            app.toCallable(tool) else null
    }

    override fun localCapabilityHints() = gateway.apps.value.mapNotNull { it.discoveryHint }

    override suspend fun prepareLocalApps(appIds: Set<String>?) {
        when {
            appIds == null -> gateway.ensureAllApps()
            appIds.isNotEmpty() -> gateway.ensureApps(appIds)
        }
    }

    override suspend fun listAuthorizedTools(): List<AgentCallableTool> =
        gateway.currentApps().filter { it.status == AppConnectionStatus.CONNECTED }.flatMap { app ->
            app.authorizedTools(gateway.effectiveGrantsFor(app.identity))
        }

    override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
        // 1. Re-verify app is CONNECTED and matches exact trusted identity (default-deny on drift/conflict)
        val startedNs = System.nanoTime()
        val liveApp = gateway.resolveForCall(
            request.trustRef.appId, request.aapToolName, request.timeoutMs, request.trustRef.grantScopeKey
        )?.takeIf {
            it.status == AppConnectionStatus.CONNECTED
        } ?: return AgentToolCallResult(
            status = ToolExecutionStatus.DENIED_UNAVAILABLE,
            errorCode = AapErrorType.APP_UNAVAILABLE.code,
            errorType = AapErrorType.APP_UNAVAILABLE.name,
            safeErrorMessage = "Target app '${request.trustRef.appId}' is unavailable, disconnected, or failed identity match."
        )

        // 2. Re-verify tool is registered on this verified app
        val toolDescriptor = liveApp.tools.firstOrNull { it.name == request.aapToolName }
            ?: return AgentToolCallResult(
                status = ToolExecutionStatus.FAILED,
                errorCode = AapErrorType.TOOL_NOT_FOUND.code,
                errorType = AapErrorType.TOOL_NOT_FOUND.name,
                safeErrorMessage = "Tool '${request.aapToolName}' is not registered on '${liveApp.appId}'."
            )

        if (request.expectedToolDefinitionHash != null &&
            liveApp.toCallable(toolDescriptor).toolDefinitionHash() != request.expectedToolDefinitionHash
        ) return AgentToolCallResult(
            status = ToolExecutionStatus.DENIED_UNAVAILABLE,
            errorCode = AapErrorType.APP_UNAVAILABLE.code,
            errorType = AapErrorType.APP_UNAVAILABLE.name,
            safeErrorMessage = "The authorized tool definition changed before dispatch."
        )

        // Capture before dispatch. The user can revoke and regrant while the provider,
        // a sibling call or a prompt is outstanding. A fresh grant permits only fresh data.
        val readGrant: (() -> Boolean)? = if (toolDescriptor.sideEffect == SideEffect.READ_ONLY) {
            val store = gateway.permissionStore
            val identity = liveApp.identity
            val permissions = toolDescriptor.requiredPermissions
            val epoch = store.revocationEpoch(identity, permissions)
            fun(): Boolean = !store.loadFailed && store.revocationEpoch(identity, permissions) == epoch
        } else null

        // PhoneGateway checks grants before verification and again atomically at the Binder dispatch boundary.
        val callRes = gateway.callTool(
            appId = liveApp.appId,
            toolName = toolDescriptor.name,
            arguments = request.arguments,
            idempotencyKey = request.idempotencyKey,
            timeoutMs = request.timeoutMs - (System.nanoTime() - startedNs) / 1_000_000L,
            expectedAppInstanceGeneration = request.expectedAppInstanceGeneration,
            expectedApp = liveApp,
            verifyToolDefinition = request.expectedToolDefinitionHash != null,
            verificationBudgetMs = request.verificationBudgetMs,
            callerAuthorizeAtDispatch = request.preDispatchAuthorize,
            onConfirmedNotDispatched = request.onConfirmedNotDispatched
        )

        // A matching package and generation after reconnection do not identify the original route.
        val readRoute: (suspend () -> Boolean)? = if (readGrant != null) {
            val scope = liveApp.identity.grantScopeKey
            { gateway.connectedApp(liveApp.appId, scope) === liveApp && readGrant() }
        } else null
        val env = callRes.envelope
        return if (env.isSuccess) {
            val resultObj = env.result
            val outputObj = resultObj?.get("output")?.jsonObject
            val replayed = resultObj?.get("replayed")?.jsonPrimitive?.booleanOrNull ?: false
            AgentToolCallResult(
                status = if (replayed) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS,
                output = outputObj, readRouteCurrent = readRoute, readGrantCurrent = readGrant,
                durationMs = callRes.durationMs
            )
        } else {
            val err = env.error
            val errType = err?.data?.errorType?.let { AapErrorType.fromNameOrNull(it) }
            val detailsOutcomeUnknown = err?.data?.details?.get("outcomeUnknown") == JsonPrimitive(true)
            val notDispatched = err?.data?.details?.get("dispatched") == JsonPrimitive(false)
            val isWriteOp = toolDescriptor.sideEffect != SideEffect.READ_ONLY

            val mappedStatus = when {
                errType == AapErrorType.EXECUTION_TIMEOUT -> {
                    if (isWriteOp && notDispatched && !detailsOutcomeUnknown) {
                        ToolExecutionStatus.DENIED_UNAVAILABLE
                    } else {
                        ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN
                    }
                }
                // Post-dispatch failures on WRITE tools (including DeadObjectException / RemoteException
                // / APP_UNAVAILABLE after dispatch, response parse failure, or outputSchema violation)
                // MUST NEVER be treated as "definitely not executed"!
                isWriteOp && (detailsOutcomeUnknown || (!notDispatched && errType == AapErrorType.APP_UNAVAILABLE) || errType == AapErrorType.EXECUTION_FAILED) ->
                    ToolExecutionStatus.OUTCOME_UNKNOWN
                errType == AapErrorType.APP_INSTANCE_CHANGED -> ToolExecutionStatus.FAILED
                errType == AapErrorType.BUSINESS_REJECTED -> ToolExecutionStatus.BUSINESS_REJECTED
                errType == AapErrorType.PERMISSION_DENIED -> ToolExecutionStatus.DENIED_PERMISSION
                errType == AapErrorType.APP_UNAVAILABLE -> ToolExecutionStatus.DENIED_UNAVAILABLE
                errType == AapErrorType.INVALID_ARGUMENTS -> ToolExecutionStatus.INVALID_ARGUMENTS
                errType == AapErrorType.IDEMPOTENCY_CONFLICT -> ToolExecutionStatus.IDEMPOTENCY_CONFLICT
                else -> ToolExecutionStatus.FAILED
            }
            AgentToolCallResult(
                status = mappedStatus, readRouteCurrent = readRoute, readGrantCurrent = readGrant,
                errorCode = err?.code,
                errorType = err?.data?.errorType,
                errorDetails = if (mappedStatus == ToolExecutionStatus.BUSINESS_REJECTED) err?.data?.details else null,
                safeErrorMessage = when {
                    errType == AapErrorType.APP_INSTANCE_CHANGED ->
                        "Target app '${liveApp.appId}' instance generation changed before execution; write was NOT executed."
                    mappedStatus == ToolExecutionStatus.BUSINESS_REJECTED ->
                        err?.message?.take(300)?.ifBlank { null }
                            ?: "Business constraint rejected '${toolDescriptor.name}'; no changes were written."
                    mappedStatus == ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN ->
                        "Execution timed out; remote write outcome is unknown. Retry only with the same idempotencyKey."
                    mappedStatus == ToolExecutionStatus.OUTCOME_UNKNOWN ->
                        "Remote execution outcome is unknown (communication or response validation error after dispatch). Do not blindly repeat with a new key."
                    mappedStatus == ToolExecutionStatus.DENIED_PERMISSION ->
                        "Permission denied for '${toolDescriptor.name}'."
                    mappedStatus == ToolExecutionStatus.DENIED_UNAVAILABLE ->
                        "Target app '${liveApp.appId}' is currently unavailable."
                    mappedStatus == ToolExecutionStatus.IDEMPOTENCY_CONFLICT ->
                        "Idempotency conflict: key was already used with different arguments."
                    mappedStatus == ToolExecutionStatus.INVALID_ARGUMENTS ->
                        "Invalid arguments rejected for '${toolDescriptor.name}'."
                    else ->
                        "Tool execution failed (${err?.data?.errorType ?: "EXECUTION_FAILED"})."
                },
                durationMs = callRes.durationMs
            )
        }
    }

    override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? {
        val liveApp = gateway.connectedApp(trustRef.appId, trustRef.grantScopeKey) ?: return null
        // Phase 3.8.1 P1-01: STRICT live query only — NEVER fall back to cached liveApp.instanceGeneration!
        return gateway.queryLiveAppInstanceGeneration(liveApp.appId, expectedApp = liveApp)
    }
}

/** Local and mTLS discovery use the same projection of each verified descriptor. */
internal fun DiscoveredApp.authorizedTools(grants: Set<String>) =
    tools.filter { grants.containsAll(it.requiredPermissions) }.map { toCallable(it) }

private fun DiscoveredApp.toCallable(tool: ToolDescriptor) = AgentCallableTool(
    trustRef = AgentAppTrustRef(
        deviceId = identity.deviceId,
        transportKind = identity.transportKind,
        principalId = identity.principalId,
        appId = appId,
        appName = appName,
        deviceName = if (identity.deviceId == "local-android") "Android" else identity.deviceId
    ),
    aapToolName = tool.name,
    description = tool.description,
    inputSchema = tool.inputSchema,
    outputSchema = tool.outputSchema,
    requiredPermissions = tool.requiredPermissions,
    sideEffect = tool.sideEffect,
    idempotencyRequired = tool.idempotency.required,
    outputDataClassification = tool.outputDataClassification,
    appInstanceGeneration = instanceGeneration
)
