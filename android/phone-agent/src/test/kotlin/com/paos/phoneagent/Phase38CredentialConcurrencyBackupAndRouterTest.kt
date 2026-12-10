package com.paos.phoneagent

import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.HybridModelRouter
import com.paos.agent.core.ModelAvailabilityState
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RoutingContext
import com.paos.agent.core.TaskComplexity
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalGenerationResult
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalInferenceEngine
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelMetadata
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.localmodel.LocalModelVerificationLevel
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 3.8 P0 Security & Regression Tests:
 * - Section 3.1: All 6 API Key + Credential Revision concurrency barrier scenarios against a REAL HTTP Trap Server.
 * - Section 3.3: Verified legacy `.backup` retention on rename failure & metadata commit failure state consistency.
 * - Section 11: HybridModelRouter read-query fix ("我今天下午有什么安排吗？") while preserving all write/delete guards.
 */
class Phase38CredentialConcurrencyBackupAndRouterTest {

    private class TrapServer : AutoCloseable {
        val hits = AtomicInteger(0)
        val authHeaders = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

        init {
            pool.execute {
                while (running.get()) {
                    val c = try { socket.accept() } catch (_: Exception) { break }
                    pool.execute {
                        c.use { s ->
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
                                val hdrStr = hdr.toString(Charsets.UTF_8.name())
                                val len = Regex("(?im)^Content-Length:\\s*(\\d+)").find(hdrStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                                val buf = ByteArray(len)
                                var r = 0
                                while (r < len) {
                                    val n = input.read(buf, r, len - r)
                                    if (n <= 0) break
                                    r += n
                                }
                                Regex("(?im)^Authorization:\\s*(.+)$").find(hdrStr)?.groupValues?.get(1)?.trim()
                                    ?.let { authHeaders.add(it) }
                                hits.incrementAndGet()
                                val body = """{"id":"c1","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""
                                val bytes = body.toByteArray(Charsets.UTF_8)
                                s.getOutputStream().write(
                                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()
                                )
                                s.getOutputStream().write(bytes)
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
            pool.shutdownNow()
        }
    }

    private class ControllableSecretStore : KeystoreSecretStore(context = null) {
        private val lock = Any()
        private var key: String? = null
        private var boundUrl: String? = null
        private val rev = AtomicLong(0L)
        private val stateRef = java.util.concurrent.atomic.AtomicReference(com.paos.agent.core.CredentialStoreState.UNAVAILABLE)
        @Volatile var failNextSave: Boolean = false

        override fun credentialRevision(): Long = rev.get()
        override fun credentialState(): com.paos.agent.core.CredentialStoreState = stateRef.get()
        override fun markPersistenceUncertain(): Long = synchronized(lock) {
            stateRef.set(com.paos.agent.core.CredentialStoreState.PERSISTENCE_UNCERTAIN)
            rev.incrementAndGet()
        }
        override fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean = synchronized(lock) {
            if (failNextSave) {
                failNextSave = false
                rev.incrementAndGet()
                stateRef.set(com.paos.agent.core.CredentialStoreState.PERSISTENCE_UNCERTAIN)
                return false
            }
            key = apiKey.trim()
            boundUrl = EndpointUrlNormalizer.normalize(boundBaseUrl)
            rev.incrementAndGet()
            stateRef.set(com.paos.agent.core.CredentialStoreState.READY)
            true
        }
        override fun readCredentialSnapshot(baseUrl: String): BoundCredentialSnapshot? = synchronized(lock) {
            if (stateRef.get() != com.paos.agent.core.CredentialStoreState.READY) return null
            val norm = EndpointUrlNormalizer.normalize(baseUrl)
            val k = key ?: return null
            if (boundUrl != norm) return null
            BoundCredentialSnapshot(k, norm, rev.get())
        }
        override fun readCredentialSnapshotForRevision(baseUrl: String, expectedRevision: Long): BoundCredentialSnapshot? = synchronized(lock) {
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

    private fun req(text: String) = ModelRequest(messages = listOf(ModelMessage(ChatRole.USER, text)), tools = emptyList())

    // =========================================================================
    // Section 3.1: All 6 API Key + Credential Revision Concurrency Barrier Tests
    // =========================================================================
    @Test
    fun section31_allSixApiKeyCredentialConcurrencyScenariosAgainstRealHttpTrapServer(): Unit = runBlocking {
        TrapServer().use { server ->
            val secrets = ControllableSecretStore()
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val store = ModelConfigStore(context = null, secretStore = secrets, routingPolicy = policy)
            val cfg = ModelProviderConfig(
                providerName = "TrapCloud38",
                baseUrl = server.baseUrl,
                modelId = "gpt-p38",
                timeoutMs = 8_000L,
                maxOutputTokens = 64,
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            assertTrue(store.saveConfig(cfg, "sk-p38-key-v1-OLD").isSuccess)
            assertFalse(
                "BoundCredentialSnapshot.toString must redact secret key",
                secrets.readCredentialSnapshot(cfg.normalizedBaseUrl()).toString().contains("sk-p38-key-v1")
            )

            // Scenario 1: Rotation happens AFTER checking policy revision, BEFORE reading API key!
            run {
                val pausedBeforeRead = CountDownLatch(1)
                val rotationDone = CountDownLatch(1)
                val hooks = CloudDispatchTestHooks(
                    onBeforeReadCredentialSnapshot = {
                        pausedBeforeRead.countDown()
                        assertTrue(rotationDone.await(5, TimeUnit.SECONDS))
                    }
                )
                val task1 = policy.createTaskAuthorization("s31-t1", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov1 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task1, dispatchTestHooks = hooks))
                val callJob = async(Dispatchers.IO) { prov1.complete(req("race-before-key-read")) }
                assertTrue(pausedBeforeRead.await(5, TimeUnit.SECONDS))

                // Rotate to v2 while task1 is paused right before reading API key!
                assertTrue(store.saveConfig(cfg, "sk-p38-key-v2-NEW").isSuccess)
                rotationDone.countDown()

                val res1 = callJob.await()
                assertTrue("Old task must fail when key rotated before read, got $res1", res1 is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (res1 as ModelResult.Failure).error.type)
                assertEquals("Zero HTTP hits allowed", 0, server.hits.get())
                assertTrue("New key must NEVER be sent by old task", server.authHeaders.none { it.contains("v2-NEW") })
                assertEquals(0, policy.activePermitCount())
            }

            // Scenario 2: API key persisted on disk, PAUSED BEFORE routingPolicy.update() runs -> old task attempts send!
            run {
                val keySavedBeforePolicy = CountDownLatch(1)
                val oldSendFinished = CountDownLatch(1)
                val task2 = policy.createTaskAuthorization("s31-t2", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov2 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task2))

                store.onAfterKeySavedBeforePolicyUpdateForTests = {
                    keySavedBeforePolicy.countDown()
                    assertTrue(oldSendFinished.await(5, TimeUnit.SECONDS))
                }
                val rotateJob = async(Dispatchers.IO) { store.saveConfig(cfg, "sk-p38-key-v3-HALFWAY") }
                assertTrue(keySavedBeforePolicy.await(5, TimeUnit.SECONDS))

                // At this exact instant: key v3 IS saved in KeystoreSecretStore (rev=3), policy.update has NOT run yet!
                val res2 = prov2.complete(req("send-before-policy-update"))
                oldSendFinished.countDown()
                assertTrue(rotateJob.await().isSuccess)
                store.onAfterKeySavedBeforePolicyUpdateForTests = null

                assertTrue("Old task must fail even before policy.update runs, got $res2", res2 is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (res2 as ModelResult.Failure).error.type)
                assertEquals("Zero HTTP hits allowed in half-updated window", 0, server.hits.get())
                assertEquals(0, policy.activePermitCount())
            }

            // Scenario 3: Old task already REGISTERED permit (and already read key v3!) -> meets credential rotation before send!
            run {
                val registeredLatch = CountDownLatch(1)
                val rotatedLatch = CountDownLatch(1)
                val hooks = CloudDispatchTestHooks(
                    onAfterPermitRegisteredBeforeSend = {
                        registeredLatch.countDown()
                        assertTrue(rotatedLatch.await(5, TimeUnit.SECONDS))
                    }
                )
                val task3 = policy.createTaskAuthorization("s31-t3", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov3 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task3, dispatchTestHooks = hooks))
                val callJob = async(Dispatchers.IO) { prov3.complete(req("registered-then-rotated")) }
                assertTrue(registeredLatch.await(5, TimeUnit.SECONDS))
                assertEquals(1, policy.activePermitCount())

                assertTrue(store.saveConfig(cfg, "sk-p38-key-v4-ROTATED").isSuccess)
                assertEquals("Rotation must cancel registered old permit immediately", 0, policy.activePermitCount())
                rotatedLatch.countDown()

                val res3 = callJob.await()
                assertTrue(res3 is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (res3 as ModelResult.Failure).error.type)
                assertEquals("Zero HTTP hits allowed after registered permit cancelled", 0, server.hits.get())
                assertEquals(0, policy.activePermitCount())
            }

            // Scenario 4: Credential persistence failure -> fails closed, cancels active permits, rev unchanged!
            run {
                val revBefore = secrets.credentialRevision()
                val registeredLatch = CountDownLatch(1)
                val failDoneLatch = CountDownLatch(1)
                val hooks = CloudDispatchTestHooks(
                    onAfterPermitRegisteredBeforeSend = {
                        registeredLatch.countDown()
                        assertTrue(failDoneLatch.await(5, TimeUnit.SECONDS))
                    }
                )
                val task4 = policy.createTaskAuthorization("s31-t4", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov4 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task4, dispatchTestHooks = hooks))
                val callJob = async(Dispatchers.IO) { prov4.complete(req("persist-fail-case")) }
                assertTrue(registeredLatch.await(5, TimeUnit.SECONDS))

                secrets.failNextSave = true
                val saveFailure = store.saveConfig(cfg, "sk-p38-key-v5-FAIL")
                assertTrue("Persistence failure must return Result.failure", saveFailure.isFailure)
                assertEquals(
                    "Phase 3.8.1 P1-02: Failed save MUST enter PERSISTENCE_UNCERTAIN",
                    com.paos.agent.core.CredentialStoreState.PERSISTENCE_UNCERTAIN,
                    secrets.credentialState()
                )
                assertTrue(
                    "Phase 3.8.1 P1-02: Failed save MUST advance credentialRevision to invalidate unregistered tasks",
                    secrets.credentialRevision() > revBefore
                )
                assertEquals("Failed save must fail-closed by cancelling active permits", 0, policy.activePermitCount())
                failDoneLatch.countDown()

                val res4 = callJob.await()
                assertTrue(res4 is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (res4 as ModelResult.Failure).error.type)
                assertEquals(0, server.hits.get())
                assertNull("Unrecovered PERSISTENCE_UNCERTAIN store must NOT build cloud provider", store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT))

                // Cleanly recover before Scenario 5
                assertTrue(store.saveConfig(cfg, "sk-p38-key-v5-RECOVERED").isSuccess)
                assertEquals(com.paos.agent.core.CredentialStoreState.READY, secrets.credentialState())
            }

            // Scenario 5: Credential cleared -> old task fails with 0 HTTP hits!
            run {
                val task5 = policy.createTaskAuthorization("s31-t5", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov5 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task5))
                assertTrue(store.clearApiKey())
                val res5 = prov5.complete(req("after-clear"))
                assertTrue(res5 is ModelResult.Failure)
                assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (res5 as ModelResult.Failure).error.type)
                assertEquals(0, server.hits.get())
            }

            // Scenario 6: New task created AFTER saving new credential legitimately uses new credential!
            run {
                assertTrue(store.saveConfig(cfg, "sk-p38-key-v6-VALID").isSuccess)
                val task6 = policy.createTaskAuthorization("s31-t6", ModelRequestOrigin.FOREGROUND_CHAT)
                val prov6 = requireNotNull(store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = task6))
                val res6 = prov6.complete(req("fresh-valid-request"))
                assertTrue("Fresh task with new key should succeed, got $res6", res6 is ModelResult.Success)
                assertEquals(1, server.hits.get())
                assertEquals(listOf("Bearer sk-p38-key-v6-VALID"), server.authHeaders.toList())
                assertEquals(0, policy.activePermitCount())
            }
        }
    }

    // =========================================================================
    // Section 3.3: Verified legacy `.backup` retention & commit-failure consistency
    // =========================================================================
    private class TestLocalStore : LocalModelSettingsStore(context = null) {
        var cfg = LocalModelConfig()
        var meta: LocalModelMetadata? = null
        var failNextMetaSave = false
        override fun loadConfig(): LocalModelConfig = cfg
        override fun saveConfig(config: LocalModelConfig): Boolean { cfg = config; return true }
        override fun loadMetadata(): LocalModelMetadata? = meta
        override fun saveMetadata(metadata: LocalModelMetadata?): Boolean {
            if (failNextMetaSave) { failNextMetaSave = false; return false }
            meta = metadata
            return true
        }
    }

    private class NoopFakeEngine : LocalInferenceEngine {
        override val backendDisplayName = "NoopEngine"
        override val isLoaded = false
        override suspend fun load(modelFile: File, cacheDir: File, backend: LocalInferenceBackend, maxContextTokens: Int) = 1L
        override suspend fun generate(systemPrompt: String?, userPrompt: String, maxOutputTokens: Int, temperature: Double, generationId: Long, onTokenDelta: (String) -> Unit) =
            LocalGenerationResult("OK", 1, 1, 1.0, 1, 1, null, null, null, 1)
        override fun cancelActiveGeneration(expectedGenerationId: Long?) = Unit
        override suspend fun unload() = Unit
    }

    @Test
    fun section33_verifiedLegacyBackupIsPreservedOnRenameFailureAndCommitFailureReconcilesState(): Unit = runBlocking {
        val root = Files.createTempDirectory("paos_p38_backup_ret").toFile()
        try {
            val modelsDir = File(root, "models").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val srcDir = File(root, "src").apply { mkdirs() }

            fun makeModel(dir: File, name: String, fill: Byte): File {
                val f = File(dir, name)
                val b = ByteArray(2048) { fill }
                "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
                f.writeBytes(b)
                return f
            }
            fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

            val goodModel = makeModel(srcDir, "good.litertlm", 0x33)
            val badModel = makeModel(srcDir, "bad.litertlm", 0x44)
            val goodSha = sha(goodModel)
            val legacyName = "legacy_model.litertlm"

            // Write corrupted uncommitted target + verified legacy `.backup` + unrelated orphan file
            File(modelsDir, legacyName).writeBytes(badModel.readBytes())
            val backupFile = File(modelsDir, "$legacyName.backup").apply { writeBytes(goodModel.readBytes()) }
            val orphanFile = File(modelsDir, "orphan_junk.litertlm").apply { writeBytes(badModel.readBytes()) }

            val store = TestLocalStore().apply {
                meta = LocalModelMetadata(
                    modelId = "local:good:${goodSha.take(16)}",
                    displayName = "GoodModel",
                    fileName = legacyName,
                    format = "litertlm",
                    sizeBytes = 2048L,
                    sha256Prefix = goodSha.take(16),
                    importedAtEpochMs = System.currentTimeMillis(),
                    sha256Hex = goodSha,
                    verificationLevel = LocalModelVerificationLevel.EXPECTED_SHA256_MATCHED
                )
            }

            // 1. Inject rename failure during startup recovery -> MUST enter FAILED and PRESERVE verified backup!
            val mgrFailRename = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = NoopFakeEngine(),
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir,
                legacyBackupRenameHook = { _, _ -> false }
            )
            assertEquals(LocalModelState.FAILED, mgrFailRename.status.value.state)
            assertTrue("Verified legacy backup MUST NOT be deleted when rename fails!", backupFile.exists())
            assertEquals(goodSha, sha(backupFile))
            assertFalse("Unrelated orphan file should still be cleaned up", orphanFile.exists())

            // 2. Subsequent startup when rename succeeds -> recovers model completely from preserved backup!
            val mgrRecovered = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = NoopFakeEngine(),
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir
            )
            assertEquals(LocalModelState.INSTALLED, mgrRecovered.status.value.state)
            assertTrue(File(modelsDir, legacyName).exists())
            assertEquals(goodSha, sha(File(modelsDir, legacyName)))
            assertFalse(backupFile.exists())

            // 3. Metadata commit failure when persisted metadata was wiped/missing -> in-memory reconciles cleanly!
            store.meta = null
            File(modelsDir, legacyName).delete()
            store.failNextMetaSave = true
            val failedImport = mgrRecovered.importFromLocalFile(goodModel, expectedSha256Hex = goodSha)
            assertFalse(failedImport.success)
            assertFalse("Must not claim keptPreviousModel when persisted metadata is absent", failedImport.keptPreviousModel)
            assertEquals(LocalModelState.FAILED, mgrRecovered.status.value.state)
            assertEquals(null, mgrRecovered.status.value.metadata)
        } finally {
            root.deleteRecursively()
        }
    }

    // =========================================================================
    // Section 11: HybridModelRouter read-query fix vs write/delete protection
    // =========================================================================
    @Test
    fun section11_routerRecognizesAfternoonScheduleQuestionAsCalendarReadWhileBlockingAllWritesInLocalMode() {
        val router = HybridModelRouter()
        fun routeLocal(msg: String) = router.route(
            RoutingContext(
                mode = ModelRoutingMode.LOCAL,
                userMessage = msg,
                localModelInstalled = true,
                localModelState = ModelAvailabilityState.READY,
                localModelSupportsWriteTools = false,
                cloudConfigured = true,
                networkAvailable = true
            )
        )

        // Read queries MUST route to LOCAL_LLM with SIMPLE_READ_TOOL (Calendar)
        for (readPrompt in listOf("我今天下午有什么安排吗？", "今天有哪些安排", "查询我今天的日程安排")) {
            val d = routeLocal(readPrompt)
            assertEquals("Expected SIMPLE_READ_TOOL for '$readPrompt'", TaskComplexity.SIMPLE_READ_TOOL, d.complexity)
            assertEquals("Expected LOCAL_LLM for '$readPrompt'", ExecutionRouteTarget.LOCAL_LLM, d.target)
        }

        // Write / reschedule / delete / cancel MUST STILL be strictly BLOCKED (LOCAL_WRITE_UNSUPPORTED)!
        for (writePrompt in listOf(
            "帮我安排今天下午的会议",
            "把今天的日程改到明天",
            "删除这个会议",
            "取消下午的安排"
        )) {
            val d = routeLocal(writePrompt)
            assertEquals("Expected BLOCKED for write/delete '$writePrompt'", ExecutionRouteTarget.BLOCKED, d.target)
            assertEquals("LOCAL_WRITE_UNSUPPORTED", d.reasonCode)
        }
    }
}
