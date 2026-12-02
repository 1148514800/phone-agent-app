package com.paos.transport.https

import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.CloudEgressClassifier
import com.paos.agent.core.SafeErrorSanitizer
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.network.DeviceDescribeResult
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceIdentity
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceToolCallParams
import com.paos.network.DeviceToolCallResult
import com.paos.network.DeviceToolsListResult
import com.paos.network.RemoteAppSummary
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.ToolDescriptor
import java.util.UUID

data class CrossDeviceEgressPromptRequest(
    val peer: TrustedPeerDevice,
    val appId: String,
    val appName: String,
    val toolName: String,
    val classification: DataClassification,
    val outputFieldKeys: List<String>
)

interface CrossDeviceEgressPrompt {
    suspend fun requestOneTimeCrossDeviceEgress(request: CrossDeviceEgressPromptRequest): Boolean
}

object DenyByDefaultCrossDeviceEgressPrompt : CrossDeviceEgressPrompt {
    override suspend fun requestOneTimeCrossDeviceEgress(request: CrossDeviceEgressPromptRequest): Boolean = false
}

sealed class DeviceRpcCallOutcome {
    data class Success(val result: DeviceToolCallResult) : DeviceRpcCallOutcome()
    data class Error(
        val errorType: DeviceErrorType,
        val message: String,
        val outcomeUncertain: Boolean = false
    ) : DeviceRpcCallOutcome()
}

interface DeviceRpcBackend {
    fun describeLocalDevice(): DeviceDescribeResult
    suspend fun listAppsForPeer(peer: TrustedPeerDevice): List<RemoteAppSummary>
    suspend fun listToolsForPeer(peer: TrustedPeerDevice, appId: String): DeviceToolsListResult?
    suspend fun callToolForPeer(peer: TrustedPeerDevice, params: DeviceToolCallParams): DeviceRpcCallOutcome
}

data class LocalAppDescriptorSnapshot(
    val appId: String,
    val appName: String,
    val appVersion: String,
    val status: String,
    val tools: List<AgentCallableTool>
)

/**
 * Unified Device RPC Backend shared by BOTH Desktop Gateway and Phone Gateway!
 *
 * Enforces strictly:
 * - Layer 2: [DevicePermissionStore.isToolAllowed] for the authenticated peer device
 * - Execution strictly through unified [SecureToolExecutor] (never raw Binder / bypassing pending-write lock!)
 * - Layer 3: [DevicePermissionStore.isDataEgressAllowed] (plus optional one-time prompt; SENSITIVE never auto-granted)
 */
