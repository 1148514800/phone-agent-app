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
 * Cryptographically bound Layer 2 tool grant (Phase 3.1 & Phase 3.8 Section 3.2 Problem A).
 * Binds caller peerDeviceId + full 64-hex peerCertSha256 + targetDeviceId + target appId +
 * toolName + targetAppScopeKey + live toolDefinitionHash + grantSchemaVersion + protocolVersion.
 *
 * Legacy v1 grants (or records missing required identity bindings) MUST NOT be auto-upgraded to valid;
 * they fail closed (default DENY) and require explicit re-authorization!
 */
@Serializable
data class BoundToolGrant(
    val peerDeviceId: String,
    val peerCertSha256: String = "",
    val targetDeviceId: String = "",
    val appId: String,
    val toolName: String,
    val targetAppScopeKey: String? = null,
    val toolDefinitionHash: String? = null,
    val grantSchemaVersion: Int = 1,
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION
)

/**
 * Cryptographically bound Layer 3 cross-device data egress grant (Phase 3.1 & Phase 3.8 Section 3.2 Problem A).
 */
@Serializable
data class BoundEgressGrant(
    val peerDeviceId: String,
    val peerCertSha256: String = "",
    val targetDeviceId: String = "",
    val appId: String,
    val classification: DataClassification,
    val targetAppScopeKey: String? = null,
    val grantSchemaVersion: Int = 1,
    val protocolVersion: String = DeviceProtocol.PROTOCOL_VERSION
)

@Serializable
data class DevicePermissionSnapshot(
    /** Display-only keys for UI indexing; NEVER used as an authorization bypass! */
    val toolGrants: Set<String> = emptySet(),
    /** Display-only keys for UI indexing; NEVER used as an authorization bypass! */
    val egressGrants: Set<String> = emptySet(),
    /** Authoritative bound grants carrying full identity & version bindings. */
    val boundToolGrants: List<BoundToolGrant> = emptyList(),
    val boundEgressGrants: List<BoundEgressGrant> = emptyList()
)

interface DevicePermissionStore {
    val snapshot: StateFlow<DevicePermissionSnapshot>

    /**
     * Authoritative verification binding full peer certificate SHA-256, target device ID,
     * target trusted app identity, live tool definition digest, and grant schema version >= 2.
     */
    fun isToolAllowed(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        toolDefinitionHash: String? = null,
        targetDeviceId: String? = null
    ): Boolean

    fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        toolDefinitionHash: String? = null,
        targetDeviceId: String? = null
    )

    fun revokeTool(peerDeviceId: String, appId: String, toolName: String)

    fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        targetDeviceId: String? = null
    ): Boolean

    fun grantDataEgress(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String? = null,
        targetAppScopeKey: String? = null,
        targetDeviceId: String? = null
    )

    fun revokeDataEgress(peerDeviceId: String, appId: String, classification: DataClassification)

    fun revokeAllForDevice(peerDeviceId: String)

    /** Counts legacy/ambiguous grants that fail strict v2 identity binding and require re-authorization. */
    fun countInvalidatedLegacyGrants(): Int = 0

    /** Purges legacy/ambiguous grants that cannot satisfy v2 identity binding. Returns count purged. */
    fun purgeInvalidatedLegacyGrants(): Int = 0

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
        toolDefinitionHash: String?,
        targetDeviceId: String?
    ): Boolean {
        if (peerDeviceId.isBlank() || appId.isBlank() || toolName.isBlank()) return false
        val snap = _snapshot.value
        val boundMatches = snap.boundToolGrants.filter {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.toolName == toolName
        }
        // Phase 3.8 Section 3.2 Problem A: NEVER fall back to legacy unbound string-set `toolGrants`!
        if (boundMatches.isEmpty()) return false

        val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }
        return boundMatches.any { g ->
            if (g.grantSchemaVersion < CURRENT_GRANT_SCHEMA_VERSION) return@any false
            if (g.protocolVersion != DeviceProtocol.PROTOCOL_VERSION) return@any false
            if (!isFullSha256Hex(g.peerCertSha256)) return@any false
            val certOk = if (normCert != null) g.peerCertSha256 == normCert else true
            val targetDevOk = if (targetDeviceId != null) {
                g.targetDeviceId.isNotBlank() && g.targetDeviceId == targetDeviceId
            } else {
                true
            }
            val scopeOk = if (targetAppScopeKey != null) {
                !g.targetAppScopeKey.isNullOrBlank() && g.targetAppScopeKey == targetAppScopeKey
            } else {
                true
            }
            val defOk = if (toolDefinitionHash != null) {
                !g.toolDefinitionHash.isNullOrBlank() && g.toolDefinitionHash == toolDefinitionHash
            } else {
                true
            }
            certOk && targetDevOk && scopeOk && defOk
        }
    }

    override fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?,
        targetDeviceId: String?
    ) {
        synchronized(lock) {
            val updated = applyGrantTool(
                current = _snapshot.value,
                peerDeviceId = peerDeviceId,
                appId = appId,
                toolName = toolName,
                peerCertSha256 = peerCertSha256,
                targetAppScopeKey = targetAppScopeKey,
                toolDefinitionHash = toolDefinitionHash,
                targetDeviceId = targetDeviceId
            )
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
        targetAppScopeKey: String?,
        targetDeviceId: String?
    ): Boolean = when (classification) {
        DataClassification.PUBLIC -> true
        // SENSITIVE data is NEVER persistently auto-exported across devices!
        DataClassification.SENSITIVE -> false
        DataClassification.METADATA, DataClassification.PRIVATE_CONTENT -> {
            if (peerDeviceId.isBlank() || appId.isBlank()) {
                false
            } else {
                val snap = _snapshot.value
                val boundMatches = snap.boundEgressGrants.filter {
                    it.peerDeviceId == peerDeviceId && it.appId == appId && it.classification == classification
                }
                // Phase 3.8 Section 3.2 Problem A: NEVER fall back to legacy unbound string-set `egressGrants`!
                if (boundMatches.isEmpty()) {
                    false
                } else {
                    val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }
                    boundMatches.any { g ->
                        if (g.grantSchemaVersion < CURRENT_GRANT_SCHEMA_VERSION) return@any false
                        if (g.protocolVersion != DeviceProtocol.PROTOCOL_VERSION) return@any false
                        if (!isFullSha256Hex(g.peerCertSha256)) return@any false
                        val certOk = if (normCert != null) g.peerCertSha256 == normCert else true
                        val targetDevOk = if (targetDeviceId != null) {
                            g.targetDeviceId.isNotBlank() && g.targetDeviceId == targetDeviceId
                        } else {
                            true
                        }
                        val scopeOk = if (targetAppScopeKey != null) {
                            !g.targetAppScopeKey.isNullOrBlank() && g.targetAppScopeKey == targetAppScopeKey
                        } else {
                            true
                        }
                        certOk && targetDevOk && scopeOk
                    }
                }
            }
        }
    }

    override fun grantDataEgress(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        targetDeviceId: String?
    ) {
        if (classification == DataClassification.SENSITIVE || classification == DataClassification.PUBLIC) return
        synchronized(lock) {
            val updated = applyGrantEgress(
                current = _snapshot.value,
                peerDeviceId = peerDeviceId,
                appId = appId,
                classification = classification,
                peerCertSha256 = peerCertSha256,
                targetAppScopeKey = targetAppScopeKey,
                targetDeviceId = targetDeviceId
            )
            persistUpdated(updated)
            _snapshot.value = updated
        }
    }

    override fun countInvalidatedLegacyGrants(): Int {
        val snap = _snapshot.value
        val validToolKeys = snap.boundToolGrants
            .filter { isStrictlyValidBoundToolGrant(it) }
            .map { toolKey(it.peerDeviceId, it.appId, it.toolName) }
            .toSet()
        val validEgressKeys = snap.boundEgressGrants
            .filter { isStrictlyValidBoundEgressGrant(it) }
            .map { egressKey(it.peerDeviceId, it.appId, it.classification) }
            .toSet()
        val badBoundTools = snap.boundToolGrants.count { !isStrictlyValidBoundToolGrant(it) }
        val badBoundEgress = snap.boundEgressGrants.count { !isStrictlyValidBoundEgressGrant(it) }
        val orphanLegacyTools = snap.toolGrants.count { it !in validToolKeys && snap.boundToolGrants.none { b -> toolKey(b.peerDeviceId, b.appId, b.toolName) == it } }
        val orphanLegacyEgress = snap.egressGrants.count { it !in validEgressKeys && snap.boundEgressGrants.none { b -> egressKey(b.peerDeviceId, b.appId, b.classification) == it } }
        return badBoundTools + badBoundEgress + orphanLegacyTools + orphanLegacyEgress
    }

    override fun purgeInvalidatedLegacyGrants(): Int {
        return synchronized(lock) {
            val beforeCount = countInvalidatedLegacyGrants()
            if (beforeCount == 0) return@synchronized 0
            val snap = _snapshot.value
            val validTools = snap.boundToolGrants.filter { isStrictlyValidBoundToolGrant(it) }
            val validEgress = snap.boundEgressGrants.filter { isStrictlyValidBoundEgressGrant(it) }
            val cleaned = DevicePermissionSnapshot(
                toolGrants = validTools.map { toolKey(it.peerDeviceId, it.appId, it.toolName) }.toSet(),
                egressGrants = validEgress.map { egressKey(it.peerDeviceId, it.appId, it.classification) }.toSet(),
                boundToolGrants = validTools,
                boundEgressGrants = validEgress
            )
            persistUpdated(cleaned)
            _snapshot.value = cleaned
            beforeCount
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
        toolDefinitionHash: String?,
        targetDeviceId: String? = null
    ): DevicePermissionSnapshot {
        val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }.orEmpty()
        require(isFullSha256Hex(normCert)) {
            "Remote tool grant requires a valid 64-hex peer X.509 SHA-256 fingerprint."
        }
        val filtered = current.boundToolGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.toolName == toolName
        }
        val newBound = BoundToolGrant(
            peerDeviceId = peerDeviceId,
            peerCertSha256 = normCert,
            targetDeviceId = targetDeviceId.orEmpty(),
            appId = appId,
            toolName = toolName,
            targetAppScopeKey = targetAppScopeKey,
            toolDefinitionHash = toolDefinitionHash,
            grantSchemaVersion = CURRENT_GRANT_SCHEMA_VERSION,
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION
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
        targetAppScopeKey: String?,
        targetDeviceId: String? = null
    ): DevicePermissionSnapshot {
        val normCert = peerCertSha256?.let { DeviceCertificateGenerator.normalizeFingerprint(it) }.orEmpty()
        require(isFullSha256Hex(normCert)) {
            "Cross-device data egress grant requires a valid 64-hex peer X.509 SHA-256 fingerprint."
        }
        val filtered = current.boundEgressGrants.filterNot {
            it.peerDeviceId == peerDeviceId && it.appId == appId && it.classification == classification
        }
        val newBound = BoundEgressGrant(
            peerDeviceId = peerDeviceId,
            peerCertSha256 = normCert,
            targetDeviceId = targetDeviceId.orEmpty(),
            appId = appId,
            classification = classification,
            targetAppScopeKey = targetAppScopeKey,
            grantSchemaVersion = CURRENT_GRANT_SCHEMA_VERSION,
            protocolVersion = DeviceProtocol.PROTOCOL_VERSION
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
        const val CURRENT_GRANT_SCHEMA_VERSION = 2
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun isFullSha256Hex(value: String?): Boolean =
            !value.isNullOrBlank() && SHA256_HEX_REGEX.matches(value.lowercase())

        fun isStrictlyValidBoundToolGrant(g: BoundToolGrant): Boolean =
            g.grantSchemaVersion >= CURRENT_GRANT_SCHEMA_VERSION &&
                g.protocolVersion == DeviceProtocol.PROTOCOL_VERSION &&
                g.peerDeviceId.isNotBlank() &&
                isFullSha256Hex(g.peerCertSha256) &&
                g.appId.isNotBlank() &&
                g.toolName.isNotBlank()

        fun isStrictlyValidBoundEgressGrant(g: BoundEgressGrant): Boolean =
            g.grantSchemaVersion >= CURRENT_GRANT_SCHEMA_VERSION &&
                g.protocolVersion == DeviceProtocol.PROTOCOL_VERSION &&
                g.peerDeviceId.isNotBlank() &&
                isFullSha256Hex(g.peerCertSha256) &&
                g.appId.isNotBlank()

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
        toolDefinitionHash: String?,
        targetDeviceId: String?
    ): Boolean {
        refreshFromDiskIfChanged()
        return super.isToolAllowed(peerDeviceId, appId, toolName, peerCertSha256, targetAppScopeKey, toolDefinitionHash, targetDeviceId)
    }

    override fun isDataEgressAllowed(
        peerDeviceId: String,
        appId: String,
        classification: DataClassification,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        targetDeviceId: String?
    ): Boolean {
        refreshFromDiskIfChanged()
        return super.isDataEgressAllowed(peerDeviceId, appId, classification, peerCertSha256, targetAppScopeKey, targetDeviceId)
    }

    override fun grantTool(
        peerDeviceId: String,
        appId: String,
        toolName: String,
        peerCertSha256: String?,
        targetAppScopeKey: String?,
        toolDefinitionHash: String?,
        targetDeviceId: String?
    ) {
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyGrantTool(current, peerDeviceId, appId, toolName, peerCertSha256, targetAppScopeKey, toolDefinitionHash, targetDeviceId)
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
        targetAppScopeKey: String?,
        targetDeviceId: String?
    ) {
        if (classification == DataClassification.SENSITIVE || classification == DataClassification.PUBLIC) return
        val updated = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val next = applyGrantEgress(current, peerDeviceId, appId, classification, peerCertSha256, targetAppScopeKey, targetDeviceId)
            next to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), next)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
    }

    override fun purgeInvalidatedLegacyGrants(): Int {
        val (purged, updated) = AtomicLockedFile.updateAtomically(file) { raw ->
            val current = decodeSnapshotOrThrow(raw)
            val validTools = current.boundToolGrants.filter { isStrictlyValidBoundToolGrant(it) }
            val validEgress = current.boundEgressGrants.filter { isStrictlyValidBoundEgressGrant(it) }
            val cleaned = DevicePermissionSnapshot(
                toolGrants = validTools.map { toolKey(it.peerDeviceId, it.appId, it.toolName) }.toSet(),
                egressGrants = validEgress.map { egressKey(it.peerDeviceId, it.appId, it.classification) }.toSet(),
                boundToolGrants = validTools,
                boundEgressGrants = validEgress
            )
            val diff = (current.boundToolGrants.size - validTools.size) +
                (current.boundEgressGrants.size - validEgress.size) +
                (current.toolGrants.size - cleaned.toolGrants.size).coerceAtLeast(0) +
                (current.egressGrants.size - cleaned.egressGrants.size).coerceAtLeast(0)
            (diff to cleaned) to AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), cleaned)
        }
        synchronized(lock) {
            replaceAllLocked(updated)
            lastLoadedSignature = fileSignature(file)
        }
        return purged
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
