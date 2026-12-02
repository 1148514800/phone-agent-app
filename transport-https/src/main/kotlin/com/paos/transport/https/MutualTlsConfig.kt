package com.paos.transport.https

import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceTrustStore
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Strict Mutual TLS (mTLS) configuration with explicit SHA-256 certificate pinning (Phase 3 Section 8).
 *
 * Security invariants:
 * - ZERO trust-all TLS mode.
 * - ZERO global HostnameVerifier or global SSLContext overrides.
 * - Restricts TLS protocols strictly to TLSv1.3 and TLSv1.2.
 * - Server authenticates client strictly against live [DeviceTrustStore] SHA-256 pins.
 * - Client authenticates server strictly against the paired peer's exact SHA-256 pin.
 */
object MutualTlsConfig {
    private val ALLOWED_TLS_PROTOCOLS = setOf("TLSv1.3", "TLSv1.2")

    fun filterSecureTlsProtocols(supported: Array<String>): Array<String> {
        val selected = supported.filter { it in ALLOWED_TLS_PROTOCOLS }.toTypedArray()
        require(selected.isNotEmpty()) { "No secure TLS protocol (TLSv1.2/TLSv1.3) supported by JVM/Android provider" }
        return selected
    }

    fun buildServerSslContext(
        keyMaterial: DeviceKeyMaterial,
        trustStore: DeviceTrustStore
    ): SSLContext {
        val keyManager = SingleKeyMaterialManager(keyMaterial)
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Client did not present a TLS certificate")
                }
                val leaf = chain[0]
                leaf.checkValidity()
                val fp = DeviceCertificateGenerator.sha256Fingerprint(leaf)
                val peer = trustStore.findByCertSha256(fp)
                    ?: throw CertificateException("Unpaired or revoked client certificate (fp=${fp.take(12)}...)")
                // Verify exact DER equality against pinned certificate to defeat any ambiguity
                val pinnedCert = DeviceCertificateGenerator.parsePem(peer.certPem)
                if (!leaf.encoded.contentEquals(pinnedCert.encoded)) {
                    throw CertificateException("Client certificate DER bytes do not match pinned certificate")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Server TrustManager cannot be used for outbound client connections")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        return ctx
    }

    fun buildClientSslContext(
        keyMaterial: DeviceKeyMaterial,
        expectedPeerCertSha256: String,
        expectedPeerCertPem: String? = null
    ): SSLContext {
        val expectedNorm = DeviceCertificateGenerator.normalizeFingerprint(expectedPeerCertSha256)
        val expectedDer = expectedPeerCertPem?.let { DeviceCertificateGenerator.parsePem(it).encoded }
        val keyManager = SingleKeyMaterialManager(keyMaterial)
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client TrustManager cannot be used for inbound server connections")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Remote server did not present a TLS certificate")
                }
                val leaf = chain[0]
                leaf.checkValidity()
                val actualFp = DeviceCertificateGenerator.sha256Fingerprint(leaf)
                if (actualFp != expectedNorm) {
                    throw CertificateException(
                        "Remote server certificate fingerprint mismatch (expected=${expectedNorm.take(12)}..., actual=${actualFp.take(12)}...)"
                    )
                }
                if (expectedDer != null && !leaf.encoded.contentEquals(expectedDer)) {
                    throw CertificateException("Remote server certificate DER bytes do not match pinned certificate")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        return ctx
    }

    /**
     * Per-connection pinned-certificate peer identity verifier for LAN IP connections.
     * NEVER disables verification globally; verifies the exact negotiated TLS peer certificate SHA-256 pin.
     */
    fun pinnedPeerHostnameVerifier(expectedPeerCertSha256: String): HostnameVerifier {
        val expectedNorm = DeviceCertificateGenerator.normalizeFingerprint(expectedPeerCertSha256)
        return HostnameVerifier { _, session: SSLSession ->
            runCatching {
                val certs = session.peerCertificates
                if (certs.isEmpty()) return@runCatching false
                val leaf = certs[0] as? X509Certificate ?: return@runCatching false
                leaf.checkValidity()
                DeviceCertificateGenerator.sha256Fingerprint(leaf) == expectedNorm
            }.getOrDefault(false)
        }
    }

    private class SingleKeyMaterialManager(
        private val keyMaterial: DeviceKeyMaterial
    ) : X509ExtendedKeyManager() {
        private val alias = "paos-device"

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String = alias

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String = alias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?
        ): String = alias

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?
        ): String = alias

        override fun getCertificateChain(alias: String?): Array<X509Certificate> =
            arrayOf(keyMaterial.certificate)

        override fun getPrivateKey(alias: String?): PrivateKey =
            keyMaterial.privateKey
    }
}
