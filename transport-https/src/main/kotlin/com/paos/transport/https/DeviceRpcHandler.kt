package com.paos.transport.https

import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AuthorizationCheckStage
import com.paos.agent.core.CloudEgressClassifier
import com.paos.agent.core.RemoteAuthorizationCheckResult
import com.paos.agent.core.RemoteAuthorizationVerifier
import com.paos.agent.core.SafeErrorSanitizer
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceDescribeResult
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceIdentity
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceToolCallParams
import com.paos.network.DeviceToolCallResult
import com.paos.network.DeviceToolsListResult
import com.paos.network.DeviceTrustStore
import com.paos.network.EgressStatus
import com.paos.network.RemoteAppSummary
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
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
    suspend fun callToolForPeer(
        peer: TrustedPeerDevice,
        params: DeviceToolCallParams,
        isConnectionAlive: () -> Boolean = { true }
    ): DeviceRpcCallOutcome
}

data class LocalAppDescriptorSnapshot(
    val appId: String,
    val appName: String,
    val appVersion: String,
    val status: String,
    val tools: List<AgentCallableTool>
)

/**
 * Builds the authoritative [RemoteAuthorizationVerifier] wired into [SecureToolExecutor] (Phase 3.1 Section 1).
 * Re-verifies LIVE device pairing, FULL X.509 certificate SHA-256 fingerprint, target trusted app identity,
 * live tool definition digest, and per-device tool permission at EVERY stage.
 */
fun createLiveRemoteAuthorizationVerifier(
    trustStore: DeviceTrustStore,
    permissionStore: DevicePermissionStore,
    localDeviceIdProvider: () -> String? = { null }
): RemoteAuthorizationVerifier = RemoteAuthorizationVerifier { caller, trustRef, tool, stage ->
    val livePeer = trustStore.findByDeviceId(caller.deviceId)
        ?: return@RemoteAuthorizationVerifier RemoteAuthorizationCheckResult.denied(
            errorCode = "DEVICE_NOT_PAIRED",
            reason = "Remote device '${caller.deviceId}' is no longer paired (checked at ${stage.name})."
        )

    val expectedCert = DeviceCertificateGenerator.normalizeFingerprint(livePeer.certSha256)
    val actualCert = DeviceCertificateGenerator.normalizeFingerprint(caller.certSha256.orEmpty())
    if (actualCert.isBlank() || actualCert != expectedCert) {
        return@RemoteAuthorizationVerifier RemoteAuthorizationCheckResult.denied(
            errorCode = "DEVICE_IDENTITY_MISMATCH",
            reason = "Remote device certificate fingerprint mismatch (checked at ${stage.name})."
        )
    }

    val toolDefHash = SecureToolExecutor.computeToolDefinitionHash(tool)
    val toolAllowed = permissionStore.isToolAllowed(
        peerDeviceId = livePeer.deviceId,
        appId = trustRef.appId,
        toolName = tool.aapToolName,
        peerCertSha256 = actualCert,
        targetAppScopeKey = trustRef.grantScopeKey,
        toolDefinitionHash = toolDefHash,
        targetDeviceId = localDeviceIdProvider()
    )
    if (!toolAllowed) {
        return@RemoteAuthorizationVerifier RemoteAuthorizationCheckResult.denied(
            errorCode = "DEVICE_PERMISSION_DENIED",
            reason = "Device '${livePeer.deviceName}' lacks authorization for '${tool.aapToolName}' on '${trustRef.appId}' (checked at ${stage.name})."
        )
    }

    RemoteAuthorizationCheckResult.ALLOWED
}

/**
 * Unified Device RPC Backend shared by BOTH Desktop Gateway and Phone Gateway (Phase 3 & Phase 3.1).
 *
 * Phase 3.1 Hardening:
 * - Wires live [RemoteAuthorizationVerifier] directly into [SecureToolExecutor] AND registers revocation
 *   listeners so unpairing a device or revoking a tool immediately cancels pending undispatched remote approvals.
 * - Separates business execution status from cross-device return-data egress status (Section 2):
 *   a committed write whose return payload is denied egress returns `executionSucceeded = true`,
 *   `status = SUCCESS/REPLAYED`, `egressStatus = DENIED`, and `output = null` (zero data leak, zero false failure!).
 * - Enforces bounded timeout on one-time cross-device egress prompt (`egressPromptTimeoutMs`).
 */
