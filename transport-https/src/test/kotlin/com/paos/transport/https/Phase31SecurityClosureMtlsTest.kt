package com.paos.transport.https

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.IdempotencyRecordPresence
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.InMemoryRemoteOperationLedger
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.PersistedRemoteOpRecord
import com.paos.agent.core.RemoteOperationLedger
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.network.AtomicLockedFile
import com.paos.network.DeviceCertificateGenerator
import com.paos.network.DeviceErrorType
import com.paos.network.DeviceKeyMaterial
import com.paos.network.DeviceProtocol
import com.paos.network.DeviceType
import com.paos.network.EgressStatus
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.protocol.AapCodec
import com.paos.protocol.CanonicalJson
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * PAOS Phase 3.1 (v0.4.1) Security Closure Real mTLS HTTPS Test Suite.
 *
 * Every network security scenario runs over REAL loopback TLS/mTLS sockets
 * with pinned EC P-256 certificates (never fake transport substitutes).
 */
class Phase31SecurityClosureMtlsTest {

    @Serializable
    private data class LedgerSnapshot(val records: List<PersistedRemoteOpRecord> = emptyList())

    private class PersistentTestLedger(private val file: File) : RemoteOperationLedger {
        override fun find(
            callerNamespace: String,
            targetGrantScopeKey: String,
            aapToolName: String,
            idempotencyKey: String
        ): PersistedRemoteOpRecord? {
            val raw = runCatching { AtomicLockedFile.readTextLocked(file) }.getOrNull() ?: return null
            val recs = runCatching { AapCodec.json.decodeFromString(LedgerSnapshot.serializer(), raw).records }
                .getOrNull() ?: return null
            val key = InMemoryRemoteOperationLedger.ledgerKey(callerNamespace, targetGrantScopeKey, aapToolName, idempotencyKey)
            return recs.lastOrNull {
                InMemoryRemoteOperationLedger.ledgerKey(it.callerNamespace, it.targetGrantScopeKey, it.aapToolName, it.idempotencyKey) == key
            }
        }

        override fun save(record: PersistedRemoteOpRecord): Boolean = runCatching {
            AtomicLockedFile.updateAtomically(file) { raw ->
                val cur = if (raw.isNullOrBlank()) emptyList()
                else AapCodec.json.decodeFromString(LedgerSnapshot.serializer(), raw).records
                val k = InMemoryRemoteOperationLedger.ledgerKey(
                    record.callerNamespace, record.targetGrantScopeKey, record.aapToolName, record.idempotencyKey
                )
                val next = cur.filterNot {
                    InMemoryRemoteOperationLedger.ledgerKey(it.callerNamespace, it.targetGrantScopeKey, it.aapToolName, it.idempotencyKey) == k
                } + record
                next to AapCodec.json.encodeToString(LedgerSnapshot.serializer(), LedgerSnapshot(next))
            }
            true
        }.getOrDefault(false)

        override fun revokeForDevice(peerDeviceId: String) {
            runCatching {
                AtomicLockedFile.updateAtomically(file) { raw ->
                    val cur = if (raw.isNullOrBlank()) emptyList()
                    else AapCodec.json.decodeFromString(LedgerSnapshot.serializer(), raw).records
                    val next = cur.filterNot { it.peerDeviceId == peerDeviceId }
                    next to AapCodec.json.encodeToString(LedgerSnapshot.serializer(), LedgerSnapshot(next))
                }
            }
        }
    }