class SecureDeviceRpcBackend(
    private val localIdentityProvider: () -> DeviceIdentity,
    private val localAppsProvider: suspend () -> List<LocalAppDescriptorSnapshot>,
    private val secureToolExecutor: SecureToolExecutor,
    private val devicePermissionStore: DevicePermissionStore,
    private val crossDeviceEgressPrompt: CrossDeviceEgressPrompt = DenyByDefaultCrossDeviceEgressPrompt,
    private val approvalTimeoutMs: Long = DeviceProtocol.DEFAULT_APPROVAL_TIMEOUT_MS
) : DeviceRpcBackend {

    override fun describeLocalDevice(): DeviceDescribeResult {
        val id = localIdentityProvider()
        return DeviceDescribeResult(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            deviceId = id.deviceId,
            deviceName = id.deviceName,
            deviceType = id.deviceType,
            certSha256 = id.certSha256,
            serverStatus = "ONLINE"
        )
    }

    override suspend fun listAppsForPeer(peer: TrustedPeerDevice): List<RemoteAppSummary> {
        return localAppsProvider().map { app ->
            val grantedTools = app.tools
                .map { it.aapToolName }
                .filter { devicePermissionStore.isToolAllowed(peer.deviceId, app.appId, it) }
            RemoteAppSummary(
                appId = app.appId,
                appName = app.appName,
                appVersion = app.appVersion,
                status = app.status,
                toolCount = app.tools.size,
                grantedToolNames = grantedTools
            )
        }
    }

    override suspend fun listToolsForPeer(peer: TrustedPeerDevice, appId: String): DeviceToolsListResult? {
        val id = localIdentityProvider()
        val app = localAppsProvider().firstOrNull { it.appId == appId } ?: return null
        val grantedNames = app.tools
            .map { it.aapToolName }
            .filter { devicePermissionStore.isToolAllowed(peer.deviceId, app.appId, it) }
        val descriptors = app.tools.map { tool ->
            ToolDescriptor(
                name = tool.aapToolName,
                description = tool.description,
                inputSchema = tool.inputSchema,
                outputSchema = tool.outputSchema,
                requiredPermissions = tool.requiredPermissions,
                sideEffect = tool.sideEffect,
                idempotency = IdempotencySpec(
                    required = tool.idempotencyRequired,
                    scope = if (tool.idempotencyRequired) "caller_and_tool" else "none"
                ),
                outputDataClassification = tool.outputDataClassification
            )
        }
        return DeviceToolsListResult(
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
            deviceId = id.deviceId,
            appId = app.appId,
            appName = app.appName,
            appVersion = app.appVersion,
            tools = descriptors,
            grantedToolNames = grantedNames
        )
    }

    override suspend fun callToolForPeer(
        peer: TrustedPeerDevice,
        params: DeviceToolCallParams
    ): DeviceRpcCallOutcome {
        val localId = localIdentityProvider()

        // Layer 2: Verify per-device app+tool permission BEFORE invoking SecureToolExecutor!
        if (!devicePermissionStore.isToolAllowed(peer.deviceId, params.appId, params.toolName)) {
            return DeviceRpcCallOutcome.Error(
                errorType = DeviceErrorType.DEVICE_PERMISSION_DENIED,
                message = "Device '${peer.deviceName}' is not granted permission to invoke '${params.toolName}' on '${params.appId}'."
            )
        }

        // Locate local app & tool
        val app = localAppsProvider().firstOrNull { it.appId == params.appId }
            ?: return DeviceRpcCallOutcome.Error(
                errorType = DeviceErrorType.APP_UNAVAILABLE,
                message = "App '${params.appId}' is unavailable or not connected on '${localId.deviceName}'."
            )
        val callableTool = app.tools.firstOrNull { it.aapToolName == params.toolName }
            ?: return DeviceRpcCallOutcome.Error(
                errorType = DeviceErrorType.TOOL_NOT_FOUND,
                message = "Tool '${params.toolName}' not found on '${params.appId}'."
            )

        // Execute strictly through unified SecureToolExecutor!
        val callerPrincipal = TrustedCallerPrincipal.remoteDevice(
            deviceId = peer.deviceId,
            deviceName = peer.deviceName,
            certSha256 = peer.certSha256
        )
        val reqTimeout = (params.timeoutMs ?: 10_000L).coerceIn(500L, 30_000L)
        val outcome = secureToolExecutor.execute(
            SecureToolExecutionRequest(
                caller = callerPrincipal,
                runId = "net-${UUID.randomUUID().toString().take(12)}",
                trustRef = callableTool.trustRef,
                aapToolName = callableTool.aapToolName,
                arguments = params.arguments,
                expectedToolDefinition = callableTool,
                clientOperationId = params.operationId,
                timeoutMs = reqTimeout,
                approvalTimeoutMs = approvalTimeoutMs,
                allowDestructive = false
            )
        )

        if (outcome.blockedStatus != null) {
            val errType = when (outcome.blockedStatus) {
                "USER_REJECTED" -> DeviceErrorType.USER_APPROVAL_REJECTED
                "APPROVAL_EXPIRED" -> DeviceErrorType.USER_APPROVAL_EXPIRED
                "WRITE_PAUSED_PENDING_RESOLUTION" -> DeviceErrorType.WRITE_PAUSED_PENDING_RESOLUTION
                "IDEMPOTENCY_CONFLICT" -> DeviceErrorType.IDEMPOTENCY_CONFLICT
                "INVALID_ARGUMENTS" -> DeviceErrorType.INVALID_ARGUMENTS
                "DENIED_PERMISSION", "DENIED_DESTRUCTIVE_POLICY" -> DeviceErrorType.DEVICE_PERMISSION_DENIED
                else -> DeviceErrorType.EXECUTION_FAILED
            }
            return DeviceRpcCallOutcome.Error(
                errorType = errType,
                message = SafeErrorSanitizer.sanitize(outcome.toolResult.safeErrorMessage, "Blocked (${outcome.blockedStatus})."),
                outcomeUncertain = outcome.outcomeUncertain
            )
        }

        val res = outcome.toolResult
        if (!res.isSuccess) {
            val errType = when (res.status) {
                ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, ToolExecutionStatus.OUTCOME_UNKNOWN -> DeviceErrorType.OUTCOME_UNKNOWN
                ToolExecutionStatus.IDEMPOTENCY_CONFLICT -> DeviceErrorType.IDEMPOTENCY_CONFLICT
                ToolExecutionStatus.INVALID_ARGUMENTS -> DeviceErrorType.INVALID_ARGUMENTS
                ToolExecutionStatus.DENIED_PERMISSION -> DeviceErrorType.DEVICE_PERMISSION_DENIED
                ToolExecutionStatus.DENIED_UNAVAILABLE -> DeviceErrorType.APP_UNAVAILABLE
                else -> DeviceErrorType.EXECUTION_FAILED
            }
            return DeviceRpcCallOutcome.Error(
                errorType = errType,
                message = SafeErrorSanitizer.sanitize(res.safeErrorMessage, "Tool execution failed."),
                outcomeUncertain = res.isOutcomeUncertain
            )
        }

        // Layer 3: Enforce Cross-Device Data Egress Authorization BEFORE transmitting output across the LAN!
        val effectiveClassification = CloudEgressClassifier.effectiveClassification(callableTool.outputDataClassification)
        val egressAllowed = if (devicePermissionStore.isDataEgressAllowed(peer.deviceId, app.appId, effectiveClassification)) {
            true
        } else {
            crossDeviceEgressPrompt.requestOneTimeCrossDeviceEgress(
                CrossDeviceEgressPromptRequest(
                    peer = peer,
                    appId = app.appId,
                    appName = app.appName,
                    toolName = callableTool.aapToolName,
                    classification = effectiveClassification,
                    outputFieldKeys = res.output?.keys?.sorted().orEmpty()
                )
            )
        }

        if (!egressAllowed) {
            return DeviceRpcCallOutcome.Error(
                errorType = DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED,
                message = "Cross-device data egress (${effectiveClassification.name.lowercase()}) from '${app.appId}' to '${peer.deviceName}' is not authorized."
            )
        }

        return DeviceRpcCallOutcome.Success(
            DeviceToolCallResult(
                protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
                deviceId = localId.deviceId,
                appId = app.appId,
                toolName = callableTool.aapToolName,
                status = res.status.name,
                output = res.output,
                replayed = res.status == ToolExecutionStatus.REPLAYED,
                outputDataClassification = effectiveClassification,
                outcomeUncertain = false
            )
        )
    }
}
