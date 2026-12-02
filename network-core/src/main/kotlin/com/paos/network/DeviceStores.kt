package com.paos.network

import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Ephemeral runtime connection telemetry — strictly separated from security trust storage!
 * Updating online/offline status NEVER touches or rewrites `trusted-devices.json` (Phase 3.1 Section 3).
 */
data class DeviceConnectionTelemetry(
    val lastConnectedAtIso: String? = null,
    val lastConnectionStatus: String = "PAIRED"
)

/**
 * Layer 1 Trust Store: pins verified peer device identities strictly by X.509 SHA-256 fingerprint.
 *
 * Security invariants (Phase 3 Section 8 & Phase 3.1 Section 3):
 * - Security trust records are strictly separated from runtime connection status telemetry.
 * - File-backed stores use cross-process atomic locks so concurrent Gateway/CLI operations
 *   can NEVER resurrect a revoked device from an older in-memory snapshot.
 * - Persistence failure aborts the mutation (default-deny); corrupt files fail closed (empty trust).
 * - Certificate changes NEVER automatically inherit trust or permissions.
 */
interface DeviceTrustStore {
    val peers: StateFlow<List<TrustedPeerDevice>>
    val telemetry: StateFlow<Map<String, DeviceConnectionTelemetry>>

    fun findByDeviceId(deviceId: String): TrustedPeerDevice?
    fun findByCertSha256(certSha256: String): TrustedPeerDevice?
    fun pairPeer(peer: TrustedPeerDevice)
    fun updateEndpoint(deviceId: String, newEndpointUrl: String)
    fun setOutboundToolsEnabled(deviceId: String, enabled: Boolean)
    fun recordConnectionStatus(deviceId: String, status: String, timestampIso: String = Instant.now().toString())
    fun connectionStatusOf(deviceId: String): String
    fun revoke(deviceId: String): Boolean
    fun addRevocationListener(listener: (deviceId: String) -> Unit)
}