class SecureDeviceRpcBackend(
    private val localIdentityProvider: () -> DeviceIdentity,
    private val localAppsProvider: suspend () -> List<LocalAppDescriptorSnapshot>,
    private val secureToolExecutor: SecureToolExecutor,
    private val devicePermissionStore: DevicePermissionStore,
    private val deviceTrustStore: DeviceTrustStore? = null,
    private val crossDeviceEgressPrompt: CrossDeviceEgressPrompt = DenyByDefaultCrossDeviceEgressPrompt,
    private val approvalTimeoutMs: Long = DeviceProtocol.DEFAULT_APPROVAL_TIMEOUT_MS,
    private val egressPromptTimeoutMs: Long = DeviceProtocol.DEFAULT_EGRESS_PROMPT_TIMEOUT_MS
) : DeviceRpcBackend {

    init {
        if (deviceTrustStore != null) {
            secureToolExecutor.remoteAuthorizationVerifier =
                createLiveRemoteAuthorizationVerifier(deviceTrustStore, devicePermissionStore) { localIdentityProvider().deviceId }
            deviceTrustStore.addRevocationListener { peerDeviceId ->
                secureToolExecutor.cancelPendingRequestsForDevice(peerDeviceId, "DEVICE_NOT_PAIRED")
            }
        }
        devicePermissionStore.addToolRevocationListener { peerDeviceId, appId, toolName ->
            secureToolExecutor.cancelPendingRequestsForTool(peerDeviceId, appId, toolName, "DEVICE_PERMISSION_DENIED")
        }
    }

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
        val localDevId = localIdentityProvider().deviceId
        return localAppsProvider().map { app ->
            val grantedTools = app.tools
                .filter { tool ->
                    devicePermissionStore.isToolAllowed(
                        peerDeviceId = peer.deviceId,
                        appId = app.appId,
                        toolName = tool.aapToolName,
                        peerCertSha256 = peer.certSha256,
                        targetAppScopeKey = tool.trustRef.grantScopeKey,
                        toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(tool),
                        targetDeviceId = localDevId
                    )
                }
                .map { it.aapToolName }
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
            .filter { tool ->
                devicePermissionStore.isToolAllowed(
                    peerDeviceId = peer.deviceId,
                    appId = app.appId,
                    toolName = tool.aapToolName,
                    peerCertSha256 = peer.certSha256,
                    targetAppScopeKey = tool.trustRef.grantScopeKey,
                    toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(tool),
                    targetDeviceId = id.deviceId
                )
            }
            .map { it.aapToolName }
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
        params: DeviceToolCallParams,
        isConnectionAlive: () -> Boolean
    ): DeviceRpcCallOutcome {
        val localId = localIdentityProvider()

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

        // Defense-in-depth entry check (authoritative multi-stage checks also run INSIDE SecureToolExecutor!)
        val toolDefHash = SecureToolExecutor.computeToolDefinitionHash(callableTool)
        if (!devicePermissionStore.isToolAllowed(
                peerDeviceId = peer.deviceId,
                appId = params.appId,
                toolName = params.toolName,
                peerCertSha256 = peer.certSha256,
                targetAppScopeKey = callableTool.trustRef.grantScopeKey,
                toolDefinitionHash = toolDefHash,
                targetDeviceId = localId.deviceId
            )
        ) {
            return DeviceRpcCallOutcome.Error(
                errorType = DeviceErrorType.DEVICE_PERMISSION_DENIED,
                message = "Device '${peer.deviceName}' is not granted permission to invoke '${params.toolName}' on '${params.appId}'."
            )
        }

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
                allowDestructive = false,
                isRequestAlive = isConnectionAlive
            )
        )

        if (outcome.blockedStatus != null) {
            val errType = when (outcome.blockedStatus) {
                "DEVICE_NOT_PAIRED" -> DeviceErrorType.DEVICE_NOT_PAIRED
                "DEVICE_IDENTITY_MISMATCH" -> DeviceErrorType.DEVICE_IDENTITY_MISMATCH
                "DEVICE_PERMISSION_DENIED", "DENIED_PERMISSION", "DENIED_DESTRUCTIVE_POLICY" -> DeviceErrorType.DEVICE_PERMISSION_DENIED
                "USER_REJECTED" -> DeviceErrorType.USER_APPROVAL_REJECTED
                "APPROVAL_EXPIRED" -> DeviceErrorType.USER_APPROVAL_EXPIRED
                "WRITE_PAUSED_PENDING_RESOLUTION" -> DeviceErrorType.WRITE_PAUSED_PENDING_RESOLUTION
                "IDEMPOTENCY_CONFLICT" -> DeviceErrorType.IDEMPOTENCY_CONFLICT
                "INVALID_ARGUMENTS" -> DeviceErrorType.INVALID_ARGUMENTS
                "CLIENT_DISCONNECTED" -> DeviceErrorType.CLIENT_DISCONNECTED
                "SERVER_STOPPED" -> DeviceErrorType.SERVER_STOPPED
                "TOOL_DEFINITION_CHANGED" -> DeviceErrorType.TOOL_DEFINITION_CHANGED
                "APP_INSTANCE_CHANGED" -> DeviceErrorType.APP_INSTANCE_CHANGED
                "MANUAL_VERIFICATION_REQUIRED" -> DeviceErrorType.MANUAL_VERIFICATION_REQUIRED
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
                ToolExecutionStatus.BUSINESS_REJECTED -> DeviceErrorType.BUSINESS_REJECTED
                ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN -> DeviceErrorType.EXECUTION_TIMEOUT
                ToolExecutionStatus.OUTCOME_UNKNOWN -> DeviceErrorType.OUTCOME_UNKNOWN
                ToolExecutionStatus.IDEMPOTENCY_CONFLICT -> DeviceErrorType.IDEMPOTENCY_CONFLICT
                ToolExecutionStatus.INVALID_ARGUMENTS -> DeviceErrorType.INVALID_ARGUMENTS
                ToolExecutionStatus.DENIED_PERMISSION -> DeviceErrorType.DEVICE_PERMISSION_DENIED
                ToolExecutionStatus.DENIED_UNAVAILABLE -> DeviceErrorType.APP_UNAVAILABLE
                else -> if (res.errorType == "APP_INSTANCE_CHANGED") DeviceErrorType.APP_INSTANCE_CHANGED else DeviceErrorType.EXECUTION_FAILED
            }
            return DeviceRpcCallOutcome.Error(
                errorType = errType,
                message = SafeErrorSanitizer.sanitize(res.safeErrorMessage, "Tool execution failed."),
                outcomeUncertain = res.isOutcomeUncertain
            )
        }

        // Layer 3 & PRE_EGRESS: Re-verify live device pairing/cert/permissions AND cross-device data egress BEFORE returning output!
        val isWriteOp = callableTool.sideEffect != SideEffect.READ_ONLY
        val effectiveClassification = CloudEgressClassifier.effectiveClassification(callableTool.outputDataClassification)
        val preEgressAuth = secureToolExecutor.verifyRemotePreEgress(callerPrincipal, callableTool.trustRef, callableTool)
        val egressAllowed = if (!preEgressAuth.allowed) {
            false
        } else if (devicePermissionStore.isDataEgressAllowed(
                peerDeviceId = peer.deviceId,
                appId = app.appId,
                classification = effectiveClassification,
                peerCertSha256 = peer.certSha256,
                targetAppScopeKey = callableTool.trustRef.grantScopeKey,
                targetDeviceId = localId.deviceId
            )
        ) {
            true
        } else {
            try {
                withTimeout(egressPromptTimeoutMs.coerceAtLeast(1L)) {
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
            } catch (_: TimeoutCancellationException) {
                false
            }
        }

        // Re-check PRE_EGRESS after one-time prompt if prompt was shown
        val finalEgressAllowed = egressAllowed &&
            secureToolExecutor.verifyRemotePreEgress(callerPrincipal, callableTool.trustRef, callableTool).allowed

        if (!finalEgressAllowed) {
            // Phase 3.1 Section 2: A committed WRITE operation MUST NOT be reported as execution failure
            // when return-data egress is denied! Return executionSucceeded=true + egressStatus=DENIED + output=null!
            if (isWriteOp) {
                return DeviceRpcCallOutcome.Success(
                    DeviceToolCallResult(
                        protocolVersion = DeviceProtocol.PROTOCOL_VERSION,
                        deviceId = localId.deviceId,
                        appId = app.appId,
                        toolName = callableTool.aapToolName,
                        status = res.status.name,
                        executionSucceeded = true,
                        output = null,
                        replayed = res.status == ToolExecutionStatus.REPLAYED,
                        outputDataClassification = effectiveClassification,
                        egressStatus = EgressStatus.DENIED,
                        egressMessage = "Operation succeeded on '${localId.deviceName}', but return payload (${effectiveClassification.name.lowercase()}) was withheld by cross-device data egress policy. Do NOT repeat the write.",
                        outcomeUncertain = false
                    )
                )
            }
            return DeviceRpcCallOutcome.Error(
                errorType = if (!preEgressAuth.allowed && preEgressAuth.errorCode == "DEVICE_NOT_PAIRED") {
                    DeviceErrorType.DEVICE_NOT_PAIRED
                } else {
                    DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED
                },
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
                executionSucceeded = true,
                output = res.output,
                replayed = res.status == ToolExecutionStatus.REPLAYED,
                outputDataClassification = effectiveClassification,
                egressStatus = EgressStatus.ALLOWED,
                outcomeUncertain = false
            )
        )
    }
}
