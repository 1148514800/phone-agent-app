package com.paos.phoneagent

import com.paos.agent.core.ChatRole
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.ModelToolDefinition
import com.paos.agent.core.PolicyEnforcingCloudModelProvider
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import com.paos.phoneagent.localmodel.LiteRtLocalModelProvider
import com.paos.phoneagent.localmodel.LocalEngineErrorCode
import com.paos.phoneagent.localmodel.LocalEngineException
import com.paos.phoneagent.localmodel.LocalGenerationResult
import com.paos.phoneagent.localmodel.LocalInferenceBackend
import com.paos.phoneagent.localmodel.LocalInferenceEngine
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import com.paos.phoneagent.localmodel.LocalModelMetadata
import com.paos.phoneagent.localmodel.LocalModelSettingsStore
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.localmodel.LocalModelVerificationLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 3.7.1 Phone-Agent JVM tests covering:
 * - P1-01 & P1-02: Real HTTP Trap Server verifying zero cloud HTTP hits in LOCAL & unauthorized LOCAL_FIRST
 *   (including connection tests & mid-stream SSE revocation).
 * - P2-1: LocalModelManager unified load/auto-load fault injection (never stuck in LOADING), retry,
 *   config-drift reload, and generation-scoped cancellation.
 * - P2-5: Transactional model file import preserving old model on corruption/size/SHA/disk/cancel
 *   plus startup `.importing` cleanup & `.backup` recovery.
 * - P2-4 & P2-6: Honest metrics separation (`streamedChunks`, `chunks/s`, `estimatedTokens`, `actualTokens=null`)
 *   and bounded malformed-JSON tool retry in LiteRtLocalModelProvider.
 */
class Phase371LocalLifecycleFileAndHttpGateTest {

    private class InMemoryLocalSettingsStore(
        initialConfig: LocalModelConfig = LocalModelConfig(),
        initialMeta: LocalModelMetadata? = null
    ) : LocalModelSettingsStore(null) {
        var config: LocalModelConfig = initialConfig
        var meta: LocalModelMetadata? = initialMeta
        var failNextMetadataCommit: Boolean = false

        override fun loadConfig(): LocalModelConfig = config
        override fun saveConfig(config: LocalModelConfig): Boolean {
            this.config = config
            return true
        }
        override fun loadMetadata(): LocalModelMetadata? = meta
        override fun saveMetadata(metadata: LocalModelMetadata?): Boolean {
            if (failNextMetadataCommit) {
                failNextMetadataCommit = false
                return false
            }
            this.meta = metadata
            return true
        }
    }

    private class ControllableFakeEngine : LocalInferenceEngine {
        override val backendDisplayName: String = "FakeLiteRT"
        private val loaded = AtomicBoolean(false)
        override val isLoaded: Boolean get() = loaded.get()

        var loadCalls = AtomicInteger(0)
        var unloadCalls = AtomicInteger(0)
        var lastLoadedBackend: LocalInferenceBackend? = null
        var lastLoadedContext: Int? = null
        var failNextLoadWith: Throwable? = null
        var nextGenerateOutputs = ArrayDeque<String>()
        var generateDelayMs: Long = 0L
        val activeGen = AtomicLong(0L)
        val cancelledGenIds = mutableListOf<Long?>()
        val generateStartedLatch = AtomicInteger(0)

        override suspend fun load(
            modelFile: File,
            cacheDir: File,
            backend: LocalInferenceBackend,
            maxContextTokens: Int
        ): Long {
            loadCalls.incrementAndGet()
            failNextLoadWith?.let { err ->
                failNextLoadWith = null
                loaded.set(false)
                throw err
            }
            loaded.set(true)
            lastLoadedBackend = backend
            lastLoadedContext = maxContextTokens
            return 15L
        }