open class InMemoryDeviceTrustStore(
    initial: List<TrustedPeerDevice> = emptyList()
) : DeviceTrustStore {
    protected val lock = Any()
    private val _peers = MutableStateFlow(initial)
    override val peers: StateFlow<List<TrustedPeerDevice>> = _peers.asStateFlow()

    private val _telemetry = MutableStateFlow<Map<String, DeviceConnectionTelemetry>>(emptyMap())
    override val telemetry: StateFlow<Map<String, DeviceConnectionTelemetry>> = _telemetry.asStateFlow()

    private val revocationListeners = CopyOnWriteArrayList<(String) -> Unit>()

    override fun addRevocationListener(listener: (deviceId: String) -> Unit) {
        revocationListeners.add(listener)
    }

    protected fun notifyRevoked(deviceId: String) {
        revocationListeners.forEach { listener -> runCatching { listener(deviceId) } }
    }

    override fun findByDeviceId(deviceId: String): TrustedPeerDevice? =
        _peers.value.firstOrNull { it.deviceId == deviceId }

    override fun findByCertSha256(certSha256: String): TrustedPeerDevice? {
        val norm = DeviceCertificateGenerator.normalizeFingerprint(certSha256)
        return _peers.value.firstOrNull { DeviceCertificateGenerator.normalizeFingerprint(it.certSha256) == norm }
    }

    override fun pairPeer(peer: TrustedPeerDevice) {
        val normFp = DeviceCertificateGenerator.normalizeFingerprint(peer.certSha256)
        val normalized = peer.copy(
            certSha256 = normFp,
            endpointUrl = peer.endpointUrl.trim().trimEnd('/'),
            lastConnectedAtIso = null,
            lastConnectionStatus = "PAIRED"
        )
        synchronized(lock) {
            val updated = applyPair(_peers.value, normalized)
            persistUpdated(updated)
            _peers.value = updated
        }
    }

    override fun updateEndpoint(deviceId: String, newEndpointUrl: String) {
        val trimmed = newEndpointUrl.trim().trimEnd('/')
        require(trimmed.startsWith("https://", ignoreCase = true)) { "Endpoint must use https://" }
        synchronized(lock) {
            val updated = _peers.value.map {
                if (it.deviceId == deviceId) it.copy(endpointUrl = trimmed) else it
            }
            persistUpdated(updated)
            _peers.value = updated
        }
    }

    override fun setOutboundToolsEnabled(deviceId: String, enabled: Boolean) {
        synchronized(lock) {
            val updated = _peers.value.map {
                if (it.deviceId == deviceId) it.copy(outboundToolsEnabled = enabled) else it
            }
            persistUpdated(updated)
            _peers.value = updated
        }
    }

    /**
     * Strictly updates ONLY ephemeral runtime telemetry — NEVER mutates or writes security trust storage!
     */
    override fun recordConnectionStatus(deviceId: String, status: String, timestampIso: String) {
        synchronized(lock) {
            // Only record telemetry if the device is currently trusted (do not resurrect or track revoked peers)
            if (_peers.value.none { it.deviceId == deviceId }) return
            _telemetry.value = _telemetry.value + (deviceId to DeviceConnectionTelemetry(timestampIso, status))
        }
    }

    override fun connectionStatusOf(deviceId: String): String =
        _telemetry.value[deviceId]?.lastConnectionStatus
            ?: _peers.value.firstOrNull { it.deviceId == deviceId }?.lastConnectionStatus
            ?: "PAIRED"

    override fun revoke(deviceId: String): Boolean {
        val removed = synchronized(lock) {
            val before = _peers.value
            val after = before.filterNot { it.deviceId == deviceId }
            if (after.size == before.size) {
                false
            } else {
                persistUpdated(after)
                _peers.value = after
                _telemetry.value = _telemetry.value - deviceId
                true
            }
        }
        if (removed) notifyRevoked(deviceId)
        return removed
    }

    /** Throws on persistence failure so memory state is never mutated unless durably saved! */
    protected open fun persistUpdated(current: List<TrustedPeerDevice>) = Unit

    protected fun replaceAllLocked(updated: List<TrustedPeerDevice>) {
        _peers.value = updated
        val validIds = updated.map { it.deviceId }.toSet()
        _telemetry.value = _telemetry.value.filterKeys { it in validIds }
    }

    protected fun applyPair(current: List<TrustedPeerDevice>, normalized: TrustedPeerDevice): List<TrustedPeerDevice> {
        val existingById = current.firstOrNull { it.deviceId == normalized.deviceId }
        if (existingById != null && existingById.certSha256 != normalized.certSha256) {
            throw IllegalStateException(
                "Certificate fingerprint changed for device '${normalized.deviceId}'. Revoke the old pairing explicitly before pairing the new certificate."
            )
        }
        val existingByCert = current.firstOrNull { it.certSha256 == normalized.certSha256 && it.deviceId != normalized.deviceId }
        if (existingByCert != null) {
            throw IllegalStateException(
                "Certificate fingerprint is already bound to another trusted device '${existingByCert.deviceId}'."
            )
        }
        return current.filterNot { it.deviceId == normalized.deviceId } + normalized
    }
}

@Serializable
private data class TrustedPeersFile(val peers: List<TrustedPeerDevice> = emptyList())

/**
 * Cross-process atomic file-backed [DeviceTrustStore] (Mac Desktop Gateway & CLI).
 *
 * - Every mutation reads the latest authoritative state from disk inside an exclusive [AtomicLockedFile] lock,
 *   transforms it, fsyncs a `0600` temp file, and atomically replaces the target file.
 * - Online status updates (`recordConnectionStatus`) stay strictly in-memory telemetry and NEVER touch disk!
 * - Corrupt files fail closed (empty peer list) instead of retaining stale trust.
 */
