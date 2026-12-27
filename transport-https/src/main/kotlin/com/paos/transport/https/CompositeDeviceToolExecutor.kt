package com.paos.transport.https

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.IdempotencyRecordPresence
import com.paos.agent.core.LocalBinderToolSource
import com.paos.agent.core.ToolExecutionStatus
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceTrustStore
import com.paos.network.EgressStatus
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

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
 * [AgentToolExecutor] (Phase 3 & Phase 3.1).
 *
 * Phase 3.1 Hardening:
 * - Probes enabled remote peers CONCURRENTLY under a strict bounded total budget (`totalDiscoveryBudgetMs`)
 *   so offline remote devices NEVER stall local Notes/Todo tool discovery!
 * - Passes cached `outputSchema` to [HttpsDeviceClient.callTool] for strict client-side schema verification.
 * - Preserves separated execution vs. egress status (`executionSucceeded=true, egressStatus=DENIED -> remoteEgressDenied=true`)
 *   so Agent Runtime never treats a committed write with denied egress as a failed write!
 */
class CompositeDeviceToolExecutor(
    private val localExecutor: AgentToolExecutor,
    private val trustStore: DeviceTrustStore,
    private val remoteClient: HttpsDeviceClient,
    private val localDeviceIdProvider: () -> String,
    private val discoveryTimeoutMs: Int = DeviceProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS.toInt(),
    private val totalDiscoveryBudgetMs: Long = DeviceProtocol.DEFAULT_TOTAL_DISCOVERY_BUDGET_MS
) : AgentToolExecutor, LocalBinderToolSource {

    override val supportsTargetedDiscovery: Boolean get() = localExecutor.supportsTargetedDiscovery

    override suspend fun prepareLocalApps(appIds: Set<String>?) = localExecutor.prepareLocalApps(appIds)

    override val pinsLocalGeneration: Boolean get() = localExecutor.pinsLocalGeneration

    override suspend fun findAuthorizedLocalTool(ref: AgentAppTrustRef, name: String) =
        if (localExecutor is LocalBinderToolSource) localExecutor.findAuthorizedLocalTool(ref, name)
        else super<LocalBinderToolSource>.findAuthorizedLocalTool(ref, name)

    override fun localCapabilityHints() = localExecutor.localCapabilityHints()

    private val _remoteSnapshots = MutableStateFlow<Map<String, DiscoveredRemoteDeviceSnapshot>>(emptyMap())
    val remoteSnapshots: StateFlow<Map<String, DiscoveredRemoteDeviceSnapshot>> = _remoteSnapshots.asStateFlow()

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

    override suspend fun listAuthorizedLocalBinderTools(): List<AgentCallableTool> =
        localExecutor.listAuthorizedTools()

    override suspend fun listAuthorizedTools(): List<AgentCallableTool> {
        val combined = mutableListOf<AgentCallableTool>()
        combined.addAll(listAuthorizedLocalBinderTools())

        val enabledPeers = trustStore.peers.value.filter { it.outboundToolsEnabled }
        if (enabledPeers.isEmpty()) return combined

        // Concurrent bounded discovery so offline remote peers NEVER block local Notes/Todo discovery!
        val remoteTools = withTimeoutOrNull(totalDiscoveryBudgetMs) {
            coroutineScope {
                enabledPeers.map { peer ->
                    async {
                        try {
                            val snap = refreshPeer(peer)
                            if (snap.reachable) snap.apps.flatMap { it.tools } else emptyList()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
        }.orEmpty()

        combined.addAll(remoteTools)
        return combined
    }

    override suspend fun checkIdempotencyRecordPresence(
        trustRef: AgentAppTrustRef,
        aapToolName: String,
        idempotencyKey: String
    ): IdempotencyRecordPresence {
        val localDevId = localDeviceIdProvider()
        if (trustRef.transportKind != "https-mtls" || trustRef.deviceId == localDevId) {
            return localExecutor.checkIdempotencyRecordPresence(trustRef, aapToolName, idempotencyKey)
        }
        return IdempotencyRecordPresence.UNKNOWN
    }

    override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? {
        val localDevId = localDeviceIdProvider()
        if (trustRef.transportKind != "https-mtls" || trustRef.deviceId == localDevId) {
            return localExecutor.queryAppInstanceGeneration(trustRef)
        }
        return null
    }

    override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
        val localDevId = localDeviceIdProvider()
        if (request.trustRef.transportKind != "https-mtls" || request.trustRef.deviceId == localDevId) {
            return localExecutor.executeTool(request)
        }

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
            expectedOutputSchema = cachedTool?.outputSchema,
            toolTimeoutMs = request.timeoutMs,
            readTimeoutMs = (request.timeoutMs.toInt() + 5_000).coerceAtLeast(10_000)
        )
        val durationMs = (System.nanoTime() - startNs) / 1_000_000L

        return when (rpcResult) {
            is RemoteRpcResult.Success -> {
                trustStore.recordConnectionStatus(peer.deviceId, "ONLINE")
                val r = rpcResult.value
                // Defense-in-depth (Phase 3.8 Section 3.2 Problem C): never map non-success/uncertain result as SUCCESS!
                if (!r.executionSucceeded || r.outcomeUncertain || (r.status != "SUCCESS" && r.status != "REPLAYED")) {
                    AgentToolCallResult(
                        status = if (r.outcomeUncertain || isWrite) ToolExecutionStatus.OUTCOME_UNKNOWN else ToolExecutionStatus.FAILED,
                        errorType = if (r.outcomeUncertain || isWrite) DeviceErrorType.OUTCOME_UNKNOWN.name else DeviceErrorType.EXECUTION_FAILED.name,
                        safeErrorMessage = r.egressMessage ?: "Remote response did not confirm successful execution (status=${r.status}).",
                        durationMs = durationMs
                    )
                } else {
                    val egressDenied = r.egressStatus == EgressStatus.DENIED
                    AgentToolCallResult(
                        status = if (r.replayed) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS,
                        output = if (egressDenied) null else r.output,
                        durationMs = durationMs,
                        remoteEgressDenied = egressDenied,
                        remoteEgressMessage = r.egressMessage
                    )
                }
            }
            is RemoteRpcResult.Failure -> {
                if (rpcResult.preSendFailure) {
                    trustStore.recordConnectionStatus(peer.deviceId, "OFFLINE")
                }
                val mappedStatus = when {
                    rpcResult.errorType == DeviceErrorType.EXECUTION_TIMEOUT && (rpcResult.outcomeUncertain || isWrite) ->
                        ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN
                    rpcResult.outcomeUncertain || rpcResult.errorType == DeviceErrorType.OUTCOME_UNKNOWN ->
                        ToolExecutionStatus.OUTCOME_UNKNOWN
                    rpcResult.errorType == DeviceErrorType.BUSINESS_REJECTED -> ToolExecutionStatus.BUSINESS_REJECTED
                    rpcResult.errorType == DeviceErrorType.DEVICE_PERMISSION_DENIED ||
                        rpcResult.errorType == DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED ||
                        rpcResult.errorType == DeviceErrorType.DEVICE_NOT_PAIRED ||
                        rpcResult.errorType == DeviceErrorType.DEVICE_IDENTITY_MISMATCH ||
                        rpcResult.errorType == DeviceErrorType.USER_APPROVAL_REJECTED ||
                        rpcResult.errorType == DeviceErrorType.USER_APPROVAL_EXPIRED -> ToolExecutionStatus.DENIED_PERMISSION
                    rpcResult.errorType == DeviceErrorType.IDEMPOTENCY_CONFLICT -> ToolExecutionStatus.IDEMPOTENCY_CONFLICT
                    rpcResult.errorType == DeviceErrorType.INVALID_ARGUMENTS -> ToolExecutionStatus.INVALID_ARGUMENTS
                    rpcResult.errorType == DeviceErrorType.APP_UNAVAILABLE ||
                        rpcResult.errorType == DeviceErrorType.SERVER_STOPPED ||
                        rpcResult.errorType == DeviceErrorType.CLIENT_DISCONNECTED -> ToolExecutionStatus.DENIED_UNAVAILABLE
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
