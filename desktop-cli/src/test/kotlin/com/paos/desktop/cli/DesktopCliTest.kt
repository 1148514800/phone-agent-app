package com.paos.desktop.cli

import com.paos.desktop.gateway.DesktopEnvPaths
import com.paos.desktop.gateway.DesktopGatewayRuntime
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceType
import com.paos.network.PairingBundle
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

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

            // Server trusts CLI and grants desktop.status + METADATA egress
            serverRuntime.trustStore.pairPeer(cliBundle.toTrustedPeer())
            serverRuntime.permissionStore.grantTool(cliBundle.deviceId, "paos.desktop", "desktop.status")
            serverRuntime.permissionStore.grantDataEgress(cliBundle.deviceId, "paos.desktop", DataClassification.METADATA)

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
}
