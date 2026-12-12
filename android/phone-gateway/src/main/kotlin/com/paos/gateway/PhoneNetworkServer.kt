package com.paos.gateway

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.SecureToolExecutor
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DevicePermissionStore
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceTrustStore
import com.paos.transport.https.CrossDeviceEgressPrompt
import com.paos.transport.https.DenyByDefaultCrossDeviceEgressPrompt
import com.paos.transport.https.HttpsDeviceServer
import com.paos.transport.https.LocalAppDescriptorSnapshot
import com.paos.transport.https.SecureDeviceRpcBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Foreground-controlled Phone Gateway mTLS HTTPS Network Service (Phase 3 Section 9).
 *
 * Security invariants:
 * - Default **OFF**; started/stopped explicitly by user in the Devices UI.
 * - Routes ALL incoming remote tool calls strictly through unified [SecureToolExecutor]
 *   (NEVER directly calling raw Binder or bypassing pending-write / approval locks!).
 * - Zero UPnP, zero public internet exposure, strict mTLS certificate pinning, 64 KiB cap, rate limiting.
 */
class PhoneNetworkServer(
    private val keyMaterialProvider: () -> DeviceKeyMaterial,
    private val trustStore: DeviceTrustStore,
    private val permissionStore: DevicePermissionStore,
    private val gateway: PhoneGateway,
    private val secureToolExecutor: SecureToolExecutor,
    private val crossDeviceEgressPrompt: CrossDeviceEgressPrompt = DenyByDefaultCrossDeviceEgressPrompt,
    private val approvalTimeoutMs: Long = DeviceProtocol.DEFAULT_APPROVAL_TIMEOUT_MS
) {
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _listenEndpoint = MutableStateFlow<String?>(null)
    val listenEndpoint: StateFlow<String?> = _listenEndpoint.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    private var activeServer: HttpsDeviceServer? = null

    @Synchronized
    fun start(bindHost: String = detectPreferredBindHost(), port: Int = DEFAULT_PORT): Int {
        activeServer?.let {
            if (it.isRunning.value) return it.boundPort
        }
        return try {
            val km = keyMaterialProvider()
            val backend = SecureDeviceRpcBackend(
                localIdentityProvider = { km.identity },
                localAppsProvider = { snapshotConnectedLocalApps() },
                secureToolExecutor = secureToolExecutor,
                devicePermissionStore = permissionStore,
                deviceTrustStore = trustStore,
                crossDeviceEgressPrompt = crossDeviceEgressPrompt,
                approvalTimeoutMs = approvalTimeoutMs
            )
            val server = HttpsDeviceServer(
                keyMaterial = km,
                trustStore = trustStore,
                backend = backend,
                onServerStopping = {
                    secureToolExecutor.cancelAllPendingRemoteRequests("SERVER_STOPPED")
                }
            )
            val boundPort = server.start(bindHost = bindHost.trim().ifBlank { "127.0.0.1" }, port = port)
            activeServer = server
            _isRunning.value = true
            _listenEndpoint.value = server.endpointUrl()
            _lastError.value = null
            boundPort
        } catch (e: Exception) {
            _isRunning.value = false
            _listenEndpoint.value = null
            _lastError.value = "Failed to start network service: ${e.message ?: e::class.simpleName}"
            -1
        }
    }

    @Synchronized
    fun stop() {
        activeServer?.stop()
        activeServer = null
        _isRunning.value = false
        _listenEndpoint.value = null
    }

    fun setTestResponseDropHook(hook: ((method: String, peerDeviceId: String) -> Boolean)?) {
        activeServer?.dropResponseAfterExecutionForTest = hook
    }

    private fun snapshotConnectedLocalApps(): List<LocalAppDescriptorSnapshot> {
        return gateway.apps.value
            .filter { it.status == AppConnectionStatus.CONNECTED }
            .map { app ->
                val trustRef = AgentAppTrustRef(
                    deviceId = app.identity.deviceId,
                    transportKind = app.identity.transportKind,
                    principalId = app.identity.principalId,
                    appId = app.appId,
                    appName = app.appName,
                    deviceName = if (app.identity.deviceId == "local-android") "Android" else app.identity.deviceId
                )
                val effective = gateway.effectiveGrantsFor(app.identity)
                val tools = app.tools.filter { effective.containsAll(it.requiredPermissions) }.map { t ->
                    AgentCallableTool(
                        trustRef = trustRef,
                        aapToolName = t.name,
                        description = t.description,
                        inputSchema = t.inputSchema,
                        outputSchema = t.outputSchema,
                        requiredPermissions = t.requiredPermissions,
                        sideEffect = t.sideEffect,
                        idempotencyRequired = t.idempotency.required,
                        outputDataClassification = t.outputDataClassification
                    )
                }
                LocalAppDescriptorSnapshot(
                    appId = app.appId,
                    appName = app.appName,
                    appVersion = app.appVersion,
                    status = app.status.name,
                    tools = tools
                )
            }
    }

    companion object {
        const val DEFAULT_PORT = 8443

        fun detectPreferredBindHost(): String {
            return detectLanIpv4Address() ?: "127.0.0.1"
        }

        fun detectLanIpv4Address(): String? {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    for (addr in iface.inetAddresses.toList()) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            return@runCatching addr.hostAddress
                        }
                    }
                }
                null
            }.getOrNull()
        }
    }
}
