package com.paos.desktop.gateway

import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.SecureToolExecutor
import com.paos.network.AtomicLockedFile
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceType
import com.paos.network.FileDevicePermissionStore
import com.paos.network.FileDeviceTrustStore
import com.paos.network.PairingBundle
import com.paos.protocol.AapCodec
import com.paos.transport.https.HttpsDeviceServer
import com.paos.transport.https.LocalAppDescriptorSnapshot
import com.paos.transport.https.SecureDeviceRpcBackend
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class DesktopGatewayState(
    val running: Boolean,
    val pid: Long,
    val deviceId: String,
    val deviceName: String,
    val certSha256: String,
    val bindHost: String,
    val port: Int,
    val endpointUrl: String,
    val startedAtIso: String
)

/**
 * Mac Desktop Gateway runtime (Phase 3 Sections 9 & 10).
 *
 * - Stores identity, pairing trust store, permissions, demo-data, and metadata logs strictly under `$PAOS_ENV_ROOT/desktop`.
 * - Defaults to explicit loopback bind (`127.0.0.1`) or user-specified LAN interface — never `0.0.0.0` by default.
 * - Routes all incoming Phone requests strictly through [SecureToolExecutor] + [SecureDeviceRpcBackend] + [HttpsDeviceServer].
 */
class DesktopGatewayRuntime(
    val envPaths: DesktopEnvPaths = DesktopEnvPaths.resolve(),
    deviceName: String = "PAOS Mac Desktop"
) {
    val keyMaterial: DeviceKeyMaterial
    val trustStore: FileDeviceTrustStore
    val permissionStore: FileDevicePermissionStore
    val remoteOperationLedger: FileRemoteOperationLedger
    val demoProvider: DesktopDemoProvider
    val secureToolExecutor: SecureToolExecutor
    val server: HttpsDeviceServer

    init {
        envPaths.ensureDirectories()
        keyMaterial = DeviceCertificateGenerator.loadOrCreateFileIdentity(
            identityDir = envPaths.identityDir,
            defaultDeviceName = deviceName,
            deviceType = DeviceType.MAC_DESKTOP
        )
        trustStore = FileDeviceTrustStore(envPaths.trustStoreFile)
        permissionStore = FileDevicePermissionStore(envPaths.permissionStoreFile)
        remoteOperationLedger = FileRemoteOperationLedger(envPaths.remoteOpLedgerFile)
        demoProvider = DesktopDemoProvider(
            demoDataDir = envPaths.demoDataDir,
            identityProvider = { keyMaterial.identity }
        )
        // Phase 3 Desktop tools are strictly READ_ONLY; reject any unexpected write by default!
        val denyWritesGate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.reject()
        }
        secureToolExecutor = SecureToolExecutor(
            toolExecutor = demoProvider.toAgentToolExecutor(),
            approvalGate = denyWritesGate,
            pendingWriteJournal = InMemoryPendingWriteJournal(),
            remoteOperationLedger = remoteOperationLedger
        )
        val backend = SecureDeviceRpcBackend(
            localIdentityProvider = { keyMaterial.identity },
            localAppsProvider = {
                listOf(
                    LocalAppDescriptorSnapshot(
                        appId = DesktopDemoProvider.APP_ID,
                        appName = DesktopDemoProvider.APP_NAME,
                        appVersion = DesktopDemoProvider.APP_VERSION,
                        status = "CONNECTED",
                        tools = demoProvider.toCallableTools()
                    )
                )
            },
            secureToolExecutor = secureToolExecutor,
            devicePermissionStore = permissionStore,
            deviceTrustStore = trustStore
        )
        server = HttpsDeviceServer(
            keyMaterial = keyMaterial,
            trustStore = trustStore,
            backend = backend,
            onServerStopping = {
                secureToolExecutor.cancelAllPendingRemoteRequests("SERVER_STOPPED")
            }
        )
    }

    fun start(bindHost: String = "127.0.0.1", port: Int = 8443): DesktopGatewayState {
        val cleanHost = bindHost.trim().ifBlank { "127.0.0.1" }
        val actualPort = server.start(cleanHost, port)
        val state = DesktopGatewayState(
            running = true,
            pid = ProcessHandle.current().pid(),
            deviceId = keyMaterial.identity.deviceId,
            deviceName = keyMaterial.identity.deviceName,
            certSha256 = keyMaterial.identity.certSha256,
            bindHost = cleanHost,
            port = actualPort,
            endpointUrl = server.endpointUrl(),
            startedAtIso = Instant.now().toString()
        )
        writeState(state)
        appendMetadataLog("START bind=$cleanHost port=$actualPort deviceId=${state.deviceId}")
        return state
    }

    fun stop() {
        server.stop()
        if (envPaths.stateFile.exists()) {
            runCatching { envPaths.stateFile.delete() }
        }
        appendMetadataLog("STOP deviceId=${keyMaterial.identity.deviceId}")
    }

    fun pairingBundle(endpointUrl: String): PairingBundle =
        keyMaterial.toPairingBundle(endpointUrl)

    private fun writeState(state: DesktopGatewayState) {
        val json = AapCodec.json.encodeToString(DesktopGatewayState.serializer(), state)
        AtomicLockedFile.updateAtomically(envPaths.stateFile) { Unit to json }
    }

    private fun appendMetadataLog(line: String) {
        runCatching {
            envPaths.logsDir.mkdirs()
            envPaths.logFile.appendText("${Instant.now()} $line\n")
        }
    }
}
