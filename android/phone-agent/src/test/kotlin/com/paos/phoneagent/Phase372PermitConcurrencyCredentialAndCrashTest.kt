package com.paos.phoneagent

import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudRequestPermitState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.PolicyEnforcingCloudModelProvider
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import com.paos.phoneagent.localmodel.ImportTxStage
import com.paos.phoneagent.localmodel.LocalGenerationResult
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalInferenceEngine
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelMetadata
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.localmodel.LocalModelVerificationLevel
import com.paos.phoneagent.localmodel.SimulatedImportCrashError
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 3.7.2 comprehensive deterministic JVM test suite covering:
 * - Section 7 Scenarios A–I: Precise CountDownLatch / CyclicBarrier concurrency tests for
 *   linearized CloudRequestPermit, mid-SSE revocation, retroactive privilege expansion denial,
 *   post-revocation non-resurrection, API Key / Base URL / Model ID mutation, multi-task isolation,
 *   and zero permit leaks across all exit paths.
 * - Section 5: Independent opaque credentialRevision (never logging or embedding plaintext API keys).
 * - Section 6.3: All 10 model-import crash-recovery & legacy v0.4.7.1 `.backup` SHA-256 verification tests.
 */
class Phase372PermitConcurrencyCredentialAndCrashTest {

    private class TrapHttpServer(
        private val responder: (requestHeaders: String, body: String, sockOut: java.io.OutputStream) -> Unit
    ) : AutoCloseable {
        val hits = AtomicInteger(0)
        val receivedAuthHeaders = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()

        val baseUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}/v1"