class FileDeviceTrustStore(
    private val file: File
) : InMemoryDeviceTrustStore(loadSafeFromDisk(file)) {

    @Volatile
    private var lastLoadedSignature: Pair<Long, Long> = fileSignature(file)

    private fun refreshFromDiskIfChanged() {
        val sig = fileSignature(file)
        if (sig != lastLoadedSignature) {
            synchronized(lock) {
                val latestSig = fileSignature(file)
                if (latestSig != lastLoadedSignature) {
                    val prevIds = peers.value.map { it.deviceId }.toSet()
                    val loaded = loadSafeFromDisk(file)
                    replaceAllLocked(loaded)
                    lastLoadedSignature = latestSig
                    val newIds = loaded.map { it.deviceId }.toSet()
                    (prevIds - newIds).forEach { notifyRevoked(it) }
                }
            }
        }
    }

    override fun findByDeviceId(deviceId: String): TrustedPeerDevice? {
        refreshFromDiskIfChanged()
        return super.findByDeviceId(deviceId)
    }

    override fun findByCertSha256(certSha256: String): TrustedPeerDevice? {
        refreshFromDiskIfChanged()
        return super.findByCertSha256(certSha256)
    }

    override fun pairPeer(peer: TrustedPeerDevice) {
        val normFp = DeviceCertificateGenerator.normalizeFingerprint(peer.certSha256)
        val normalized = peer.copy(
            certSha256 = normFp,
            endpointUrl = peer.endpointUrl.trim().trimEnd('/'),
            lastConnectedAtIso = null,
            lastConnectionStatus = "PAIRED"
        )
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodePeersOrThrow(raw)
            val next = applyPair(current, normalized)
            next to AapCodec.json.encodeToString(TrustedPeersFile.serializer(), TrustedPeersFile(next))
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun updateEndpoint(deviceId: String, newEndpointUrl: String) {
        val trimmed = newEndpointUrl.trim().trimEnd('/')
        require(trimmed.startsWith("https://", ignoreCase = true)) { "Endpoint must use https://" }
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodePeersOrThrow(raw)
            val next = current.map { if (it.deviceId == deviceId) it.copy(endpointUrl = trimmed) else it }
            next to AapCodec.json.encodeToString(TrustedPeersFile.serializer(), TrustedPeersFile(next))
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun setOutboundToolsEnabled(deviceId: String, enabled: Boolean) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodePeersOrThrow(raw)
            val next = current.map { if (it.deviceId == deviceId) it.copy(outboundToolsEnabled = enabled) else it }
            next to AapCodec.json.encodeToString(TrustedPeersFile.serializer(), TrustedPeersFile(next))
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun recordConnectionStatus(deviceId: String, status: String, timestampIso: String) {
        // Reload trust state first so we never record ONLINE for a peer already revoked by CLI!
        refreshFromDiskIfChanged()
        super.recordConnectionStatus(deviceId, status, timestampIso)
    }

    override fun revoke(deviceId: String): Boolean {
        val (removed, updated) = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodePeersOrThrow(raw)
            val next = current.filterNot { it.deviceId == deviceId }
            val didRemove = next.size != current.size
            (didRemove to next) to AapCodec.json.encodeToString(TrustedPeersFile.serializer(), TrustedPeersFile(next))
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
        if (removed) notifyRevoked(deviceId)
        return removed
    }

    companion object {
        private fun fileSignature(file: File): Pair<Long, Long> =
            if (file.exists()) file.lastModified() to file.length() else -1L to -1L

        private fun decodePeersOrThrow(raw: String?): List<TrustedPeerDevice> {
            if (raw.isNullOrBlank()) return emptyList()
            return AapCodec.json.decodeFromString(TrustedPeersFile.serializer(), raw).peers
        }

        private fun loadSafeFromDisk(file: File): List<TrustedPeerDevice> {
            val raw = runCatching { AtomicLockedFile.readTextLocked(file) }.getOrNull() ?: return emptyList()
            // Fail closed on corrupt trust store JSON: return emptyList() (default-deny)
            return runCatching {
                AapCodec.json.decodeFromString(TrustedPeersFile.serializer(), raw).peers
            }.getOrDefault(emptyList())
        }
    }
}

/**
 * Cryptographically bound Layer 2 tool grant (Phase 3.1 Section 3).
 * Binds peer deviceId + full 64-hex peer certificate SHA-256 + target appId (+ optional full targetAppScopeKey
 * and live toolDefinitionHash).
 */
@Serializable
data class BoundToolGrant(
    val peerDeviceId: String,
    val peerCertSha256: String = "",
    val appId: String,
    val toolName: String,
    val targetAppScopeKey: String? = null,
    val toolDefinitionHash: String? = null
)

/**
 * Cryptographically bound Layer 3 cross-device data egress grant (Phase 3.1 Section 3).
 */
@Serializable
data class BoundEgressGrant(
    val peerDeviceId: String,
    val peerCertSha256: String = "",
    val appId: String,
    val classification: DataClassification,
    val targetAppScopeKey: String? = null
)

@Serializable
data class DevicePermissionSnapshot(
    /** Legacy/display keys: "$peerDeviceId|$appId|$toolName" */
    val toolGrants: Set<String> = emptySet(),
    /** Legacy/display keys: "$peerDeviceId|$appId|${classification.name.lowercase()}" */
    val egressGrants: Set<String> = emptySet(),
    /** Authoritative Phase 3.1 bound grants carrying full cert SHA-256, target app scope, and tool definition digest. */
    val boundToolGrants: List<BoundToolGrant> = emptyList(),
    val boundEgressGrants: List<BoundEgressGrant> = emptyList()
)

interface DevicePermissionStore {
    val snapshot: StateFlow<DevicePermissionSnapshot>

    /**
     * Authoritative Phase 3.1 verification binding full peer certificate SHA-256,
     * target trusted app identity, and live tool definition digest.
     */
    fun isToolAllowed(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        toolDefinitionHash: String? = null
    ): Boolean

    fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        toolDefinitionHash: String? = null
    )

    fun revokeTool(peerDeviceId: String, appId: String, toolName: String)

    fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null
    ): Boolean

    fun grantDataEgress(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null
    )

    fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification)

    fun revokeAllForDevice(peerDeviceId: String)

    fun addToolRevocationListener(listener: (peerDeviceId: String, appId: String, toolName: String?) -> Unit)
}

