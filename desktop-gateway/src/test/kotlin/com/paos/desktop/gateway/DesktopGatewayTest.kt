package com.paos.desktop.gateway

import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceType
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import com.paos.protocol.DataClassification
import com.paos.transport.https.HttpsDeviceClient
import com.paos.transport.https.RemoteRpcResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopGatewayTest {

    @Test
    fun `desktop gateway serves status demo list and demo get over real mTLS and blocks path traversal or symlink escape`() = runBlocking {
        val tmpRoot = Files.createTempDirectory("paos-desktop-gw-test-").toFile()
        val runtime = DesktopGatewayRuntime(DesktopEnvPaths(tmpRoot), deviceName = "Test Mac")
        val state = runtime.start("127.0.0.1", 0)
        try {
            val phoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-01", "Android Phone", DeviceType.ANDROID_PHONE)
            val phoneClient = HttpsDeviceClient(localKeyMaterialProvider = { phoneKeys })
            val macPeer = runtime.pairingBundle(state.endpointUrl).toTrustedPeer()

            // Pair phone on Mac Desktop Gateway (initially ZERO tool/egress permissions!)
            runtime.trustStore.pairPeer(phoneKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer())

            // Without Layer 2 tool permission -> DEVICE_PERMISSION_DENIED
            val deniedStatus = phoneClient.callTool(macPeer, "paos.desktop", "desktop.status", JsonObject(emptyMap()))
            assertTrue(deniedStatus is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.DEVICE_PERMISSION_DENIED, (deniedStatus as RemoteRpcResult.Failure).errorType)

            // Grant desktop.status + METADATA egress with full v2 identity binding -> succeeds!
            val macTools = runtime.demoProvider.toCallableTools().associateBy { it.aapToolName }
            val macScope = macTools.values.first().trustRef.grantScopeKey
            fun grantMacTool(name: String) {
                val t = macTools.getValue(name)
                runtime.permissionStore.grantTool(
                    peerDeviceId = phoneKeys.identity.deviceId,
                    appId = "paos.desktop",
                    toolName = name,
                    peerCertSha256 = phoneKeys.identity.certSha256,
                    targetAppScopeKey = macScope,
                    toolDefinitionHash = com.paos.agent.core.SecureToolExecutor.computeToolDefinitionHash(t),
                    targetDeviceId = state.deviceId
                )
            }
            grantMacTool("desktop.status")
            runtime.permissionStore.grantDataEgress(
                peerDeviceId = phoneKeys.identity.deviceId,
                appId = "paos.desktop",
                classification = DataClassification.METADATA,
                peerCertSha256 = phoneKeys.identity.certSha256,
                targetAppScopeKey = macScope,
                targetDeviceId = state.deviceId
            )
            val okStatus = phoneClient.callTool(macPeer, "paos.desktop", "desktop.status", JsonObject(emptyMap()))
            assertTrue("Expected desktop.status success, got $okStatus", okStatus is RemoteRpcResult.Success)
            assertEquals("RUNNING", (okStatus as RemoteRpcResult.Success).value.output!!["status"]!!.jsonPrimitive.content)

            // Grant desktop.demo.list + desktop.demo.get WITHOUT PRIVATE_CONTENT egress -> blocked by Layer 3!
            grantMacTool("desktop.demo.list")
            grantMacTool("desktop.demo.get")
            val egressBlocked = phoneClient.callTool(macPeer, "paos.desktop", "desktop.demo.list", JsonObject(emptyMap()))
            assertTrue(egressBlocked is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED, (egressBlocked as RemoteRpcResult.Failure).errorType)

            // Grant PRIVATE_CONTENT egress -> demo.list & demo.get succeed!
            runtime.permissionStore.grantDataEgress(
                peerDeviceId = phoneKeys.identity.deviceId,
                appId = "paos.desktop",
                classification = DataClassification.PRIVATE_CONTENT,
                peerCertSha256 = phoneKeys.identity.certSha256,
                targetAppScopeKey = macScope,
                targetDeviceId = state.deviceId
            )
            val listRes = phoneClient.callTool(macPeer, "paos.desktop", "desktop.demo.list", JsonObject(emptyMap()))
            assertTrue(listRes is RemoteRpcResult.Success)
            val docs = (listRes as RemoteRpcResult.Success).value.output!!["documents"]!!.jsonArray
            assertEquals(3, docs.size)

            val getRes = phoneClient.callTool(
                macPeer,
                "paos.desktop",
                "desktop.demo.get",
                buildJsonObject { put("docId", "project-plan") }
            )
            assertTrue(getRes is RemoteRpcResult.Success)
            assertTrue((getRes as RemoteRpcResult.Success).value.output!!["content"]!!.jsonPrimitive.content.contains("PAOS Phase 3 Project Plan"))

            // Path traversal and arbitrary paths rejected!
            val traversalRes = phoneClient.callTool(
                macPeer,
                "paos.desktop",
                "desktop.demo.get",
                buildJsonObject { put("docId", "../identity/keystore.pass") }
            )
            assertTrue(traversalRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.INVALID_ARGUMENTS, (traversalRes as RemoteRpcResult.Failure).errorType)

            // Symlink escape inside demo-data strictly rejected!
            val outsideFile = File(tmpRoot, "outside-secret.txt").apply { writeText("TOP_SECRET") }
            val targetDoc = File(runtime.envPaths.demoDataDir, "release-checklist.md")
            targetDoc.delete()
            Files.createSymbolicLink(targetDoc.toPath(), outsideFile.toPath())

            var symlinkBlocked = false
            try {
                runtime.demoProvider.resolveSafeDemoFile("release-checklist")
            } catch (e: AapException) {
                symlinkBlocked = e.errorType == AapErrorType.PERMISSION_DENIED
            }
            assertTrue("Expected symlink escape to be rejected!", symlinkBlocked)
        } finally {
            runtime.stop()
            tmpRoot.deleteRecursively()
        }
    }
}