        init {
            pool.execute {
                while (running.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute {
                        client.use { sock ->
                            runCatching {
                                val input = BufferedInputStream(sock.getInputStream())
                                val headerBytes = ByteArrayOutputStream()
                                var p3 = 0; var p2 = 0; var p1 = 0
                                while (true) {
                                    val b = input.read()
                                    if (b == -1) return@use
                                    headerBytes.write(b)
                                    if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
                                    p3 = p2; p2 = p1; p1 = b
                                }
                                val headersStr = headerBytes.toString(Charsets.UTF_8.name())
                                val contentLen = Regex("(?im)^Content-Length:\\s*(\\d+)")
                                    .find(headersStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                                val bodyBuf = ByteArray(contentLen)
                                var readTotal = 0
                                while (readTotal < contentLen) {
                                    val n = input.read(bodyBuf, readTotal, contentLen - readTotal)
                                    if (n <= 0) break
                                    readTotal += n
                                }
                                Regex("(?im)^Authorization:\\s*(.+)$").find(headersStr)?.groupValues?.get(1)?.trim()
                                    ?.let { receivedAuthHeaders.add(it) }
                                hits.incrementAndGet()
                                responder(headersStr, String(bodyBuf, 0, readTotal, Charsets.UTF_8), sock.getOutputStream())
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    private fun writeOkJson(out: java.io.OutputStream, content: String = "OK") {
        val body = """{"id":"c1","choices":[{"index":0,"message":{"role":"assistant","content":"$content"},"finish_reason":"stop"}]}"""
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.UTF_8)
        )
        out.write(bytes)
        out.flush()
    }

    private fun testConfig(baseUrl: String, streaming: Boolean = false, timeoutMs: Long = 8_000L): ModelProviderConfig =
        ModelProviderConfig(
            providerName = "TrapCloud",
            baseUrl = baseUrl,
            modelId = "gpt-test",
            timeoutMs = timeoutMs,
            maxOutputTokens = 64,
            allowInsecureHttpForTests = true,
            streamingEnabled = streaming
        )

    private fun sampleReq(text: String = "hello"): ModelRequest =
        ModelRequest(messages = listOf(ModelMessage(ChatRole.USER, text)), tools = emptyList())

    // =========================================================================
    // Section 7 — Scenario A: Revoke after initial check, BEFORE permit register
    // =========================================================================
    @Test
    fun scenarioA_revokeAfterInitialCheckBeforePermitRegisterProducesZeroHttpHits(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out) }.use { server ->
            val cfg = testConfig(server.baseUrl)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.CLOUD,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val enteredHook = CountDownLatch(1)
            val revokedDone = CountDownLatch(1)
            val hooks = CloudDispatchTestHooks(
                onAfterInitialCheckBeforeRegister = {
                    enteredHook.countDown()
                    assertTrue(revokedDone.await(5, TimeUnit.SECONDS))
                }
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-a" }, routingPolicy = policy, dispatchTestHooks = hooks)
            val guarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, testHooks = hooks)

            val callJob = async(Dispatchers.IO) { guarded.complete(sampleReq()) }
            assertTrue("Request should pause right after initial check", enteredHook.await(5, TimeUnit.SECONDS))

            // Revoke authorization BEFORE permit registration
            policy.update(routingMode = ModelRoutingMode.LOCAL)
            revokedDone.countDown()

            val result = callJob.await()
            assertTrue("Expected failure after revocation, got $result", result is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (result as ModelResult.Failure).error.type)
            assertEquals("Zero HTTP requests may reach server", 0, server.hits.get())
            assertEquals("Zero permits leaked", 0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario B: Revoke after permit REGISTERED, BEFORE send
    // =========================================================================
    @Test
    fun scenarioB_revokeAfterPermitRegisteredBeforeSendProducesZeroHttpHits(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out) }.use { server ->
            val cfg = testConfig(server.baseUrl)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.CLOUD,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val permitRegistered = CountDownLatch(1)
            val revokedDone = CountDownLatch(1)
            val observedPermit = AtomicReference<com.paos.agent.core.CloudRequestPermit?>(null)
            val hooks = CloudDispatchTestHooks(
                onAfterPermitRegisteredBeforeSend = { permit ->
                    observedPermit.set(permit)
                    assertEquals(CloudRequestPermitState.REGISTERED, permit.state)
                    assertEquals(1, policy.activePermitCount())
                    permitRegistered.countDown()
                    assertTrue(revokedDone.await(5, TimeUnit.SECONDS))
                }
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-b" }, routingPolicy = policy, dispatchTestHooks = hooks)
            val guarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, testHooks = hooks)

            val callJob = async(Dispatchers.IO) { guarded.complete(sampleReq()) }
            assertTrue("Request must register permit before send", permitRegistered.await(5, TimeUnit.SECONDS))

            // Revoke while permit is REGISTERED
            policy.update(routingMode = ModelRoutingMode.LOCAL)
            assertEquals(CloudRequestPermitState.CANCELLED, observedPermit.get()?.state)
            assertEquals("Revocation must immediately evict registered permit", 0, policy.activePermitCount())
            revokedDone.countDown()

            val result = callJob.await()
            assertTrue(result is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (result as ModelResult.Failure).error.type)
            assertEquals("Permit cancelled before tryEnterNetworkSend MUST produce 0 HTTP hits", 0, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario C: Simultaneous tryEnterNetworkSend vs revocation barrier
    // =========================================================================
    @Test
    fun scenarioC_concurrentSendVsRevocationLinearizationBarrier(): Unit = runBlocking {
        TrapHttpServer { _, _, out ->
            // Short delay before responding so in-flight cancellation can interrupt cleanly
            Thread.sleep(60)
            writeOkJson(out)
        }.use { server ->
            val cfg = testConfig(server.baseUrl, timeoutMs = 4_000L)
            var revokedBeforeSendCount = 0
            var enteredInFlightThenCancelledCount = 0

            repeat(20) { iter ->
                val hitsBefore = server.hits.get()
                val policy = DefaultModelRoutingPolicy(
                    initialRoutingMode = ModelRoutingMode.CLOUD,
                    initialCloudProviderFingerprint = cfg.computeFingerprint(),
                    initialCredentialRevision = 1L
                )
                val barrier = CyclicBarrier(2)
                val enteredInFlight = AtomicBoolean(false)
                val hooks = CloudDispatchTestHooks(
                    onBeforeEnterNetworkSend = {
                        barrier.await(5, TimeUnit.SECONDS)
                    },
                    onAfterEnterNetworkSend = {
                        enteredInFlight.set(true)
                    }
                )
                val taskAuth = policy.createTaskAuthorization(taskRunId = "race-$iter", origin = ModelRequestOrigin.FOREGROUND_CHAT)
                val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-c" }, routingPolicy = policy, dispatchTestHooks = hooks)
                val guarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = taskAuth, testHooks = hooks)

                val sendJob = async(Dispatchers.IO) { guarded.complete(sampleReq("iter-$iter")) }
                val revokeJob = async(Dispatchers.IO) {
                    barrier.await(5, TimeUnit.SECONDS)
                    policy.update(routingMode = ModelRoutingMode.LOCAL)
                }

                val sendRes = sendJob.await()
                revokeJob.await()
                val hitsDelta = server.hits.get() - hitsBefore

                if (!enteredInFlight.get()) {
                    // Revocation won the linearization race -> MUST have ZERO HTTP hits!
                    revokedBeforeSendCount++
                    assertEquals("Iteration $iter: revocation linearized before send MUST produce 0 hits", 0, hitsDelta)
                    assertTrue(sendRes is ModelResult.Failure)
                    assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (sendRes as ModelResult.Failure).error.type)
                } else {
                    // Send won the linearization race -> at most 1 hit for this request, AND any follow-up request MUST get 0 hits!
                    enteredInFlightThenCancelledCount++
                    assertTrue("At most 1 HTTP hit for the in-flight request", hitsDelta <= 1)
                }

                // Follow-up request on the same task MUST ALWAYS be rejected with 0 additional hits!
                val hitsAfterFirst = server.hits.get()
                val followUp = guarded.complete(sampleReq("followup-$iter"))
                assertTrue(followUp is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (followUp as ModelResult.Failure).error.type)
                assertEquals(hitsAfterFirst, server.hits.get())
                assertEquals("Zero permit leaks after race iteration $iter", 0, policy.activePermitCount())
            }

            assertEquals(20, revokedBeforeSendCount + enteredInFlightThenCancelledCount)
        }
    }

    // =========================================================================
    // Section 7 — Scenario D: Mid-SSE streaming revocation
    // =========================================================================
    @Test
    fun scenarioD_midSseStreamRevocationStopsDeltasBlocksSubsequentTurnsAndNeverAutoResumes(): Unit = runBlocking {
        val chunk1Sent = CountDownLatch(1)
        val releaseChunk2 = CountDownLatch(1)
        TrapHttpServer { _, _, out ->
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.UTF_8)
            )
            out.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n".toByteArray())
            out.flush()
            chunk1Sent.countDown()
            releaseChunk2.await(5, TimeUnit.SECONDS)
            runCatching {
                out.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo-AFTER-REVOKE\"},\"finish_reason\":\"stop\"}]}\n\n".toByteArray())
                out.write("data: [DONE]\n\n".toByteArray())
                out.flush()
            }
        }.use { server ->
            val cfg = testConfig(server.baseUrl, streaming = true)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.CLOUD,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val taskAuth = policy.createTaskAuthorization(taskRunId = "sse-task", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-d" }, routingPolicy = policy)
            val guarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = taskAuth)

            val receivedDeltas = CopyOnWriteArrayList<String>()
            val gotFirstDelta = CountDownLatch(1)
            val streamJob = async(Dispatchers.IO) {
                guarded.completeStream(sampleReq("stream me")) { delta ->
                    receivedDeltas.add(delta)
                    gotFirstDelta.countDown()
                }
            }

            assertTrue(chunk1Sent.await(5, TimeUnit.SECONDS))
            assertTrue(gotFirstDelta.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("Hel"), receivedDeltas.toList())

            // Revoke authorization mid-SSE!
            policy.update(routingMode = ModelRoutingMode.LOCAL)
            releaseChunk2.countDown()

            val streamRes = streamJob.await()
            assertTrue("Mid-stream revocation must fail stream, got $streamRes", streamRes is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (streamRes as ModelResult.Failure).error.type)
            assertFalse("Post-revocation delta must never reach UI", receivedDeltas.any { it.contains("AFTER-REVOKE") })
            assertEquals(1, server.hits.get())
            assertEquals(0, policy.activePermitCount())

            // Even if user re-enables CLOUD, Turn 2 on the revoked task MUST stay blocked (0 extra hits)!
            policy.update(routingMode = ModelRoutingMode.CLOUD)
            val turn2 = guarded.completeStream(sampleReq("turn 2")) {}
            assertTrue(turn2 is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (turn2 as ModelResult.Failure).error.type)
            assertEquals("No Turn 2 HTTP call allowed on revoked task", 1, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario E: Mid-run privilege expansion (Scenarios A & B from Section 4.3)
    // =========================================================================
    @Test
    fun scenarioE_midRunPrivilegeExpansionDeniedForOldTaskAllowedForNewTask(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out) }.use { server ->
            val cfg = testConfig(server.baseUrl)
            val fp = cfg.computeFingerprint()
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.LOCAL,
                initialAllowCloudFallbackInLocalFirst = false,
                initialCloudProviderFingerprint = fp,
                initialCredentialRevision = 1L
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-e" }, routingPolicy = policy)

            // 1. Task created in strict LOCAL mode -> user later switches to CLOUD!
            val localTaskAuth = policy.createTaskAuthorization(taskRunId = "old-local-task", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            policy.update(routingMode = ModelRoutingMode.CLOUD)

            val oldLocalAsChat = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = localTaskAuth)
            val oldLocalAsFallback = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_FALLBACK, taskAuthorization = localTaskAuth)

            val res1 = oldLocalAsChat.complete(sampleReq("old local prompt"))
            val res2 = oldLocalAsFallback.complete(sampleReq("old local fallback"))
            assertTrue(res1 is ModelResult.Failure)
            assertTrue(res2 is ModelResult.Failure)
            assertEquals("Old LOCAL task MUST NOT retroactively upload to cloud", 0, server.hits.get())

            // 2. Task created in LOCAL_FIRST with fallback=false -> user later enables fallback=true!
            policy.update(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = false)
            val localFirstNoFallbackAuth = policy.createTaskAuthorization(taskRunId = "old-lf-task", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            policy.update(allowCloudFallbackInLocalFirst = true)

            val oldLfFallback = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_FALLBACK, taskAuthorization = localFirstNoFallbackAuth)
            val res3 = oldLfFallback.complete(sampleReq("old lf fallback"))
            assertTrue(res3 is ModelResult.Failure)
            assertTrue((res3 as ModelResult.Failure).error.message.contains("TASK_CREATED_WITHOUT_CLOUD_FALLBACK_AUTH"))
            assertEquals("Old LOCAL_FIRST(no-fallback) task MUST NOT gain retroactive fallback", 0, server.hits.get())

            // 3. Brand-new task created AFTER enabling fallback IS permitted!
            val freshTaskAuth = policy.createTaskAuthorization(taskRunId = "new-lf-task", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val freshFallback = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_FALLBACK, taskAuthorization = freshTaskAuth)
            val res4 = freshFallback.complete(sampleReq("fresh allowed prompt"))
            assertTrue("New task created under authorized mode must succeed, got $res4", res4 is ModelResult.Success)
            assertEquals(1, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario F: Revoke then re-enable NEVER resurrects old task
    // =========================================================================
    @Test
    fun scenarioF_revokeThenReenableNeverResurrectsOldTask(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out) }.use { server ->
            val cfg = testConfig(server.baseUrl)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.LOCAL_FIRST,
                initialAllowCloudFallbackInLocalFirst = true,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-f" }, routingPolicy = policy)
            val oldTask = policy.createTaskAuthorization(taskRunId = "sticky-revoke-task", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val oldProvider = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_FALLBACK, taskAuthorization = oldTask)

            // Turn 1 succeeds while authorized
            assertTrue(oldProvider.complete(sampleReq("turn 1")) is ModelResult.Success)
            assertEquals(1, server.hits.get())

            // User revokes fallback, then re-enables fallback!
            policy.update(allowCloudFallbackInLocalFirst = false)
            oldTask.markRevoked("LOCAL_FIRST_CLOUD_FALLBACK_NOT_AUTHORIZED")
            policy.update(allowCloudFallbackInLocalFirst = true)

            // Old task MUST stay permanently denied even though live policy allows fallback again!
            val resAfterReenable = oldProvider.complete(sampleReq("turn 2 should stay blocked"))
            assertTrue(resAfterReenable is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (resAfterReenable as ModelResult.Failure).error.type)
            assertTrue(resAfterReenable.error.message.contains("TASK_CLOUD_AUTH_PERMANENTLY_REVOKED"))
            assertEquals("Revoked old task must NOT resume after re-enable", 1, server.hits.get())

            // Brand-new task works cleanly
            val newTask = policy.createTaskAuthorization(taskRunId = "new-task-after-reenable", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val newProvider = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_FALLBACK, taskAuthorization = newTask)
            assertTrue(newProvider.complete(sampleReq("fresh turn")) is ModelResult.Success)
            assertEquals(2, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 5 & Section 7 — Scenario G: API Key rotation/clear, Model ID & Base URL mutation
    // =========================================================================
    private class InMemorySecretStore : KeystoreSecretStore(context = null) {
        private val lock = Any()
        private var key: String? = null
        private var boundUrl: String? = null
        private val rev = AtomicLong(0L)
        private val stateRef = AtomicReference(com.paos.agent.core.CredentialStoreState.UNAVAILABLE)

        override fun credentialRevision(): Long = rev.get()
        override fun credentialState(): com.paos.agent.core.CredentialStoreState = stateRef.get()
        override fun markPersistenceUncertain(): Long = synchronized(lock) {
            stateRef.set(com.paos.agent.core.CredentialStoreState.PERSISTENCE_UNCERTAIN)
            rev.incrementAndGet()
        }
        override fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean = synchronized(lock) {
            key = apiKey.trim()
            boundUrl = com.paos.model.openai.EndpointUrlNormalizer.normalize(boundBaseUrl)
            rev.incrementAndGet()
            stateRef.set(com.paos.agent.core.CredentialStoreState.READY)
            true
        }
        override fun readCredentialSnapshot(baseUrl: String): com.paos.agent.core.BoundCredentialSnapshot? = synchronized(lock) {
            if (stateRef.get() != com.paos.agent.core.CredentialStoreState.READY) return null
            val norm = com.paos.model.openai.EndpointUrlNormalizer.normalize(baseUrl)
            val k = key ?: return null
            if (boundUrl != norm) return null
            com.paos.agent.core.BoundCredentialSnapshot(k, norm, rev.get())
        }
        override fun readCredentialSnapshotForRevision(baseUrl: String, expectedRevision: Long): com.paos.agent.core.BoundCredentialSnapshot? = synchronized(lock) {
            if (stateRef.get() != com.paos.agent.core.CredentialStoreState.READY) return null
            if (rev.get() != expectedRevision) return null
            readCredentialSnapshot(baseUrl)?.takeIf { it.credentialRevision == expectedRevision }
        }
        override fun getApiKeyForBaseUrl(baseUrl: String): String? = readCredentialSnapshot(baseUrl)?.apiKey
        override fun hasApiKeyBoundTo(baseUrl: String): Boolean = readCredentialSnapshot(baseUrl) != null
        override fun clearApiKey(): Boolean = synchronized(lock) {
            key = null
            boundUrl = null
            rev.incrementAndGet()
            stateRef.set(com.paos.agent.core.CredentialStoreState.UNAVAILABLE)
            true
        }
    }

    @Test
    fun scenarioG_apiKeyRotationClearAndProviderEndpointMutationsInvalidateOldTask(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out) }.use { server ->
            val secrets = InMemorySecretStore()
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val store = ModelConfigStore(context = null, secretStore = secrets, routingPolicy = policy)

            val cfg1 = testConfig(server.baseUrl)
            assertTrue(store.saveConfig(cfg1, newApiKey = "sk-secret-key-v1-DO-NOT-LEAK").isSuccess)
            assertEquals(1L, store.state.value.credentialRevision)
            assertEquals(1L, policy.currentCredentialRevision())

            val task1 = policy.createTaskAuthorization(taskRunId = "cred-task-1", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            // Verify API key is NEVER embedded in TaskAuthorizationContext!
            assertFalse("API key must never appear in TaskAuthorizationContext", task1.context.toString().contains("sk-secret-key"))

            val provider1 = requireNotNull(
                store.buildProvider(origin = ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task1)
            )
            assertTrue(provider1.complete(sampleReq("before key rotation")) is ModelResult.Success)
            assertEquals(1, server.hits.get())
            assertEquals("Bearer sk-secret-key-v1-DO-NOT-LEAK", server.receivedAuthHeaders.last())

            // 1. Rotate ONLY the API key (identical providerName, baseUrl, modelId -> identical providerFingerprint!)
            val fpBefore = cfg1.computeFingerprint()
            assertTrue(store.saveConfig(cfg1, newApiKey = "sk-secret-key-v2-ROTATED").isSuccess)
            assertEquals(fpBefore, store.state.value.config?.computeFingerprint())
            assertEquals(2L, store.state.value.credentialRevision)
            assertEquals(2L, policy.currentCredentialRevision())

            // Old task MUST immediately fail with CLOUD_CREDENTIAL_CHANGED and NEVER send rotated key!
            val afterRotate = provider1.complete(sampleReq("old task after key rotation"))
            assertTrue(afterRotate is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (afterRotate as ModelResult.Failure).error.type)
            assertTrue(afterRotate.error.message.contains("CLOUD_CREDENTIAL_CHANGED"))
            assertEquals("Old task must not make HTTP request after API key rotation", 1, server.hits.get())
            assertFalse("Rotated key must never be sent by old task", server.receivedAuthHeaders.any { it.contains("v2-ROTATED") })

            // New task uses rotated key cleanly
            val task2 = policy.createTaskAuthorization(taskRunId = "cred-task-2", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val provider2 = requireNotNull(store.buildProvider(origin = ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task2))
            assertTrue(provider2.complete(sampleReq("new task with v2 key")) is ModelResult.Success)
            assertEquals(2, server.hits.get())
            assertEquals("Bearer sk-secret-key-v2-ROTATED", server.receivedAuthHeaders.last())

            // 2. Clear API key -> increments credentialRevision & invalidates task2!
            store.clearApiKey()
            assertEquals(3L, policy.currentCredentialRevision())
            val afterClear = provider2.complete(sampleReq("after clear key"))
            assertTrue(afterClear is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (afterClear as ModelResult.Failure).error.type)
            assertEquals(2, server.hits.get())

            // 3. Re-save key, start task3, then switch Model ID -> invalidates task3!
            assertTrue(store.saveConfig(cfg1, newApiKey = "sk-secret-key-v3").isSuccess)
            val task3 = policy.createTaskAuthorization(taskRunId = "cred-task-3", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val provider3 = requireNotNull(store.buildProvider(origin = ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task3))
            assertTrue(store.saveConfig(cfg1.copy(modelId = "gpt-different-model"), newApiKey = null).isSuccess)
            val afterModelSwitch = provider3.complete(sampleReq("after model switch"))
            assertTrue(afterModelSwitch is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (afterModelSwitch as ModelResult.Failure).error.type)
            assertTrue(afterModelSwitch.error.message.contains("CLOUD_PROVIDER_IDENTITY_CHANGED"))
            assertEquals(2, server.hits.get())

            // 4a. Switch Base URL / Endpoint WITHOUT a new key -> fails safely, clears old API key & invalidates task4!
            val task4 = policy.createTaskAuthorization(taskRunId = "cred-task-4", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val provider4 = requireNotNull(store.buildProvider(origin = ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task4))
            val endpointWithoutKey = store.saveConfig(
                cfg1.copy(modelId = "gpt-different-model", baseUrl = "${server.baseUrl}/alt"),
                newApiKey = null
            )
            assertTrue("Endpoint change without new key must refuse silent key reuse", endpointWithoutKey.isFailure)
            assertFalse("Endpoint change without new key must clear old API key", store.state.value.hasBoundApiKey)
            val afterEndpointSwitch = provider4.complete(sampleReq("after endpoint switch"))
            assertTrue(afterEndpointSwitch is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (afterEndpointSwitch as ModelResult.Failure).error.type)
            assertEquals(2, server.hits.get())

            // 4b. Switch Base URL / Endpoint WITH a new key -> succeeds for new endpoint, invalidates prior task5!
            assertTrue(store.saveConfig(cfg1, newApiKey = "sk-secret-key-v4").isSuccess)
            val task5 = policy.createTaskAuthorization(taskRunId = "cred-task-5", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val provider5 = requireNotNull(store.buildProvider(origin = ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task5))
            assertTrue(
                store.saveConfig(
                    cfg1.copy(baseUrl = "${server.baseUrl}/alt2"),
                    newApiKey = "sk-secret-key-v5-alt2"
                ).isSuccess
            )
            val afterEndpointWithKey = provider5.complete(sampleReq("after endpoint switch with key"))
            assertTrue(afterEndpointWithKey is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (afterEndpointWithKey as ModelResult.Failure).error.type)
            assertEquals(2, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario H: Multi-task permit isolation
    // =========================================================================
    @Test
    fun scenarioH_multiTaskIsolationCancellingOneTaskDoesNotCancelAnother(): Unit = runBlocking {
        TrapHttpServer { _, _, out -> writeOkJson(out, "ISOLATED_OK") }.use { server ->
            val cfg = testConfig(server.baseUrl)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.CLOUD,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val bothRegistered = CountDownLatch(2)
            val releaseBoth = CountDownLatch(1)
            val hooks = CloudDispatchTestHooks(
                onAfterPermitRegisteredBeforeSend = {
                    bothRegistered.countDown()
                    assertTrue(releaseBoth.await(5, TimeUnit.SECONDS))
                }
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-h" }, routingPolicy = policy, dispatchTestHooks = hooks)
            val authA = policy.createTaskAuthorization(taskRunId = "task-alpha", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val authB = policy.createTaskAuthorization(taskRunId = "task-beta", origin = ModelRequestOrigin.FOREGROUND_CHAT)
            val provA = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = authA, testHooks = hooks)
            val provB = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = authB, testHooks = hooks)

            val jobA = async(Dispatchers.IO) { provA.complete(sampleReq("alpha")) }
            val jobB = async(Dispatchers.IO) { provB.complete(sampleReq("beta")) }

            assertTrue("Both tasks must register permits", bothRegistered.await(5, TimeUnit.SECONDS))
            assertEquals(2, policy.activePermitCount())

            // Cancel ONLY task-alpha!
            policy.cancelPermitsForTask("task-alpha", "USER_CANCELLED_ALPHA")
            assertEquals("Only task-beta permit should remain active", 1, policy.activePermitCount())
            releaseBoth.countDown()

            val resA = jobA.await()
            val resB = jobB.await()
            assertTrue("task-alpha must fail with AUTHORIZATION_REVOKED", resA is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (resA as ModelResult.Failure).error.type)
            assertTrue("task-beta must NOT be affected by task-alpha cancellation, got $resB", resB is ModelResult.Success)
            assertEquals("Exactly 1 HTTP hit (from task-beta only)", 1, server.hits.get())
            assertEquals(0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 7 — Scenario I: Zero permit leaks across all exit paths
    // =========================================================================
    @Test
    fun scenarioI_zeroPermitLeaksAcrossAllExitPaths(): Unit = runBlocking {
        val mode = AtomicReference("OK")
        val slowEntered = CountDownLatch(1)
        val slowRelease = CountDownLatch(1)
        TrapHttpServer { _, _, out ->
            when (mode.get()) {
                "OK" -> writeOkJson(out)
                "ERR500" -> {
                    val body = """{"error":{"message":"server boom"}}"""
                    out.write("HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                    out.flush()
                }
                "STALL" -> {
                    slowEntered.countDown()
                    slowRelease.await(5, TimeUnit.SECONDS)
                }
            }
        }.use { server ->
            val cfg = testConfig(server.baseUrl, timeoutMs = 600L)
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.CLOUD,
                initialCloudProviderFingerprint = cfg.computeFingerprint(),
                initialCredentialRevision = 1L
            )
            val raw = OpenAiCompatibleModelProvider(cfg, apiKeyProvider = { "sk-sec7-i" }, routingPolicy = policy)
            val guarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.FOREGROUND_CHAT)

            // 1. Normal completion
            assertTrue(guarded.complete(sampleReq("ok")) is ModelResult.Success)
            assertEquals(0, policy.activePermitCount())

            // 2. HTTP 500 error
            mode.set("ERR500")
            assertTrue(guarded.complete(sampleReq("err500")) is ModelResult.Failure)
            assertEquals(0, policy.activePermitCount())

            // 3. Socket timeout
            mode.set("STALL")
            val timeoutRes = guarded.complete(sampleReq("timeout"))
            assertTrue(timeoutRes is ModelResult.Failure)
            assertEquals(0, policy.activePermitCount())

            // 4. Coroutine cancellation mid-request
            val cancelJob = launch(Dispatchers.IO) {
                guarded.complete(sampleReq("cancel-me"))
            }
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS))
            cancelJob.cancelAndJoin()
            assertEquals("Coroutine cancellation must release permit", 0, policy.activePermitCount())
            slowRelease.countDown()

            // 5. Connection test (Stage 1 + Stage 3 -> 2 separate permits, both released!)
            mode.set("OK")
            val connGuarded = PolicyEnforcingCloudModelProvider(raw, policy, ModelRequestOrigin.CONNECTION_TEST)
            val report = connGuarded.testConnection()
            assertTrue(report.networkReachable && report.authValid)
            assertEquals("Both Stage 1 and Stage 3 permits must be released", 0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // Section 6.3 — All 10 Model File Import Crash-Recovery & Consistency Tests
    // =========================================================================
    private class TestLocalSettingsStore(
        initialConfig: LocalModelConfig = LocalModelConfig()
    ) : LocalModelSettingsStore(context = null) {
        var config: LocalModelConfig = initialConfig
        var metadata: LocalModelMetadata? = null
        var failNextMetadataCommit: Boolean = false

        override fun loadConfig(): LocalModelConfig = config
        override fun saveConfig(config: LocalModelConfig): Boolean {
            this.config = config
            return true
        }
        override fun loadMetadata(): LocalModelMetadata? = metadata
        override fun saveMetadata(metadata: LocalModelMetadata?): Boolean {
            if (failNextMetadataCommit) {
                failNextMetadataCommit = false
                return false
            }
            this.metadata = metadata
            return true
        }
    }

    private class MinimalFakeEngine : LocalInferenceEngine {
        override val backendDisplayName: String = "FakeEngine"
        private val loaded = AtomicBoolean(false)
        val loadedFiles = CopyOnWriteArrayList<String>()
        override val isLoaded: Boolean get() = loaded.get()
        override suspend fun load(modelFile: File, cacheDir: File, backend: LocalInferenceBackend, maxContextTokens: Int): Long {
            loadedFiles.add(modelFile.name)
            loaded.set(true)
            return 5L
        }
        override suspend fun generate(
            systemPrompt: String?,
            userPrompt: String,
            maxOutputTokens: Int,
            temperature: Double,
            generationId: Long,
            onTokenDelta: (String) -> Unit
        ): LocalGenerationResult = LocalGenerationResult("OK", 1L, 1, 10.0, 5, 1, null, null, null, 2L)
        override fun cancelActiveGeneration(expectedGenerationId: Long?) = Unit
        override suspend fun unload() { loaded.set(false) }
    }

    private fun writeLiteRtModel(dir: File, name: String, fill: Byte, sizeBytes: Int = 2048): File {
        val f = File(dir, name)
        val bytes = ByteArray(sizeBytes) { fill }
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        f.writeBytes(bytes)
        return f
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    @Test
    fun crashRecovery_allTenModelImportWindowsAndLegacyBackupUpgrade(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("paos_p372_crash_recovery").toFile()
        try {
            val modelsDir = File(tempRoot, "models")
            val cacheDir = File(tempRoot, "cache")
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val store = TestLocalSettingsStore()
            var fakeFreeDisk = 512L * 1024L * 1024L

            fun newManager(engine: LocalInferenceEngine = MinimalFakeEngine()): LocalModelManager = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = engine,
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir,
                availableDiskBytesProvider = { fakeFreeDisk },
                lowMemoryProvider = { false },
                pssMbProvider = { 80 }
            )

            // Same display filename ("qwen.litertlm") AND EXACT SAME SIZE (2048 bytes), DIFFERENT SHA-256!
            val dirA = File(srcDir, "a").apply { mkdirs() }
            val dirB = File(srcDir, "b").apply { mkdirs() }
            val modelA = writeLiteRtModel(dirA, "qwen.litertlm", fill = 0x11, sizeBytes = 2048)
            val modelB = writeLiteRtModel(dirB, "qwen.litertlm", fill = 0x22, sizeBytes = 2048)
            val shaA = sha256(modelA)
            val shaB = sha256(modelB)
            assertNotEquals(shaA, shaB)

            // Baseline install Model A
            val mgr0 = newManager()
            assertTrue(mgr0.importFromLocalFile(modelA, expectedSha256Hex = shaA).success)
            val fileAName = mgr0.status.value.metadata!!.fileName
            assertEquals(shaA, mgr0.status.value.metadata!!.sha256Hex)
            assertTrue(mgr0.loadModel().success)

            // Case 1: Crash DURING_STAGING_WRITE -> cold restart -> .importing deleted, Model A intact & loadable!
            val mgr1 = newManager()
            mgr1.importCrashHookForTests = { stage ->
                if (stage == ImportTxStage.DURING_STAGING_WRITE) throw SimulatedImportCrashError(stage)
            }
            var crashed1 = false
            try { mgr1.importFromLocalFile(modelB, expectedSha256Hex = shaB) } catch (_: SimulatedImportCrashError) { crashed1 = true }
            assertTrue(crashed1)
            assertTrue("Staging .importing file exists right at crash", modelsDir.listFiles()!!.any { it.name.endsWith(".importing") })
            val afterRestart1 = newManager()
            assertFalse(modelsDir.listFiles()!!.any { it.name.endsWith(".importing") })
            assertEquals(LocalModelState.INSTALLED, afterRestart1.status.value.state)
            assertEquals(shaA, afterRestart1.status.value.metadata?.sha256Hex)
            assertTrue(afterRestart1.loadModel().success)

            // Case 2: Crash AFTER_VALIDATION_BEFORE_RENAME -> cold restart -> .importing deleted, Model A intact!
            val mgr2 = newManager()
            mgr2.importCrashHookForTests = { stage ->
                if (stage == ImportTxStage.AFTER_VALIDATION_BEFORE_RENAME) throw SimulatedImportCrashError(stage)
            }
            var crashed2 = false
            try { mgr2.importFromLocalFile(modelB, expectedSha256Hex = shaB) } catch (_: SimulatedImportCrashError) { crashed2 = true }
            assertTrue(crashed2)
            val afterRestart2 = newManager()
            assertEquals(listOf(fileAName), modelsDir.listFiles()!!.map { it.name })
            assertEquals(shaA, afterRestart2.status.value.metadata?.sha256Hex)
            assertTrue(afterRestart2.loadModel().success)

            // Case 3 & Case 8 (same size, different SHA-256): Crash AFTER_RENAME_BEFORE_METADATA_COMMIT!
            // Both immutable fileA and uncommitted immutable fileB exist on disk while metadata still points to A!
            val mgr3 = newManager()
            mgr3.importCrashHookForTests = { stage ->
                if (stage == ImportTxStage.AFTER_RENAME_BEFORE_METADATA_COMMIT) throw SimulatedImportCrashError(stage)
            }
            var crashed3 = false
            try { mgr3.importFromLocalFile(modelB, expectedSha256Hex = shaB) } catch (_: SimulatedImportCrashError) { crashed3 = true }
            assertTrue(crashed3)
            assertEquals("Both old and uncommitted immutable files exist right at crash", 2, modelsDir.listFiles()!!.size)
            val afterRestart3 = newManager()
            assertEquals("Uncommitted immutable file B must be deleted on startup", listOf(fileAName), modelsDir.listFiles()!!.map { it.name })
            assertEquals(LocalModelState.INSTALLED, afterRestart3.status.value.state)
            assertEquals(shaA, afterRestart3.status.value.metadata?.sha256Hex)
            assertEquals(shaA, sha256(File(modelsDir, fileAName)))
            assertTrue(afterRestart3.loadModel().success)

            // Case 5: Metadata commit returns false -> uncommitted immutable B deleted immediately, A preserved!
            store.failNextMetadataCommit = true
            val commitFail = afterRestart3.importFromLocalFile(modelB, expectedSha256Hex = shaB)
            assertFalse(commitFail.success)
            assertTrue(commitFail.keptPreviousModel)
            assertEquals(listOf(fileAName), modelsDir.listFiles()!!.map { it.name })
            assertEquals(shaA, afterRestart3.status.value.metadata?.sha256Hex)

            // Case 6: Insufficient disk space -> fails cleanly, Model A preserved!
            fakeFreeDisk = 1024L
            val lowDisk = afterRestart3.importFromLocalFile(modelB, expectedSha256Hex = shaB)
            assertFalse(lowDisk.success)
            assertTrue(lowDisk.keptPreviousModel)
            assertEquals(shaA, afterRestart3.status.value.metadata?.sha256Hex)
            fakeFreeDisk = 512L * 1024L * 1024L

            // Case 9: Import coroutine cancellation mid-stream -> .importing cleaned, Model A intact!
            val startedRead = CountDownLatch(1)
            val slowStream = object : InputStream() {
                private val data = modelB.readBytes()
                private var pos = 0
                override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos == 0) {
                        val first = minOf(len, 256)
                        System.arraycopy(data, 0, b, off, first)
                        pos += first
                        startedRead.countDown()
                        return first
                    }
                    Thread.sleep(200)
                    return if (pos < data.size) {
                        val n = minOf(len, data.size - pos)
                        System.arraycopy(data, pos, b, off, n)
                        pos += n
                        n
                    } else -1
                }
            }
            val cancelImportJob = launch(Dispatchers.IO) {
                try {
                    afterRestart3.importFromStream("qwen.litertlm", "litertlm", 2048L, shaB, slowStream)
                } catch (_: CancellationException) {
                    // Expected
                }
            }
            assertTrue(startedRead.await(5, TimeUnit.SECONDS))
            cancelImportJob.cancelAndJoin()
            assertEquals(listOf(fileAName), modelsDir.listFiles()!!.map { it.name })
            assertEquals(shaA, afterRestart3.status.value.metadata?.sha256Hex)

            // Case 4 & Case 7 (same display filename -> unique immutable filename):
            // Crash AFTER_METADATA_COMMIT_BEFORE_CLEANUP! Both A and B exist on disk, metadata points to B!
            val mgr4 = newManager()
            mgr4.importCrashHookForTests = { stage ->
                if (stage == ImportTxStage.AFTER_METADATA_COMMIT_BEFORE_CLEANUP) throw SimulatedImportCrashError(stage)
            }
            var crashed4 = false
            try { mgr4.importFromLocalFile(modelB, expectedSha256Hex = shaB) } catch (_: SimulatedImportCrashError) { crashed4 = true }
            assertTrue(crashed4)
            assertEquals("Both old A and newly committed B exist right at crash", 2, modelsDir.listFiles()!!.size)
            val fileBName = store.metadata!!.fileName
            assertNotEquals("Same display filename must produce distinct immutable filename", fileAName, fileBName)
            val afterRestart4 = newManager()
            assertEquals("Obsolete Model A must be cleaned up on startup; committed B retained", listOf(fileBName), modelsDir.listFiles()!!.map { it.name })
            assertEquals(LocalModelState.INSTALLED, afterRestart4.status.value.state)
            assertEquals(shaB, afterRestart4.status.value.metadata?.sha256Hex)
            assertEquals(shaB, sha256(File(modelsDir, fileBName)))
            assertTrue(afterRestart4.loadModel().success)

            // Case 10a: Legacy v0.4.7.1 upgrade crash where SAME-SIZE uncommitted Model A overwrote target
            //           and committed Model B sits in `.backup` (the exact P2 crash window fixed in Phase 3.7.2!)
            val legacyName = "legacy_same_name.litertlm"
            modelsDir.listFiles()?.forEach { it.delete() }
            store.metadata = LocalModelMetadata(
                modelId = "local:qwen:${shaB.take(16)}",
                displayName = "Qwen2.5-1.5B-Instruct",
                fileName = legacyName,
                format = "litertlm",
                sizeBytes = 2048L,
                sha256Prefix = shaB.take(16),
                importedAtEpochMs = System.currentTimeMillis(),
                sha256Hex = shaB,
                verificationLevel = LocalModelVerificationLevel.EXPECTED_SHA256_MATCHED
            )
            // Uncommitted same-size Model A at target, committed Model B at target.backup + stray .importing!
            File(modelsDir, legacyName).writeBytes(modelA.readBytes())
            File(modelsDir, "$legacyName.backup").writeBytes(modelB.readBytes())
            File(modelsDir, "legacy.importing").writeText("half")

            val afterLegacyRecovery = newManager()
            assertEquals(LocalModelState.INSTALLED, afterLegacyRecovery.status.value.state)
            assertEquals("Legacy .backup with matching SHA-B MUST replace same-size uncommitted target SHA-A!", shaB, sha256(File(modelsDir, legacyName)))
            assertFalse(File(modelsDir, "$legacyName.backup").exists())
            assertFalse(File(modelsDir, "legacy.importing").exists())
            assertTrue(afterLegacyRecovery.loadModel().success)

            // Case 10b: Unprovable consistency (target corrupted with same size, wrong SHA-256, no valid backup)
            //           -> MUST mark FAILED with explicit consistency error and REFUSE to load!
            File(modelsDir, legacyName).writeBytes(modelA.readBytes()) // Wrong SHA for committed shaB!
            val brokenEngine = MinimalFakeEngine()
            val afterCorrupt = newManager(brokenEngine)
            assertEquals(LocalModelState.FAILED, afterCorrupt.status.value.state)
            assertNotNull(afterCorrupt.status.value.errorMessage)
            assertTrue(afterCorrupt.status.value.errorMessage!!.contains("consistency", ignoreCase = true))
            val refuseLoad = afterCorrupt.loadModel()
            assertFalse("Must refuse to load file that fails consistency verification", refuseLoad.success)
            assertTrue("Engine load must NEVER be invoked on unverified file", brokenEngine.loadedFiles.isEmpty())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