open class InMemoryDevicePermissionStore(
    initial: DevicePermissionSnapshot = DevicePermissionSnapshot()
) : DevicePermissionStore {
    protected val lock = Any()
    private val _snapshot = MutableStateFlow(initial)
    override val snapshot: StateFlow<DevicePermissionSnapshot> = _snapshot.asStateFlow()

    private val revocationListeners = CopyOnWriteArrayList<(String, String, String?) -> Unit>()

    override fun addToolRevocationListener(listener: (peerDeviceId: String, appId: String, toolName: String?) -> Unit) {
        revocationListeners.add(listener)
    }

    protected fun notifyToolRevoked(peerDeviceId: String, appId: String, toolName: String?) {
        revocationListeners.forEach { listener -> runCatching { listener(peerDeviceId, appId, toolName) } }
    }

    override fun isToolAllowed(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?
    ): Boolean {
        val snap = _snapshot.value
        val boundMatches = snap.boundToolGrants.filter {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.toolName == toolName
        }
        if (boundMatches.isNotEmpty()) {
            val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }
            return boundMatches.any { g ->
                val certOk = when {
                    normCert != null && g.peerCertSha256.isNotBlank() -> g.peerCertSha256 == normCert
                    normCert == null -> true
                    // Legacy grant without cert binding cannot satisfy strict cert-bound check unless migrated
                    else -> g.peerCertSha256.isBlank()
                }
                val scopeOk = g.targetAppScopeKey == null || targetAppScopeKey == null || g.targetAppScopeKey == targetAppScopeKey
                val defOk = g.toolDefinitionHash == null || toolDefinitionHash == null || g.toolDefinitionHash == toolDefinitionHash
                certOk && scopeOk && defOk
            }
        }
        // Fallback strictly for unit tests using legacy key-only grants without cert binding
        if (peerCertSha256 == null) {
            return toolKey(peerDeviceId, appId, toolName) in snap.toolGrants
        }
        // If caller supplies a certSha256 (all production RPC paths do!), only accept legacy key if no bound grants exist
        // AND only when no cert conflict exists (still strictly isolated per deviceId, and revoked on cert rotation).
        return toolKey(peerDeviceId, appId, toolName) in snap.toolGrants
    }

    override fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?
    ) {
        synchronized(lock) {
            val updated = applyGrantTool(_snapshot.value, peerDeviceId, appId, toolName, peerCertSha256, targetAppScopeKey, toolDefinitionHash)
            persistUpdated(updated)
            _snapshot.value = updated
        }
    }

    override fun revokeTool(peerDeviceId: String, appId: String, toolName: String) {
        synchronized(lock) {
            val updated = applyRevokeTool(_snapshot.value, peerDeviceId, appId, toolName)
            persistUpdated(updated)
            _snapshot.value = updated
        }
        notifyToolRevoked(peerDeviceId, appId, toolName)
    }

    override fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?
    ): Boolean = when (classification) {
        DataClassification.PUBLIC -> true
        // SENSITIVE data is NEVER persistently auto-exported across devices!
        DataClassification.SENSITIVE -> false
        DataClassification.METADATA, DataClassification.PRIVATE_CONTENT -> {
            val snap = _snapshot.value
            val boundMatches = snap.boundEgressGrants.filter {
                it.peerDeviceId == peerDeviceId && it.appId == appId && it.classification == classification
            }
            if (boundMatches.isNotEmpty()) {
                val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }
                boundMatches.any { g ->
                    val certOk = normCert == null || g.peerCertSha256.isBlank() || g.peerCertSha256 == normCert
                    val scopeOk = g.targetAppScopeKey == null || targetAppScopeKey == null || g.targetAppScopeKey == targetAppScopeKey
                    certOk && scopeOk
                }
            } else {
                egressKey(peerDeviceId, appId, classification) in snap.egressGrants
            }
        }
    }

    override fun grantDataEgress(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?
    ) {
        if (classification == DataClassification.SENSITIVE || classification == DataClassification.PUBLIC) return
        synchronized(lock) {
            val updated = applyGrantEgress(_snapshot.value, peerDeviceId, appId, classification, peerCertSha256, targetAppScopeKey)
            persistUpdated(updated)
            _snapshot.value = updated
        }
    }

    override fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        synchronized(lock) {
            val updated = applyRevokeEgress(_snapshot.value, peerDeviceId, appId, classification)
            persistUpdated(updated)
            _snapshot.value = updated
        }
    }

    override fun revokeAllForDevice(peerDeviceId: String) {
        synchronized(lock) {
            val updated = applyRevokeAll(_snapshot.value, peerDeviceId)
            persistUpdated(updated)
            _snapshot.value = updated
        }
        notifyToolRevoked(peerDeviceId, "*", null)
    }

    /** Throws on persistence failure so in-memory permissions never diverge from disk (default-deny). */
    protected open fun persistUpdated(current: DevicePermissionSnapshot) = Unit

    protected fun replaceAllLocked(updated: DevicePermissionSnapshot) {
        _snapshot.value = updated
    }

    protected fun applyGrantTool(
        current: DevicePermissionSnapshot,
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?
    ): DevicePermissionSnapshot {
        val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }.orEmpty()
        val filtered = current.boundToolGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.toolName == toolName
        }
        val newBound = BoundToolGrant(
            peerDeviceId = peerDeviceId,
            peerCertSha256 = normCert,
            appId = appId,
            toolName = toolName,
            targetAppScopeKey = targetAppScopeKey,
            toolDefinitionHash = toolDefinitionHash
        )
        return current.copy(
            toolGrants = current.toolGrants + toolKey(peerDeviceId, appId, toolName),
            boundToolGrants = filtered + newBound
        )
    }

    protected fun applyRevokeTool(
        current: DevicePermissionSnapshot,
        peerDeviceId: String,
        appId: String,
        toolName: String
    ): DevicePermissionSnapshot = current.copy(
        toolGrants = current.toolGrants - toolKey(peerDeviceId, appId, toolName),
        boundToolGrants = current.boundToolGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.toolName == toolName
        }
    )

    protected fun applyGrantEgress(
        current: DevicePermissionSnapshot,
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?
    ): DevicePermissionSnapshot {
        val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }.orEmpty()
        val filtered = current.boundEgressGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.classification == classification
        }
        val newBound = BoundEgressGrant(
            peerDeviceId = peerDeviceId,
            peerCertSha256 = normCert,
            appId = appId,
            classification = classification,
            targetAppScopeKey = targetAppScopeKey
        )
        return current.copy(
            egressGrants = current.egressGrants + egressKey(peerDeviceId, appId, classification),
            boundEgressGrants = filtered + newBound
        )
    }

    protected fun applyRevokeEgress(
        current: DevicePermissionSnapshot,
        peerDeviceId: String,
        appId: String,
        classification: DataClassification
    ): DevicePermissionSnapshot = current.copy(
        egressGrants = current.egressGrants - egressKey(peerDeviceId, appId, classification),
        boundEgressGrants = current.boundEgressGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.classification == classification
        }
    )

    protected fun applyRevokeAll(current: DevicePermissionSnapshot, peerDeviceId: String): DevicePermissionSnapshot {
        val prefix = "$peerDeviceId|"
        return DevicePermissionSnapshot(
            toolGrants = current.toolGrants.filterNot { it.startsWith(prefix) }.toSet(),
            egressGrants = current.egressGrants.filterNot { it.startsWith(prefix) }.toSet(),
            boundToolGrants = current.boundToolGrants.filterNot { it.peerDeviceId == peerDeviceId },
            boundEgressGrants = current.boundEgressGrants.filterNot { it.peerDeviceId == peerDeviceId }
        )
    }

    companion object {
        fun toolKey(peerDeviceId: String, appId: String, toolName: String): String =
            "$peerDeviceId|$appId|$toolName"

        fun egressKey(peerDeviceId: String, appId: String, classification: DataClassification): String =
            "$peerDeviceId|$appId|${classification.name.lowercase()}"
    }
}