    private fun buildCreateTool(
        trustRef: AgentAppTrustRef,
        outputDataClassification: DataClassification = DataClassification.METADATA,
        extraSchemaField: Boolean = false
    ): AgentCallableTool = AgentCallableTool(
        trustRef = trustRef,
        aapToolName = "todo.create",
        description = "Create todo item",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("title"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
                if (extraSchemaField) {
                    put("priority", buildJsonObject { put("type", "string") })
                }
            })
        },
        outputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("todoId"), JsonPrimitive("status"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("todoId", buildJsonObject { put("type", "string") })
                put("status", buildJsonObject { put("type", "string") })
            })
        },
        requiredPermissions = listOf("todo.write"),
        sideEffect = SideEffect.WRITE,
        idempotencyRequired = true,
        outputDataClassification = outputDataClassification
    )

    private class LiveServerHarness(
        val phoneKeys: DeviceKeyMaterial = DeviceCertificateGenerator.createEphemeralIdentity(
            "android-p31-01", "Android P3.1", DeviceType.ANDROID_PHONE
        ),
        val macKeys: DeviceKeyMaterial = DeviceCertificateGenerator.createEphemeralIdentity(
            "mac-p31-01", "Mac P3.1", DeviceType.MAC_DESKTOP
        ),
        val approvalHandler: suspend (ApprovalRequest) -> ApprovalReceipt = { it.approve() },
        val ledger: RemoteOperationLedger = InMemoryRemoteOperationLedger(),
        val committedWrites: MutableMap<String, Pair<String, JsonObject>> = linkedMapOf(),
        val presenceMode: AtomicReference<String> = AtomicReference("TRACKED"), // TRACKED, UNKNOWN
        val currentCreateTool: AtomicReference<AgentCallableTool>? = null,
        val crossDeviceEgressPrompt: CrossDeviceEgressPrompt = DenyByDefaultCrossDeviceEgressPrompt
    ) {
        val phoneTrust = InMemoryDeviceTrustStore()
        val phonePerms = InMemoryDevicePermissionStore()
        val writeCreateCount = AtomicInteger(0)
        val appSnapshotReads = AtomicInteger(0)
        val observedIdempotencyKeys = CopyOnWriteArrayList<String>()

        val todoTrust = AgentAppTrustRef(
            deviceId = phoneKeys.identity.deviceId,
            transportKind = "android-binder",
            principalId = "pkg=com.paos.todo:sig=test-p31",
            appId = "paos.todo",
            appName = "PAOS Todo",
            deviceName = "Android P3.1"
        )

        val toolRef: AtomicReference<AgentCallableTool> = currentCreateTool ?: AtomicReference(
            AgentCallableTool(
                trustRef = todoTrust,
                aapToolName = "todo.create",
                description = "Create todo item",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("title"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
                    })
                },
                outputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("todoId"), JsonPrimitive("status"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("todoId", buildJsonObject { put("type", "string") })
                        put("status", buildJsonObject { put("type", "string") })
                    })
                },
                requiredPermissions = listOf("todo.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            )
        )

        val localExecutor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(toolRef.get())

            override suspend fun checkIdempotencyRecordPresence(
                trustRef: AgentAppTrustRef,
                aapToolName: String,
                idempotencyKey: String
            ): IdempotencyRecordPresence {
                if (presenceMode.get() == "UNKNOWN") return IdempotencyRecordPresence.UNKNOWN
                return if (committedWrites.containsKey(idempotencyKey)) {
                    IdempotencyRecordPresence.PRESENT
                } else {
                    IdempotencyRecordPresence.MISSING
                }
            }

            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val key = request.idempotencyKey!!
                observedIdempotencyKeys.add(key)
                val hash = CanonicalJson.sha256Hex(request.arguments)
                val existing = committedWrites[key]
                return if (existing != null) {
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
        }

        val secureExecutor = SecureToolExecutor(
            toolExecutor = localExecutor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = approvalHandler(request)
            },
            pendingWriteJournal = InMemoryPendingWriteJournal(),
            remoteOperationLedger = ledger
        )

        val backend = SecureDeviceRpcBackend(
            localIdentityProvider = { phoneKeys.identity },
            localAppsProvider = {
                appSnapshotReads.incrementAndGet()
                listOf(
                    LocalAppDescriptorSnapshot(
                        appId = "paos.todo",
                        appName = "PAOS Todo",
                        appVersion = "0.1.0",
                        status = "CONNECTED",
                        tools = listOf(toolRef.get())
                    )
                )
            },
            secureToolExecutor = secureExecutor,
            devicePermissionStore = phonePerms,
            deviceTrustStore = phoneTrust,
            crossDeviceEgressPrompt = crossDeviceEgressPrompt,
            approvalTimeoutMs = 5_000L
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

        fun pairAndGrantWrite(grantMetadataEgress: Boolean = true) {
            phoneTrust.pairPeer(macPeerForPhone)
            val tool = toolRef.get()
            phonePerms.grantTool(
                peerDeviceId = macKeys.identity.deviceId,
                appId = "paos.todo",
                toolName = "todo.create",
                peerCertSha256 = macKeys.identity.certSha256,
                targetAppScopeKey = todoTrust.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(tool),
                targetDeviceId = phoneKeys.identity.deviceId
            )
            if (grantMetadataEgress) {
                phonePerms.grantDataEgress(
                    peerDeviceId = macKeys.identity.deviceId,
                    appId = "paos.todo",
                    classification = DataClassification.METADATA,
                    peerCertSha256 = macKeys.identity.certSha256,
                    targetAppScopeKey = todoTrust.grantScopeKey,
                    targetDeviceId = phoneKeys.identity.deviceId
                )
            }
        }

        fun close() = server.stop()
    }

    // -------------------------------------------------------------------------
    // Requirement 6.1: Unpair device while remote write waits for approval -> zero write
    // -------------------------------------------------------------------------
    @Test
    fun `unpairing device while remote write waits for approval cancels request with zero writes and leaves local writes unaffected`() = runBlocking {
        val approvalEntered = CompletableDeferred<Unit>()
        val approveLocal = AtomicInteger(0)
        val h = LiveServerHarness(
            approvalHandler = { req ->
                if (req.callerSummary.contains("Remote Device")) {
                    approvalEntered.complete(Unit)
                    delay(4_000L) // Wait until cancelled by unpair
                    req.approve()
                } else {
                    approveLocal.incrementAndGet()
                    req.approve()
                }
            }
        )
        try {
            h.pairAndGrantWrite()

            val remoteDeferred = async(Dispatchers.IO) {
                h.macClient.callTool(
                    peer = h.phonePeerForMac,
                    appId = "paos.todo",
                    toolName = "todo.create",
                    arguments = buildJsonObject { put("title", "Should Be Cancelled On Unpair") },
                    operationId = "op-unpair-mid-approval",
                    isWrite = true
                )
            }

            approvalEntered.await()
            assertTrue(h.phoneTrust.revoke(h.macKeys.identity.deviceId))

            val remoteRes = remoteDeferred.await()
            assertTrue("Expected failure after unpair, got $remoteRes", remoteRes is RemoteRpcResult.Failure)
            val fail = remoteRes as RemoteRpcResult.Failure
            assertEquals(DeviceErrorType.DEVICE_NOT_PAIRED, fail.errorType)
            assertFalse("Undispatched cancel must NOT be marked OUTCOME_UNKNOWN", fail.outcomeUncertain)
            assertEquals("Zero writes must occur after unpair during approval", 0, h.writeCreateCount.get())
            assertFalse("Pending write journal must remain clean", h.secureExecutor.hasUnresolvedWrite())

            // Verify local tool execution is completely unaffected by remote device revocation!
            val localOutcome = h.secureExecutor.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(),
                    runId = "local-run-after-unpair",
                    trustRef = h.todoTrust,
                    aapToolName = "todo.create",
                    arguments = buildJsonObject { put("title", "Local Task Unaffected") }
                )
            )
            assertTrue("Local write should still succeed after remote unpair", localOutcome.isSuccess)
            assertEquals(1, h.writeCreateCount.get())
            assertEquals(1, approveLocal.get())
        } finally {
            h.close()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.2: Revoke tool permission while waiting for approval -> zero write
    // -------------------------------------------------------------------------
    @Test
    fun `revoking tool permission while remote write waits for approval cancels request with zero writes and leaves local writes unaffected`() = runBlocking {
        val approvalEntered = CompletableDeferred<Unit>()
        val h = LiveServerHarness(
            approvalHandler = { req ->
                if (req.callerSummary.contains("Remote Device")) {
                    approvalEntered.complete(Unit)
                    delay(4_000L) // Wait until cancelled by tool revocation
                    req.approve()
                } else {
                    req.approve()
                }
            }
        )
        try {
            h.pairAndGrantWrite()

            val remoteDeferred = async(Dispatchers.IO) {
                h.macClient.callTool(
                    peer = h.phonePeerForMac,
                    appId = "paos.todo",
                    toolName = "todo.create",
                    arguments = buildJsonObject { put("title", "Should Be Cancelled On Tool Revoke") },
                    operationId = "op-revoke-tool-mid-approval",
                    isWrite = true
                )
            }

            approvalEntered.await()
            h.phonePerms.revokeTool(h.macKeys.identity.deviceId, "paos.todo", "todo.create")

            val remoteRes = remoteDeferred.await()
            assertTrue("Expected failure after tool revoke, got $remoteRes", remoteRes is RemoteRpcResult.Failure)
            val fail = remoteRes as RemoteRpcResult.Failure
            assertEquals(DeviceErrorType.DEVICE_PERMISSION_DENIED, fail.errorType)
            assertFalse("Undispatched cancel must NOT be marked OUTCOME_UNKNOWN", fail.outcomeUncertain)
            assertEquals("Zero writes must occur after tool revoke during approval", 0, h.writeCreateCount.get())
            assertFalse(h.secureExecutor.hasUnresolvedWrite())

            // Local execution remains unaffected
            val localOutcome = h.secureExecutor.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(),
                    runId = "local-run-after-perm-revoke",
                    trustRef = h.todoTrust,
                    aapToolName = "todo.create",
                    arguments = buildJsonObject { put("title", "Local Task After Perm Revoke") }
                )
            )
            assertTrue(localOutcome.isSuccess)
            assertEquals(1, h.writeCreateCount.get())
        } finally {
            h.close()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.3: Client disconnects mid-approval, then user approves stale prompt -> zero write
    // -------------------------------------------------------------------------
    @Test
    fun `client disconnect during approval prevents stale approval from committing write`() = runBlocking {
        val approvalEntered = CompletableDeferred<Unit>()
        val manualUserApprove = CompletableDeferred<Boolean>()
        val h = LiveServerHarness(
            approvalHandler = { req ->
                approvalEntered.complete(Unit)
                val approved = manualUserApprove.await()
                if (approved) req.approve() else req.reject()
            }
        )
        try {
            h.pairAndGrantWrite()

            // Open a REAL mTLS SSLSocket directly so we can violently close it mid-approval
            val clientSslCtx = MutualTlsConfig.buildClientSslContext(
                h.macKeys, h.phoneKeys.identity.certSha256, h.phonePeerForMac.certPem
            )
            val sslSock = clientSslCtx.socketFactory.createSocket("127.0.0.1", h.port) as SSLSocket
            withContext(Dispatchers.IO) {
                sslSock.startHandshake()
                val rpcBody = AapCodec.buildRequestJson(
                    id = "req-disconnect-1",
                    method = DeviceProtocol.METHOD_DEVICE_TOOLS_CALL,
                    params = buildJsonObject {
                        put("protocolVersion", DeviceProtocol.PROTOCOL_VERSION)
                        put("claimedDeviceId", h.macKeys.identity.deviceId)
                        put("appId", "paos.todo")
                        put("toolName", "todo.create")
                        put("arguments", buildJsonObject { put("title", "Ghost Write After Disconnect") })
                        put("operationId", "op-disconnect-01")
                        put("timeoutMs", 5_000L)
                    }
                )
                val bodyBytes = rpcBody.toByteArray(Charsets.UTF_8)
                val httpReq = "POST ${DeviceProtocol.RPC_PATH} HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${h.port}\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                sslSock.outputStream.write(httpReq.toByteArray(Charsets.UTF_8))
                sslSock.outputStream.write(bodyBytes)
                sslSock.outputStream.flush()
            }

            // Wait until Phone is genuinely waiting at the approval dialog
            approvalEntered.await()

            // Client disconnects BEFORE user approves!
            withContext(Dispatchers.IO) { sslSock.close() }
            // Give server disconnect watcher a moment to detect EOF and cancel RPC
            delay(400L)

            // Now user belatedly taps "Approve" on the stale dialog!
            manualUserApprove.complete(true)
            delay(300L)

            // Confirm ZERO writes occurred and pending write journal is clean!
            assertEquals("Stale approval after client disconnect MUST commit ZERO writes", 0, h.writeCreateCount.get())
            assertFalse("Undispatched disconnect cancel must NOT poison pending write journal", h.secureExecutor.hasUnresolvedWrite())
        } finally {
            h.close()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.4: Write succeeds, return-data egress denied -> client & AgentRuntime recognize success
    // -------------------------------------------------------------------------
    @Test
    fun `committed write with denied cross-device egress returns executionSucceeded true egressStatus DENIED null output and stops duplicate write in AgentRuntime`() = runBlocking {
        val h = LiveServerHarness()
        try {
            // Grant todo.create tool access, but DO NOT grant METADATA cross-device egress!
            h.pairAndGrantWrite(grantMetadataEgress = false)

            // 1. Direct mTLS client verification
            val res = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Buy Milk") },
                operationId = "op-egress-denied-1",
                isWrite = true,
                expectedOutputSchema = h.toolRef.get().outputSchema
            )
            assertTrue("Committed write with denied egress MUST return Success (not Failure): $res", res is RemoteRpcResult.Success)
            val ok = (res as RemoteRpcResult.Success).value
            assertTrue("executionSucceeded MUST be true", ok.executionSucceeded)
            assertEquals("SUCCESS", ok.status)
            assertEquals(EgressStatus.DENIED, ok.egressStatus)
            assertNull("Forbidden output payload MUST be withheld (null)", ok.output)
            assertNotNull("Clear egressMessage must be provided", ok.egressMessage)
            assertEquals("Write must execute exactly once", 1, h.writeCreateCount.get())

            // 2. End-to-end CompositeDeviceToolExecutor + AgentRuntime verification
            val clientTrustStore = InMemoryDeviceTrustStore(listOf(h.phonePeerForMac))
            val emptyLocalExec = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools(): List<AgentCallableTool> = emptyList()
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                    AgentToolCallResult(status = ToolExecutionStatus.FAILED, errorType = "NOT_LOCAL")
            }
            val composite = CompositeDeviceToolExecutor(
                localExecutor = emptyLocalExec,
                trustStore = clientTrustStore,
                remoteClient = h.macClient,
                localDeviceIdProvider = { h.macKeys.identity.deviceId }
            )
            val clientSecureExec = SecureToolExecutor(
                toolExecutor = composite,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
                }
            )

            // Fake model invokes remote todo.create once, verifies tool message tells it SUCCESS_EGRESS_DENIED, and finishes WITHOUT repeating!
            val observedToolMessages = mutableListOf<String>()
            val turnCounter = AtomicInteger(0)
            val fakeModel = object : ModelProvider {
                override val providerName = "FakeCloud"
                override val modelId = "fake-v1"
                override val providerFingerprint = "fp-fake-cloud-1"
                override val endpointHost = "api.fake.local"

                override suspend fun complete(request: ModelRequest): ModelResult {
                    val turn = turnCounter.incrementAndGet()
                    if (turn == 1) {
                        val tool = request.tools.single { it.name.contains("todo_create") || it.name.contains("todo") }
                        return ModelResult.Success(
                            assistantText = null,
                            toolCalls = listOf(
                                ToolCallSpec(
                                    id = "call-1",
                                    name = tool.name,
                                    argumentsJson = """{"title":"Agent Egress Denied Write"}"""
                                )
                            )
                        )
                    }
                    val lastToolMsg = request.messages.last { it.role == ChatRole.TOOL }.content.orEmpty()
                    observedToolMessages.add(lastToolMsg)
                    return ModelResult.Success(
                        assistantText = "Task created successfully on remote phone (return details withheld).",
                        toolCalls = emptyList()
                    )
                }

                override suspend fun testConnection(): ConnectionTestReport =
                    ConnectionTestReport(true, true, true, "OK")
            }

            val runtime = AgentRuntime(
                secureExecutor = clientSecureExec,
                cloudEgressStore = InMemoryCloudEgressStore(),
                cloudEgressPrompt = object : CloudEgressPrompt {
                    override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
                        com.paos.agent.core.CloudEgressPromptDecision.ALLOW_ONCE
                }
            )

            val runResult = runtime.executeRun(
                userMessage = "Create a todo on my phone",
                priorMessages = emptyList(),
                modelProvider = fakeModel
            )
            assertEquals(RunState.COMPLETED, runResult.finalState)
            assertEquals("AgentRuntime must execute the remote write ONLY once (no duplicate retry!)", 2, h.writeCreateCount.get())
            assertEquals(1, observedToolMessages.size)
            assertTrue("Tool message must indicate SUCCESS_EGRESS_DENIED", observedToolMessages.single().contains("SUCCESS_EGRESS_DENIED"))
            assertTrue("Tool message must indicate executionSucceeded=true", observedToolMessages.single().contains("\"executionSucceeded\":true"))
            assertFalse("Tool message must NOT leak todo-2 ID when egress was denied", observedToolMessages.single().contains("todo-2"))
        } finally {
            h.close()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.6: Distinct long operationIds sharing long prefix -> distinct keys, zero collision
    // -------------------------------------------------------------------------
    @Test
    fun `distinct long operationIds sharing a 64-char prefix produce distinct business idempotency keys and missing opId is rejected`() = runBlocking {
        val h = LiveServerHarness()
        try {
            h.pairAndGrantWrite()

            // 1. Missing operationId on remote write MUST be rejected with INVALID_ARGUMENTS!
            val missingOpRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Missing OpId") },
                operationId = null,
                isWrite = true
            )
            assertTrue(missingOpRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.INVALID_ARGUMENTS, (missingOpRes as RemoteRpcResult.Failure).errorType)
            assertEquals(0, h.writeCreateCount.get())

            // 2. Invalid operationId characters rejected
            val badOpRes = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Bad OpId") },
                operationId = "bad op id with spaces!",
                isWrite = true
            )
            assertTrue(badOpRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.INVALID_ARGUMENTS, (badOpRes as RemoteRpcResult.Failure).errorType)
            assertEquals(0, h.writeCreateCount.get())

            // 3. Two 90-char operationIds identical for the first 80 chars MUST NOT collide!
            val sharedPrefix = "tenant-alpha-workspace-prod-" + "x".repeat(52)
            val longOpId1 = "${sharedPrefix}-item-0001"
            val longOpId2 = "${sharedPrefix}-item-0002"
            assertTrue(longOpId1.length > 80)

            val res1 = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Long Op First") },
                operationId = longOpId1,
                isWrite = true
            )
            val res2 = h.macClient.callTool(
                peer = h.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = buildJsonObject { put("title", "Long Op Second") },
                operationId = longOpId2,
                isWrite = true
            )
            assertTrue("First long opId failed: $res1", res1 is RemoteRpcResult.Success)
            assertTrue("Second long opId failed: $res2", res2 is RemoteRpcResult.Success)
            assertFalse((res1 as RemoteRpcResult.Success).value.replayed)
            assertFalse((res2 as RemoteRpcResult.Success).value.replayed)
            assertEquals(2, h.writeCreateCount.get())
            assertEquals(2, h.observedIdempotencyKeys.size)
            assertNotEquals(
                "Business idempotency keys for distinct long operationIds MUST be distinct!",
                h.observedIdempotencyKeys[0],
                h.observedIdempotencyKeys[1]
            )
            assertTrue(h.observedIdempotencyKeys[0].startsWith("r2-"))
            assertTrue(h.observedIdempotencyKeys[1].startsWith("r2-"))
        } finally {
            h.close()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.7: Safe replay verification after Gateway restart, tool def change, cleared app data
    // -------------------------------------------------------------------------
    @Test
    fun `safe replay verification across gateway restart tool definition change cleared app data and unpaired peer`() = runBlocking {
        val tempDir = Files.createTempDirectory("paos-p31-replay-").toFile()
        val ledgerFile = File(tempDir, "remote-op-ledger.json")
        val sharedPhoneKeys = DeviceCertificateGenerator.createEphemeralIdentity("android-restart-01", "Phone Restart", DeviceType.ANDROID_PHONE)
        val sharedMacKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-restart-01", "Mac Restart", DeviceType.MAC_DESKTOP)
        val sharedAppDb = linkedMapOf<String, Pair<String, JsonObject>>()
        val secretTitle = "Private Secret Title 777"
        val args = buildJsonObject { put("title", secretTitle) }
        val opId = "op-safe-replay-stable-99"

        // --- Phase A: Initial committed write ---
        val h1 = LiveServerHarness(
            phoneKeys = sharedPhoneKeys,
            macKeys = sharedMacKeys,
            ledger = PersistentTestLedger(ledgerFile),
            committedWrites = sharedAppDb
        )
        try {
            h1.pairAndGrantWrite()
            val firstRes = h1.macClient.callTool(
                peer = h1.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Initial write failed: $firstRes", firstRes is RemoteRpcResult.Success)
            assertEquals(1, h1.writeCreateCount.get())

            // Verify persisted ledger contains NO plaintext private arguments!
            val ledgerRaw = ledgerFile.readText()
            assertFalse("Persisted remote op ledger MUST NEVER store private argument plaintext!", ledgerRaw.contains(secretTitle))
        } finally {
            h1.close()
        }

        // --- Phase B: Restart Gateway with SAME persisted ledger & SAME app DB (PRESENT) -> safe replay succeeds ---
        val h2 = LiveServerHarness(
            phoneKeys = sharedPhoneKeys,
            macKeys = sharedMacKeys,
            ledger = PersistentTestLedger(ledgerFile),
            committedWrites = sharedAppDb,
            approvalHandler = { error("Safe replay of already-confirmed op MUST NOT re-prompt approval") }
        )
        try {
            h2.pairAndGrantWrite()
            val replayAfterRestart = h2.macClient.callTool(
                peer = h2.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Replay after restart with PRESENT record should succeed: $replayAfterRestart", replayAfterRestart is RemoteRpcResult.Success)
            assertTrue((replayAfterRestart as RemoteRpcResult.Success).value.replayed)
            assertEquals("Zero new writes on safe replay after restart", 0, h2.writeCreateCount.get())

            // --- Phase C: Tool definition changes -> replay MUST be blocked (TOOL_DEFINITION_CHANGED) ---
            val mutatedTool = buildCreateTool(
                trustRef = h2.todoTrust,
                outputDataClassification = DataClassification.PRIVATE_CONTENT,
                extraSchemaField = true
            )
            h2.toolRef.set(mutatedTool)
            // Even if permission is re-granted for the new tool def, ledger toolDefinitionHash mismatch blocks auto-replay!
            h2.phonePerms.grantTool(
                peerDeviceId = sharedMacKeys.identity.deviceId,
                appId = "paos.todo",
                toolName = "todo.create",
                peerCertSha256 = sharedMacKeys.identity.certSha256,
                targetAppScopeKey = h2.todoTrust.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(mutatedTool),
                targetDeviceId = h2.phoneKeys.identity.deviceId
            )
            val replayAfterDefChange = h2.macClient.callTool(
                peer = h2.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Replay after tool definition change MUST fail: $replayAfterDefChange", replayAfterDefChange is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.TOOL_DEFINITION_CHANGED, (replayAfterDefChange as RemoteRpcResult.Failure).errorType)
            assertEquals(0, h2.writeCreateCount.get())

            // Restore original tool definition & grant
            val origTool = buildCreateTool(trustRef = h2.todoTrust, outputDataClassification = DataClassification.METADATA)
            h2.toolRef.set(origTool)
            h2.phonePerms.grantTool(
                peerDeviceId = sharedMacKeys.identity.deviceId,
                appId = "paos.todo",
                toolName = "todo.create",
                peerCertSha256 = sharedMacKeys.identity.certSha256,
                targetAppScopeKey = h2.todoTrust.grantScopeKey,
                toolDefinitionHash = SecureToolExecutor.computeToolDefinitionHash(origTool),
                targetDeviceId = h2.phoneKeys.identity.deviceId
            )

            // --- Phase D: Target test app data cleared (MISSING) -> replay blocked with MANUAL_VERIFICATION_REQUIRED ---
            sharedAppDb.clear()
            val replayAfterAppClear = h2.macClient.callTool(
                peer = h2.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = opId,
                isWrite = true
            )
            assertTrue("Replay after clearing target app data MUST fail: $replayAfterAppClear", replayAfterAppClear is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.MANUAL_VERIFICATION_REQUIRED, (replayAfterAppClear as RemoteRpcResult.Failure).errorType)
            assertEquals("MUST NOT silently re-create write after app data was cleared!", 0, h2.writeCreateCount.get())

            // --- Phase E: Fresh Gateway restart where target app returns UNKNOWN -> blocked with MANUAL_VERIFICATION_REQUIRED ---
            val h3 = LiveServerHarness(
                phoneKeys = sharedPhoneKeys,
                macKeys = sharedMacKeys,
                ledger = PersistentTestLedger(ledgerFile),
                committedWrites = sharedAppDb,
                presenceMode = AtomicReference("UNKNOWN")
            )
            try {
                h3.pairAndGrantWrite()
                val replayWhenUnknown = h3.macClient.callTool(
                    peer = h3.phonePeerForMac,
                    appId = "paos.todo",
                    toolName = "todo.create",
                    arguments = args,
                    operationId = opId,
                    isWrite = true
                )
                assertTrue("Replay when presence is UNKNOWN after restart MUST fail: $replayWhenUnknown", replayWhenUnknown is RemoteRpcResult.Failure)
                assertEquals(DeviceErrorType.MANUAL_VERIFICATION_REQUIRED, (replayWhenUnknown as RemoteRpcResult.Failure).errorType)
                assertEquals(0, h3.writeCreateCount.get())
            } finally {
                h3.close()
            }

            // --- Phase F: Unpaired peer attempting replay -> blocked and ledger entry purged ---
            h2.phoneTrust.revoke(sharedMacKeys.identity.deviceId)
            val replayAfterUnpair = h2.macClient.callTool(
                peer = h2.phonePeerForMac,
                appId = "paos.todo",
                toolName = "todo.create",
                arguments = args,
                operationId = opId,
                isWrite = true
            )
            assertTrue(replayAfterUnpair is RemoteRpcResult.Failure)
            assertEquals(0, h2.writeCreateCount.get())
        } finally {
            h2.close()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 6.8: Strict client validation of error ID, error code/type, tool identity & outputSchema
    // -------------------------------------------------------------------------
    @Test
    fun `strict client validation rejects mismatched error response ID inconsistent error code wrong tool identity and outputSchema violation`() = runBlocking {
        val serverKeys = DeviceCertificateGenerator.createEphemeralIdentity("srv-strict-01", "Strict Test Server", DeviceType.ANDROID_PHONE)
        val clientKeys = DeviceCertificateGenerator.createEphemeralIdentity("cli-strict-01", "Strict Test Client", DeviceType.MAC_DESKTOP)
        val srvTrust = InMemoryDeviceTrustStore(listOf(clientKeys.toPairingBundle("https://127.0.0.1:1").toTrustedPeer()))
        val sslCtx = MutualTlsConfig.buildServerSslContext(serverKeys, srvTrust)
        val srvSock = sslCtx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        srvSock.needClientAuth = true
        val port = srvSock.localPort

        // Responder script returning crafted responses given the parsed request ID
        val responseBuilder = AtomicReference<(String) -> String>({ _ -> "{}" })
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { srvSock.accept() as SSLSocket }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        s.startHandshake()
                        val inp = BufferedInputStream(s.inputStream)
                        val reqRaw = readHttpRequestBody(inp)
                        val reqId = runCatching {
                            AapCodec.json.parseToJsonElement(reqRaw).jsonObject["id"]?.jsonPrimitive?.content ?: ""
                        }.getOrDefault("")
                        val body = responseBuilder.get()(reqId)
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                        s.outputStream.write(resp.toByteArray(Charsets.UTF_8))
                        s.outputStream.write(bodyBytes)
                        s.outputStream.flush()
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val peer = serverKeys.toPairingBundle("https://127.0.0.1:$port").toTrustedPeer()
        val client = HttpsDeviceClient(localKeyMaterialProvider = { clientKeys })
        val strictOutputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("todoId"), JsonPrimitive("status"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("todoId", buildJsonObject { put("type", "string") })
                put("status", buildJsonObject { put("type", "string") })
            })
        }

        try {
            // Case 1: Error response with MISMATCHED id
            responseBuilder.set { _ ->
                """{"jsonrpc":"2.0","id":"wrong-error-id-999","error":{"code":-32012,"message":"Denied","data":{"errorType":"DEVICE_PERMISSION_DENIED","outcomeUnknown":false}}}"""
            }
            val readBadErrId = client.callTool(peer, "paos.todo", "todo.list", JsonObject(emptyMap()), isWrite = false)
            assertTrue(readBadErrId is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.PROTOCOL_RESPONSE_INVALID, (readBadErrId as RemoteRpcResult.Failure).errorType)

            val writeBadErrId = client.callTool(peer, "paos.todo", "todo.create", buildJsonObject { put("title", "X") }, operationId = "op-bad-err-id", isWrite = true)
            assertTrue(writeBadErrId is RemoteRpcResult.Failure)
            assertTrue((writeBadErrId as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, writeBadErrId.errorType)

            // Case 2: Error response with inconsistent error code vs errorType
            responseBuilder.set { reqId ->
                """{"jsonrpc":"2.0","id":"$reqId","error":{"code":-32001,"message":"Spoofed code","data":{"errorType":"DEVICE_PERMISSION_DENIED","outcomeUnknown":false}}}"""
            }
            val badCodeRes = client.callTool(peer, "paos.todo", "todo.list", JsonObject(emptyMap()), isWrite = false)
            assertTrue(badCodeRes is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.PROTOCOL_RESPONSE_INVALID, (badCodeRes as RemoteRpcResult.Failure).errorType)

            // Case 3: Success response with mismatched toolName
            responseBuilder.set { reqId ->
                """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"srv-strict-01","appId":"paos.todo","toolName":"spoofed.tool","status":"SUCCESS","executionSucceeded":true,"egressStatus":"ALLOWED","output":{"todoId":"t1","status":"pending"}}}"""
            }
            val badToolRes = client.callTool(
                peer, "paos.todo", "todo.create", buildJsonObject { put("title", "X") },
                operationId = "op-bad-tool", isWrite = true, expectedOutputSchema = strictOutputSchema
            )
            assertTrue(badToolRes is RemoteRpcResult.Failure)
            assertTrue((badToolRes as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, badToolRes.errorType)

            // Case 4: Success response with mismatched appId
            responseBuilder.set { reqId ->
                """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"srv-strict-01","appId":"paos.evil","toolName":"todo.create","status":"SUCCESS","executionSucceeded":true,"egressStatus":"ALLOWED","output":{"todoId":"t1","status":"pending"}}}"""
            }
            val badAppRes = client.callTool(
                peer, "paos.todo", "todo.create", buildJsonObject { put("title", "X") },
                operationId = "op-bad-app", isWrite = true, expectedOutputSchema = strictOutputSchema
            )
            assertTrue(badAppRes is RemoteRpcResult.Failure)
            assertTrue((badAppRes as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, badAppRes.errorType)

            // Case 5: Success response violating expectedOutputSchema (missing required 'status' & extra forbidden field)
            responseBuilder.set { reqId ->
                """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"srv-strict-01","appId":"paos.todo","toolName":"todo.create","status":"SUCCESS","executionSucceeded":true,"egressStatus":"ALLOWED","output":{"todoId":"t1","unexpectedField":123}}}"""
            }
            val badSchemaRes = client.callTool(
                peer, "paos.todo", "todo.create", buildJsonObject { put("title", "X") },
                operationId = "op-bad-schema", isWrite = true, expectedOutputSchema = strictOutputSchema
            )
            assertTrue(badSchemaRes is RemoteRpcResult.Failure)
            assertTrue((badSchemaRes as RemoteRpcResult.Failure).outcomeUncertain)
            assertEquals(DeviceErrorType.OUTCOME_UNKNOWN, badSchemaRes.errorType)

            // Case 6: Success response violating egressStatus=DENIED invariant (non-null output!)
            responseBuilder.set { reqId ->
                """{"jsonrpc":"2.0","id":"$reqId","result":{"protocolVersion":"0.1","deviceId":"srv-strict-01","appId":"paos.todo","toolName":"todo.list","status":"SUCCESS","executionSucceeded":true,"egressStatus":"DENIED","output":{"leaked":"oops"}}}"""
            }
            val badEgressInv = client.callTool(peer, "paos.todo", "todo.list", JsonObject(emptyMap()), isWrite = false)
            assertTrue(badEgressInv is RemoteRpcResult.Failure)
            assertEquals(DeviceErrorType.PROTOCOL_RESPONSE_INVALID, (badEgressInv as RemoteRpcResult.Failure).errorType)
        } finally {
            running.set(false)
            runCatching { srvSock.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun selectedBinderToolRechecksLocalGrantsWithoutDiscoveringRemoteApps() = runBlocking {
        val h = LiveServerHarness()
        try {
            h.pairAndGrantWrite()
            val tool = AgentCallableTool(
                AgentAppTrustRef("local-android", "android-binder", "pkg=notes", "paos.notes", "Notes"),
                "notes.list", "Local notes", buildJsonObject { put("type", "object") },
                buildJsonObject { put("type", "object") }, emptyList(), SideEffect.READ_ONLY,
                idempotencyRequired = false, outputDataClassification = DataClassification.METADATA
            )
            var granted = true
            var calls = 0
            val local = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools() = if (granted) listOf(tool) else emptyList()
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    calls++
                    return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("count", 0) })
                }
            }
            val composite = CompositeDeviceToolExecutor(
                local, InMemoryDeviceTrustStore(listOf(h.phonePeerForMac)), h.macClient, { "local-android" }
            )
            val gate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = error("Unexpected approval")
            }
            val scoped = SecureToolExecutor(composite, gate)
            val request = SecureToolExecutionRequest(
                TrustedCallerPrincipal.localAgent(), "local-run", tool.trustRef, tool.aapToolName,
                arguments = buildJsonObject {}, expectedToolDefinition = tool
            )
            assertTrue(scoped.execute(request).isSuccess)
            granted = false
            assertEquals("DENIED_PERMISSION", scoped.execute(request).blockedStatus)
            assertEquals(1, calls)
            assertEquals(0, h.appSnapshotReads.get())
            assertTrue(composite.remoteSnapshots.value.isEmpty())

            granted = true
            // Load the TLS provider/classes outside the discovery budget and the timed runs.
            val warmup = h.macClient.listApps(h.phonePeerForMac, timeoutMs = 10_000)
            assertTrue("Loopback server did not start: $warmup", warmup is RemoteRpcResult.Success)
            val before = h.appSnapshotReads.get()
            // A plain delegate exposes only the original full-list contract.
            val full = SecureToolExecutor(object : AgentToolExecutor by composite {}, gate)
            assertTrue(full.execute(request).isSuccess)
            assertTrue(composite.remoteSnapshots.value.values.single().reachable)
            assertEquals(before + 2, h.appSnapshotReads.get())
            if (System.getenv("PAOS_BENCH_LOCAL") == "1") {
                compareDiscovery("selected_read", full, scoped, h.appSnapshotReads, initialDiscoveryReads = 0) {
                    check(it.execute(request).isSuccess)
                }
                compareDiscovery("agent_run", full, scoped, h.appSnapshotReads, initialDiscoveryReads = 2) { executor ->
                    val countBefore = calls
                    runNotesRead(executor)
                    check(calls == countBefore + 1)
                }
            }
        } finally {
            h.close()
        }
    }

    private suspend fun compareDiscovery(
        label: String, full: SecureToolExecutor, scoped: SecureToolExecutor,
        listings: AtomicInteger, initialDiscoveryReads: Int, action: suspend (SecureToolExecutor) -> Unit
    ) {
        val samples = listOf(mutableListOf<Long>(), mutableListOf<Long>())
        val counts = listOf(mutableListOf<Int>(), mutableListOf<Int>())
        // Both comparisons share one peer, with 1 + 2 + 7 * (2 + 4 + 2) = 59 RPCs in its 60-RPC window.
        repeat(7) { round ->
            for (i in listOf(round % 2, 1 - round % 2)) {
                val before = listings.get()
                val start = System.nanoTime()
                action(if (i == 0) full else scoped)
                val elapsed = System.nanoTime() - start
                val reads = listings.get() - before
                check(reads == initialDiscoveryReads + if (i == 0) 2 else 0) { "$label: $reads peer reads" }
                if (round >= 2) {
                    samples[i].add(elapsed)
                    counts[i].add(reads)
                }
            }
        }
        for (i in samples.indices) {
            val ns = samples[i].sorted()
            println("$label scoped=${i == 1} median_ns=${ns[ns.size / 2]} samples_ns=$ns peer_snapshot_reads=${counts[i]}")
        }
    }

    private suspend fun runNotesRead(executor: SecureToolExecutor) {
        var turns = 0
        val model = object : ModelProvider {
            override val providerName = "FakeCloud"
            override val modelId = "fake-v1"
            override val providerFingerprint = "fp-fake-cloud-1"
            override val endpointHost = "api.fake.local"
            override suspend fun complete(request: ModelRequest): ModelResult {
                if (++turns == 1) {
                    val notes = request.tools.single { "notes" in it.name }
                    return ModelResult.Success(null, listOf(ToolCallSpec("call-1", notes.name, "{}")))
                }
                check(request.messages.any { it.role == ChatRole.TOOL && "count" in it.content.orEmpty() })
                return ModelResult.Success("0 notes", emptyList())
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
        }
        val runtime = AgentRuntime(
            secureExecutor = executor, cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
                    com.paos.agent.core.CloudEgressPromptDecision.ALLOW_ONCE
            }
        )
        val result = runtime.executeRun(userMessage = "List my notes", priorMessages = emptyList(), modelProvider = model)
        check(result.finalState == RunState.COMPLETED && turns == 2)
    }

    // -------------------------------------------------------------------------
    // Requirement 5: Offline / hanging peer does NOT stall local tool discovery
    // -------------------------------------------------------------------------
    @Test
    fun `offline or hanging remote peer respects bounded discovery budget without blocking local tools`() = runBlocking {
        val localKeys = DeviceCertificateGenerator.createEphemeralIdentity("phone-disc-01", "Phone Disc", DeviceType.ANDROID_PHONE)
        val stallPeerKeys = DeviceCertificateGenerator.createEphemeralIdentity("mac-hang-01", "Hanging Mac", DeviceType.MAC_DESKTOP)

        // Open a plain TCP server socket that accepts connections and intentionally stalls (simulating blackhole/hung peer)
        val stallSocket = java.net.ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val acceptLatch = CountDownLatch(1)
        val stallThread = Thread {
            runCatching {
                val c = stallSocket.accept()
                acceptLatch.countDown()
                Thread.sleep(8_000L)
                c.close()
            }
        }
        stallThread.isDaemon = true
        stallThread.start()

        try {
            val hangingPeer = stallPeerKeys.toPairingBundle("https://127.0.0.1:${stallSocket.localPort}").toTrustedPeer()
            val trustStore = InMemoryDeviceTrustStore(listOf(hangingPeer))
            val localTrustRef = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.notes", "paos.notes", "Notes", "Android")
            val localTool = AgentCallableTool(
                trustRef = localTrustRef,
                aapToolName = "notes.list",
                description = "Local notes",
                inputSchema = buildJsonObject { put("type", "object") },
                outputSchema = buildJsonObject { put("type", "object") },
                requiredPermissions = emptyList(),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
            val localExec = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(localTool)
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                    AgentToolCallResult(status = ToolExecutionStatus.SUCCESS)
            }
            val composite = CompositeDeviceToolExecutor(
                localExecutor = localExec,
                trustStore = trustStore,
                remoteClient = HttpsDeviceClient(localKeyMaterialProvider = { localKeys }),
                localDeviceIdProvider = { "local-android" },
                discoveryTimeoutMs = 450,
                totalDiscoveryBudgetMs = 600L
            )

            val startMs = System.currentTimeMillis()
            val tools = composite.listAuthorizedTools()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("Discovery with hung peer must complete within bounded budget (took ${elapsedMs}ms)", elapsedMs < 2_500L)
            assertEquals("Local tools must still be returned cleanly", 1, tools.size)
            assertEquals("notes.list", tools.single().aapToolName)
        } finally {
            runCatching { stallSocket.close() }
            stallThread.interrupt()
        }
    }

    private fun readHttpRequestBody(inp: BufferedInputStream): String {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = inp.read()
            if (b == -1) break
            headerBuf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else 0
                else -> 0
            }
            if (state == 4) break
        }
        val headers = headerBuf.toString(Charsets.UTF_8.name())
        val contentLength = headers.lines()
            .firstOrNull { it.lowercase().startsWith("content-length:") }
            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
        if (contentLength <= 0) return ""
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = inp.read(body, read, contentLength - read)
            if (n <= 0) break
            read += n
        }
        return String(body, 0, read, Charsets.UTF_8)
    }
}
