package com.paos.network

import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant

/**
 * Layer 1 Trust Store: pins verified peer device identities strictly by X.509 SHA-256 fingerprint.
 *
 * Security invariants (Phase 3 Section 8):
 * - Certificate changes NEVER automatically inherit trust or permissions.
 * - Revoking a peer removes it immediately; subsequent TLS/RPC calls fail.
 * - Changing a peer's LAN IP endpoint updates only `endpointUrl` while preserving `deviceId` + `certSha256`.
 */
interface DeviceTrustStore {
    val peers: StateFlow<List<TrustedPeerDevice>>
    fun findByDeviceId(deviceId: String): TrustedPeerDevice?
    fun findByCertSha256(certSha256: String): TrustedPeerDevice?
    fun pairPeer(peer: TrustedPeerDevice)
    fun updateEndpoint(deviceId: String, newEndpointUrl: String)
    fun setOutboundToolsEnabled(deviceId: String, enabled: Boolean)
    fun recordConnectionStatus(deviceId: String, status: String, timestampIso: String = Instant.now().toString())
    fun revoke(deviceId: String): Boolean
}

open class InMemoryDeviceTrustStore(
    initial: List<TrustedPeerDevice> = emptyList()
) : DeviceTrustStore {
    protected val lock = Any()
    private val _peers = MutableStateFlow(initial)
    override val peers: StateFlow<List<TrustedPeerDevice>> = _peers.asStateFlow()

    override fun findByDeviceId(deviceId: String): TrustedPeerDevice? =
        _peers.value.firstOrNull { it.deviceId == deviceId }

    override fun findByCertSha256(certSha256: String): TrustedPeerDevice? {
        val norm = DeviceCertificateGenerator.normalizeFingerprint(certSha256)
        return _peers.value.firstOrNull { DeviceCertificateGenerator.normalizeFingerprint(it.certSha256) == norm }
    }

    override fun pairPeer(peer: TrustedPeerDevice) {
        val normFp = DeviceCertificateGenerator.normalizeFingerprint(peer.certSha256)
        val normalized = peer.copy(certSha256 = normFp, endpointUrl = peer.endpointUrl.trim().trimEnd('/'))
        synchronized(lock) {
            val existingById = _peers.value.firstOrNull { it.deviceId == normalized.deviceId }
            if (existingById != null && existingById.certSha256 != normalized.certSha256) {
                throw IllegalStateException(
                    "Certificate fingerprint changed for device '${normalized.deviceId}'. Revoke the old pairing explicitly before pairing the new certificate."
                )
            }
            val existingByCert = _peers.value.firstOrNull { it.certSha256 == normalized.certSha256 && it.deviceId != normalized.deviceId }
            if (existingByCert != null) {
                throw IllegalStateException(
                    "Certificate fingerprint is already bound to another trusted device '${existingByCert.deviceId}'."
                )
            }
            val updated = _peers.value.filterNot { it.deviceId == normalized.deviceId } + normalized
            _peers.value = updated
            onMutated(updated)
        }
    }

    override fun updateEndpoint(deviceId: String, newEndpointUrl: String) {
        val trimmed = newEndpointUrl.trim().trimEnd('/')
        require(trimmed.startsWith("https://", ignoreCase = true)) { "Endpoint must use https://" }
        synchronized(lock) {
            val updated = _peers.value.map {
                if (it.deviceId == deviceId) it.copy(endpointUrl = trimmed) else it
            }
            _peers.value = updated
            onMutated(updated)
        }
    }

    override fun setOutboundToolsEnabled(deviceId: String, enabled: Boolean) {
        synchronized(lock) {
            val updated = _peers.value.map {
                if (it.deviceId == deviceId) it.copy(outboundToolsEnabled = enabled) else it
            }
            _peers.value = updated
            onMutated(updated)
        }
    }

    override fun recordConnectionStatus(deviceId: String, status: String, timestampIso: String) {
        synchronized(lock) {
            val updated = _peers.value.map {
                if (it.deviceId == deviceId) {
                    it.copy(lastConnectedAtIso = timestampIso, lastConnectionStatus = status)
                } else {
                    it
                }
            }
            _peers.value = updated
            onMutated(updated)
        }
    }

    override fun revoke(deviceId: String): Boolean {
        synchronized(lock) {
            val before = _peers.value
            val after = before.filterNot { it.deviceId == deviceId }
            if (after.size == before.size) return false
            _peers.value = after
            onMutated(after)
            return true
        }
    }

    protected open fun onMutated(current: List<TrustedPeerDevice>) = Unit

    protected fun replaceAllLocked(updated: List<TrustedPeerDevice>) {
        _peers.value = updated
    }
}

@Serializable
private data class TrustedPeersFile(val peers: List<TrustedPeerDevice> = emptyList())

