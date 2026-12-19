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
        val certA = "a".repeat(64)
        val scopeNotes = "local|binder|pkg=com.paos.notes|paos.notes"
        val hashList = "b".repeat(64)
        perms.grantTool("mac-A", "paos.notes", "notes.list", certA, scopeNotes, hashList, targetDeviceId = "phone-01")
        perms.grantDataEgress("mac-A", "paos.notes", DataClassification.METADATA, certA, scopeNotes, targetDeviceId = "phone-01")
        perms.grantDataEgress("mac-A", "paos.notes", DataClassification.SENSITIVE, certA, scopeNotes, targetDeviceId = "phone-01") // MUST be ignored!

        assertTrue(perms.isToolAllowed("mac-A", "paos.notes", "notes.list", certA, scopeNotes, hashList, targetDeviceId = "phone-01"))
        assertFalse(perms.isToolAllowed("mac-B", "paos.notes", "notes.list", certA, scopeNotes, hashList, targetDeviceId = "phone-01"))
        assertFalse(perms.isToolAllowed("mac-A", "paos.notes", "notes.create", certA, scopeNotes, hashList, targetDeviceId = "phone-01"))

        assertTrue(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.METADATA, certA, scopeNotes, targetDeviceId = "phone-01"))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.PRIVATE_CONTENT, certA, scopeNotes, targetDeviceId = "phone-01"))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.SENSITIVE, certA, scopeNotes, targetDeviceId = "phone-01"))
        assertFalse(perms.isDataEgressAllowed("mac-B", "paos.notes", DataClassification.METADATA, certA, scopeNotes, targetDeviceId = "phone-01"))

        perms.revokeAllForDevice("mac-A")
        assertFalse(perms.isToolAllowed("mac-A", "paos.notes", "notes.list", certA, scopeNotes, hashList, targetDeviceId = "phone-01"))
        assertFalse(perms.isDataEgressAllowed("mac-A", "paos.notes", DataClassification.METADATA, certA, scopeNotes, targetDeviceId = "phone-01"))
    }

    @Test
    fun `file identity and file stores persist across reopen`() {
        val tempDir = Files.createTempDirectory("paos-net-test-").toFile()
        try {
            val idDir = tempDir.resolve("identity")
            val km1 = DeviceCertificateGenerator.loadOrCreateFileIdentity(idDir, "Mac Dev", DeviceType.MAC_DESKTOP)
            val km2 = DeviceCertificateGenerator.loadOrCreateFileIdentity(idDir, "Mac Dev", DeviceType.MAC_DESKTOP)
            assertEquals(km1.identity.deviceId, km2.identity.deviceId)
            assertEquals(km1.identity.certSha256, km2.identity.certSha256)

            val trustFile = tempDir.resolve("pairing/trusted.json")
            val trust1 = FileDeviceTrustStore(trustFile)
            val peer = DeviceCertificateGenerator.createEphemeralIdentity("phone-9", "Phone", DeviceType.ANDROID_PHONE)
                .toPairingBundle("https://127.0.0.1:9443").toTrustedPeer()
            trust1.pairPeer(peer)
            val trust2 = FileDeviceTrustStore(trustFile)
            assertNotNull(trust2.findByDeviceId("phone-9"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `private identity and trust files use 0600 on POSIX file systems`() {
        val tempDir = Files.createTempDirectory("paos-mode-test-").toFile()
        try {
            org.junit.Assume.assumeTrue(Files.getFileStore(tempDir.toPath()).supportsFileAttributeView("posix"))
            val idDir = tempDir.resolve("identity")
            val identity = DeviceCertificateGenerator.loadOrCreateFileIdentity(idDir, "Mac Dev", DeviceType.MAC_DESKTOP)
            val trustFile = tempDir.resolve("pairing/trusted.json")
            FileDeviceTrustStore(trustFile).pairPeer(identity.toPairingBundle("https://127.0.0.1:9443").toTrustedPeer())
            for (file in listOf(idDir.resolve("device-keystore.p12"), idDir.resolve("keystore.pass"), trustFile)) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent CLI revoke and Gateway online status updates never resurrect revoked device`() {
        val tempDir = Files.createTempDirectory("paos-race-test-").toFile()
        try {
            val trustFile = tempDir.resolve("pairing/trusted-devices.json")
            val peerA = DeviceCertificateGenerator.createEphemeralIdentity("phone-race-A", "Phone A", DeviceType.ANDROID_PHONE)
                .toPairingBundle("https://127.0.0.1:8443").toTrustedPeer()
            val peerB = DeviceCertificateGenerator.createEphemeralIdentity("phone-race-B", "Phone B", DeviceType.ANDROID_PHONE)
                .toPairingBundle("https://127.0.0.1:8444").toTrustedPeer()

            // Two independent FileDeviceTrustStore instances sharing the same file (simulating Gateway + CLI processes)
            val gatewayStore = FileDeviceTrustStore(trustFile)
            gatewayStore.pairPeer(peerA)
            val cliStore = FileDeviceTrustStore(trustFile)
            assertNotNull(cliStore.findByDeviceId("phone-race-A"))

            val startGate = java.util.concurrent.CountDownLatch(1)
            val gatewayErr = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val cliErr = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

            val gatewayThread = Thread {
                runCatching {
                    startGate.await()
                    repeat(80) { i ->
                        gatewayStore.recordConnectionStatus("phone-race-A", if (i % 2 == 0) "ONLINE" else "OFFLINE")
                        if (i == 40) {
                            // Also perform an unrelated security mutation (pairing peerB) concurrently!
                            gatewayStore.pairPeer(peerB)
                        }
                        gatewayStore.findByDeviceId("phone-race-A")
                    }
                }.onFailure { gatewayErr.set(it) }
            }
            val cliThread = Thread {
                runCatching {
                    startGate.await()
                    Thread.sleep(5L)
                    assertTrue("CLI revoke must remove phone-race-A", cliStore.revoke("phone-race-A"))
                }.onFailure { cliErr.set(it) }
            }

            gatewayThread.start()
            cliThread.start()
            startGate.countDown()
            gatewayThread.join(5_000)
            cliThread.join(5_000)

            assertNull("Gateway thread threw: ${gatewayErr.get()}", gatewayErr.get())
            assertNull("CLI thread threw: ${cliErr.get()}", cliErr.get())

            // Reload fresh instance from disk — phone-race-A MUST stay revoked, peerB MUST survive!
            val reloaded = FileDeviceTrustStore(trustFile)
            assertNull("Revoked device MUST NEVER be resurrected by concurrent status updates!", reloaded.findByDeviceId("phone-race-A"))
            assertNull("Gateway instance MUST observe revocation!", gatewayStore.findByDeviceId("phone-race-A"))
            assertNull("CLI instance MUST observe revocation!", cliStore.findByDeviceId("phone-race-A"))
            assertNotNull("Concurrent unrelated pairing peerB MUST NOT be lost!", reloaded.findByDeviceId("phone-race-B"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `permission bindings enforce full cert scope and tool digest and stores fail closed on corrupt or unwritable files`() {
        val tempDir = Files.createTempDirectory("paos-bind-test-").toFile()
        try {
            val perms = InMemoryDevicePermissionStore()
            val certA = "a".repeat(64)
            val certB = "b".repeat(64)
            val scopeA = "local-android|android-binder|pkg=com.paos.todo:sig=111|paos.todo"
            val scopeB = "local-android|android-binder|pkg=com.paos.todo:sig=222|paos.todo"
            val hashA = "1".repeat(64)
            val hashB = "2".repeat(64)

            perms.grantTool("mac-1", "paos.todo", "todo.create", certA, scopeA, hashA)
            perms.grantDataEgress("mac-1", "paos.todo", DataClassification.METADATA, certA, scopeA)

            // Exact binding allowed
            assertTrue(perms.isToolAllowed("mac-1", "paos.todo", "todo.create", certA, scopeA, hashA))
            assertTrue(perms.isDataEgressAllowed("mac-1", "paos.todo", DataClassification.METADATA, certA, scopeA))

            // Any mismatch in peer cert, target app scope, or tool definition hash -> DENIED!
            assertFalse(perms.isToolAllowed("mac-1", "paos.todo", "todo.create", certB, scopeA, hashA))
            assertFalse(perms.isToolAllowed("mac-1", "paos.todo", "todo.create", certA, scopeB, hashA))
            assertFalse(perms.isToolAllowed("mac-1", "paos.todo", "todo.create", certA, scopeA, hashB))
            assertFalse(perms.isDataEgressAllowed("mac-1", "paos.todo", DataClassification.METADATA, certB, scopeA))
            assertFalse(perms.isDataEgressAllowed("mac-1", "paos.todo", DataClassification.METADATA, certA, scopeB))

            // Corrupt files fail closed (zero trusted devices, zero permissions)
            val corruptTrustFile = tempDir.resolve("corrupt-trust.json").apply { writeText("{corrupt json!!!") }
            val corruptTrust = FileDeviceTrustStore(corruptTrustFile)
            assertTrue(corruptTrust.peers.value.isEmpty())

            val corruptPermFile = tempDir.resolve("corrupt-perms.json").apply { writeText("NOT_JSON") }
            val corruptPerms = FileDevicePermissionStore(corruptPermFile)
            assertFalse(corruptPerms.isToolAllowed("mac-1", "paos.todo", "todo.create"))

            // Persistence failure aborts mutation (default-deny; never silently mutates memory!)
            val blockingRegularFile = tempDir.resolve("not-a-directory").apply { writeText("block") }
            val impossibleTrustFile = java.io.File(blockingRegularFile, "trusted.json")
            val failingStore = FileDeviceTrustStore(impossibleTrustFile)
            val peer = DeviceCertificateGenerator.createEphemeralIdentity("phone-fail", "Phone Fail", DeviceType.ANDROID_PHONE)
                .toPairingBundle("https://127.0.0.1:8443").toTrustedPeer()
            var threw = false
            try {
                failingStore.pairPeer(peer)
            } catch (_: Exception) {
                threw = true
            }
            assertTrue("Persistence failure MUST throw and abort mutation", threw)
            assertNull("Memory state MUST NOT contain unpersisted peer on persistence failure", failingStore.findByDeviceId("phone-fail"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
