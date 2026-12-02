package com.paos.network

import com.paos.protocol.AapConstants
import kotlinx.serialization.Serializable
import java.net.URI
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Instant

@Serializable
enum class DeviceType(val displayLabel: String) {
    ANDROID_PHONE("Android Phone"),
    MAC_DESKTOP("Mac Desktop")
}

@Serializable
data class DeviceIdentity(
    val deviceId: String,
    val deviceName: String,
    val deviceType: DeviceType,
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val certSha256: String,
    val endpoints: List<String> = emptyList()
)

/**
 * Out-of-band pairing bundle exchanged manually between Mac and Phone.
 * Security invariant: NEVER contains any private key material.
 */
@Serializable
data class PairingBundle(
    val version: Int = 1,
    val deviceId: String,
    val deviceName: String,
    val deviceType: DeviceType,
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val endpointUrl: String,
    val certPem: String,
    val certSha256: String
) {
    /**
     * Verifies bundle structural integrity, HTTPS endpoint scheme, X.509 certificate parsing,
     * and exact SHA-256 fingerprint match against [certPem].
     */
    fun verifyIntegrity(): Result<X509Certificate> = runCatching {
        require(version == 1) { "Unsupported pairing bundle version: $version" }
        require(deviceId.isNotBlank() && deviceId.length <= 64) { "Invalid deviceId" }
        require(deviceName.isNotBlank() && deviceName.length <= 80) { "Invalid deviceName" }
        require(!certPem.contains("PRIVATE KEY", ignoreCase = true)) { "Pairing bundle must never contain a private key" }
        val uri = URI(endpointUrl.trim())
        require(uri.scheme?.equals("https", ignoreCase = true) == true) {
            "Pairing endpoint must use https:// (plaintext http:// is prohibited)"
        }
        require(!uri.host.isNullOrBlank()) { "Pairing endpoint missing host" }
        require(uri.port in 1..65535) { "Pairing endpoint must specify an explicit port (1..65535)" }

        val cert = DeviceCertificateGenerator.parsePem(certPem)
        val actualFp = DeviceCertificateGenerator.sha256Fingerprint(cert)
        val expectedFp = DeviceCertificateGenerator.normalizeFingerprint(certSha256)
        require(actualFp == expectedFp) {
            "Pairing bundle certificate SHA-256 mismatch (claimed=$expectedFp, actual=$actualFp)"
        }
        cert
    }

    fun toTrustedPeer(pairedAtIso: String = Instant.now().toString()): TrustedPeerDevice {
        verifyIntegrity().getOrThrow()
        return TrustedPeerDevice(
            deviceId = deviceId.trim(),
            deviceName = deviceName.trim(),
            deviceType = deviceType,
            protocolVersion = protocolVersion.trim(),
            certPem = certPem.trim(),
            certSha256 = DeviceCertificateGenerator.normalizeFingerprint(certSha256),
            endpointUrl = endpointUrl.trim().trimEnd('/'),
            pairedAtIso = pairedAtIso
        )
    }
}

@Serializable
data class TrustedPeerDevice(
    val deviceId: String,
    val deviceName: String,
    val deviceType: DeviceType,
    val protocolVersion: String = AapConstants.PROTOCOL_VERSION,
    val certPem: String,
    val certSha256: String,
    val endpointUrl: String,
    val pairedAtIso: String = Instant.now().toString(),
    val lastConnectedAtIso: String? = null,
    val lastConnectionStatus: String = "PAIRED",
    val outboundToolsEnabled: Boolean = true
)

/**
 * Runtime-only key material container (never serialized).
 */
data class DeviceKeyMaterial(
    val identity: DeviceIdentity,
    val privateKey: PrivateKey,
    val certificate: X509Certificate
) {
    fun toPairingBundle(endpointUrl: String): PairingBundle = PairingBundle(
        version = 1,
        deviceId = identity.deviceId,
        deviceName = identity.deviceName,
        deviceType = identity.deviceType,
        protocolVersion = identity.protocolVersion,
        endpointUrl = endpointUrl.trim().trimEnd('/'),
        certPem = DeviceCertificateGenerator.toPem(certificate),
        certSha256 = identity.certSha256
    )
}
