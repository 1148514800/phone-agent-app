package com.paos.network

import com.paos.protocol.AapCodec
import com.paos.protocol.lowerHex
import kotlinx.serialization.Serializable
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

/**
 * Cross-platform (JDK 17 + Android API 26-35) X.509 v3 self-signed EC P-256 certificate builder.
 *
 * Uses strictly standard JCA APIs (`KeyPairGenerator`, `Signature`, `CertificateFactory`) with minimal
 * ASN.1 DER encoding — zero internal `sun.security.*` APIs and zero third-party crypto provider conflicts.
 * Compatible with both JVM PKCS#12 file keystores (0600 permissions) and `AndroidKeyStore` hardware keys.
 */
object DeviceCertificateGenerator {
    private val secureRandom = SecureRandom()
    private val utcTimeFormatter = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

    // Standard OIDs
    private val OID_ECDSA_WITH_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
    private val OID_CN = intArrayOf(2, 5, 4, 3)
    private val OID_O = intArrayOf(2, 5, 4, 10)
    private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
    private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
    private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
    private val OID_EKU_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
    private val OID_EKU_CLIENT_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 2)

    fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return gen.generateKeyPair()
    }

    /**
     * Builds and self-signs an X.509 v3 end-entity certificate valid for both TLS server and client auth.
     * Works with both standard JVM private keys and `AndroidKeyStore` EC private keys.
     */
    fun buildSelfSignedCertificate(
        deviceId: String,
        deviceName: String,
        publicKey: PublicKey,
        privateKey: PrivateKey,
        validityDays: Long = 365L
    ): X509Certificate {
        val now = Instant.now()
        val notBefore = now.minusSeconds(300L) // 5 min clock skew allowance
        val notAfter = now.plusSeconds(validityDays * 86_400L)

        // Positive 120-bit serial number
        val serialBytes = ByteArray(15).also { secureRandom.nextBytes(it) }
        val serial = BigInteger(1, serialBytes).let { if (it == BigInteger.ZERO) BigInteger.ONE else it }

        val sigAlgId = derSequence(derOid(OID_ECDSA_WITH_SHA256))
        val safeCn = "paos:${deviceId.replace(Regex("[^A-Za-z0-9._:-]"), "_").take(48)}"
        val safeOrg = "PAOS-${deviceName.replace(Regex("[^A-Za-z0-9 ._-]"), "").take(24).ifBlank { "Device" }}"
        val dn = derSequence(
            derSet(derSequence(derOid(OID_CN), derUtf8String(safeCn))),
            derSet(derSequence(derOid(OID_O), derUtf8String(safeOrg)))
        )

        val validity = derSequence(
            derUtcTime(notBefore),
            derUtcTime(notAfter)
        )

        val spki = publicKey.encoded

        // Extensions: BasicConstraints (CA=false), KeyUsage (digitalSignature), EKU (serverAuth + clientAuth)
        val basicConstraintsExt = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derBoolean(true),
            derOctetString(derSequence(derBoolean(false)))
        )
        // digitalSignature = bit 0 of 1-byte bit string (unusedBits=7, byte=0x80)
        val keyUsageExt = derSequence(
            derOid(OID_KEY_USAGE),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
        )
        val ekuExt = derSequence(
            derOid(OID_EXT_KEY_USAGE),
            derOctetString(derSequence(derOid(OID_EKU_SERVER_AUTH), derOid(OID_EKU_CLIENT_AUTH)))
        )
        val extensionsField = derExplicitTag(3, derSequence(basicConstraintsExt, keyUsageExt, ekuExt))

        val tbsCertificate = derSequence(
            derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serial),
            sigAlgId,
            dn, // issuer
            validity,
            dn, // subject
            spki,
            extensionsField
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(tbsCertificate)
        val signatureDer = signer.sign()

        val fullCertDer = derSequence(
            tbsCertificate,
            sigAlgId,
            derBitString(signatureDer, unusedBits = 0)
        )

        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
        cert.verify(publicKey)
        return cert
    }

    fun sha256Fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.lowerHex()
    }

    fun normalizeFingerprint(raw: String): String =
        raw.replace(":", "").replace(" ", "").trim().lowercase()

    fun formatFingerprint(sha256Hex: String): String {
        val norm = normalizeFingerprint(sha256Hex).uppercase()
        return norm.chunked(2).joinToString(":")
    }

    fun toPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    fun parsePem(pem: String): X509Certificate {
        val clean = pem
            .replace("-----BEGIN CERTIFICATE-----", "")
            .replace("-----END CERTIFICATE-----", "")
            .replace(Regex("\\s+"), "")
        require(clean.isNotEmpty()) { "Empty certificate PEM" }
        val der = Base64.getDecoder().decode(clean)
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    /**
     * Generates an ephemeral in-memory [DeviceKeyMaterial] (primarily for unit/integration tests).
     */
    fun createEphemeralIdentity(
        deviceId: String,
        deviceName: String,
        deviceType: DeviceType
    ): DeviceKeyMaterial {
        val kp = generateEcKeyPair()
        val cert = buildSelfSignedCertificate(deviceId, deviceName, kp.public, kp.private)
        val fp = sha256Fingerprint(cert)
        val identity = DeviceIdentity(
            deviceId = deviceId,
            deviceName = deviceName,
            deviceType = deviceType,
            certSha256 = fp
        )
        return DeviceKeyMaterial(identity, kp.private, cert)
    }

    @Serializable
    private data class StoredIdentityMeta(
        val deviceId: String,
        val deviceName: String,
        val deviceType: DeviceType,
        val certSha256: String
    )

    /**
     * Loads or creates a persistent JVM device identity under [identityDir] using PKCS#12 + random
     * generated passphrase with strict POSIX `0700` directory and `0600` file permissions.
     * Never uses hardcoded default credentials.
     */
    fun loadOrCreateFileIdentity(
        identityDir: File,
        defaultDeviceName: String,
        deviceType: DeviceType
    ): DeviceKeyMaterial {
        if (!identityDir.exists()) {
            identityDir.mkdirs()
        }
        setPosixPermissionsQuietly(identityDir, "rwx------")

        val metaFile = File(identityDir, "device-identity.json")
        val p12File = File(identityDir, "device-keystore.p12")
        val passFile = File(identityDir, "keystore.pass")
        val certPemFile = File(identityDir, "device-cert.pem")
        val alias = "paos-device"

        if (metaFile.exists() && p12File.exists() && passFile.exists()) {
            val meta = AapCodec.json.decodeFromString(StoredIdentityMeta.serializer(), metaFile.readText())
            val pass = passFile.readText().trim().toCharArray()
            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(p12File).use { ks.load(it, pass) }
            val privateKey = ks.getKey(alias, pass) as PrivateKey
            val cert = ks.getCertificate(alias) as X509Certificate
            val fp = sha256Fingerprint(cert)
            require(fp == meta.certSha256) { "Stored identity certificate fingerprint mismatch on disk!" }
            val identity = DeviceIdentity(
                deviceId = meta.deviceId,
                deviceName = meta.deviceName,
                deviceType = meta.deviceType,
                certSha256 = fp
            )
            return DeviceKeyMaterial(identity, privateKey, cert)
        }

        val prefix = if (deviceType == DeviceType.MAC_DESKTOP) "mac" else "android"
        val deviceId = "$prefix-${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val kp = generateEcKeyPair()
        val cert = buildSelfSignedCertificate(deviceId, defaultDeviceName, kp.public, kp.private)
        val fp = sha256Fingerprint(cert)

        // Generate cryptographically random per-installation passphrase (zero default credentials)
        val passBytes = ByteArray(32).also { secureRandom.nextBytes(it) }
        val passStr = Base64.getUrlEncoder().withoutPadding().encodeToString(passBytes)
        val passChars = passStr.toCharArray()

        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, passChars)
        ks.setKeyEntry(alias, kp.private, passChars, arrayOf(cert))

        FileOutputStream(p12File).use { ks.store(it, passChars) }
        setPosixPermissionsQuietly(p12File, "rw-------")

        passFile.writeText(passStr)
        setPosixPermissionsQuietly(passFile, "rw-------")

        certPemFile.writeText(toPem(cert))
        setPosixPermissionsQuietly(certPemFile, "rw-r--r--")

        val meta = StoredIdentityMeta(deviceId, defaultDeviceName, deviceType, fp)
        metaFile.writeText(AapCodec.json.encodeToString(StoredIdentityMeta.serializer(), meta))
        setPosixPermissionsQuietly(metaFile, "rw-------")

        val identity = DeviceIdentity(
            deviceId = deviceId,
            deviceName = defaultDeviceName,
            deviceType = deviceType,
            certSha256 = fp
        )
        return DeviceKeyMaterial(identity, kp.private, cert)
    }

    fun setPosixPermissionsQuietly(file: File, permString: String) {
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permString))
        }
    }

    // --- Minimal ASN.1 DER primitives ---

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 0x80) {
            out.write(length)
        } else {
            val bytes = mutableListOf<Int>()
            var rem = length
            while (rem > 0) {
                bytes.add(rem and 0xFF)
                rem = rem ushr 8
            }
            out.write(0x80 or bytes.size)
            for (i in bytes.indices.reversed()) {
                out.write(bytes[i])
            }
        }
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return derTag(0x30, body.toByteArray())
    }

    private fun derSet(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return derTag(0x31, body.toByteArray())
    }

    private fun derExplicitTag(tagNumber: Int, content: ByteArray): ByteArray =
        derTag(0xA0 or tagNumber, content)

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBoolean(value: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTag(0x03, content)
    }

    private fun derUtf8String(value: String): ByteArray = derTag(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derUtcTime(instant: Instant): ByteArray =
        derTag(0x17, utcTimeFormatter.format(instant).toByteArray(Charsets.US_ASCII))

    private fun derOid(components: IntArray): ByteArray {
        require(components.size >= 2)
        val out = ByteArrayOutputStream()
        out.write(components[0] * 40 + components[1])
        for (i in 2 until components.size) {
            var v = components[i]
            val stack = IntArray(6)
            var idx = 0
            stack[idx++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[idx++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in idx - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTag(0x06, out.toByteArray())
    }
}