        override suspend fun generate(
            systemPrompt: String?,
            userPrompt: String,
            maxOutputTokens: Int,
            temperature: Double,
            generationId: Long,
            onTokenDelta: (String) -> Unit
        ): LocalGenerationResult {
            if (!loaded.get()) {
                throw LocalEngineException(LocalEngineErrorCode.NOT_LOADED, "Not loaded")
            }
            activeGen.set(generationId)
            generateStartedLatch.incrementAndGet()
            try {
                if (generateDelayMs > 0L) {
                    delay(generateDelayMs)
                }
                val text = if (nextGenerateOutputs.isNotEmpty()) nextGenerateOutputs.removeFirst() else "本地回复完成"
                onTokenDelta(text.take(3))
                if (text.length > 3) onTokenDelta(text.drop(3))
                return LocalGenerationResult(
                    text = text,
                    ttftMs = 10L,
                    streamedChunks = 2,
                    decodeChunksPerSec = 20.0,
                    estimatedPromptTokens = 50,
                    estimatedOutputTokens = 12,
                    actualPromptTokens = null,
                    actualOutputTokens = null,
                    actualDecodeTokensPerSec = null,
                    totalLatencyMs = 100L
                )
            } finally {
                activeGen.compareAndSet(generationId, 0L)
            }
        }

        override fun cancelActiveGeneration(expectedGenerationId: Long?) {
            if (expectedGenerationId != null && activeGen.get() != expectedGenerationId) return
            cancelledGenIds.add(expectedGenerationId)
        }

        override suspend fun unload() {
            unloadCalls.incrementAndGet()
            loaded.set(false)
        }
    }

