package com.paos.transport.https

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceTrustStore
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiscoveredRemoteDeviceSnapshot(
    val peer: TrustedPeerDevice,
    val reachable: Boolean,
    val statusMessage: String,
    val apps: List<RemoteDiscoveredApp>
)

data class RemoteDiscoveredApp(
    val appId: String,
    val appName: String,
    val appVersion: String,
    val tools: List<AgentCallableTool>
)

/**
 * Unifies local Android Binder tools and paired remote HTTPS device tools into a single
 * [AgentToolExecutor] (Phase 3 Sections 6 & 12).
 *
 * Guarantees:
 * - Zero device-specific Agent Loop: local and remote tools register through the same [ToolRegistry].
 * - Offline or unreachable remote devices degrade gracefully and NEVER break local Notes/Todo execution.
 * - Cross-device identity isolation: remote tools carry `deviceId = peer.deviceId`, `transportKind = "https-mtls"`,
 *   and `principalId = "cert:<sha256[0..15]>"`, ensuring zero routing collisions or permission inheritance.
 */
class CompositeDeviceToolExecutor(
    private val localExecutor: AgentToolExecutor,
    private val trustStore: DeviceTrustStore,
    private val remoteClient: HttpsDeviceClient,
    private val localDeviceIdProvider: () -> String,
    private val discoveryTimeoutMs: Int = DeviceProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS.toInt()
) : AgentToolExecutor {

    private val _remoteSnapshots = MutableStateFlow<Map<String, DiscoveredRemoteDeviceSnapshot>>(emptyMap())
    val remoteSnapshots: StateFlow<Map<String, DiscoveredRemoteDeviceSnapshot>> = _remoteSnapshots.asStateFlow()

    /**
     * Refreshes discovered remote apps/tools for a single paired peer (used by Devices UI "Refresh").
     */
    suspend fun refreshPeer(peer: TrustedPeerDevice): DiscoveredRemoteDeviceSnapshot {
        val appsResult = remoteClient.listApps(peer, timeoutMs = discoveryTimeoutMs)
        val snapshot = when (appsResult) {
            is RemoteRpcResult.Failure -> {
                trustStore.recordConnectionStatus(peer.deviceId, "OFFLINE")
                DiscoveredRemoteDeviceSnapshot(
                    peer = peer,
                    reachable = false,
                    statusMessage = appsResult.safeMessage,
                    apps = emptyList()
                )
            }
            is RemoteRpcResult.Success -> {
                trustStore.recordConnectionStatus(peer.deviceId, "ONLINE")
                val discoveredApps = mutableListOf<RemoteDiscoveredApp>()
                for (appSummary in appsResult.value.apps) {
                    val toolsRes = remoteClient.listTools(peer, appSummary.appId, timeoutMs = discoveryTimeoutMs)
                    if (toolsRes is RemoteRpcResult.Success) {
                        val grantedSet = toolsRes.value.grantedToolNames.toSet()
                        val trustRef = AgentAppTrustRef(
                            deviceId = peer.deviceId,
                            transportKind = "https-mtls",
                            principalId = "cert:${peer.certSha256.take(16)}",
                            appId = toolsRes.value.appId,
                            appName = toolsRes.value.appName,
                            deviceName = peer.deviceName
                        )
                        val callableTools = toolsRes.value.tools
                            .filter { it.name in grantedSet }
                            .map { desc ->
                                AgentCallableTool(
                                    trustRef = trustRef,
                                    aapToolName = desc.name,
                                    description = desc.description,
                                    inputSchema = desc.inputSchema,
                                    outputSchema = desc.outputSchema,
                                    requiredPermissions = desc.requiredPermissions,
                                    sideEffect = desc.sideEffect,
                                    idempotencyRequired = desc.idempotency.required,
                                    outputDataClassification = desc.outputDataClassification
                                )
                            }
                        discoveredApps.add(
                            RemoteDiscoveredApp(
                                appId = toolsRes.value.appId,
                                appName = toolsRes.value.appName,
                                appVersion = toolsRes.value.appVersion,
                                tools = callableTools
                            )
                        )
                    }
                }
                val totalTools = discoveredApps.sumOf { it.tools.size }
                DiscoveredRemoteDeviceSnapshot(
                    peer = peer,
                    reachable = true,
                    statusMessage = "Online • ${discoveredApps.size} app(s), $totalTools authorized tool(s)",
                    apps = discoveredApps
                )
            }
        }
        _remoteSnapshots.value = _remoteSnapshots.value + (peer.deviceId to snapshot)
        return snapshot
    }

    fun removePeerSnapshot(deviceId: String) {
        _remoteSnapshots.value = _remoteSnapshots.value - deviceId
    }

    override suspend fun listAuthorizedTools(): List<AgentCallableTool> {
        val combined = mutableListOf<AgentCallableTool>()
        combined.addAll(localExecutor.listAuthorizedTools())

        val enabledPeers = trustStore.peers.value.filter { it.outboundToolsEnabled }
        for (peer in enabledPeers) {
            try {
                val snap = refreshPeer(peer)
                if (snap.reachable) {
                    snap.apps.forEach { combined.addAll(it.tools) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Offline remote device must NEVER break local tool discovery!
            }
        }
        return combined
    }

    override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
        val localDevId = localDeviceIdProvider()
        if (request.trustRef.transportKind != "https-mtls" || request.trustRef.deviceId == localDevId) {
            return localExecutor.executeTool(request)
        }

        // Re-verify peer is STILL paired, enabled, and matches pinned cert prefix LIVE before calling!
        val peer = trustStore.findByDeviceId(request.trustRef.deviceId)
            ?: return AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = DeviceErrorType.DEVICE_NOT_PAIRED.name,
                safeErrorMessage = "Remote device '${request.trustRef.deviceName}' is no longer paired."
            )
        if (!peer.outboundToolsEnabled) {
            return AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = DeviceErrorType.DEVICE_PERMISSION_DENIED.name,
                safeErrorMessage = "Remote tools for '${peer.deviceName}' are disabled."
            )
        }
        val expectedPrincipal = "cert:${peer.certSha256.take(16)}"
        if (request.trustRef.principalId != expectedPrincipal) {
            return AgentToolCallResult(
                status = ToolExecutionStatus.DENIED_PERMISSION,
                errorType = DeviceErrorType.DEVICE_IDENTITY_MISMATCH.name,
                safeErrorMessage = "Pinned certificate mismatch for remote device '${peer.deviceName}'."
            )
        }

        val cachedTool = _remoteSnapshots.value[peer.deviceId]
            ?.apps?.firstOrNull { it.appId == request.trustRef.appId }
            ?.tools?.firstOrNull { it.aapToolName == request.aapToolName }
        val isWrite = (cachedTool?.sideEffect ?: SideEffect.READ_ONLY) != SideEffect.READ_ONLY

        val startNs = System.nanoTime()
        val rpcResult = remoteClient.callTool(
            peer = peer,
            appId = request.trustRef.appId,
            toolName = request.aapToolName,
            arguments = request.arguments,
            operationId = request.idempotencyKey,
            isWrite = isWrite,
            toolTimeoutMs = request.timeoutMs,
            readTimeoutMs = (request.timeoutMs.toInt() + 5_000).coerceAtLeast(10_000)
        )
        val durationMs = (System.nanoTime() - startNs) / 1_000_000L

        return when (rpcResult) {
            is RemoteRpcResult.Success -> {
                trustStore.recordConnectionStatus(peer.deviceId, "ONLINE")
                val r = rpcResult.value
                AgentToolCallResult(
                    status = if (r.replayed) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS,
                    output = r.output,
                    durationMs = durationMs
                )
            }
            is RemoteRpcResult.Failure -> {
                if (rpcResult.preSendFailure) {
                    trustStore.recordConnectionStatus(peer.deviceId, "OFFLINE")
                }
                val mappedStatus = when {
                    rpcResult.outcomeUncertain -> ToolExecutionStatus.OUTCOME_UNKNOWN
                    rpcResult.errorType == DeviceErrorType.DEVICE_PERMISSION_DENIED ||
                        rpcResult.errorType == DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED ||
                        rpcResult.errorType == DeviceErrorType.DEVICE_NOT_PAIRED ||
                        rpcResult.errorType == DeviceErrorType.USER_APPROVAL_REJECTED ||
                        rpcResult.errorType == DeviceErrorType.USER_APPROVAL_EXPIRED -> ToolExecutionStatus.DENIED_PERMISSION
                    rpcResult.errorType == DeviceErrorType.IDEMPOTENCY_CONFLICT -> ToolExecutionStatus.IDEMPOTENCY_CONFLICT
                    rpcResult.errorType == DeviceErrorType.INVALID_ARGUMENTS -> ToolExecutionStatus.INVALID_ARGUMENTS
                    rpcResult.errorType == DeviceErrorType.APP_UNAVAILABLE ||
                        rpcResult.errorType == DeviceErrorType.SERVER_STOPPED -> ToolExecutionStatus.DENIED_UNAVAILABLE
                    else -> ToolExecutionStatus.FAILED
                }
                AgentToolCallResult(
                    status = mappedStatus,
                    errorCode = rpcResult.errorType.code,
                    errorType = rpcResult.errorType.name,
                    safeErrorMessage = rpcResult.safeMessage,
                    durationMs = durationMs
                )
            }
        }
    }
}