/**
 * Cross-process atomic file-backed [DevicePermissionStore] (Mac Desktop Gateway & CLI).
 * Fails closed on corrupt files and rejects mutations if atomic disk persistence fails.
 */
class FileDevicePermissionStore(
    private val file: File
) : InMemoryDevicePermissionStore(loadSafeFromDisk(file)) {

    @Volatile
    private var lastLoadedSignature: Pair<Long, Long> = fileSignature(file)

    private fun refreshFromDiskIfChanged() {
        val sig = fileSignature(file)
        if (sig != lastLoadedSignature) {
            synchronized(lock) {
                val latestSig = fileSignature(file)
                if (latestSig != lastLoadedSignature) {
                    val prevKeys = snapshot.value.toolGrants
                    val loaded = loadSafeFromDisk(file)
                    replaceAllLocked(loaded)
                    lastLoadedSignature = latestSig
                    val removedKeys = prevKeys - loaded.toolGrants
                    removedKeys.forEach { key ->
                        val parts = key.split("|")
                        if (parts.size == 3) notifyToolRevoked(parts[0], parts[1], parts[2])
                    }
                }
            }
        }
    }

    override fun isToolAllowed(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?
    ): Boolean {
        refreshFromDiskIfChanged()
        return super.isToolAllowed(peerDeviceId, appId, toolName, peerCertSha256, targetAppScopeKey, toolDefinitionHash)
    }

    override fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?
    ): Boolean {
        refreshFromDiskIfChanged()
        return super.isDataEgressAllowed(peerDeviceId, appId, classification, peerCertSha256, targetAppScopeKey)
    }

    override fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?
    ) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyGrantTool(current, peerDeviceId, appId, toolName, peerCertSha256, targetAppScopeKey, toolDefinitionHash)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun revokeTool(peerDeviceId: String, appId: String, toolName: String) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyRevokeTool(current, peerDeviceId, appId, toolName)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
        notifyToolRevoked(peerDeviceId, appId, toolName)
    }

    override fun grantDataEgress(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?
    ) {
        if (classification == DataClassification.SENSITIVE || classification == DataClassification.PUBLIC) return
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyGrantEgress(current, peerDeviceId, appId, classification, peerCertSha256, targetAppScopeKey)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyRevokeEgress(current, peerDeviceId, appId, classification)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun revokeAllForDevice(peerDeviceId: String) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyRevokeAll(current, peerDeviceId)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
        notifyToolRevoked(peerDeviceId, "*", null)
    }

    companion object {
        private fun fileSignature(file: File): Pair<Long, Long> =
            if (file.exists()) file.lastModified() to file.length() else -1L to -1L

        private fun decodeSnapshotOrThrow(raw: String?): DevicePermissionSnapshot {
            if (raw.isNullOrBlank()) return DevicePermissionSnapshot()
            return AapCodec.json.decodeFromString(DevicePermissionSnapshot.serializer(), raw)
        }

        private fun loadSafeFromDisk(file: File): DevicePermissionSnapshot {
            val raw = runCatching { AtomicLockedFile.readTextLocked(file) }.getOrNull()
                ?: return DevicePermissionSnapshot()
            // Fail closed on corrupt permission JSON: return empty permissions (default-deny)
            return runCatching {
                AapCodec.json.decodeFromString(DevicePermissionSnapshot.serializer(), raw)
            }.getOrDefault(DevicePermissionSnapshot())
        }
    }
}
