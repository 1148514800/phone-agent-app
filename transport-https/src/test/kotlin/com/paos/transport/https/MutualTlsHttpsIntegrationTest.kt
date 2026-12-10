package com.paos.transport.https

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceType
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * REAL Mutual TLS (mTLS) HTTPS integration tests over actual loopback TCP/TLS sockets (Phase 3 Section 16).
 * ZERO plaintext HTTP substitutes!
 */
class MutualTlsHttpsIntegrationTest {

    private class Harness(
        val approvalBehavior: suspend (ApprovalRequest) -> ApprovalReceipt = { it.approve() },
        val approvalTimeoutMs: Long = 5_000L
    ) {
        val phoneKeys: DeviceKeyMaterial = DeviceCertificateGenerator.createEphemeralIdentity("android-phone-01", "Android Phone", DeviceType.ANDROID_PHONE)
        val macKeys: DeviceKeyMaterial = DeviceCertificateGenerator.createEphemeralIdentity("mac-desktop-01", "MacBook Pro", DeviceType.MAC_DESKTOP)
        val rogueKeys: DeviceKeyMaterial = DeviceCertificateGenerator.createEphemeralIdentity("rogue-99", "Rogue Laptop", DeviceType.MAC_DESKTOP)

        val phoneTrust = InMemoryDeviceTrustStore()
        val phonePerms = InMemoryDevicePermissionStore()
        val committedWrites = mutableMapOf<String, Pair<String, JsonObject>>()
        val writeCreateCount = AtomicInteger(0)

        private val todoTrust = AgentAppTrustRef(
            deviceId = phoneKeys.identity.deviceId,
            transportKind = "android-binder",
            principalId = "pkg=com.paos.todo:sig=test",
            appId = "paos.todo",
            appName = "PAOS Todo",
            deviceName = "Android Phone"
        )

        private val listTool = AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.list",
            description = "List todos",
            inputSchema = buildJsonObject { put("type", "object"); put("additionalProperties", false) },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        private val createTool = AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.create",
            description = "Create todo",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
                })
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.METADATA
        )

        private val sensitiveTool = AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.secret",
            description = "Sensitive secret",
            inputSchema = buildJsonObject { put("type", "object"); put("additionalProperties", false) },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        )

        private val localExec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(listTool, createTool, sensitiveTool)
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "inst-todo-harness-v1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                return when (request.aapToolName) {
                    "todo.list" -> AgentToolCallResult(
                        status = ToolExecutionStatus.SUCCESS,
                        output = buildJsonObject { put("count", committedWrites.size) }
                    )
                    "todo.secret" -> AgentToolCallResult(
                        status = ToolExecutionStatus.SUCCESS,
                        output = buildJsonObject { put("secret", "top-secret-value") }
                    )
                    "todo.create" -> {
                        val key = request.idempotencyKey!!
                        val hash = CanonicalJson.sha256Hex(request.arguments)
                        val existing = committedWrites[key]
                        if (existing != null) {
                            if (existing.first == hash) {
                                AgentToolCallResult(status = ToolExecutionStatus.REPLAYED, output = existing.second)
                            } else {
                                AgentToolCallResult(status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT, errorType = "IDEMPOTENCY_CONFLICT")
                            }
                        } else {
                            val idx = writeCreateCount.incrementAndGet()
                            val out = buildJsonObject {
                                put("todoId", "todo-$idx")
                                put("status", "pending")
                            }
                            committedWrites[key] = hash to out
                            AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = out)
                        }
                    }
                    else -> AgentToolCallResult(status = ToolExecutionStatus.FAILED, errorType = "TOOL_NOT_FOUND")
                }
            }
        }

        val secureExecutor = SecureToolExecutor(
            toolExecutor = localExec,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = approvalBehavior(request)
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )

        val backend = SecureDeviceRpcBackend(
            localIdentityProvider = { phoneKeys.identity },
            localAppsProvider = {
                listOf(
                    LocalAppDescriptorSnapshot(
                        appId = "paos.todo",
                        appName = "PAOS Todo",
                        appVersion = "0.1.0",
                        status = "CONNECTED",
                        tools = listOf(listTool, createTool, sensitiveTool)
                    )
                )
            },
            secureToolExecutor = secureExecutor,
            devicePermissionStore = phonePerms,
            deviceTrustStore = phoneTrust,
            approvalTimeoutMs = approvalTimeoutMs
        )

        val server = HttpsDeviceServer(
            keyMaterial = phoneKeys,
            trustStore = phoneTrust,
            backend = backend,
            onServerStopping = { secureExecutor.cancelAllPendingRemoteRequests("SERVER_STOPPED") }
        )

        val port: Int = server.start("127.0.0.1", 0)
        val phonePeerForMac = phoneKeys.toPairingBundle("https://127.0.0.1:$port").toTrustedPeer()
        val macPeerForPhone = macKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer()
        val macClient = HttpsDeviceClient(localKeyMaterialProvider = { macKeys })
        val rogueClient = HttpsDeviceClient(localKeyMaterialProvider = { rogueKeys })

        fun pairMacWithFullPermissions() {
            phoneTrust.pairPeer(macPeerForPhone)
            listOf(listTool, createTool, sensitiveTool).forEach { tool ->
                phonePerms.grantTool(
                    peerDeviceId = macKeys.identity.deviceId,
                    appId = "paos.todo",
                    toolName = tool.aapToolName,
                    peerCertSha256 = macKeys.identity.certSha256,
                    targetAppScopeKey = todoTrust.grantScopeKey,
                    toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(tool),
                    targetDeviceId = phoneKeys.identity.deviceId
                )
            }
            phonePerms.grantDataEgress(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                classification = DataClassification.METADATA,
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                targetDeviceId = phoneKeys.identity.deviceId
            )
            phonePerms.grantDataEgress(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                classification = DataClassification.PRIVATE_CONTENT,
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                targetDeviceId = phoneKeys.identity.deviceId
            )
        }

        fun close() = server.stop()
    }

    @Test
    fun `paired device succeeds over real mTLS HTTPS for describe apps list tools list read and approved write`() = runBlocking {
        val h = Harness()
        try {
            h.pairMacWithFullPermissions()

            val desc = h.macClient.describeDevice(h.phonePeerForMac)
            assertTrue("describe failed: $desc", desc is RemoteRpcResult.Success)
            assertEquals("android-phone-01", (desc as RemoteRpcResult.Success).value.deviceId)

            val apps = h.macClient.listApps(h.phonePeerForMac)
            assertTrue(apps is RemoteRpcResult.Success)
            assertEquals("paos.todo", (apps as RemoteRpcResult.Success).value.apps.single().appId)

            val tools = h.macClient.listTools(h.phonePeerForMac, "paos.todo")
            assertTrue(tools is RemoteRpcResult.Success)
            assertEquals(3, (tools as RemoteRpcResult.Success).value.tools.size)

            val readRes = h.macClient.callTool(h.phonePeerForMac, "paos.todo", "todo.list", JsonObject(emptyMap()))
            assertTrue(readRes is RemoteRpcResult.Success)
            assertEquals("0", (readRes as RemoteRpcResult.Success).value.output!!["count"]!!.jsonPrimitive.content)

            val writeRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Real mTLS Task") },
                operationId = "op-mtls-1",
                isWrite = true
            )
            assertTrue(writeRes is RemoteRpcResult.Success)
            assertEquals("todo-1", (writeRes as RemoteRpcResult.Success).value.output!!["todoId"]!!.jsonPrimitive.content)
            assertEquals(1, h.writeCreateCount.get())
        } finally {
            h.close()
        }
    }

    @Test
    fun `unpaired device wrong cert forged deviceId and revoked peer are strictly rejected`() = runBlocking {
        val h = Harness()
        try {
            h.pairMacWithFullPermissions()

            // 1. Unpaired rogue client rejected at mTLS handshake!
            val unpairedRes = h.rogueClient.describeDevice(h.phonePeerForMac)
            assertTrue(unpairedRes is RemoteRpcResult.Failure)

            // 2. Wrong certificate claiming paired Mac's deviceId rejected!
            val wrongCertKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-desktop-01", "Fake Mac", DeviceType.MAC_DESKTOP)
            val wrongCertClient = HttpsDeviceClient(localKeyMaterialProvider = { wrongCertKeys })
            val wrongCertRes = wrongCertClient.describeDevice(h.phonePeerForMac)
            assertTrue(wrongCertRes is RemoteRpcResult.Failure)

            // 3. Legitimate mTLS Mac attempting to forge claimedDeviceId rejected with DEVICE_IDENTITY_MISMATCH!
            val forgedIdRes = h.macClient.describeDevice(h.phonePeerForMac, claimedDeviceIdOverride = "forged-other-device")
            assertTrue(forgedIdRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.DEVICE_IDENTITY_MISMATCH, (forgedIdRes as RemoteRpcResult.Failure).errorType)

            // 4. Revoke Mac -> subsequent requests immediately rejected!
            assertTrue(h.phoneTrust.revoke(h.macKeys.identity.deviceId))
            h.phonePerms.revokeAllForDevice(h.macKeys.identity.deviceId)
            val afterRevoke = h.macClient.describeDevice(h.phonePeerForMac)
            assertTrue(afterRevoke is RemoteRpcResult.Failure)
        } finally {
            h.close()
        }
    }

    @Test
    fun `MITM server certificate and rotated server certificate are rejected by pinned client`() = runBlocking {
        val h = Harness()
        val mitmKeys = DeviceCertificateGenerator.createEphemeralIdentity("android-phone-01", "MITM Phone", DeviceType.ANDROID_PHONE)
        val mitmTrust = InMemoryDeviceTrustStore(listOf(h.macPeerForPhone))
        val mitmServer = HttpsDeviceServer(mitmKeys, mitmTrust, h.backend)
        val mitmPort = mitmServer.start("127.0.0.1", 0)
        try {
            // Client expects h.phoneKeys certSha256, but connects to MITM/rotated server running on mitmPort
            val peerPointingToMitm = h.phonePeerForMac.copy(endpointUrl = "https://127.0.0.1:$mitmPort")
            val res = h.macClient.describeDevice(peerPointingToMitm)
            assertTrue("Expected TLS pin failure against MITM/rotated cert, got $res", res is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.DEVICE_NOT_PAIRED, (res as RemoteRpcResult.Failure).errorType)
        } finally {
            mitmServer.stop()
            h.close()
        }
    }

    @Test
    fun `oversized request body is rejected with HTTP 413 PAYLOAD_TOO_LARGE`() = runBlocking {
        val h = Harness()
        try {
            h.pairMacWithFullPermissions()
            val oversized = ByteArray(DeviceProtocol.MAX_PAYLOAD_BYTES + 1024) { 'A'.code.toByte() }
            val (code, body) = h.macClient.sendRawBody(h.phonePeerForMac, oversized)
            assertEquals(413, code)
            assertTrue(body.contains("PAYLOAD_TOO_LARGE"))
        } finally {
            h.close()
        }
    }

    @Test
    fun `malformed JSON-RPC response from server is handled safely and treated as OUTCOME_UNKNOWN for writes`() = runBlocking {
        val serverKeys = DeviceCertificateGenerator.createEphemeralIdentity("bad-srv", "Bad Server", DeviceType.ANDROID_PHONE)
        val clientKeys = DeviceCertificateGenerator.createEphemeralIdentity("cli-1", "Mac", DeviceType.MAC_DESKTOP)
        val srvTrust = InMemoryDeviceTrustStore(listOf(clientKeys.toPairingBundle("https://127.0.0.1:1").toTrustedPeer()))
        val sslCtx = MutualTlsConfig.buildServerSslContext(serverKeys, srvTrust)
        val srvSock = sslCtx.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        srvSock.needClientAuth = true
        val port = srvSock.localPort

        val serverThread = Thread {
            runCatching {
                val c = srvSock.accept() as SSLSocket
                c.use {
                    it.startHandshake()
                    val inp = BufferedInputStream(it.inputStream)
                    val buf = ByteArray(4096)
                    inp.read(buf)
                    val badBody = "{not-valid-json-rpc"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${badBody.length}\r\nConnection: close\r\n\r\n$badBody"
                    it.outputStream.write(resp.toByteArray())
                    it.outputStream.flush()
                }
            }
        }
        serverThread.start()
        try {
            val peer = serverKeys.toPairingBundle("https://127.0.0.1:$port").toTrustedPeer()
            val client = HttpsDeviceClient(localKeyMaterialProvider = { clientKeys })
            val writeRes = client.callTool(
                peer = peer,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Test") },
                operationId = "op-bad-json",
                isWrite = true
            )
            assertTrue(writeRes is RemoteRpcResult.Failure)
            assertTrue((writeRes as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, writeRes.errorType)
        } finally {
            runCatching { srvSock.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `remote write rejection and approval timeout execute zero side effects`() = runBlocking {
        // 1. User rejects write on phone
        val hReject = Harness(approvalBehavior = { it.reject() })
        try {
            hReject.pairMacWithFullPermissions()
            val res = hReject.macClient.callTool(
                peer = hReject.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Rejected Task") },
                operationId = "op-reject-1",
                isWrite = true
            )
            assertTrue(res is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.USER_APPROVAL_REJECTED, (res as RemoteRpcResult.Failure).errorType)
            assertEquals(0, hReject.writeCreateCount.get())
        } finally {
            hReject.close()
        }

        // 2. Approval expires -> zero late execution!
        val hExpire = Harness(
            approvalBehavior = { req ->
                delay(400L)
                req.approve()
            },
            approvalTimeoutMs = 60L
        )
        try {
            hExpire.pairMacWithFullPermissions()
            val res = hExpire.macClient.callTool(
                peer = hExpire.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Expired Task") },
                operationId = "op-expire-1",
                isWrite = true
            )
            assertTrue(res is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.USER_APPROVAL_EXPIRED, (res as RemoteRpcResult.Failure).errorType)
            delay(450L)
            assertEquals(0, hExpire.writeCreateCount.get())
        } finally {
            hExpire.close()
        }
    }

    @Test
    fun `response dropped after phone commits write produces OUTCOME_UNKNOWN and same-key retry replays with zero duplicates`() = runBlocking {
        val h = Harness()
        try {
            h.pairMacWithFullPermissions()
            val dropOnce = AtomicBoolean(true)
            h.server.dropResponseAfterExecutionForTest = { method, _ ->
                method == DeviceProtocol.METHOD_DEVICE_TOOLS_CALL && dropOnce.compareAndSet(true, false)
            }

            val args = buildJsonObject { put("title", "Idempotent Cross-Device Task") }

            // 1. First call commits on phone, then socket drops BEFORE response reaches Mac!
            val firstRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = "op-drop-retry-42",
                isWrite = true
            )
            assertTrue("Expected failure on dropped socket, got $firstRes", firstRes is RemoteRpcResult.Failure)
            assertTrue((firstRes as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, firstRes.errorType)
            assertEquals(1, h.writeCreateCount.get()) // Committed once on phone!

            // 2. Mac retries with EXACT SAME operationId & SAME arguments -> returns REPLAYED with ZERO duplicate!
            val retryRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = "op-drop-retry-42",
                isWrite = true
            )
            assertTrue("Retry failed: $retryRes", retryRes is RemoteRpcResult.Success)
            val valObj = (retryRes as RemoteRpcResult.Success).value
            assertTrue(valObj.replayed)
            assertEquals("todo-1", valObj.output!!["todoId"]!!.jsonPrimitive.content)
            assertEquals(1, h.writeCreateCount.get()) // STILL ONLY 1 RECORD!

            // 3. Reusing same operationId with DIFFERENT arguments -> IDEMPOTENCY_CONFLICT!
            val conflictRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Mutated Title") },
                operationId = "op-drop-retry-42",
                isWrite = true
            )
            assertTrue(conflictRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.IDEMPOTENCY_CONFLICT, (conflictRes as RemoteRpcResult.Failure).errorType)
            assertEquals(1, h.writeCreateCount.get())
        } finally {
            h.close()
        }
    }

    @Test
    fun `sensitive cross-device data is never auto-exported and server stop rejects new connections`() = runBlocking {
        val h = Harness()
        try {
            h.pairMacWithFullPermissions()
            // SENSITIVE tool MUST be denied cross-device egress by default!
            val secretRes = h.macClient.callTool(h.phonePeerForMac, "paos.todo", "todo.secret", JsonObject(emptyMap()))
            assertTrue(secretRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.CROSS_DEVICE_EGRESS_DENIED, (secretRes as RemoteRpcResult.Failure).errorType)

            // Stop server -> new calls immediately fail as unreachable / pre-send failure!
            h.server.stop()
            assertFalse(h.server.isRunning.value)
            val afterStop = h.macClient.describeDevice(h.phonePeerForMac)
            assertTrue(afterStop is RemoteRpcResult.Failure)
            assertTrue((afterStop as RemoteRpcResult.Failure).preSendFailure)
        } finally {
            h.close()
        }
    }
}
