package com.paos.desktop.cli

import com.paos.desktop.gateway.DesktopDemoProvider
import com.paos.desktop.gateway.DesktopEnvPaths
import com.paos.desktop.gateway.DesktopGatewayRuntime
import com.paos.desktop.gateway.DesktopGatewayState
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceType
import com.paos.network.EgressStatus
import com.paos.network.FileDevicePermissionStore
import com.paos.network.FileDeviceTrustStore
import com.paos.network.PairingBundle
import com.paos.network.ToolDefinitionDigest
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import com.paos.transport.https.HttpsDeviceClient
import com.paos.transport.https.RemoteRpcResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

fun main(args: Array<String>) {
    val exitCode = DesktopCliApp().run(args.toList())
    if (exitCode != 0) exitProcess(exitCode)
}

/**
 * PAOS Mac CLI (Phase 3 Section 11).
 *
 * - Zero LLM integration, zero global install requirement, zero sensitive credentials in CLI args.
 * - All state resides under `$PAOS_ENV_ROOT/desktop` (or `--env-root <dir>`).
 */
class DesktopCliApp(
    private val out: (String) -> Unit = ::println,
    private val err: (String) -> Unit = { System.err.println(it) }
) {
    fun run(rawArgs: List<String>): Int {
        if (rawArgs.isEmpty() || rawArgs.first() in setOf("-h", "--help", "help")) {
            printUsage()
            return 0
        }

        // Extract optional global --env-root <path>
        val args = mutableListOf<String>()
        var envRootOverride: String? = null
        var i = 0
        while (i < rawArgs.size) {
            if (rawArgs[i] == "--env-root" && i + 1 < rawArgs.size) {
                envRootOverride = rawArgs[i + 1]
                i += 2
            } else {
                args.add(rawArgs[i])
                i++
            }
        }
        val paths = DesktopEnvPaths.resolve(envRootOverride)
        paths.ensureDirectories()

        return when (args.firstOrNull()) {
            "identity" -> handleIdentity(paths, args.drop(1))
            "gateway" -> handleGateway(paths, args.drop(1))
            "devices" -> handleDevices(paths, args.drop(1))
            "apps" -> handleApps(paths, args.drop(1))
            "tools" -> handleTools(paths, args.drop(1))
            "call" -> handleCall(paths, args.drop(1))
            else -> {
                err("Unknown command '${args.firstOrNull()}'.")
                printUsage()
                2
            }
        }
    }

    private fun handleIdentity(paths: DesktopEnvPaths, args: List<String>): Int {
        val sub = args.firstOrNull() ?: "show"
        if (sub != "show") {
            err("Usage: paos identity show [--endpoint https://127.0.0.1:8443] [--bundle-only]")
            return 2
        }
        val opts = parseOptions(args.drop(1))
        val km = DeviceCertificateGenerator.loadOrCreateFileIdentity(paths.identityDir, "PAOS Mac Desktop", DeviceType.MAC_DESKTOP)
        val runningState = loadStateIfRunning(paths)
        val endpoint = opts["--endpoint"] ?: runningState?.endpointUrl ?: "https://127.0.0.1:8443"
        val bundle = km.toPairingBundle(endpoint)
        val bundleJson = AapCodec.json.encodeToString(PairingBundle.serializer(), bundle)

        if ("--bundle-only" in opts) {
            out(bundleJson)
            return 0
        }

        out("Device Name : ${km.identity.deviceName}")
        out("Device ID   : ${km.identity.deviceId}")
        out("Device Type : ${km.identity.deviceType.displayLabel}")
        out("Fingerprint : ${DeviceCertificateGenerator.formatFingerprint(km.identity.certSha256)}")
        out("Endpoint    : $endpoint")
        out("\nPairing Bundle JSON (safe to share — contains public cert only, NEVER private key):")
        out(bundleJson)
        return 0
    }

    private fun handleGateway(paths: DesktopEnvPaths, args: List<String>): Int {
        return when (args.firstOrNull()) {
            "start" -> {
                val opts = parseOptions(args.drop(1))
                val bindHost = opts["--bind"] ?: "127.0.0.1"
                val port = (opts["--port"] ?: "8443").toIntOrNull()
                if (port == null || port !in 0..65535) {
                    err("Invalid --port value.")
                    return 2
                }
                val deviceName = opts["--name"] ?: "PAOS Mac Desktop"
                val runtime = DesktopGatewayRuntime(paths, deviceName = deviceName)
                val state = runtime.start(bindHost = bindHost, port = port)
                paths.pidFile.writeText(state.pid.toString())

                out("PAOS Desktop Gateway started (mTLS HTTPS)")
                out("  PID         : ${state.pid}")
                out("  Device ID   : ${state.deviceId}")
                out("  Endpoint    : ${state.endpointUrl}")
                out("  Fingerprint : ${DeviceCertificateGenerator.formatFingerprint(state.certSha256)}")
                out("  Demo Data   : ${paths.demoDataDir.absolutePath}")

                val latch = CountDownLatch(1)
                Runtime.getRuntime().addShutdownHook(Thread {
                    runtime.stop()
                    runCatching { paths.pidFile.delete() }
                    latch.countDown()
                })
                try {
                    latch.await()
                } catch (_: InterruptedException) {
                    runtime.stop()
                }
                0
            }
            "status" -> {
                val state = loadStateIfRunning(paths)
                if (state == null) {
                    out("PAOS Desktop Gateway: STOPPED")
                    return 1
                }
                out("PAOS Desktop Gateway: RUNNING")
                out("  PID         : ${state.pid}")
                out("  Device ID   : ${state.deviceId}")
                out("  Endpoint    : ${state.endpointUrl}")
                out("  Fingerprint : ${DeviceCertificateGenerator.formatFingerprint(state.certSha256)}")
                out("  Started At  : ${state.startedAtIso}")
                0
            }
            "stop" -> {
                val state = loadStateIfRunning(paths)
                if (state == null) {
                    runCatching { paths.stateFile.delete() }
                    runCatching { paths.pidFile.delete() }
                    out("PAOS Desktop Gateway is not running.")
                    return 0
                }
                val stopped = ProcessHandle.of(state.pid).map { it.destroy() }.orElse(false)
                if (stopped) {
                    Thread.sleep(300L)
                }
                runCatching { paths.stateFile.delete() }
                runCatching { paths.pidFile.delete() }
                out("Stopped PAOS Desktop Gateway (PID ${state.pid}).")
                0
            }
            else -> {
                err("Usage: paos gateway <start|stop|status>")
                2
            }
        }
    }

    private fun handleDevices(paths: DesktopEnvPaths, args: List<String>): Int {
        val trustStore = FileDeviceTrustStore(paths.trustStoreFile)
        val permStore = FileDevicePermissionStore(paths.permissionStoreFile)
        return when (args.firstOrNull()) {
            "pair" -> {
                val opts = parseOptions(args.drop(1))
                val rawBundle = when {
                    opts["--bundle-file"] != null -> File(opts.getValue("--bundle-file")).readText()
                    opts["--bundle-json"] != null -> opts.getValue("--bundle-json")
                    else -> {
                        err("Specify --bundle-file <path> or --bundle-json <json>.")
                        return 2
                    }
                }
                val bundle = runCatching {
                    AapCodec.json.decodeFromString(PairingBundle.serializer(), rawBundle.trim())
                }.getOrElse {
                    err("Invalid pairing bundle JSON: ${it.message}")
                    return 2
                }
                bundle.verifyIntegrity().getOrElse {
                    err("Pairing bundle integrity check FAILED: ${it.message}")
                    return 1
                }
                val actualFp = DeviceCertificateGenerator.normalizeFingerprint(bundle.certSha256)
                val formattedFp = DeviceCertificateGenerator.formatFingerprint(actualFp)

                val confirmFp = opts["--confirm-fingerprint"]
                if (confirmFp != null) {
                    if (DeviceCertificateGenerator.normalizeFingerprint(confirmFp) != actualFp) {
                        err("Fingerprint confirmation mismatch! Expected $formattedFp; pairing aborted.")
                        return 1
                    }
                } else {
                    out("Verify peer device fingerprint out-of-band before trusting:")
                    out("  Device Name : ${bundle.deviceName}")
                    out("  Device ID   : ${bundle.deviceId}")
                    out("  Endpoint    : ${bundle.endpointUrl}")
                    out("  SHA-256     : $formattedFp")
                    print("Type 'yes' to confirm fingerprint and pair: ")
                    val answer = readlnOrNull()?.trim()
                    if (!answer.equals("yes", ignoreCase = true)) {
                        err("Pairing cancelled by user.")
                        return 1
                    }
                }

                try {
                    val peer = bundle.toTrustedPeer()
                    trustStore.pairPeer(peer)
                    out("Paired device '${peer.deviceName}' (deviceId=${peer.deviceId}, endpoint=${peer.endpointUrl}).")
                    out("Note: Pairing grants ZERO app/tool permissions by default; grant permissions explicitly via 'devices grant' or on the phone.")
                    0
                } catch (e: Exception) {
                    err("Pairing refused: ${e.message}")
                    1
                }
            }
            "list" -> {
                val peers = trustStore.peers.value
                if (peers.isEmpty()) {
                    out("No paired devices.")
                    return 0
                }
                peers.forEach { p ->
                    out("- ${p.deviceName} | deviceId=${p.deviceId} | type=${p.deviceType} | endpoint=${p.endpointUrl} | fp=${p.certSha256.take(16)}... | status=${trustStore.connectionStatusOf(p.deviceId)}")
                }
                0
            }
            "revoke" -> {
                val opts = parseOptions(args.drop(1))
                val devId = opts["--device"]
                if (devId.isNullOrBlank()) {
                    err("Usage: paos devices revoke --device <deviceId>")
                    return 2
                }
                val removed = trustStore.revoke(devId)
                permStore.revokeAllForDevice(devId)
                if (removed) {
                    out("Revoked device '$devId' and cleared all its permissions.")
                    0
                } else {
                    err("Device '$devId' not found.")
                    1
                }
            }
            "grant" -> {
                val opts = parseOptions(args.drop(1))
                val devId = opts["--device"]
                val appId = opts["--app"]
                val toolName = opts["--tool"]
                val egress = opts["--egress"]
                if (devId.isNullOrBlank() || appId.isNullOrBlank()) {
                    err("Usage: paos devices grant --device <id> --app <appId> [--tool <toolName>] [--egress metadata|private_content]")
                    return 2
                }
                val peer = trustStore.findByDeviceId(devId)
                if (peer == null) {
                    err("Device '$devId' is not paired.")
                    return 1
                }
                // Bind grant strictly to full peer certificate SHA-256 + local targetDeviceId + local app scope + live tool definition digest
                val localKm = DeviceCertificateGenerator.loadOrCreateFileIdentity(
                    paths.identityDir,
                    "PAOS Mac Desktop",
                    DeviceType.MAC_DESKTOP
                )
                val targetDevId = localKm.identity.deviceId
                var boundAppScopeKey = ""
                var boundToolDefHash = ""
                if (appId == DesktopDemoProvider.APP_ID) {
                    val demo = DesktopDemoProvider(paths.demoDataDir, identityProvider = { localKm.identity })
                    val callableTools = demo.toCallableTools()
                    boundAppScopeKey = callableTools.firstOrNull()?.trustRef?.grantScopeKey.orEmpty()
                    if (!toolName.isNullOrBlank()) {
                        val desc = demo.toolDescriptors.firstOrNull { it.name == toolName }
                        if (desc == null) {
                            err("Tool '$toolName' is not registered on '${DesktopDemoProvider.APP_ID}'.")
                            return 1
                        }
                        boundToolDefHash = ToolDefinitionDigest.compute(desc)
                    }
                }
                if (!toolName.isNullOrBlank()) {
                    permStore.grantTool(
                        peerDeviceId = devId,
                        appId = appId,
                        toolName = toolName,
                        peerCertSha256 = peer.certSha256,
                        targetAppScopeKey = boundAppScopeKey.ifBlank { null },
                        toolDefinitionHash = boundToolDefHash.ifBlank { null },
                        targetDeviceId = targetDevId
                    )
                    out("Granted tool '$toolName' on '$appId' to device '$devId' (bound to cert ${peer.certSha256.take(12)}...).")
                }
                if (!egress.isNullOrBlank()) {
                    val cls = when (egress.lowercase()) {
                        "metadata" -> DataClassification.METADATA
                        "private_content" -> DataClassification.PRIVATE_CONTENT
                        "sensitive" -> {
                            err("Sensitive data cannot be persistently auto-granted.")
                            return 1
                        }
                        else -> {
                            err("Invalid --egress value '$egress' (use metadata or private_content).")
                            return 2
                        }
                    }
                    permStore.grantDataEgress(
                        peerDeviceId = devId,
                        appId = appId,
                        classification = cls,
                        peerCertSha256 = peer.certSha256,
                        targetAppScopeKey = boundAppScopeKey.ifBlank { null },
                        targetDeviceId = targetDevId
                    )
                    out("Granted cross-device egress '${cls.name.lowercase()}' on '$appId' to device '$devId'.")
                }
                0
            }
            "revoke-perm" -> {
                val opts = parseOptions(args.drop(1))
                val devId = opts["--device"]
                val appId = opts["--app"]
                val toolName = opts["--tool"]
                if (devId.isNullOrBlank() || appId.isNullOrBlank() || toolName.isNullOrBlank()) {
                    err("Usage: paos devices revoke-perm --device <id> --app <appId> --tool <toolName>")
                    return 2
                }
                permStore.revokeTool(devId, appId, toolName)
                out("Revoked tool '$toolName' on '$appId' for device '$devId'.")
                0
            }
            else -> {
                err("Usage: paos devices <pair|list|revoke|grant|revoke-perm>")
                2
            }
        }
    }

    private fun handleApps(paths: DesktopEnvPaths, args: List<String>): Int {
        if (args.firstOrNull() != "list") {
            err("Usage: paos apps list --device <deviceId>")
            return 2
        }
        val opts = parseOptions(args.drop(1))
        val peer = resolvePeer(paths, opts["--device"]) ?: return 1
        val client = buildClient(paths)
        return runBlocking {
            when (val res = client.listApps(peer)) {
                is RemoteRpcResult.Success -> {
                    out(prettyJson.encodeToString(com.paos.network.DeviceAppsListResult.serializer(), res.value))
                    0
                }
                is RemoteRpcResult.Failure -> {
                    err("ERROR [${res.errorType}]: ${res.safeMessage}")
                    1
                }
            }
        }
    }

    private fun handleTools(paths: DesktopEnvPaths, args: List<String>): Int {
        if (args.firstOrNull() != "list") {
            err("Usage: paos tools list --device <deviceId> --app <appId>")
            return 2
        }
        val opts = parseOptions(args.drop(1))
        val peer = resolvePeer(paths, opts["--device"]) ?: return 1
        val appId = opts["--app"]
        if (appId.isNullOrBlank()) {
            err("Missing --app <appId>.")
            return 2
        }
        val client = buildClient(paths)
        return runBlocking {
            when (val res = client.listTools(peer, appId)) {
                is RemoteRpcResult.Success -> {
                    out(prettyJson.encodeToString(com.paos.network.DeviceToolsListResult.serializer(), res.value))
                    0
                }
                is RemoteRpcResult.Failure -> {
                    err("ERROR [${res.errorType}]: ${res.safeMessage}")
                    1
                }
            }
        }
    }

    private fun handleCall(paths: DesktopEnvPaths, args: List<String>): Int {
        val opts = parseOptions(args)
        val peer = resolvePeer(paths, opts["--device"]) ?: return 1
        val appId = opts["--app"]
        val toolName = opts["--tool"]
        if (appId.isNullOrBlank() || toolName.isNullOrBlank()) {
            err("Usage: paos call --device <deviceId> --app <appId> --tool <toolName> [--args '<json>'] [--op-id <id>] [--timeout-ms <ms>]")
            return 2
        }
        val rawArgsJson = opts["--args"] ?: "{}"
        val argsObj = runCatching {
            AapCodec.json.parseToJsonElement(rawArgsJson).jsonObject
        }.getOrElse {
            err("Invalid --args JSON object: ${it.message}")
            return 2
        }
        val explicitOpId = opts["--op-id"]
        if (explicitOpId != null && !DeviceProtocol.isValidOperationId(explicitOpId)) {
            err("Invalid --op-id '$explicitOpId'. Must match ${DeviceProtocol.VALID_OPERATION_ID_REGEX.pattern}.")
            return 2
        }
        val timeoutMs = (opts["--timeout-ms"] ?: "10000").toLongOrNull() ?: 10_000L
        val client = buildClient(paths)

        return runBlocking {
            // Phase 3.1 Section 4: Determine read/write strictly from trusted ToolDescriptor.sideEffect
            // (NEVER guess from tool name suffix!), and validate output against descriptor.outputSchema.
            val toolsRes = client.listTools(peer, appId)
            val descriptor = when (toolsRes) {
                is RemoteRpcResult.Success -> {
                    toolsRes.value.tools.firstOrNull { it.name == toolName } ?: run {
                        err("ERROR [TOOL_NOT_FOUND]: Tool '$toolName' not found on '$appId' at '${peer.deviceName}'.")
                        return@runBlocking 1
                    }
                }
                is RemoteRpcResult.Failure -> {
                    err("ERROR [${toolsRes.errorType}]: Failed to load trusted tool descriptor before call: ${toolsRes.safeMessage}")
                    return@runBlocking 1
                }
            }

            val isWrite = descriptor.sideEffect != SideEffect.READ_ONLY
            val opId = explicitOpId ?: if (isWrite) "cli-op-${UUID.randomUUID()}" else null

            if (isWrite) {
                err("Sending ${descriptor.sideEffect.name} call '$toolName' to '${peer.deviceName}' (operationId=$opId). Waiting for on-device user approval...")
            }
            when (val res = client.callTool(
                peer = peer,
                appId = appId,
                toolName = toolName,
                arguments = argsObj,
                operationId = opId,
                isWrite = isWrite,
                expectedOutputSchema = descriptor.outputSchema,
                toolTimeoutMs = timeoutMs,
                readTimeoutMs = (timeoutMs.toInt() + 65_000).coerceAtLeast(15_000)
            )) {
                is RemoteRpcResult.Success -> {
                    out(prettyJson.encodeToString(com.paos.network.DeviceToolCallResult.serializer(), res.value))
                    if (res.value.executionSucceeded && res.value.egressStatus == EgressStatus.DENIED) {
                        err("NOTICE: Operation succeeded on remote device (${res.value.status}), but return data was not authorized for cross-device egress (${res.value.egressMessage ?: "egress denied"}). Do NOT repeat this write.")
                    }
                    0
                }
                is RemoteRpcResult.Failure -> {
                    err("ERROR [${res.errorType}]: ${res.safeMessage}")
                    if (res.outcomeUncertain && opId != null) {
                        err("OUTCOME_UNKNOWN: Do NOT repeat with a new operationId! Verify the target app or safely retry with EXACT same '--op-id $opId' and identical '--args'.")
                    }
                    1
                }
            }
        }
    }

    private fun resolvePeer(paths: DesktopEnvPaths, deviceIdOrName: String?): com.paos.network.TrustedPeerDevice? {
        if (deviceIdOrName.isNullOrBlank()) {
            err("Missing --device <deviceId>.")
            return null
        }
        val trustStore = FileDeviceTrustStore(paths.trustStoreFile)
        val byId = trustStore.findByDeviceId(deviceIdOrName)
            ?: trustStore.peers.value.firstOrNull { it.deviceName.equals(deviceIdOrName, ignoreCase = true) }
        if (byId == null) {
            err("No paired device found matching '$deviceIdOrName'. Run 'devices list' to see paired devices.")
        }
        return byId
    }

    private fun buildClient(paths: DesktopEnvPaths): HttpsDeviceClient {
        val km = DeviceCertificateGenerator.loadOrCreateFileIdentity(paths.identityDir, "PAOS Mac Desktop", DeviceType.MAC_DESKTOP)
        return HttpsDeviceClient(localKeyMaterialProvider = { km })
    }

    private fun loadStateIfRunning(paths: DesktopEnvPaths): DesktopGatewayState? {
        if (!paths.stateFile.exists()) return null
        val state = runCatching {
            AapCodec.json.decodeFromString(DesktopGatewayState.serializer(), paths.stateFile.readText())
        }.getOrNull() ?: return null
        val alive = ProcessHandle.of(state.pid).map { it.isAlive }.orElse(false)
        return if (alive) state else null
    }

    private fun parseOptions(tokens: List<String>): Map<String, String> {
        val map = linkedMapOf<String, String>()
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.startsWith("--")) {
                if (i + 1 < tokens.size && !tokens[i + 1].startsWith("--")) {
                    map[t] = tokens[i + 1]
                    i += 2
                } else {
                    map[t] = "true"
                    i++
                }
            } else {
                i++
            }
        }
        return map
    }

    private fun printUsage() {
        out(
            """
            PAOS Desktop CLI (Phase 3.1 v0.4.1)
            Usage: paos [--env-root <dir>] <command> [options]

            Commands:
              identity show [--endpoint https://127.0.0.1:8443] [--bundle-only]
              gateway start [--bind 127.0.0.1] [--port 8443] [--name "PAOS Mac Desktop"]
              gateway stop
              gateway status
              devices pair (--bundle-file <path> | --bundle-json <json>) [--confirm-fingerprint <sha256>]
              devices list
              devices revoke --device <deviceId>
              devices grant --device <deviceId> --app <appId> [--tool <toolName>] [--egress metadata|private_content]
              devices revoke-perm --device <deviceId> --app <appId> --tool <toolName>
              apps list --device <deviceId>
              tools list --device <deviceId> --app <appId>
              call --device <deviceId> --app <appId> --tool <toolName> [--args '<json>'] [--op-id <id>] [--timeout-ms <ms>]
            """.trimIndent()
        )
    }
}