class FileDeviceTrustStore(
    private val file: File
) : InMemoryDeviceTrustStore(loadInitial(file)) {

    @Volatile
    private var lastLoadedSignature: Pair<Long, Long> = fileSignature(file)

    private fun refreshIfChangedOnDisk() {
        val sig = fileSignature(file)
        if (sig != lastLoadedSignature) {
            synchronized(lock) {
                val latestSig = fileSignature(file)
                if (latestSig != lastLoadedSignature) {
                    replaceAllLocked(loadInitial(file))
                    lastLoadedSignature = latestSig
                }
            }
        }
    }

    override fun findByDeviceId(deviceId: String): TrustedPeerDevice? {
        refreshIfChangedOnDisk()
        return super.findByDeviceId(deviceId)
    }

    override fun findByCertSha256(certSha256: String): TrustedPeerDevice? {
        refreshIfChangedOnDisk()
        return super.findByCertSha256(certSha256)
    }

    override fun pairPeer(peer: TrustedPeerDevice) {
        refreshIfChangedOnDisk()
        super.pairPeer(peer)
    }

    override fun revoke(deviceId: String): Boolean {
        refreshIfChangedOnDisk()
        return super.revoke(deviceId)
    }

    override fun onMutated(current: List<TrustedPeerDevice>) {
        file.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
            DeviceCertificateGenerator.setPosixPermissionsQuietly(parent, "rwx------")
        }
        val payload = AapCodec.json.encodeToString(TrustedPeersFile.serializer(), TrustedPeersFile(current))
        file.writeText(payload)
        DeviceCertificateGenerator.setPosixPermissionsQuietly(file, "rw-------")
        lastLoadedSignature = fileSignature(file)
    }

    companion object {
        private fun fileSignature(file: File): Pair<Long, Long> =
            if (file.exists()) file.lastModified() to file.length() else -1L to -1L

        private fun loadInitial(file: File): List<TrustedPeerDevice> {
            if (!file.exists()) return emptyList()
            return runCatching {
                AapCodec.json.decodeFromString(TrustedPeersFile.serializer(), file.readText()).peers
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * Layers 2 & 3 Authorization Store (Phase 3 Section 13):
 * - Layer 2: Per-peer-device, per-app, per-tool access grant (completely separate from local Agent permissions!)
 * - Layer 3: Per-peer-device, per-app cross-device data egress grant (METADATA vs PRIVATE_CONTENT;
 *   SENSITIVE is NEVER persistently auto-allowed, and METADATA never auto-upgrades to PRIVATE_CONTENT!).
 */
@Serializable
data class DevicePermissionSnapshot(
    /** Key: "$peerDeviceId|$appId|$toolName" */
    val toolGrants: Set<String> = emptySet(),
    /** Key: "$peerDeviceId|$appId|${classification.name.lowercase()}" */
    val egressGrants: Set<String> = emptySet()
)

interface DevicePermissionStore {
    val snapshot: StateFlow<DevicePermissionSnapshot>
    fun isToolAllowed(peerDeviceId: String, appId: String, toolName: String): Boolean
    fun grantTool(peerDeviceId: String, appId: String, toolName: String)
    fun revokeTool(peerDeviceId: String, appId: String, toolName: String)
    fun isDataEgressAllowed(peerDeviceId: String, appId: String, classification: DataClassification): Boolean
    fun grantDataEgress(peerDeviceId: String, appId: String, classification: DataClassification)
    fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification)
    fun revokeAllForDevice(peerDeviceId: String)
}

open class InMemoryDevicePermissionStore(
    initial: DevicePermissionSnapshot = DevicePermissionSnapshot()
) : DevicePermissionStore {
    protected val lock = Any()
    private val _snapshot = MutableStateFlow(initial)
    override val snapshot: StateFlow<DevicePermissionSnapshot> = _snapshot.asStateFlow()

    override fun isToolAllowed(peerDeviceId: String, appId: String, toolName: String): Boolean =
        toolKey(peerDeviceId, appId, toolName) in _snapshot.value.toolGrants

    override fun grantTool(peerDeviceId: String, appId: String, toolName: String) {
        synchronized(lock) {
            val updated = _snapshot.value.copy(
                toolGrants = _snapshot.value.toolGrants + toolKey(peerDeviceId, appId, toolName)
            )
            _snapshot.value = updated
            onMutated(updated)
        }
    }

    override fun revokeTool(peerDeviceId: String, appId: String, toolName: String) {
        synchronized(lock) {
            val updated = _snapshot.value.copy(
                toolGrants = _snapshot.value.toolGrants - toolKey(peerDeviceId, appId, toolName)
            )
            _snapshot.value = updated
            onMutated(updated)
        }
    }

    override fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification
    ): Boolean = when (classification) {
        DataClassification.PUBLIC -> true
        // SENSITIVE data is NEVER persistently auto-exported across devices!
        DataClassification.SENSITIVE -> false
        DataClassification.METADATA, DataClassification.PRIVATE_CONTENT ->
            egressKey(peerDeviceId, appId, classification) in _snapshot.value.egressGrants
    }

    override fun grantDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        // Enforce policy: SENSITIVE cannot be granted persistently
        if (classification == DataClassification.SENSITIVE || classification == DataClassification.PUBLIC) return
        synchronized(lock) {
            val updated = _snapshot.value.copy(
                egressGrants = _snapshot.value.egressGrants + egressKey(peerDeviceId, appId, classification)
            )
            _snapshot.value = updated
            onMutated(updated)
        }
    }

    override fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        synchronized(lock) {
            val updated = _snapshot.value.copy(
                egressGrants = _snapshot.value.egressGrants - egressKey(peerDeviceId, appId, classification)
            )
            _snapshot.value = updated
            onMutated(updated)
        }
    }

    override fun revokeAllForDevice(peerDeviceId: String) {
        val prefix = "$peerDeviceId|"
        synchronized(lock) {
            val updated = DevicePermissionSnapshot(
                toolGrants = _snapshot.value.toolGrants.filterNot { it.startsWith(prefix) }.toSet(),
                egressGrants = _snapshot.value.egressGrants.filterNot { it.startsWith(prefix) }.toSet()
            )
            _snapshot.value = updated
            onMutated(updated)
        }
    }

    protected open fun onMutated(current: DevicePermissionSnapshot) = Unit

    protected fun replaceAllLocked(updated: DevicePermissionSnapshot) {
        _snapshot.value = updated
    }

    companion object {
        fun toolKey(peerDeviceId: String, appId: String, toolName: String): String =
            "$peerDeviceId|$appId|$toolName"

        fun egressKey(peerDeviceId: String, appId: String, classification: DataClassification): String =
            "$peerDeviceId|$appId|${classification.name.lowercase()}"
    }
}