    private fun createValidLiteRtFile(dir: File, name: String, bodyFill: Byte = 0x42, sizeBytes: Int = 2048): File {
        val f = File(dir, name)
        val bytes = ByteArray(sizeBytes) { bodyFill }
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        f.writeBytes(bytes)
        return f
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun realHttpTrapServerVerifiesZeroCloudCallsInLocalAndUnauthorizedLocalFirstAndMidStreamRevocation(): Unit = runBlocking {
        val hits = AtomicInteger(0)
        val sseStarted = CountDownLatch(1)
        val running = AtomicBoolean(true)
        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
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
                            val headerBytes = java.io.ByteArrayOutputStream()
                            var prev3 = 0; var prev2 = 0; var prev1 = 0
                            while (true) {
                                val b = input.read()
                                if (b == -1) return@use
                                headerBytes.write(b)
                                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                                prev3 = prev2; prev2 = prev1; prev1 = b
                            }
                            val headerText = headerBytes.toString("UTF-8")
                            val contentLength = headerText.lines()
                                .firstOrNull { it.lowercase().startsWith("content-length:") }
                                ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                            val bodyBuf = ByteArray(contentLength)
                            var off = 0
                            while (off < contentLength) {
                                val n = input.read(bodyBuf, off, contentLength - off)
                                if (n <= 0) break
                                off += n
                            }
                            val reqBody = String(bodyBuf, Charsets.UTF_8)
                            val hitNum = hits.incrementAndGet()
                            val out = sock.getOutputStream()
                            if (reqBody.contains("\"stream\":true")) {
                                out.write(
                                    ("HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                                )
                                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"part1\"}}]}\n\n".toByteArray(Charsets.UTF_8))
                                out.flush()
                                sseStarted.countDown()
                                Thread.sleep(2_500)
                                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"part2\"},\"finish_reason\":\"stop\"}]}\n\n".toByteArray(Charsets.UTF_8))
                                out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                                out.flush()
                            } else {
                                val resp = """{"id":"ok-$hitNum","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""
                                    .toByteArray(Charsets.UTF_8)
                                out.write(
                                    ("HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: application/json\r\n" +
                                        "Content-Length: ${resp.size}\r\n" +
                                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
                                )
                                out.write(resp)
                                out.flush()
                            }
                        }
                    }
                }
            }
        }

        try {
            val cfg = ModelProviderConfig(
                providerName = "HttpTrap",
                baseUrl = "http://127.0.0.1:${serverSocket.localPort}/v1",
                modelId = "trap-model",
                timeoutMs = 10_000L,
                maxOutputTokens = 128,
                allowInsecureHttpForTests = true,
                streamingEnabled = true
            )
            val fp = cfg.computeFingerprint()
            val policy = DefaultModelRoutingPolicy(
                initialRoutingMode = ModelRoutingMode.LOCAL,
                initialAllowCloudFallbackInLocalFirst = false,
                initialCloudProviderFingerprint = fp
            )

            fun buildGuarded(origin: ModelRequestOrigin, rev: Long? = null): PolicyEnforcingCloudModelProvider {
                val raw = OpenAiCompatibleModelProvider(
                    config = cfg,
                    apiKeyProvider = { "sk-test-trap-key" },
                    preRequestAuthorizationGate = {
                        policy.evaluateCloudRequest(origin, fp, rev).takeIf { !it.allowed }?.reasonCode
                    }
                )
                return PolicyEnforcingCloudModelProvider(raw, policy, origin, rev)
            }

            val req = ModelRequest(messages = listOf(ModelMessage(ChatRole.USER, "hello")), tools = emptyList())

            // 1. Strict LOCAL mode: chat, fallback, background, AND connection test make ZERO HTTP requests!
            for (origin in ModelRequestOrigin.entries) {
                val res = buildGuarded(origin).complete(req)
                assertTrue(res is ModelResult.Failure)
                assertEquals(ModelErrorType.POLICY_BLOCKED, (res as ModelResult.Failure).error.type)
            }
            val connInLocal = buildGuarded(ModelRequestOrigin.CONNECTION_TEST).testConnection()
            assertFalse(connInLocal.networkReachable)
            assertEquals(ModelErrorType.POLICY_BLOCKED, connInLocal.error?.type)
            assertEquals("Strict LOCAL must produce ZERO HTTP hits", 0, hits.get())

            // 2. LOCAL_FIRST with fallback=false: foreground, fallback, background, connection test ALL ZERO HTTP hits!
            policy.update(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = false)
            for (origin in ModelRequestOrigin.entries) {
                val res = buildGuarded(origin).complete(req)
                assertTrue(res is ModelResult.Failure)
            }
            val connInLocalFirstBlocked = buildGuarded(ModelRequestOrigin.CONNECTION_TEST).testConnection()
            assertFalse(connInLocalFirstBlocked.networkReachable)
            assertEquals("Unauthorized LOCAL_FIRST must produce ZERO HTTP hits", 0, hits.get())

            // 3. LOCAL_FIRST with fallback=true: legitimate cloud call succeeds!
            val authorizedRev = policy.update(allowCloudFallbackInLocalFirst = true).revision
            val okRes = buildGuarded(ModelRequestOrigin.FOREGROUND_FALLBACK, authorizedRev).complete(req)
            assertTrue("Authorized LOCAL_FIRST fallback should succeed, got $okRes", okRes is ModelResult.Success)
            assertEquals(1, hits.get())

            // 4. Mid-stream SSE revocation: revoking cloud authorization while streaming immediately aborts stream!
            val streamProvider = buildGuarded(ModelRequestOrigin.FOREGROUND_CHAT, authorizedRev)
            val streamJob = async(Dispatchers.IO) {
                streamProvider.completeStream(req) {}
            }
            assertTrue("SSE stream should start", sseStarted.await(3, TimeUnit.SECONDS))
            policy.update(routingMode = ModelRoutingMode.LOCAL)
            val streamOutcome = streamJob.await()
            assertTrue("Mid-stream revocation must fail/abort stream, got $streamOutcome", streamOutcome is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (streamOutcome as ModelResult.Failure).error.type)
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun localModelManagerAutoLoadFaultRecoveryConfigDriftReloadAndGenerationScopedCancel(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("paos_p371_lifecycle").toFile()
        try {
            val modelsDir = File(tempRoot, "models")
            val cacheDir = File(tempRoot, "cache")
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val store = InMemoryLocalSettingsStore()
            val engine = ControllableFakeEngine()
            val policy = DefaultModelRoutingPolicy()
            val manager = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = engine,
                minValidModelBytes = 512L,
                routingPolicy = policy,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir,
                availableDiskBytesProvider = { 512L * 1024L * 1024L },
                lowMemoryProvider = { false },
                pssMbProvider = { 128 }
            )

            // Import a valid model
            val modelFile = createValidLiteRtFile(srcDir, "Qwen2.5-1.5B-Instruct_test.litertlm")
            val imp = manager.importFromLocalFile(modelFile)
            assertTrue(imp.success)
            assertEquals(LocalModelState.INSTALLED, manager.status.value.state)

            // 1. Auto-load inside runInference fails with RuntimeException -> MUST NOT stay stuck in LOADING!
            engine.failNextLoadWith = RuntimeException("Simulated native init crash")
            var caughtErr: Throwable? = null
            try {
                manager.runInference("sys", "hi", 64) {}
            } catch (t: Throwable) {
                caughtErr = t
            }
            assertNotNull(caughtErr)
            assertEquals("Auto-load failure must transition to FAILED, never LOADING!", LocalModelState.FAILED, manager.status.value.state)
            assertTrue("Partial native resources must be cleaned via unload()", engine.unloadCalls.get() >= 1)

            // 2. Retry after FAILED succeeds cleanly!
            val genRes = manager.runInference("sys", "hello", 64) {}
            assertEquals(LocalModelState.READY, manager.status.value.state)
            assertEquals(LocalInferenceBackend.CPU, manager.status.value.loadedBackend)
            assertEquals(LocalModelConfig.DEFAULT_MAX_CONTEXT_TOKENS, manager.status.value.loadedMaxContextTokens)
            assertFalse(manager.status.value.requiresReload)
            // Verify honest metrics separation (Section 10)
            assertEquals(2, genRes.streamedChunks)
            assertEquals(20.0, genRes.decodeChunksPerSec)
            assertNull("LiteRT-LM Session has no actual token count", genRes.actualOutputTokens)
            assertEquals(2, manager.status.value.metrics.lastStreamedChunks)
            assertNull(manager.status.value.metrics.lastActualDecodeTokensPerSec)

            // 3. Changing backend or maxContextTokens sets requiresReload=true and next inference auto-reloads with new config!
            manager.updateConfig { it.copy(backend = LocalInferenceBackend.GPU, maxContextTokens = 4096) }
            assertTrue("Config change while loaded must flag requiresReload", manager.status.value.requiresReload)
            val loadsBefore = engine.loadCalls.get()
            manager.runInference("sys", "after config change", 64) {}
            assertEquals(loadsBefore + 1, engine.loadCalls.get())
            assertEquals(LocalInferenceBackend.GPU, engine.lastLoadedBackend)
            assertEquals(4096, engine.lastLoadedContext)
            assertFalse(manager.status.value.requiresReload)

            // 4. Generation-scoped cancellation: cancelling stale genId MUST NOT cancel active new genId!
            engine.generateDelayMs = 250L
            val staleGen = manager.allocateGenerationId()
            val activeGen = manager.allocateGenerationId()
            val job = async(Dispatchers.IO) {
                manager.runInference("sys", "slow", 64, generationId = activeGen) {}
            }
            delay(50)
            manager.cancelActiveGeneration(expectedGenerationId = staleGen)
            assertTrue("Cancelling stale genId must not touch active engine genId", engine.cancelledGenIds.isEmpty())
            manager.cancelActiveGeneration(expectedGenerationId = activeGen)
            assertEquals(listOf<Long?>(activeGen), engine.cancelledGenIds)
            job.await()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun transactionalFileImportPreservesOldModelOnFailuresAndRecoversIncompleteImportsOnStartup(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("paos_p371_import").toFile()
        try {
            val modelsDir = File(tempRoot, "models")
            val cacheDir = File(tempRoot, "cache")
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val store = InMemoryLocalSettingsStore()
            val engine = ControllableFakeEngine()
            var fakeFreeDiskBytes = 512L * 1024L * 1024L

            val manager = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = engine,
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir,
                availableDiskBytesProvider = { fakeFreeDiskBytes },
                lowMemoryProvider = { false },
                pssMbProvider = { 100 }
            )

            // 1. Install Model A (without expected digest -> FINGERPRINT_AND_HEADER_ONLY)
            val modelA = createValidLiteRtFile(srcDir, "model_a.litertlm", bodyFill = 0x11, sizeBytes = 2048)
            val shaA = sha256Of(modelA)
            val resA = manager.importFromLocalFile(modelA)
            assertTrue(resA.success)
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)
            assertEquals(LocalModelVerificationLevel.FINGERPRINT_AND_HEADER_ONLY, manager.status.value.metadata?.verificationLevel)

            // Load Model A so it's READY
            assertTrue(manager.loadModel().success)
            assertEquals(LocalModelState.READY, manager.status.value.state)

            // 2. Attempt replacing with corrupt header -> MUST fail and preserve Model A intact & READY!
            val badHeader = File(srcDir, "model_a.litertlm.bad.litertlm").apply {
                writeBytes(ByteArray(2048) { 0x55 })
            }
            val badHeaderRes = manager.importFromLocalFile(badHeader)
            assertFalse(badHeaderRes.success)
            assertTrue(badHeaderRes.keptPreviousModel)
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)
            assertEquals(LocalModelState.READY, manager.status.value.state)
            assertTrue(File(modelsDir, manager.status.value.metadata!!.fileName).exists())

            // 3. Attempt replacing with mismatched expected size -> MUST fail & preserve Model A!
            val sizeMismatch = manager.importFromLocalFile(modelA, expectedSizeBytesOverride = 4096L)
            assertFalse(sizeMismatch.success)
            assertTrue(sizeMismatch.keptPreviousModel)
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)

            // 4. Attempt replacing with wrong expected SHA-256 -> MUST fail & preserve Model A!
            val badShaRes = manager.importFromLocalFile(modelA, expectedSha256Hex = "0".repeat(64))
            assertFalse(badShaRes.success)
            assertTrue(badShaRes.keptPreviousModel)
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)

            // 5. Attempt replacing when disk space is insufficient -> MUST fail & preserve Model A!
            fakeFreeDiskBytes = 1024L
            val lowDiskRes = manager.importFromLocalFile(modelA)
            assertFalse(lowDiskRes.success)
            assertTrue(lowDiskRes.keptPreviousModel)
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)
            fakeFreeDiskBytes = 512L * 1024L * 1024L

            // 6. Attempt replacing with same filename when metadata commit fails -> deletes uncommitted immutable file -> Model A preserved!
            val modelAFileName = manager.status.value.metadata!!.fileName
            val modelB = createValidLiteRtFile(srcDir, "model_a.litertlm", bodyFill = 0x22, sizeBytes = 2048)
            val shaB = sha256Of(modelB)
            store.failNextMetadataCommit = true
            val commitFailRes = manager.importFromLocalFile(modelB, expectedSha256Hex = shaB)
            assertFalse(commitFailRes.success)
            assertTrue(commitFailRes.keptPreviousModel)
            assertEquals("Original Model A file bytes must remain untouched", shaA, sha256Of(File(modelsDir, modelAFileName)))
            assertEquals(shaA, manager.status.value.metadata?.sha256Hex)

            // 7. Valid replacement with matching expected SHA-256 -> succeeds with EXPECTED_SHA256_MATCHED on a new immutable path!
            val okReplace = manager.importFromLocalFile(modelB, expectedSha256Hex = shaB)
            assertTrue(okReplace.success)
            assertEquals(shaB, manager.status.value.metadata?.sha256Hex)
            assertEquals(LocalModelVerificationLevel.EXPECTED_SHA256_MATCHED, manager.status.value.metadata?.verificationLevel)
            val modelBFileName = manager.status.value.metadata!!.fileName
            assertTrue("Immutable filename must differ from old model filename", modelBFileName != modelAFileName)

            // 8. Startup crash recovery: orphaned .importing removed & missing target restored from verified legacy .backup!
            val orphanImporting = File(modelsDir, "crashed.litertlm.abcd.importing").apply { writeText("partial") }
            val liveTarget = File(modelsDir, modelBFileName)
            val simulatedBackup = File(modelsDir, "$modelBFileName.backup")
            assertTrue(liveTarget.renameTo(simulatedBackup))
            assertFalse(liveTarget.exists())

            val recoveredManager = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = ControllableFakeEngine(),
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir
            )
            assertFalse("Orphaned .importing file must be cleaned on startup", orphanImporting.exists())
            assertTrue("Backup file must be restored to target on startup crash recovery", liveTarget.exists())
            assertFalse(simulatedBackup.exists())
            assertEquals(LocalModelState.INSTALLED, recoveredManager.status.value.state)
            assertEquals(shaB, recoveredManager.status.value.metadata?.sha256Hex)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun liteRtProviderRetriesMalformedToolJsonOnceAndRejectsOversizedContextCleanly(): Unit = runBlocking {
        val tempRoot = Files.createTempDirectory("paos_p371_provider").toFile()
        try {
            val modelsDir = File(tempRoot, "models")
            val cacheDir = File(tempRoot, "cache")
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val store = InMemoryLocalSettingsStore(LocalModelConfig(maxContextTokens = 1024, maxOutputTokens = 128))
            val engine = ControllableFakeEngine()
            val manager = LocalModelManager(
                context = null,
                settingsStore = store,
                engine = engine,
                minValidModelBytes = 512L,
                modelsDirOverride = modelsDir,
                cacheDirOverride = cacheDir,
                availableDiskBytesProvider = { 512L * 1024L * 1024L },
                lowMemoryProvider = { false },
                pssMbProvider = { 90 }
            )
            val modelFile = createValidLiteRtFile(srcDir, "Qwen2.5-1.5B-Instruct.litertlm")
            assertTrue(manager.importFromLocalFile(modelFile).success)
            val provider = LiteRtLocalModelProvider(manager)

            val todoTool = ModelToolDefinition(
                name = "paos_todo__todo_list",
                description = "List todos",
                parametersSchema = buildJsonObject { put("type", "object") }
            )

            // 1st attempt malformed JSON -> bounded 1-shot retry succeeds on 2nd attempt!
            engine.nextGenerateOutputs.addLast("""{"tool_call":{"name":"paos_todo__todo_list"}}""") // missing arguments
            engine.nextGenerateOutputs.addLast("""{"tool_call":{"name":"paos_todo__todo_list","arguments":{}}}""")
            val ok = provider.completeStream(
                ModelRequest(
                    messages = listOf(ModelMessage(ChatRole.USER, "列出我的待办")),
                    tools = listOf(todoTool),
                    maxOutputTokens = 128
                )
            ) {}
            assertTrue("Expected Success after bounded JSON repair retry, got $ok", ok is ModelResult.Success)
            assertEquals("paos_todo__todo_list", (ok as ModelResult.Success).toolCalls.first().name)
            assertNull("Honest usage must stay null when engine has no actual token count", ok.usage)

            // Oversized prompt returns explicit CONTEXT_LIMIT_EXCEEDED without calling engine
            val overflow = provider.completeStream(
                ModelRequest(
                    messages = listOf(ModelMessage(ChatRole.USER, "超长测试内容".repeat(400))),
                    tools = emptyList(),
                    maxOutputTokens = 128
                )
            ) {}
            assertTrue(overflow is ModelResult.Failure)
            assertEquals(ModelErrorType.CONTEXT_LIMIT_EXCEEDED, (overflow as ModelResult.Failure).error.type)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
