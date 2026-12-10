package com.paos.desktop.cli

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.desktop.gateway.DesktopEnvPaths
import com.paos.desktop.gateway.DesktopGatewayRuntime
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceType
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.network.PairingBundle
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.transport.https.HttpsDeviceServer
import com.paos.transport.https.LocalAppDescriptorSnapshot
import com.paos.transport.https.SecureDeviceRpcBackend
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class DesktopCliTest {

    @Test
    fun `CLI pairs peer lists apps and tools calls remote tool and revokes peer`() {
        val srvDir = Files.createTempDirectory("paos-cli-srv-").toFile()
        val cliDir = Files.createTempDirectory("paos-cli-client-").toFile()
        val serverRuntime = DesktopGatewayRuntime(DesktopEnvPaths(srvDir), deviceName = "Remote Target")
        val state = serverRuntime.start("127.0.0.1", 0)
        try {
            val outputs = mutableListOf<String>()
            val errors = mutableListOf<String>()
            val cli = DesktopCliApp(out = { outputs.add(it) }, err = { errors.add(it) })

            // 1. CLI generates its own identity and exports pairing bundle
            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "identity", "show", "--bundle-only")))
            val cliBundle = AapCodec.json.decodeFromString(PairingBundle.serializer(), outputs.last())

            // Server trusts CLI and grants desktop.status + METADATA egress with full v2 identity binding
            serverRuntime.trustStore.pairPeer(cliBundle.toTrustedPeer())
            val statusTool = serverRuntime.demoProvider.toCallableTools().first { it.aapToolName == "desktop.status" }
            serverRuntime.permissionStore.grantTool(
                peerDeviceId = cliBundle.deviceId,
                appId = "paos.desktop",
                toolName = "desktop.status",
                peerCertSha256 = cliBundle.certSha256,
                targetAppScopeKey = statusTool.trustRef.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(statusTool),
                targetDeviceId = state.deviceId
            )
            serverRuntime.permissionStore.grantDataEgress(
                peerDeviceId = cliBundle.deviceId,
                appId = "paos.desktop",
                classification = DataClassification.METADATA,
                peerCertSha256 = cliBundle.certSha256,
                targetAppScopeKey = statusTool.trustRef.grantScopeKey,
                targetDeviceId = state.deviceId
            )

            // 2. CLI pairs with server using fingerprint confirmation
            val srvBundleJson = AapCodec.json.encodeToString(
                PairingBundle.serializer(),
                serverRuntime.pairingBundle(state.endpointUrl)
            )
            val pairRc = cli.run(
                listOf(
                    "--env-root", cliDir.absolutePath,
                    "devices", "pair",
                    "--bundle-json", srvBundleJson,
                    "--confirm-fingerprint", state.certSha256
                )
            )
            assertEquals("Pair failed: $errors", 0, pairRc)

            // 3. List apps
            outputs.clear()
            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "apps", "list", "--device", state.deviceId)))
            assertTrue(outputs.joinToString("\n").contains("paos.desktop"))

            // 4. List tools
            outputs.clear()
            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "tools", "list", "--device", state.deviceId, "--app", "paos.desktop")))
            assertTrue(outputs.joinToString("\n").contains("desktop.status"))

            // 5. Call desktop.status over real mTLS
            outputs.clear()
            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "call", "--device", state.deviceId, "--app", "paos.desktop", "--tool", "desktop.status", "--args", "{}")))
            assertTrue(outputs.joinToString("\n").contains("RUNNING"))

            // 6. Revoke peer -> subsequent call fails
            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "devices", "revoke", "--device", state.deviceId)))
            assertEquals(1, cli.run(listOf("--env-root", cliDir.absolutePath, "apps", "list", "--device", state.deviceId)))
        } finally {
            serverRuntime.stop()
            srvDir.deleteRecursively()
            cliDir.deleteRecursively()
        }
    }

    @Test
    fun `CLI infers write mode strictly from ToolDescriptor sideEffect and surfaces committed write with denied egress cleanly`() {
        val cliDir = Files.createTempDirectory("paos-cli-sideeffect-").toFile()
        val phoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-cli-p31", "Phone P3.1", DeviceType.ANDROID_PHONE)
        val phoneTrust = InMemoryDeviceTrustStore()
        val phonePerms = InMemoryDevicePermissionStore()
        val execCount = AtomicInteger(0)

        val customTrustRef = AgentAppTrustRef(
            deviceId = phoneKeys.identity.deviceId,
            transportKind = "android-binder",
            principalId = "pkg=com.paos.custom:sig=test",
            appId = "paos.custom",
            appName = "Custom App",
            deviceName = "Phone P3.1"
        )
        // Intentionally named 'custom.submit' (NO .create/.update/.complete suffix!) to prove CLI uses ToolDescriptor.sideEffect
        val customWriteTool = AgentCallableTool(
            trustRef = customTrustRef,
            aapToolName = "custom.submit",
            description = "Custom write action",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("label"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("label", buildJsonObject { put("type", "string") })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("receiptId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("receiptId", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf("custom.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.METADATA
        )
        val localExec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(customWriteTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                execCount.incrementAndGet()
                return AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject { put("receiptId", "secret-receipt-42") }
                )
            }
        }
        val secureExec = SecureToolExecutor(
            toolExecutor = localExec,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
            }
        )
        val backend = SecureDeviceRpcBackend(
            localIdentityProvider = { phoneKeys.identity },
            localAppsProvider = {
                listOf(
                    LocalAppDescriptorSnapshot(
                        appId = "paos.custom",
                        appName = "Custom App",
                        appVersion = "0.1.0",
                        status = "CONNECTED",
                        tools = listOf(customWriteTool)
                    )
                )
            },
            secureToolExecutor = secureExec,
            devicePermissionStore = phonePerms,
            deviceTrustStore = phoneTrust
        )
        val server = HttpsDeviceServer(phoneKeys, phoneTrust, backend)
        val port = server.start("127.0.0.1", 0)
        try {
            val outputs = mutableListOf<String>()
            val errors = mutableListOf<String>()
            val cli = DesktopCliApp(out = { outputs.add(it) }, err = { errors.add(it) })

            assertEquals(0, cli.run(listOf("--env-root", cliDir.absolutePath, "identity", "show", "--bundle-only")))
            val cliBundle = AapCodec.json.decodeFromString(PairingBundle.serializer(), outputs.last())

            // Trust CLI and grant custom.submit tool (full v2 binding), WITHOUT granting METADATA cross-device egress!
            phoneTrust.pairPeer(cliBundle.toTrustedPeer())
            phonePerms.grantTool(
                peerDeviceId = cliBundle.deviceId,
                appId = "paos.custom",
                toolName = "custom.submit",
                peerCertSha256 = cliBundle.certSha256,
                targetAppScopeKey = customTrustRef.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(customWriteTool),
                targetDeviceId = phoneKeys.identity.deviceId
            )

            val phoneBundleJson = AapCodec.json.encodeToString(
                PairingBundle.serializer(),
                phoneKeys.toPairingBundle("https://127.0.0.1:$port")
            )
            assertEquals(
                0,
                cli.run(
                    listOf(
                        "--env-root", cliDir.absolutePath,
                        "devices", "pair",
                        "--bundle-json", phoneBundleJson,
                        "--confirm-fingerprint", phoneKeys.identity.certSha256
                    )
                )
            )

            // Invoke WITHOUT --write and WITHOUT --op-id -> CLI MUST read ToolDescriptor.sideEffect == WRITE,
            // auto-generate a valid operationId, execute cleanly, and report success despite denied egress!
            outputs.clear()
            errors.clear()
            val rc = cli.run(
                listOf(
                    "--env-root", cliDir.absolutePath,
                    "call",
                    "--device", phoneKeys.identity.deviceId,
                    "--app", "paos.custom",
                    "--tool", "custom.submit",
                    "--args", """{"label":"hello"}"""
                )
            )
            val stdout = outputs.joinToString("\n")
            val stderr = errors.joinToString("\n")
            assertEquals("CLI MUST exit 0 when write succeeded (even if return egress denied). stderr=$stderr", 0, rc)
            assertEquals(1, execCount.get())
            assertTrue("Stdout must show executionSucceeded: true", stdout.contains("\"executionSucceeded\": true"))
            assertTrue("Stdout must show egressStatus: DENIED", stdout.contains("\"egressStatus\": \"DENIED\""))
            assertFalse("Forbidden receiptId must NEVER leak to CLI output", stdout.contains("secret-receipt-42"))
            assertTrue("Stderr must clearly state operation succeeded and NOT to repeat write", stderr.contains("Do NOT repeat this write"))
        } finally {
            server.stop()
            cliDir.deleteRecursively()
        }
    }
}