class FileDevicePermissionStore(
    private val file: File
) : InMemoryDevicePermissionStore(loadInitial(file)) {

    @Volatile
    private var lastLoadedSignature: Pair<Long, Long> = fileSignature(file)

    private fun refreshIfChangedOnDisk() {
        val sig = fileSignature(file)
        if (sig != lastLoadedSignature) {
            synchronized(lock) {
                val latestSig = fileSignature(file)
                if (latestSig != lastLoadedSignature) {
                    replaceAllLocked(loadInitial(file))
                    lastLoadedSignature = latestSig
                }
            }
        }
    }

    override fun isToolAllowed(peerDeviceId: String, appId: String, toolName: String): Boolean {
        refreshIfChangedOnDisk()
        return super.isToolAllowed(peerDeviceId, appId, toolName)
    }

    override fun isDataEgressAllowed(peerDeviceId: String, appId: String, classification: DataClassification): Boolean {
        refreshIfChangedOnDisk()
        return super.isDataEgressAllowed(peerDeviceId, appId, classification)
    }

    override fun grantTool(peerDeviceId: String, appId: String, toolName: String) {
        refreshIfChangedOnDisk()
        super.grantTool(peerDeviceId, appId, toolName)
    }

    override fun revokeTool(peerDeviceId: String, appId: String, toolName: String) {
        refreshIfChangedOnDisk()
        super.revokeTool(peerDeviceId, appId, toolName)
    }

    override fun grantDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        refreshIfChangedOnDisk()
        super.grantDataEgress(peerDeviceId, appId, classification)
    }

    override fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        refreshIfChangedOnDisk()
        super.revokeDataEgress(peerDeviceId, appId, classification)
    }

    override fun revokeAllForDevice(peerDeviceId: String) {
        refreshIfChangedOnDisk()
        super.revokeAllForDevice(peerDeviceId)
    }

    override fun onMutated(current: DevicePermissionSnapshot) {
        file.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
            DeviceCertificateGenerator.setPosixPermissionsQuietly(parent, "rwx------")
        }
        val payload = AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), current)
        file.writeText(payload)
        DeviceCertificateGenerator.setPosixPermissionsQuietly(file, "rw-------")
        lastLoadedSignature = fileSignature(file)
    }

    companion object {
        private fun fileSignature(file: File): Pair<Long, Long> =
            if (file.exists()) file.lastModified() to file.length() else -1L to -1L

        private fun loadInitial(file: File): DevicePermissionSnapshot {
            if (!file.exists()) return DevicePermissionSnapshot()
            return runCatching {
                AapCodec.json.decodeFromString(DevicePermissionSnapshot.serializer(), file.readText())
            }.getOrDefault(DevicePermissionSnapshot())
        }
    }
}
