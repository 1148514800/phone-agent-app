package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.ChatRole
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.CredentialStoreState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionStatus
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryStatus
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalGenerationResult
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalInferenceEngine
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelMetadata
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.MemoryCloudEgressDecision
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 3.8.1 Section 6 — Historical Memory Privacy Closure against REAL HTTP Trap Servers.
 *
 * Inspects EVERY raw HTTP request body arriving at external cloud endpoints to prove ZERO
 * unauthorized memory markers leak across:
 * - Section 6.1: Local model reads memory -> switch to Cloud model; multi-turn cloud tool calling
 *   with transitive provenance & mid-run revocation; context compaction filtering.
 * - Section 6.2: Memory edited AFTER confirmation dialog opens and BEFORE send (`ALLOW_ONCE` and
 *   `ALLOW_PERSISTENT`); provider switch (Provider A -> Provider B); background proactive task
 *   with edited memory revision.
 * - Section 6.3: Disabling/deleting memory & revoking cloud grant cleanly separates memory deletion,
 *   cloud egress isolation, and preserving unrelated chat history & user prompts.
 */
class Phase381MemoryPrivacyClosureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class CapturingCloudTrapServer(
        private val responseScript: (Int, String) -> String
    ) : Closeable {
        val hits = AtomicInteger(0)
        val capturedBodies = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

        init {
            pool.execute {
                while (running.get()) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    pool.execute {
                        client.use { s ->
                            runCatching {
                                val input = BufferedInputStream(s.getInputStream())
                                val hdr = ByteArrayOutputStream()
                                var p3 = 0; var p2 = 0; var p1 = 0
                                while (true) {
                                    val b = input.read()
                                    if (b == -1) return@use
                                    hdr.write(b)
                                    if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
                                    p3 = p2; p2 = p1; p1 = b
                                }
                                val hdrStr = hdr.toString(StandardCharsets.UTF_8.name())
                                val len = Regex("(?im)^Content-Length:\\s*(\\d+)").find(hdrStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                                val buf = ByteArray(len)
                                var r = 0
                                while (r < len) {
                                    val n = input.read(buf, r, len - r)
                                    if (n <= 0) break
                                    r += n
                                }
                                val body = String(buf, 0, r, StandardCharsets.UTF_8)
                                val idx = hits.incrementAndGet()
                                capturedBodies.add(body)
                                val resp = responseScript(idx, body).toByteArray(StandardCharsets.UTF_8)
                                s.getOutputStream().write(
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n"
                                        .toByteArray(StandardCharsets.UTF_8)
                                )
                                s.getOutputStream().write(resp)
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }
            }
        }

        fun containsMarkerAnywhere(marker: String): Boolean =
            capturedBodies.any { it.contains(marker) }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            pool.shutdownNow()
        }
    }

    private class InMemorySecretStore : KeystoreSecretStore(context = null) {
        private val lock = Any()
        private var key: String? = null
        private var url: String? = null
        private val rev = AtomicLong(0L)
        private val stateRef = AtomicReference(CredentialStoreState.UNAVAILABLE)

        override fun credentialRevision(): Long = rev.get()
        override fun credentialState(): CredentialStoreState = stateRef.get()
        override fun markPersistenceUncertain(): Long = synchronized(lock) {
            stateRef.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
            rev.incrementAndGet()
        }
        override fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean = synchronized(lock) {
            key = apiKey.trim()
            url = EndpointUrlNormalizer.normalize(boundBaseUrl)
            rev.incrementAndGet()
            stateRef.set(CredentialStoreState.READY)
            true
        }
        override fun readCredentialSnapshot(baseUrl: String): BoundCredentialSnapshot? = synchronized(lock) {
            if (stateRef.get() != CredentialStoreState.READY) return null
            val norm = EndpointUrlNormalizer.normalize(baseUrl)
            val k = key ?: return null
            if (url != norm) return null
            BoundCredentialSnapshot(k, norm, rev.get())
        }
        override fun readCredentialSnapshotForRevision(baseUrl: String, expectedRevision: Long): BoundCredentialSnapshot? = synchronized(lock) {
            if (rev.get() != expectedRevision) return null
            readCredentialSnapshot(baseUrl)
        }
        override fun getApiKeyForBaseUrl(baseUrl: String): String? = readCredentialSnapshot(baseUrl)?.apiKey
        override fun hasApiKeyBoundTo(baseUrl: String): Boolean = readCredentialSnapshot(baseUrl) != null
        override fun clearApiKey(): Boolean = synchronized(lock) {
            key = null
            url = null
            rev.incrementAndGet()
            stateRef.set(CredentialStoreState.UNAVAILABLE)
            true
        }
    }

    private class EchoLocalProvider : ModelProvider {
        override val providerName: String = "LocalQwen"
        override val modelId: String = "qwen2.5-1.5b-local"
        override val endpointHost: String = "localhost"
        override val providerFingerprint: String = "local:qwen2.5-1.5b-local"
        override val streamingEnabled: Boolean = false
        override val capabilities: ModelCapabilities = ModelCapabilities(
            kind = ModelProviderKind.LOCAL,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
            maxContextTokens = 4096,
            maxOutputTokens = 512,
            supportsWriteTools = false
        )

        val seenSystemPrompts = CopyOnWriteArrayList<String>()

        override suspend fun complete(request: ModelRequest): ModelResult {
            val sys = request.messages.firstOrNull { it.role == ChatRole.SYSTEM }?.content.orEmpty()
            seenSystemPrompts.add(sys)
            // Echo back any memory content the local model saw into its assistant reply!
            return ModelResult.Success(
                assistantText = "Local reply using memory context: ${sys.substringAfter("[LONG_TERM_MEMORY", "").take(220)}",
                toolCalls = emptyList(),
                finishReason = "stop"
            )
        }

        override suspend fun testConnection(): ConnectionTestReport = ConnectionTestReport(
            networkReachable = true,
            authValid = true,
            toolCallingSupported = true,
            summary = "ok"
        )
    }

    private fun simpleChatJson(content: String): String =
        """{"id":"c1","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":${kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.serializer<String>(), content)}},"finish_reason":"stop"}]}"""

    private fun toolCallChatJson(toolAlias: String, callId: String): String =
        """{"id":"c-tool","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"$callId","type":"function","function":{"name":"$toolAlias","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""

    private suspend fun waitUntilIdle(controller: AgentSessionController, timeoutMs: Long = 8_000L) {
        withTimeout(timeoutMs) {
            // Let coroutine start
            delay(60L)
            while (controller.messages.value.any { it.isStreaming } || controller.runCoordinator.activeRun.value != null) {
                delay(30L)
            }
        }
    }

    private fun createReadyLocalModelManager(policy: DefaultModelRoutingPolicy, mode: ModelRoutingMode): LocalModelManager {
        val modelsDir = tempFolder.newFolder("models-${System.nanoTime()}")
        val cacheDir = tempFolder.newFolder("cache-${System.nanoTime()}")
        val fakeModelFile = File(modelsDir, "qwen-test.litertlm").apply {
            val bytes = ByteArray(2048) { 0x42 }
            val magic = "LITERTLM".toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(magic, 0, bytes, 0, magic.size)
            writeBytes(bytes)
        }
        val realSha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fakeModelFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        val settingsStore = object : LocalModelSettingsStore(null) {
            private var cfg = LocalModelConfig(
                routingMode = mode,
                allowCloudFallbackInLocalFirst = false,
                backend = LocalInferenceBackend.CPU,
                maxContextTokens = 4096
            )
            private var meta: LocalModelMetadata? = LocalModelMetadata(
                modelId = "qwen-test",
                displayName = "Qwen Test Local",
                fileName = fakeModelFile.name,
                format = "litertlm",
                sizeBytes = fakeModelFile.length(),
                sha256Prefix = realSha256.take(16),
                importedAtEpochMs = System.currentTimeMillis(),
                sha256Hex = realSha256
            )
            override fun loadConfig(): LocalModelConfig = cfg
            override fun saveConfig(config: LocalModelConfig): Boolean { cfg = config; return true }
            override fun loadMetadata(): LocalModelMetadata? = meta
            override fun saveMetadata(metadata: LocalModelMetadata?): Boolean { meta = metadata; return true }
        }
        val fakeEngine = object : LocalInferenceEngine {
            override val backendDisplayName: String = "FakeEngine"
            override val isLoaded: Boolean = true
            override suspend fun load(modelFile: File, cacheDir: File, backend: LocalInferenceBackend, maxContextTokens: Int): Long = 10L
            override suspend fun generate(
                systemPrompt: String?,
                userPrompt: String,
                maxOutputTokens: Int,
                temperature: Double,
                generationId: Long,
                onTokenDelta: (String) -> Unit
            ): LocalGenerationResult = LocalGenerationResult(
                text = "ok",
                ttftMs = 5L,
                streamedChunks = 1,
                decodeChunksPerSec = 10.0,
                estimatedPromptTokens = 5,
                estimatedOutputTokens = 2,
                totalLatencyMs = 10L
            )
            override fun cancelActiveGeneration(expectedGenerationId: Long?) = Unit
            override suspend fun unload() = Unit
        }
        return LocalModelManager(
            context = null,
            settingsStore = settingsStore,
            engine = fakeEngine,
            minValidModelBytes = 64L,
            routingPolicy = policy,
            modelsDirOverride = modelsDir,
            cacheDirOverride = cacheDir
        )
    }

    private fun buildReadOnlyToolExecutor(onReadToolCalled: (suspend () -> Unit)? = null): AgentToolExecutor {
        val trustRef = AgentAppTrustRef(
            deviceId = "local-android",
            transportKind = "android-binder",
            principalId = "pkg=com.paos.notes|cert=aaa",
            appId = "paos.notes",
            appName = "PAOS Notes"
        )
        val tool = AgentCallableTool(
            trustRef = trustRef,
            aapToolName = "notes.list",
            description = "List notes",
            inputSchema = buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.METADATA
        )
        return object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(tool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                onReadToolCalled?.invoke()
                return AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject { put("count", 0) }
                )
            }
        }
    }

    // =========================================================================
    // Section 6.1: Local-model memory read -> Switch to Cloud + Multi-turn Cloud + Compaction
    // =========================================================================
    @Test
    fun section61_localMemoryReadThenSwitchToCloudAndMultiTurnRevocationZeroLeak(): Unit = runBlocking {
        val localSecretMarker = "MARKER_LOCAL_ONLY_HABIT_901"
        val multiTurnMarker = "MARKER_MULTITURN_PROJECT_902"

        val memMgr = MemoryLifecycleManager(InMemoryMemoryRepository())
        memMgr.createMemory(
            category = MemoryCategory.HABIT,
            subject = "Morning running routine",
            content = "User always runs at 6am with secret code $localSecretMarker",
            tags = listOf("running", "routine")
        ).getOrThrow()
        val m2 = memMgr.createMemory(
            category = MemoryCategory.PROJECT,
            subject = "Apollo architecture notes",
            content = "Project Apollo uses codename $multiTurnMarker",
            tags = listOf("apollo", "architecture")
        ).getOrThrow()

        var revokeM2OnToolCall = false
        val trapToolExec = buildReadOnlyToolExecutor(onReadToolCalled = {
            if (revokeM2OnToolCall) {
                revokeM2OnToolCall = false
                // Revoke M2 RIGHT IN THE MIDDLE of Turn 2's cloud tool calling!
                memMgr.setMemoryStatus(m2.memoryId, MemoryStatus.DISABLED).getOrThrow()
            }
        })

        var triggerToolCallOnNextHit = false
        CapturingCloudTrapServer { _, body ->
            if (triggerToolCallOnNextHit) {
                triggerToolCallOnNextHit = false
                val alias = Regex("\"name\"\\s*:\\s*\"([^\"]*notes[^\"]*)\"").find(body)?.groupValues?.get(1)
                    ?: "paos_notes__notes_list"
                toolCallChatJson(alias, "tc-61-1")
            } else if (body.contains(multiTurnMarker)) {
                simpleChatJson("Acknowledged Apollo plan with $multiTurnMarker.")
            } else {
                simpleChatJson("Cloud response without unauthorized memories.")
            }
        }.use { cloudServer ->
            val secrets = InMemorySecretStore()
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.LOCAL)
            val modelStore = ModelConfigStore(context = null, secretStore = secrets, routingPolicy = policy)
            val cloudCfg = ModelProviderConfig(
                providerName = "TrapCloudA",
                baseUrl = cloudServer.baseUrl,
                modelId = "gpt-mem-a",
                timeoutMs = 8_000L,
                maxOutputTokens = 128,
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            assertTrue(modelStore.saveConfig(cloudCfg, "sk-mem-a-1").isSuccess)
            val localMgr = createReadyLocalModelManager(policy, ModelRoutingMode.LOCAL)
            val localProv = EchoLocalProvider()
            val egressStore = InMemoryCloudEgressStore()
            val coord = SharedUiInteractionCoordinator()
            val secureExec = SecureToolExecutor(trapToolExec, coord, InMemoryPendingWriteJournal())

            val controller = AgentSessionController(
                secureToolExecutor = secureExec,
                interactionCoordinator = coord,
                modelConfigStore = modelStore,
                cloudEgressStore = egressStore,
                memoryManager = memMgr,
                localModelManager = localMgr,
                localModelProvider = localProv,
                modelRoutingPolicy = policy
            )

            // 1. LOCAL turn reads M1 (no cloud grant!) and replies referencing localSecretMarker
            controller.sendMessage("Tell me about my morning running routine")
            waitUntilIdle(controller)
            assertTrue(
                "Local model should have seen local memory M1",
                localProv.seenSystemPrompts.any { it.contains(localSecretMarker) }
            )
            assertEquals("LOCAL mode must make 0 cloud HTTP calls", 0, cloudServer.hits.get())

            // 2. Switch to CLOUD mode and send follow-up turn; deny cloud memory prompt!
            localMgr.updateRoutingMode(ModelRoutingMode.CLOUD)
            delay(50L)
            controller.sendMessage("Continue discussing my running routine")
            withTimeout(4_000L) {
                while (controller.pendingMemoryEgress.value == null) delay(20L)
            }
            controller.resolveMemoryEgress(MemoryCloudEgressDecision.DENY)
            waitUntilIdle(controller)
            assertTrue("Cloud server should receive the cloud turn", cloudServer.hits.get() >= 1)
            assertFalse(
                "Local-only memory M1 (and local derived reply) MUST NEVER leak to Cloud HTTP body!",
                cloudServer.containsMarkerAnywhere(localSecretMarker)
            )

            // 3. Multi-turn cloud tool calling + transitive provenance + mid-run revocation!
            val fpA = cloudCfg.computeFingerprint()
            memMgr.grantForegroundCloudAccess(m2.memoryId, fpA, oneTimeOnly = false).getOrThrow()

            // Turn 1 on Cloud: retrieves M2 -> assistant reply quotes multiTurnMarker -> saved in sessionHistory with memoryProvenance
            controller.sendMessage("Summarize my Apollo architecture")
            waitUntilIdle(controller)
            assertTrue("Authorized Turn 1 should send M2 to Cloud A", cloudServer.containsMarkerAnywhere(multiTurnMarker))
            val hitsBeforeTurn2 = cloudServer.hits.get()

            // Turn 2 on Cloud: unrelated prompt (does NOT retrieve M2 itself!), relies on Turn 1 in priorSnapshot.
            // Cloud Turn 2.1 asks for notes.list tool -> DURING tool execution, M2 is DISABLED!
            // Cloud Turn 2.2 MUST be aborted BEFORE hitting HTTP server!
            triggerToolCallOnNextHit = true
            revokeM2OnToolCall = true
            controller.sendMessage("Check my notes list now")
            waitUntilIdle(controller)
            assertFalse("Tool handler must have executed and disabled M2 mid-run", revokeM2OnToolCall)
            assertEquals(
                "Turn 2 MUST abort before 2nd model HTTP request after M2 disabled mid-run!",
                hitsBeforeTurn2 + 1,
                cloudServer.hits.get()
            )
            assertTrue(
                "Turn 2 should report policy revocation",
                controller.lastError.value.orEmpty().contains("POLICY_REVOKED") ||
                    controller.messages.value.any { it.text.contains("POLICY_REVOKED") || it.isCancelled }
            )

            // Turn 3 on Cloud: after M2 disabled, prior derived history referencing M2 MUST NOT be sent to Cloud!
            val hitsBeforeTurn3 = cloudServer.hits.get()
            controller.sendMessage("Say hello briefly")
            waitUntilIdle(controller)
            assertEquals(hitsBeforeTurn3 + 1, cloudServer.hits.get())
            val turn3Body = cloudServer.capturedBodies.last()
            assertFalse(
                "Turn 3 HTTP body MUST NOT contain revoked M2 marker from Turn 1 history!",
                turn3Body.contains(multiTurnMarker)
            )

            // 4. Context compaction & AgentRuntime.filterValidPriorMessages direct check:
            // Prior messages with oneTimeMemoryScoped=true or rejected memoryProvenance MUST be dropped before sending!
            val runtime = AgentRuntime(secureExec, egressStore)
            val hitsBeforeDirect = cloudServer.hits.get()
            val cloudProv = requireNotNull(modelStore.buildProvider())
            val taintedPrior = listOf(
                ModelMessage(
                    role = ChatRole.ASSISTANT,
                    content = "One-time derived secret: MARKER_ONETIME_COMPACT_LEAK",
                    providerFingerprint = cloudProv.providerFingerprint,
                    memoryProvenance = setOf("mem-ot:r1"),
                    oneTimeMemoryScoped = true
                ),
                ModelMessage(
                    role = ChatRole.ASSISTANT,
                    content = "Revoked persistent derived secret: MARKER_REVOKED_COMPACT_LEAK",
                    providerFingerprint = cloudProv.providerFingerprint,
                    memoryProvenance = setOf("mem-rev:r1"),
                    oneTimeMemoryScoped = false
                )
            )
            val directRes = runtime.executeRun(
                userMessage = "Hello",
                priorMessages = taintedPrior,
                modelProvider = cloudProv,
                executionPolicy = AgentRunExecutionPolicy(priorMemoryTokenValidator = { false })
            )
            assertEquals(RunState.COMPLETED, directRes.finalState)
            assertEquals(hitsBeforeDirect + 1, cloudServer.hits.get())
            val directBody = cloudServer.capturedBodies.last()
            assertFalse("oneTimeMemoryScoped message must never be sent on next turn", directBody.contains("MARKER_ONETIME_COMPACT_LEAK"))
            assertFalse("Unvalidated memoryProvenance message must never be sent on next turn", directBody.contains("MARKER_REVOKED_COMPACT_LEAK"))
        }
    }

    // =========================================================================
    // Section 6.2 & 6.3: Edit-After-Confirm, Provider Switch, Background Task Edit & Deletion Isolation
    // =========================================================================
    @Test
    fun section62And63_editAfterConfirmProviderSwitchBackgroundEditAndDeletionIsolation(): Unit = runBlocking {
        val editV1Marker = "MARKER_EDIT_V1_SEEN"
        val editV2Marker = "MARKER_EDIT_V2_UNSEEN_SECRET"
        val providerAMarker = "MARKER_PROVIDER_A_ONLY_904"
        val bgV1Marker = "MARKER_BG_MEM_V1"
        val bgV2Marker = "MARKER_BG_MEM_V2_UNAUTH"
        val deleteMeMarker = "MARKER_DELETE_ME_906"

        val memMgr = MemoryLifecycleManager(InMemoryMemoryRepository())
        val mEdit = memMgr.createMemory(
            category = MemoryCategory.PREFERENCE,
            subject = "Coffee preference",
            content = "Likes latte ($editV1Marker)",
            tags = listOf("coffee", "drink")
        ).getOrThrow()
        val mProvA = memMgr.createMemory(
            category = MemoryCategory.GOAL,
            subject = "Marathon training target",
            content = "Sub-4h marathon goal ($providerAMarker)",
            tags = listOf("marathon", "training")
        ).getOrThrow()
        val mBg = memMgr.createMemory(
            category = MemoryCategory.PROJECT,
            subject = "Weekly report focus",
            content = "Highlight milestone ($bgV1Marker)",
            tags = listOf("weekly", "report")
        ).getOrThrow()
        val mDelete = memMgr.createMemory(
            category = MemoryCategory.KNOWLEDGE,
            subject = "Piano practice schedule",
            content = "Practice Chopin Nocturne ($deleteMeMarker)",
            tags = listOf("piano", "music")
        ).getOrThrow()

        CapturingCloudTrapServer { _, body ->
            if (body.contains(deleteMeMarker)) {
                simpleChatJson("Noted your piano plan ($deleteMeMarker).")
            } else {
                simpleChatJson("Clean cloud response.")
            }
        }.use { serverA ->
            CapturingCloudTrapServer { _, _ ->
                simpleChatJson("Provider B clean response.")
            }.use { serverB ->
                val secrets = InMemorySecretStore()
                val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
                val modelStore = ModelConfigStore(context = null, secretStore = secrets, routingPolicy = policy)
                val cfgA = ModelProviderConfig(
                    providerName = "TrapCloudA",
                    baseUrl = serverA.baseUrl,
                    modelId = "gpt-a",
                    timeoutMs = 8_000L,
                    maxOutputTokens = 128,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                )
                val cfgB = ModelProviderConfig(
                    providerName = "TrapCloudB",
                    baseUrl = serverB.baseUrl,
                    modelId = "gpt-b",
                    timeoutMs = 8_000L,
                    maxOutputTokens = 128,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                )
                assertTrue(modelStore.saveConfig(cfgA, "sk-a-1").isSuccess)
                val egressStore = InMemoryCloudEgressStore()
                val coord = SharedUiInteractionCoordinator()
                val secureExec = SecureToolExecutor(buildReadOnlyToolExecutor(), coord, InMemoryPendingWriteJournal())

                val controller = AgentSessionController(
                    secureToolExecutor = secureExec,
                    interactionCoordinator = coord,
                    modelConfigStore = modelStore,
                    cloudEgressStore = egressStore,
                    memoryManager = memMgr,
                    modelRoutingPolicy = policy
                )

                // 6.2-A1: Edit memory AFTER confirmation dialog opens and BEFORE send -> ALLOW_ONCE
                controller.sendMessage("What is my coffee preference?")
                withTimeout(4_000L) {
                    while (controller.pendingMemoryEgress.value == null) delay(20L)
                }
                // User edits mEdit from rev 1 -> rev 2 while dialog is still showing rev 1!
                val mEditRev2 = memMgr.updateMemory(
                    memoryId = mEdit.memoryId,
                    expectedRevision = 1,
                    category = MemoryCategory.PREFERENCE,
                    subject = "Coffee preference",
                    content = "Private allergy detail ($editV2Marker)",
                    tags = listOf("coffee", "drink")
                ).getOrThrow()
                assertEquals(2, mEditRev2.revision)
                controller.resolveMemoryEgress(MemoryCloudEgressDecision.ALLOW_ONCE)
                waitUntilIdle(controller)
                assertFalse("Edited rev1 marker must NOT be sent after mid-prompt edit", serverA.containsMarkerAnywhere(editV1Marker))
                assertFalse("Unseen rev2 marker must NOT be sent after mid-prompt edit (ALLOW_ONCE)", serverA.containsMarkerAnywhere(editV2Marker))

                // 6.2-A2: Edit memory AFTER confirmation dialog opens -> ALLOW_PERSISTENT MUST NOT grant unseen rev 3!
                controller.sendMessage("Remind me of my coffee drink preference")
                withTimeout(4_000L) {
                    while (controller.pendingMemoryEgress.value == null) delay(20L)
                }
                val editV3Marker = "MARKER_EDIT_V3_UNSEEN_PERSIST"
                memMgr.updateMemory(
                    memoryId = mEdit.memoryId,
                    expectedRevision = 2,
                    category = MemoryCategory.PREFERENCE,
                    subject = "Coffee preference",
                    content = "Updated secret ($editV3Marker)",
                    tags = listOf("coffee", "drink")
                ).getOrThrow()
                controller.resolveMemoryEgress(MemoryCloudEgressDecision.ALLOW_PERSISTENT)
                waitUntilIdle(controller)
                assertFalse("Unseen rev3 marker must NOT be sent on ALLOW_PERSISTENT", serverA.containsMarkerAnywhere(editV3Marker))
                val grantsAfter = memMgr.repository.listAllGrants().filter { it.memoryId == mEdit.memoryId && it.enabled }
                assertTrue("ALLOW_PERSISTENT MUST NOT create a grant for unseen rev 3!", grantsAfter.isEmpty())

                // 6.2-B: Provider switch (Provider A -> Provider B)
                memMgr.grantForegroundCloudAccess(mProvA.memoryId, cfgA.computeFingerprint(), oneTimeOnly = false).getOrThrow()
                controller.sendMessage("Review my marathon training target")
                waitUntilIdle(controller)
                assertTrue("Provider A is authorized for mProvA", serverA.containsMarkerAnywhere(providerAMarker))

                // Switch to Provider B -> deny prompt -> Provider B MUST receive ZERO providerAMarker!
                assertTrue(modelStore.saveConfig(cfgB, "sk-b-1").isSuccess)
                delay(50L)
                controller.sendMessage("Review my marathon training target again")
                withTimeout(4_000L) {
                    while (controller.pendingMemoryEgress.value == null) delay(20L)
                }
                controller.resolveMemoryEgress(MemoryCloudEgressDecision.DENY)
                waitUntilIdle(controller)
                assertTrue("Provider B received the turn", serverB.hits.get() >= 1)
                assertFalse(
                    "Provider B MUST NOT receive Provider-A-only memory marker!",
                    serverB.containsMarkerAnywhere(providerAMarker)
                )

                // 6.2-C: Background proactive task with edited memory -> filterAuthorizedForBackgroundTask drops stale rev!
                memMgr.setBackgroundTaskMemoryGrants(
                    taskId = "bg-task-1",
                    taskRevision = 1,
                    memoryIds = listOf(mBg.memoryId),
                    providerFingerprint = cfgB.computeFingerprint()
                ).getOrThrow()
                val beforeEditAllowed = memMgr.policy.filterAuthorizedForBackgroundTask(
                    allMemories = memMgr.repository.listActive(),
                    taskId = "bg-task-1",
                    taskRevision = 1,
                    providerFingerprint = cfgB.computeFingerprint(),
                    grants = memMgr.repository.listGrantsForTask("bg-task-1", 1)
                ).first
                assertEquals(1, beforeEditAllowed.size)
                assertTrue(beforeEditAllowed.first().content.contains(bgV1Marker))

                // Edit mBg from rev 1 -> rev 2 -> stale background grant MUST be invalidated immediately!
                memMgr.updateMemory(
                    memoryId = mBg.memoryId,
                    expectedRevision = 1,
                    category = MemoryCategory.PROJECT,
                    subject = "Weekly report focus",
                    content = "Private unreleased info ($bgV2Marker)",
                    tags = listOf("weekly", "report")
                ).getOrThrow()
                val afterEditAllowed = memMgr.policy.filterAuthorizedForBackgroundTask(
                    allMemories = memMgr.repository.listActive(),
                    taskId = "bg-task-1",
                    taskRevision = 1,
                    providerFingerprint = cfgB.computeFingerprint(),
                    grants = memMgr.repository.listGrantsForTask("bg-task-1", 1)
                ).first
                assertTrue("Edited memory MUST NOT be sent by background task without re-authorization!", afterEditAllowed.isEmpty())

                // 6.3: Deletion isolation — deleting memory blocks future retrieval & cloud egress while preserving user messages & unrelated turns!
                assertTrue(modelStore.saveConfig(cfgA, "sk-a-2").isSuccess)
                delay(50L)
                memMgr.grantForegroundCloudAccess(mDelete.memoryId, cfgA.computeFingerprint(), oneTimeOnly = false).getOrThrow()

                controller.sendMessage("Tell me my piano practice schedule")
                waitUntilIdle(controller)
                assertTrue("Before delete, authorized Provider A sees mDelete", serverA.containsMarkerAnywhere(deleteMeMarker))

                // Send an unrelated user message in the same conversation
                val unrelatedUserPrompt = "What is 2 + 2?"
                controller.sendMessage(unrelatedUserPrompt)
                waitUntilIdle(controller)

                // Now DELETE mDelete!
                assertTrue(memMgr.deleteMemory(mDelete.memoryId))
                delay(100L) // let mutation collector process

                // User's original prompts & unrelated messages remain preserved in UI messages list (deleting memory != wiping chat history!)
                assertTrue(
                    "Deleting memory MUST preserve user's own chat prompt",
                    controller.messages.value.any { it.isUser && it.text == unrelatedUserPrompt }
                )

                // Subsequent cloud turn MUST NOT retrieve mDelete or send deleteMeMarker in HTTP body!
                val hitsBeforePostDelete = serverA.hits.get()
                controller.sendMessage("Check my piano practice schedule again")
                waitUntilIdle(controller)
                assertEquals(hitsBeforePostDelete + 1, serverA.hits.get())
                val postDeleteBody = serverA.capturedBodies.last()
                assertFalse(
                    "Deleted memory marker MUST NEVER appear in subsequent Cloud HTTP bodies!",
                    postDeleteBody.contains(deleteMeMarker)
                )
            }
        }
    }
}
