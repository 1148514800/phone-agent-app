package com.paos.transport.https

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.IdempotencyRecordPresence
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.InMemoryRemoteOperationLedger
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.network.BoundEgressGrant
import com.paos.network.BoundToolGrant
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceErrorType
import com.paos.network.DevicePermissionSnapshot
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceType
import com.paos.network.EgressStatus
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket

/**
 * Phase 3.8 Section 3.2 — Real mTLS HTTPS closure tests for ALL THREE Phase 3.1 legacy P1 remote security issues:
 * - Problem A: Legacy grants lacking full v2 identity binding fail closed (default DENY), never auto-upgraded;
 *   device cert, targetDeviceId, targetAppScopeKey, and toolDefinitionHash changes all revoke authorization.
 * - Problem B: Same-Gateway-session APP data clear (`instanceGeneration` change) blocks unsafe write replay
 *   and uncertain-write retry with `APP_INSTANCE_CHANGED` (zero duplicate/phantom writes).
 * - Problem C: Remote execution failures, business rejections, uncertain outcomes, contradictory results,
 *   and non-2xx HTTP result payloads are NEVER mis-mapped as SUCCESS.
 */
class Phase38RemoteSecurityClosureMtlsTest {

    private fun todoCreateTool(trustRef: AgentAppTrustRef, extraProp: Boolean = false): AgentCallableTool =
        AgentCallableTool(
            trustRef = trustRef,
            aapToolName = "todo.create",
            description = "Create a todo item",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("title"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("title", buildJsonObject { put("type", "string") })
                    if (extraProp) put("priority", buildJsonObject { put("type", "string") })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("todoId"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("todoId", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf("todo.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.METADATA
        )

    private fun todoListTool(trustRef: AgentAppTrustRef): AgentCallableTool =
        AgentCallableTool(
            trustRef = trustRef,
            aapToolName = "todo.list",
            description = "List todo items",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {})
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("count"))))
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    put("count", buildJsonObject { put("type", "integer") })
                })
            },
            requiredPermissions = listOf("todo.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.METADATA
        )

    // =========================================================================
    // Problem A: Legacy grants lacking full identity binding fail closed (DENY)
    // =========================================================================
    @Test
    fun `problemA legacy unbound grants fail closed over real mTLS and identity or tool scope changes revoke access`() = runBlocking {
        val phoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-p38-a", "Phone A", DeviceType.ANDROID_PHONE)
        val macKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-p38-a", "Mac A", DeviceType.MAC_DESKTOP)
        val todoTrust = AgentAppTrustRef(
            deviceId = "local",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.todo;cert=aabbcc",
            appId = "paos.todo",
            appName = "PAOS Todo",
            deviceName = "Phone A"
        )
        val listTool = todoListTool(todoTrust)
        val execCount = AtomicInteger(0)

        // Seed store with BOTH legacy string-only grants AND legacy v1 BoundToolGrant missing cert/targetDeviceId/scope/hash!
        val legacySnapshot = DevicePermissionSnapshot(
            toolGrants = setOf(InMemoryDevicePermissionStore.toolKey(macKeys.identity.deviceId, "paos.todo", "todo.list")),
            egressGrants = setOf(InMemoryDevicePermissionStore.egressKey(macKeys.identity.deviceId, "paos.todo", DataClassification.METADATA)),
            boundToolGrants = listOf(
                BoundToolGrant(
                    peerDeviceId = macKeys.identity.deviceId,
                    peerCertSha256 = "",
                    targetDeviceId = "",
                    appId = "paos.todo",
                    toolName = "todo.list",
                    targetAppScopeKey = null,
                    toolDefinitionHash = null,
                    grantSchemaVersion = 1
                )
            ),
            boundEgressGrants = listOf(
                BoundEgressGrant(
                    peerDeviceId = macKeys.identity.deviceId,
                    peerCertSha256 = "",
                    targetDeviceId = "",
                    appId = "paos.todo",
                    classification = DataClassification.METADATA,
                    targetAppScopeKey = null,
                    grantSchemaVersion = 1
                )
            )
        )
        val phoneTrust = InMemoryDeviceTrustStore()
        phoneTrust.pairPeer(macKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer())
        val phonePerms = InMemoryDevicePermissionStore(legacySnapshot)

        assertTrue("Legacy grants must be detected as invalidated", phonePerms.countInvalidatedLegacyGrants() >= 2)
        assertFalse(
            "Legacy v1/unbound grant must NEVER satisfy strict v2 check",
            phonePerms.isToolAllowed(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                toolName = "todo.list",
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(listTool),
                targetDeviceId = phoneKeys.identity.deviceId
            )
        )

        val localExec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(listTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                execCount.incrementAndGet()
                return AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = buildJsonObject { put("count", 3) })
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
                listOf(LocalAppDescriptorSnapshot("paos.todo", "PAOS Todo", "0.1.1", "CONNECTED", listOf(listTool)))
            },
            secureToolExecutor = secureExec,
            devicePermissionStore = phonePerms,
            deviceTrustStore = phoneTrust
        )
        val server = HttpsDeviceServer(phoneKeys, phoneTrust, backend)
        val port = server.start("127.0.0.1", 0)
        try {
            val phonePeer = phoneKeys.toPairingBundle("https://127.0.0.1:$port").toTrustedPeer()
            val macClient = HttpsDeviceClient(localKeyMaterialProvider = { macKeys })

            // 1. Over real mTLS, legacy grant MUST be denied (0 executions)!
            val deniedLegacy = macClient.callTool(phonePeer, "paos.todo", "todo.list", JsonObject(emptyMap()))
            assertTrue("Expected legacy grant rejection, got $deniedLegacy", deniedLegacy is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.DEVICE_PERMISSION_DENIED, (deniedLegacy as RemoteRpcResult.Failure).errorType)
            assertEquals(0, execCount.get())

            // 2. Purging invalidated legacy grants removes them cleanly
            val purged = phonePerms.purgeInvalidatedLegacyGrants()
            assertTrue(purged >= 2)
            assertEquals(0, phonePerms.countInvalidatedLegacyGrants())

            // 3. Re-granting with full v2 identity binding succeeds over real mTLS!
            val toolHash = SecureToolExecutor.computeToolDefinitionHash(listTool)
            phonePerms.grantTool(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                toolName = "todo.list",
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                toolDefinitionHash = toolHash,
                targetDeviceId = phoneKeys.identity.deviceId
            )
            phonePerms.grantDataEgress(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                classification = DataClassification.METADATA,
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                targetDeviceId = phoneKeys.identity.deviceId
            )
            val okCall = macClient.callTool(phonePeer, "paos.todo", "todo.list", JsonObject(emptyMap()))
            assertTrue("Expected v2 bound grant to succeed, got $okCall", okCall is RemoteRpcResult.Success)
            assertEquals(1, execCount.get())

            // 4. Changing ANY bound dimension (cert, targetDeviceId, targetAppScopeKey, toolDefinitionHash) MUST deny!
            assertFalse(phonePerms.isToolAllowed(macKeys.identity.deviceId, "paos.todo", "todo.list", "f".repeat(64), todoTrust.grantScopeKey, toolHash, phoneKeys.identity.deviceId))
            assertFalse(phonePerms.isToolAllowed(macKeys.identity.deviceId, "paos.todo", "todo.list", macKeys.identity.certSha256, todoTrust.grantScopeKey, toolHash, "other-phone-id"))
            assertFalse(phonePerms.isToolAllowed(macKeys.identity.deviceId, "paos.todo", "todo.list", macKeys.identity.certSha256, "local|android-binder|pkg=com.evil.todo|paos.todo", toolHash, phoneKeys.identity.deviceId))
            assertFalse(phonePerms.isToolAllowed(macKeys.identity.deviceId, "paos.todo", "todo.list", macKeys.identity.certSha256, todoTrust.grantScopeKey, "0".repeat(64), phoneKeys.identity.deviceId))
        } finally {
            server.stop()
        }
    }

    // =========================================================================
    // Problem B: Same-session APP data clear blocks unsafe replay & retry
    // =========================================================================
    @Test
    fun `problemB clearing target app data within same gateway session blocks unsafe replay and uncertain retry`() = runBlocking {
        val phoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-p38-b", "Phone B", DeviceType.ANDROID_PHONE)
        val macKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-p38-b", "Mac B", DeviceType.MAC_DESKTOP)
        val todoTrust = AgentAppTrustRef(
            deviceId = "local",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.todo;cert=aabbcc",
            appId = "paos.todo",
            appName = "PAOS Todo",
            deviceName = "Phone B"
        )
        val createTool = todoCreateTool(todoTrust)

        // Simulates real APP private storage + per-data-lifecycle instanceGeneration UUID
        val appInstanceGen = AtomicReference("inst-gen-1")
        val appDb = mutableMapOf<String, Pair<String, JsonObject>>()
        val totalDbWrites = AtomicInteger(0)
        val forceNextTimeout = AtomicBoolean(false)

        val simulatedBinderExecutor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(createTool)
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = appInstanceGen.get()
            override suspend fun checkIdempotencyRecordPresence(
                trustRef: AgentAppTrustRef,
                aapToolName: String,
                idempotencyKey: String
            ): IdempotencyRecordPresence = IdempotencyRecordPresence.UNKNOWN // Real Android Binder path!

            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                if (forceNextTimeout.compareAndSet(true, false)) {
                    return AgentToolCallResult(
                        status = ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN,
                        errorType = "EXECUTION_TIMEOUT",
                        safeErrorMessage = "Simulated post-dispatch timeout"
                    )
                }
                val key = request.idempotencyKey!!
                val hash = CanonicalJson.sha256Hex(request.arguments)
                val existing = appDb[key]
                return if (existing != null) {
                    if (existing.first == hash) {
                        AgentToolCallResult(status = ToolExecutionStatus.REPLAYED, output = existing.second)
                    } else {
                        AgentToolCallResult(status = ToolExecutionStatus.IDEMPOTENCY_CONFLICT, errorType = "IDEMPOTENCY_CONFLICT")
                    }
                } else {
                    val count = totalDbWrites.incrementAndGet()
                    val out = buildJsonObject { put("todoId", "todo-$count") }
                    appDb[key] = hash to out
                    AgentToolCallResult(status = ToolExecutionStatus.SUCCESS, output = out)
                }
            }
        }

        val phoneTrust = InMemoryDeviceTrustStore()
        phoneTrust.pairPeer(macKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer())
        val phonePerms = InMemoryDevicePermissionStore()
        phonePerms.grantTool(
            peerDeviceId = macKeys.identity.deviceId,
            appId = "paos.todo",
            toolName = "todo.create",
            peerCertSha256 = macKeys.identity.certSha256,
            targetAppScopeKey = todoTrust.grantScopeKey,
            toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(createTool),
            targetDeviceId = phoneKeys.identity.deviceId
        )
        phonePerms.grantDataEgress(
            peerDeviceId = macKeys.identity.deviceId,
            appId = "paos.todo",
            classification = DataClassification.METADATA,
            peerCertSha256 = macKeys.identity.certSha256,
            targetAppScopeKey = todoTrust.grantScopeKey,
            targetDeviceId = phoneKeys.identity.deviceId
        )

        val secureExec = SecureToolExecutor(
            toolExecutor = simulatedBinderExecutor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
            },
            pendingWriteJournal = InMemoryPendingWriteJournal(),
            remoteOperationLedger = InMemoryRemoteOperationLedger()
        )
        val backend = SecureDeviceRpcBackend(
            localIdentityProvider = { phoneKeys.identity },
            localAppsProvider = {
                listOf(LocalAppDescriptorSnapshot("paos.todo", "PAOS Todo", "0.1.1", "CONNECTED", listOf(createTool)))
            },
            secureToolExecutor = secureExec,
            devicePermissionStore = phonePerms,
            deviceTrustStore = phoneTrust
        )
        val server = HttpsDeviceServer(phoneKeys, phoneTrust, backend)
        val port = server.start("127.0.0.1", 0)
        try {
            val phonePeer = phoneKeys.toPairingBundle("https://127.0.0.1:$port").toTrustedPeer()
            val macClient = HttpsDeviceClient(localKeyMaterialProvider = { macKeys })
            val args = buildJsonObject { put("title", "Same-session clear test") }

            // 1. Initial write on inst-gen-1 succeeds
            val first = macClient.callTool(phonePeer, "paos.todo", "todo.create", args, operationId = "op-p38-same-sess", isWrite = true)
            assertTrue("Initial write failed: $first", first is RemoteRpcResult.Success)
            assertEquals(1, totalDbWrites.get())

            // 2. Same-instance replay on inst-gen-1 safely replays without duplicating
            val sameInstanceReplay = macClient.callTool(phonePeer, "paos.todo", "todo.create", args, operationId = "op-p38-same-sess", isWrite = true)
            assertTrue("Same-instance replay should succeed: $sameInstanceReplay", sameInstanceReplay is RemoteRpcResult.Success)
            assertTrue((sameInstanceReplay as RemoteRpcResult.Success).value.replayed)
            assertEquals(1, totalDbWrites.get())

            // 3. Target APP data is cleared (`pm clear`) WITHIN THE SAME GATEWAY SESSION (no Gateway restart!):
            //    APP DB is empty AND instanceGeneration rotates to inst-gen-2!
            appDb.clear()
            appInstanceGen.set("inst-gen-2")

            val replayAfterClear = macClient.callTool(phonePeer, "paos.todo", "todo.create", args, operationId = "op-p38-same-sess", isWrite = true)
            assertTrue("Replay after APP data clear MUST be rejected: $replayAfterClear", replayAfterClear is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.APP_INSTANCE_CHANGED, (replayAfterClear as RemoteRpcResult.Failure).errorType)
            assertEquals("Zero duplicate/phantom writes allowed on cleared APP instance!", 1, totalDbWrites.get())

            // 4. Uncertain write (OUTCOME_UNKNOWN) on inst-gen-2 followed by APP data clear -> inst-gen-3 MUST refuse retry!
            forceNextTimeout.set(true)
            val uncertainOp = macClient.callTool(phonePeer, "paos.todo", "todo.create", args, operationId = "op-p38-uncertain", isWrite = true)
            assertTrue(uncertainOp is RemoteRpcResult.Failure)
            assertTrue((uncertainOp as RemoteRpcResult.Failure).outcomeUncertain)
            assertTrue(secureExec.hasUnresolvedWrite())

            appDb.clear()
            appInstanceGen.set("inst-gen-3")
            val retryAfterClear = macClient.callTool(phonePeer, "paos.todo", "todo.create", args, operationId = "op-p38-uncertain", isWrite = true)
            assertTrue("Retry of uncertain write on wiped APP instance MUST fail: $retryAfterClear", retryAfterClear is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.APP_INSTANCE_CHANGED, (retryAfterClear as RemoteRpcResult.Failure).errorType)
            assertEquals("Still zero new writes on wiped APP instance", 1, totalDbWrites.get())
        } finally {
            server.stop()
        }
    }

    // =========================================================================
    // Problem C: Remote execution failures NEVER mis-mapped as SUCCESS
    // =========================================================================
    @Test
    fun `problemC deceptive HTTP 200 or non-2xx remote failure payloads are never mapped as success`() = runBlocking {
        val phoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-p38-c", "Phone C", DeviceType.ANDROID_PHONE)
        val macKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-p38-c", "Mac C", DeviceType.MAC_DESKTOP)
        val trustForServer = InMemoryDeviceTrustStore().apply {
            pairPeer(macKeys.toPairingBundle("https://127.0.0.1:9999").toTrustedPeer())
        }
        val nextResponseSpec = AtomicReference<(String) -> Pair<Int, String>>()

        // Raw real mTLS server that replies with crafted HTTP status + JSON-RPC payloads
        val sslCtx = MutualTlsConfig.buildServerSslContext(phoneKeys, trustForServer)
        val serverSocket = (sslCtx.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
            needClientAuth = true
            enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2").filter { it in supportedProtocols }.toTypedArray()
        }
        val running = AtomicBoolean(true)
        val pool = Executors.newCachedThreadPool()
        pool.execute {
            while (running.get()) {
                val sock = try { serverSocket.accept() } catch (_: Exception) { break }
                pool.execute {
                    sock.use { client ->
                        runCatching {
                            val input = BufferedInputStream(client.getInputStream())
                            val hdr = ByteArrayOutputStream()
                            var p3 = 0; var p2 = 0; var p1 = 0
                            while (true) {
                                val b = input.read()
                                if (b == -1) return@use
                                hdr.write(b)
                                if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
                                p3 = p2; p2 = p1; p1 = b
                            }
                            val hdrStr = hdr.toString(Charsets.UTF_8.name())
                            val len = Regex("(?im)^Content-Length:\\s*(\\d+)").find(hdrStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val buf = ByteArray(len)
                            var r = 0
                            while (r < len) {
                                val n = input.read(buf, r, len - r)
                                if (n <= 0) break
                                r += n
                            }
                            val reqBody = String(buf, 0, r, Charsets.UTF_8)
                            val reqId = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").find(reqBody)?.groupValues?.get(1) ?: "missing"
                            val (httpCode, jsonBody) = nextResponseSpec.get().invoke(reqId)
                            val bytes = jsonBody.toByteArray(Charsets.UTF_8)
                            val reason = if (httpCode == 200) "OK" else "Internal Server Error"
                            client.getOutputStream().write(
                                "HTTP/1.1 $httpCode $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()
                            )
                            client.getOutputStream().write(bytes)
                            client.getOutputStream().flush()
                        }
                    }
                }
            }
        }

        try {
            val phonePeer = phoneKeys.toPairingBundle("https://127.0.0.1:${serverSocket.localPort}").toTrustedPeer()
            val macClient = HttpsDeviceClient(localKeyMaterialProvider = { macKeys })
            val macTrustStore = InMemoryDeviceTrustStore(listOf(phonePeer))
            val localNoop = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools(): List<AgentCallableTool> = emptyList()
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                    AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
            val composite = CompositeDeviceToolExecutor(
                localExecutor = localNoop,
                trustStore = macTrustStore,
                remoteClient = macClient,
                localDeviceIdProvider = { macKeys.identity.deviceId }
            )
            val remoteRef = AgentAppTrustRef(
                deviceId = phonePeer.deviceId,
                transportKind = "https-mtls",
                principalId = "cert:${phonePeer.certSha256.take(16)}",
                appId = "paos.todo",
                appName = "PAOS Todo",
                deviceName = phonePeer.deviceName
            )

            // 1. HTTP 200 JSON-RPC result with executionSucceeded=false, status=FAILED -> MUST map to FAILED!
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.list","status":"FAILED","executionSucceeded":false,"output":null,"replayed":false,"egressStatus":"NOT_APPLICABLE","outcomeUncertain":false}}"""
            }
            val res1 = composite.executeTool(AgentToolCallRequest(remoteRef, "todo.list", JsonObject(emptyMap())))
            assertFalse("executionSucceeded=false MUST NOT map to success", res1.isSuccess)
            assertEquals(ToolExecutionStatus.FAILED, res1.status)

            // 2. HTTP 200 JSON-RPC result with executionSucceeded=false, status=BUSINESS_REJECTED -> BUSINESS_REJECTED!
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.create","status":"BUSINESS_REJECTED","executionSucceeded":false,"output":null,"replayed":false,"egressStatus":"NOT_APPLICABLE","outcomeUncertain":false}}"""
            }
            val res2 = composite.executeTool(AgentToolCallRequest(remoteRef, "todo.create", buildJsonObject { put("title", "x") }, idempotencyKey = "op-2"))
            assertFalse(res2.isSuccess)
            assertEquals(ToolExecutionStatus.BUSINESS_REJECTED, res2.status)

            // 3. HTTP 200 JSON-RPC result with outcomeUncertain=true, status=OUTCOME_UNKNOWN -> OUTCOME_UNKNOWN!
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.create","status":"OUTCOME_UNKNOWN","executionSucceeded":false,"output":null,"replayed":false,"egressStatus":"NOT_APPLICABLE","outcomeUncertain":true}}"""
            }
            val res3 = composite.executeTool(AgentToolCallRequest(remoteRef, "todo.create", buildJsonObject { put("title", "x") }, idempotencyKey = "op-3"))
            assertFalse(res3.isSuccess)
            assertTrue(res3.isOutcomeUncertain)
            assertEquals(ToolExecutionStatus.OUTCOME_UNKNOWN, res3.status)

            // 4. Contradictory HTTP 200: executionSucceeded=true but status=FAILED -> rejected (OUTCOME_UNKNOWN for write)!
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.create","status":"FAILED","executionSucceeded":true,"output":{"todoId":"t1"},"replayed":false,"egressStatus":"ALLOWED","outcomeUncertain":false}}"""
            }
            val res4 = macClient.callTool(phonePeer, "paos.todo", "todo.create", buildJsonObject { put("title", "x") }, operationId = "op-4", isWrite = true)
            assertTrue("Contradictory result MUST fail", res4 is RemoteRpcResult.Failure)
            assertTrue((res4 as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, res4.errorType)

            // 5. HTTP 200 with egressStatus=ALLOWED but output=null -> rejected!
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.list","status":"SUCCESS","executionSucceeded":true,"output":null,"replayed":false,"egressStatus":"ALLOWED","outcomeUncertain":false}}"""
            }
            val res5 = macClient.callTool(phonePeer, "paos.todo", "todo.list", JsonObject(emptyMap()), isWrite = false)
            assertTrue("egressStatus=ALLOWED with null output MUST fail", res5 is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.PROTOCOL_RESPONSE_INVALID, (res5 as RemoteRpcResult.Failure).errorType)

            // 6. HTTP 500 carrying a JSON-RPC result payload -> NEVER mapped as success!
            nextResponseSpec.set { reqId ->
                500 to """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"${phonePeer.deviceId}","appId":"paos.todo","toolName":"todo.list","status":"SUCCESS","executionSucceeded":true,"output":{"count":1},"replayed":false,"egressStatus":"ALLOWED","outcomeUncertain":false}}"""
            }
            val res6 = macClient.callTool(phonePeer, "paos.todo", "todo.list", JsonObject(emptyMap()), isWrite = false)
            assertTrue("Non-2xx HTTP status with result MUST fail", res6 is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.PROTOCOL_RESPONSE_INVALID, (res6 as RemoteRpcResult.Failure).errorType)

            // 7. Remote EXECUTION_TIMEOUT error on WRITE -> TIMEOUT_OUTCOME_UNKNOWN (uncertain, never auto-retry!)
            nextResponseSpec.set { reqId ->
                200 to """{"jsonrpc":"2.0","id":"$reqId","error":{"code":${DeviceErrorType.EXECUTION_TIMEOUT.code},"message":"Timed out","data":{"errorType":"EXECUTION_TIMEOUT","retryable":false}}}"""
            }
            val res7 = macClient.callTool(phonePeer, "paos.todo", "todo.create", buildJsonObject { put("title", "x") }, operationId = "op-7", isWrite = true)
            assertTrue(res7 is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.EXECUTION_TIMEOUT, (res7 as RemoteRpcResult.Failure).errorType)
            assertTrue("Write timeout MUST mark outcomeUncertain=true", res7.outcomeUncertain)
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }
}
