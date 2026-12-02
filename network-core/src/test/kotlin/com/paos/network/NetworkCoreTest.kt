package com.paos.network

import com.paos.protocol.DataClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class NetworkCoreTest {

    @Test
    fun `EC P-256 self-signed certificate generation PEM round-trip and fingerprint verification`() {
        val identity = DeviceCertificateGenerator.createEphemeralIdentity(
            deviceId = "mac-test-01",
            deviceName = "Test Mac",
            deviceType = DeviceType.MAC_DESKTOP
        )
        identity.certificate.checkValidity()
        identity.certificate.verify(identity.certificate.publicKey)

        val pem = DeviceCertificateGenerator.toPem(identity.certificate)
        val parsed = DeviceCertificateGenerator.parsePem(pem)
        assertEquals(identity.identity.certSha256, DeviceCertificateGenerator.sha256Fingerprint(parsed))

        val formatted = DeviceCertificateGenerator.formatFingerprint(identity.identity.certSha256)
        assertTrue(formatted.contains(":"))
        assertEquals(identity.identity.certSha256, DeviceCertificateGenerator.normalizeFingerprint(formatted))
    }

    @Test
    fun `pairing bundle rejects plaintext HTTP tampered fingerprint and private keys`() {
        val km = DeviceCertificateGenerator.createEphemeralIdentity("phone-1", "Pixel", DeviceType.ANDROID_PHONE)
        val valid = km.toPairingBundle("https://192.168.1.25:8443")
        assertTrue(valid.verifyIntegrity().isSuccess)

        // Plaintext HTTP rejected
        val httpBundle = valid.copy(endpointUrl = "http://192.168.1.25:8443")
        assertTrue(httpBundle.verifyIntegrity().isFailure)

        // Tampered fingerprint rejected
        val tampered = valid.copy(certSha256 = "0".repeat(64))
        assertTrue(tampered.verifyIntegrity().isFailure)

        // Embedded private key rejected
        val withPrivKey = valid.copy(certPem = valid.certPem + "\n-----BEGIN PRIVATE KEY-----\nAAA\n-----END PRIVATE KEY-----")
        assertTrue(withPrivKey.verifyIntegrity().isFailure)
    }

    @Test
    fun `trust store rejects silent certificate rotation and preserves deviceId across endpoint IP updates`() {
        val store = InMemoryDeviceTrustStore()
        val km1 = DeviceCertificateGenerator.createEphemeralIdentity("mac-01", "MacBook", DeviceType.MAC_DESKTOP)
        val km2 = DeviceCertificateGenerator.createEphemeralIdentity("mac-01", "MacBook", DeviceType.MAC_DESKTOP)

        val peer1 = km1.toPairingBundle("https://192.168.1.10:8443").toTrustedPeer()
        store.pairPeer(peer1)

        // Updating IP endpoint keeps exact same deviceId & certSha256
        store.updateEndpoint("mac-01", "https://192.168.1.99:8443")
        val updated = store.findByDeviceId("mac-01")!!
        assertEquals("https://192.168.1.99:8443", updated.endpointUrl)
        assertEquals(peer1.certSha256, updated.certSha256)

        // Attempting to pair same deviceId with rotated cert MUST fail without explicit revoke!
        val rotatedPeer = km2.toPairingBundle("https://192.168.1.99:8443").toTrustedPeer()
        var rotationBlocked = false
        try {
            store.pairPeer(rotatedPeer)
        } catch (_: IllegalStateException) {
            rotationBlocked = true
        }
        assertTrue(rotationBlocked)
        assertEquals(peer1.certSha256, store.findByDeviceId("mac-01")!!.certSha256)

        // Explicit revoke removes peer cleanly
        assertTrue(store.revoke("mac-01"))
        assertNull(store.findByDeviceId("mac-01"))
        assertNull(store.findByCertSha256(peer1.certSha256))
    }

    @Test
    fun `device permission store enforces per-device isolation non-upgrade and no persistent sensitive egress`() {
        val perms = InMemoryDevicePermissionStore()
        perms.grantTool("mac-A", "paos.notes", "notes.list")
        perms.grantDataEgress("mac-A", "paos.notes", DataClassification.METADATA)
        perms.grantDataEgress("mac-A", "paos.notes", DataClassification.SENSITIVE) // MUST be ignored!

        assertTrue(perms.isToolAllowed("mac-A", "paos.notes", "notes.list"))
        assertFalse(perms.isToolAllowed("mac-B", "paos.notes", "notes.list"))
        assertFalse(perms.isToolAllowed("mac-A", "paos.notes", "notes.create"))

        assertTrue(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.METADATA))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.PRIVATE_CONTENT))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.SENSITIVE))
        assertFalse(perms.isDataEgressAllowed("mac-B", "paos.notes", DataClassification.METADATA))

        perms.revokeAllForDevice("mac-A")
        assertFalse(perms.isToolAllowed("mac-A", "paos.notes", "notes.list"))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.METADATA))
    }

    @Test
    fun `file identity and file stores persist with 0600 permissions`() {
        val tempDir = Files.createTempDirectory("paos-net-test-").toFile()
        try {
            val idDir = tempDir.resolve("identity")
            val km1 = DeviceCertificateGenerator.loadOrCreateFileIdentity(idDir, "Mac Dev", DeviceType.MAC_DESKTOP)
            val km2 = DeviceCertificateGenerator.loadOrCreateFileIdentity(idDir, "Mac Dev", DeviceType.MAC_DESKTOP)
            assertEquals(km1.identity.deviceId, km2.identity.deviceId)
            assertEquals(km1.identity.certSha256, km2.identity.certSha256)

            val p12Perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(idDir.resolve("device-keystore.p12").toPath()))
            val passPerms = PosixFilePermissions.toString(Files.getPosixFilePermissions(idDir.resolve("keystore.pass").toPath()))
            assertEquals("rw-------", p12Perms)
            assertEquals("rw-------", passPerms)

            val trustFile = tempDir.resolve("pairing/trusted.json")
            val trust1 = FileDeviceTrustStore(trustFile)
            val peer = DeviceCertificateGenerator.createEphemeralIdentity("phone-9", "Phone", DeviceType.ANDROID_PHONE)
                .toPairingBundle("https://127.0.0.1:9443").toTrustedPeer()
            trust1.pairPeer(peer)
            val trust2 = FileDeviceTrustStore(trustFile)
            assertNotNull(trust2.findByDeviceId("phone-9"))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(trustFile.toPath())))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
