package com.paos.phoneagent

import android.content.SharedPreferences
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.BoundCredentialSnapshot
import com.paos.agent.core.CallSourceKind
import com.paos.agent.core.ChatRole
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CredentialStoreState
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.InMemoryRemoteOperationLedger
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.gateway.DiscoveredEndpoint
import com.paos.gateway.DiscoveryResult
import com.paos.gateway.EndpointDiscovery
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.model.openai.EndpointUrlNormalizer
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.security.KeystoreSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.protocol.AapConstants
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AapTransport
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 3.8.1 P1 Security Closure Suite:
 * - Section 4.4: All 10 Credential Persistence Failure & Global Invalidation tests using a realistic
 *   Android SharedPreferences double that mutates in-memory map BEFORE `commit()` returns `false`,
 *   verified against a real Loopback HTTP Trap Server (0 unauthorized requests).
 * - Section 5.2: All 7 End-to-End APP Instance Generation precision race & legacy-APP compatibility
 *   tests through real `SecureToolExecutor -> GatewayAgentToolExecutor -> PhoneGateway -> AapClient -> AapDispatcher`,
 *   verifying ACTUAL business DB write counts (zero cross-instance writes!).
 */
class Phase381CredentialFailureAndInstanceRaceTest {

    // =========================================================================
    // Realistic SharedPreferences double simulating Android's commitToMemory() BEFORE writeToFile() failure!
    // =========================================================================
    private class RealisticFailingSharedPreferences : SharedPreferences {
        private val memoryMap = ConcurrentHashMap<String, Any>()
        private val diskMap = ConcurrentHashMap<String, Any>()
        @Volatile var failNextCommit: Boolean = false
        @Volatile var mutateMemoryEvenOnCommitFailure: Boolean = true

        /** Simulates cold process restart: discards unpersisted memory and reloads ONLY diskMap. */
        fun simulateProcessRestart(): RealisticFailingSharedPreferences {
            val restarted = RealisticFailingSharedPreferences()
            restarted.diskMap.putAll(this.diskMap)
            restarted.memoryMap.putAll(this.diskMap)
            return restarted
        }

        override fun getAll(): MutableMap<String, *> = HashMap(memoryMap)
        override fun getString(key: String, defValue: String?): String? = memoryMap[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (memoryMap[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = memoryMap[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = memoryMap[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = memoryMap[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = memoryMap[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = memoryMap.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { updates[key] = value }
            override fun putLong(key: String, value: Long) = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
            override fun remove(key: String) = apply { updates[key] = null }
            override fun clear() = apply { clearAll = true }

            private fun applyTo(target: ConcurrentHashMap<String, Any>) {
                if (clearAll) target.clear()
                for ((k, v) in updates) {
                    if (v == null) target.remove(k) else target[k] = v
                }
            }

            override fun commit(): Boolean {
                val shouldFail = failNextCommit
                if (shouldFail) {
                    failNextCommit = false
                    // Realistic Android SharedPreferences behavior: memoryMap IS mutated before disk write fails!
                    if (mutateMemoryEvenOnCommitFailure) {
                        applyTo(memoryMap)
                    }
                    return false
                }
                applyTo(memoryMap)
                applyTo(diskMap)
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    /**
     * Subclass of real KeystoreSecretStore backed by RealisticFailingSharedPreferences (without AndroidKeyStore
     * hardware dependency on pure JVM), preserving the EXACT state machine, revision, and commit logic!
     */
    private class RealisticTestSecretStore(
        private val backingPrefs: RealisticFailingSharedPreferences
    ) : KeystoreSecretStore(context = null, prefsOverride = backingPrefs) {
        private val lock = Any()
        private val rev = AtomicLong(0L)
        private val state = AtomicReference(CredentialStoreState.UNAVAILABLE)

        init {
            val existingRev = backingPrefs.getLong("api_key_credential_revision_v1", 0L)
            rev.set(existingRev)
            val uncertain = backingPrefs.getBoolean("api_key_persistence_uncertain_v1", false)
            val hasKey = !backingPrefs.getString("test_key_val", null).isNullOrBlank()
            val hasUrl = !backingPrefs.getString("api_key_bound_url", null).isNullOrBlank()
            state.set(
                when {
                    uncertain -> CredentialStoreState.PERSISTENCE_UNCERTAIN
                    hasKey && hasUrl -> CredentialStoreState.READY
                    !hasKey && !hasUrl -> CredentialStoreState.UNAVAILABLE
                    else -> CredentialStoreState.PERSISTENCE_UNCERTAIN
                }
            )
        }

        override fun credentialRevision(): Long = rev.get()
        override fun credentialState(): CredentialStoreState = state.get()

        override fun markPersistenceUncertain(): Long = synchronized(lock) {
            val nextRev = rev.incrementAndGet()
            state.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
            backingPrefs.edit()
                .putLong("api_key_credential_revision_v1", nextRev)
                .putBoolean("api_key_persistence_uncertain_v1", true)
                .commit()
            nextRev
        }

        override fun saveApiKey(apiKey: String, boundBaseUrl: String): Boolean = synchronized(lock) {
            val normUrl = EndpointUrlNormalizer.normalize(boundBaseUrl)
            val nextRev = rev.get() + 1L
            state.set(CredentialStoreState.MUTATING)
            val committed = backingPrefs.edit()
                .putString("test_key_val", apiKey.trim())
                .putString("api_key_bound_url", normUrl)
                .putLong("api_key_credential_revision_v1", nextRev)
                .putBoolean("api_key_persistence_uncertain_v1", false)
                .commit()
            rev.set(nextRev)
            if (committed) {
                state.set(CredentialStoreState.READY)
                true
            } else {
                state.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
                backingPrefs.edit()
                    .putLong("api_key_credential_revision_v1", nextRev)
                    .putBoolean("api_key_persistence_uncertain_v1", true)
                    .commit()
                false
            }
        }

        override fun readCredentialSnapshot(baseUrl: String): BoundCredentialSnapshot? = synchronized(lock) {
            if (state.get() != CredentialStoreState.READY) return null
            if (backingPrefs.getBoolean("api_key_persistence_uncertain_v1", false)) return null
            val normUrl = EndpointUrlNormalizer.normalize(baseUrl)
            val storedUrl = backingPrefs.getString("api_key_bound_url", null) ?: return null
            if (storedUrl != normUrl) return null
            val k = backingPrefs.getString("test_key_val", null) ?: return null
            val curRev = rev.get()
            if (backingPrefs.getLong("api_key_credential_revision_v1", -1L) != curRev) return null
            BoundCredentialSnapshot(k, storedUrl, curRev)
        }

        override fun readCredentialSnapshotForRevision(baseUrl: String, expectedRevision: Long): BoundCredentialSnapshot? =
            synchronized(lock) {
                if (state.get() != CredentialStoreState.READY) return null
                if (rev.get() != expectedRevision) return null
                readCredentialSnapshot(baseUrl)?.takeIf { it.credentialRevision == expectedRevision }
            }

        override fun hasApiKeyBoundTo(baseUrl: String): Boolean = readCredentialSnapshot(baseUrl) != null

        override fun clearApiKey(): Boolean = synchronized(lock) {
            val nextRev = rev.get() + 1L
            state.set(CredentialStoreState.MUTATING)
            val committed = backingPrefs.edit()
                .remove("test_key_val")
                .remove("api_key_bound_url")
                .putLong("api_key_credential_revision_v1", nextRev)
                .putBoolean("api_key_persistence_uncertain_v1", false)
                .commit()
            rev.set(nextRev)
            if (committed) {
                state.set(CredentialStoreState.UNAVAILABLE)
                true
            } else {
                state.set(CredentialStoreState.PERSISTENCE_UNCERTAIN)
                backingPrefs.edit()
                    .putLong("api_key_credential_revision_v1", nextRev)
                    .putBoolean("api_key_persistence_uncertain_v1", true)
                    .commit()
                false
            }
        }
    }

    private class TrapHttpServer : AutoCloseable {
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

    private fun req(text: String = "hello") =
        ModelRequest(messages = listOf(ModelMessage(ChatRole.USER, text)), tools = emptyList())

    private fun cfg(baseUrl: String, modelId: String = "gpt-p381") = ModelProviderConfig(
        providerName = "TrapCloud381",
        baseUrl = baseUrl,
        modelId = modelId,
        timeoutMs = 8_000L,
        maxOutputTokens = 64,
        allowInsecureHttpForTests = true,
        streamingEnabled = false
    )

    // =========================================================================
    // P1-02 Section 4.4: All 10 Credential Persistence Failure & Recovery Tests
    // =========================================================================
    @Test
    fun p102_allTenCredentialPersistenceFailureAndRecoveryScenariosAgainstRealTrapServer(): Unit = runBlocking {
        TrapHttpServer().use { server ->
            val secretPrefs = RealisticFailingSharedPreferences()
            val configPrefs = RealisticFailingSharedPreferences()
            val secrets = RealisticTestSecretStore(secretPrefs)
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val store = ModelConfigStore(null, secrets, policy, prefsOverride = configPrefs)
            val baseCfg = cfg(server.baseUrl)

            // Seed initial valid credential v1
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v1-init").isSuccess)
            assertEquals(CredentialStoreState.READY, store.state.value.credentialState)

            // 1. Save fails & memory UNCHANGED -> globally invalidates unregistered pre-existing task!
            val oldTask1 = policy.createTaskAuthorization("task-1", ModelRequestOrigin.FOREGROUND_CHAT)
            val oldProv1 = store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = oldTask1)!!
            secretPrefs.mutateMemoryEvenOnCommitFailure = false
            secretPrefs.failNextCommit = true
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v2-failed-nomut").isFailure)
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, store.state.value.credentialState)
            val res1 = oldProv1.complete(req("case1"))
            assertTrue("Old task MUST fail after save failure (mem unchanged): $res1", res1 is ModelResult.Failure)
            assertEquals(0, server.hits.get())

            // Recover to READY (v3)
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v3-recovered").isSuccess)
            assertEquals(CredentialStoreState.READY, store.state.value.credentialState)

            // 2 & 5. Save fails AFTER mutating in-memory SharedPreferences map + old task has NOT YET acquired permit!
            val oldTaskUnregistered = policy.createTaskAuthorization("task-unreg", ModelRequestOrigin.FOREGROUND_CHAT)
            val oldProvUnregistered = store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = oldTaskUnregistered)!!
            secretPrefs.mutateMemoryEvenOnCommitFailure = true
            secretPrefs.failNextCommit = true
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v4-mutated-in-mem").isFailure)
            // Verify the fake prefs REALLY mutated memoryMap to v4 while commit returned false!
            assertEquals("sk-p381-v4-mutated-in-mem", secretPrefs.getString("test_key_val", null))
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, secrets.credentialState())
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, policy.currentSnapshot().credentialState)
            // Old unregistered task MUST NOT acquire permit or read v4!
            val resUnreg = oldProvUnregistered.complete(req("case2_and_5"))
            assertTrue("Old unregistered task MUST be blocked when memory mutated & commit failed: $resUnreg", resUnreg is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (resUnreg as ModelResult.Failure).error.type)
            assertEquals(0, server.hits.get())

            // 7. Creating a NEW task while credential state is PERSISTENCE_UNCERTAIN -> denied & buildProvider == null
            val uncertainTask = policy.createTaskAuthorization("task-during-uncertain", ModelRequestOrigin.FOREGROUND_CHAT)
            assertFalse("New task created under PERSISTENCE_UNCERTAIN must not have cloudAllowedAtCreation", uncertainTask.context.cloudAllowedAtCreation)
            assertNull("buildProvider must return null under PERSISTENCE_UNCERTAIN", store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT))
            // Saving config without re-entering API key while PERSISTENCE_UNCERTAIN MUST fail!
            assertTrue("Cannot silently recover without re-entering API key", store.saveConfig(baseCfg, newApiKey = null).isFailure)

            // 8. Simulate APP process restart while PERSISTENCE_UNCERTAIN -> startup stays PERSISTENCE_UNCERTAIN (0 cloud hits)
            val restartedSecretPrefs = secretPrefs.simulateProcessRestart()
            val restartedConfigPrefs = configPrefs.simulateProcessRestart()
            val restartedSecrets = RealisticTestSecretStore(restartedSecretPrefs)
            val restartedPolicy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val restartedStore = ModelConfigStore(null, restartedSecrets, restartedPolicy, prefsOverride = restartedConfigPrefs)
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, restartedSecrets.credentialState())
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, restartedStore.state.value.credentialState)
            assertNull("Restarted store under PERSISTENCE_UNCERTAIN must refuse buildProvider", restartedStore.buildProvider())

            // 9 & 10. User re-configures cleanly -> NEW task succeeds with new key; OLD task NEVER resurrects!
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v5-clean-restore").isSuccess)
            assertEquals(CredentialStoreState.READY, store.state.value.credentialState)
            // Old task MUST remain permanently revoked even after clean restore!
            val oldResurrectAttempt = oldProvUnregistered.complete(req("case10-no-resurrect"))
            assertTrue("Old task MUST NOT resurrect after credential recovery", oldResurrectAttempt is ModelResult.Failure)
            assertEquals(0, server.hits.get())

            // New task succeeds cleanly with v5!
            val newTask = policy.createTaskAuthorization("task-new-v5", ModelRequestOrigin.FOREGROUND_CHAT)
            val newProv = store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = newTask)!!
            val okRes = newProv.complete(req("case9-new-ok"))
            assertTrue("New task after recovery MUST succeed: $okRes", okRes is ModelResult.Success)
            assertEquals(1, server.hits.get())
            assertEquals("Bearer sk-p381-v5-clean-restore", server.authHeaders.last())

            // 3. Credential CLEAR failure (mutates memory then fails commit) -> blocks old tasks!
            val taskBeforeClearFail = policy.createTaskAuthorization("task-before-clear-fail", ModelRequestOrigin.FOREGROUND_CHAT)
            val provBeforeClearFail = store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = taskBeforeClearFail)!!
            secretPrefs.mutateMemoryEvenOnCommitFailure = true
            secretPrefs.failNextCommit = true
            assertFalse(store.clearApiKey())
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, store.state.value.credentialState)
            val clearFailRes = provBeforeClearFail.complete(req("case3-clear-fail"))
            assertTrue(clearFailRes is ModelResult.Failure)
            assertEquals(1, server.hits.get())

            // Restore cleanly (v6)
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v6-ready").isSuccess)

            // 4. Provider CONFIG commit failure -> marks credential state PERSISTENCE_UNCERTAIN & blocks old tasks!
            val taskBeforeCfgFail = policy.createTaskAuthorization("task-before-cfg-fail", ModelRequestOrigin.FOREGROUND_CHAT)
            val provBeforeCfgFail = store.buildProvider(ModelRequestOrigin.FOREGROUND_CHAT, taskAuthorization = taskBeforeCfgFail)!!
            configPrefs.mutateMemoryEvenOnCommitFailure = true
            configPrefs.failNextCommit = true
            assertTrue(store.saveConfig(cfg(server.baseUrl, modelId = "gpt-new-model"), newApiKey = "sk-p381-v7-cfg-fail").isFailure)
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, store.state.value.credentialState)
            assertEquals(CredentialStoreState.PERSISTENCE_UNCERTAIN, secrets.credentialState())
            val cfgFailRes = provBeforeCfgFail.complete(req("case4-cfg-fail"))
            assertTrue(cfgFailRes is ModelResult.Failure)
            assertEquals(1, server.hits.get())

            // Restore cleanly (v8)
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v8-ready").isSuccess)

            // 6. Already-REGISTERED permit encounters persistence failure before network send -> cancelled, 0 HTTP hits!
            val registeredLatch = CountDownLatch(1)
            val failureDoneLatch = CountDownLatch(1)
            val hooks = CloudDispatchTestHooks(
                onAfterPermitRegisteredBeforeSend = {
                    registeredLatch.countDown()
                    assertTrue(failureDoneLatch.await(5, TimeUnit.SECONDS))
                }
            )
            val taskRegistered = policy.createTaskAuthorization("task-registered", ModelRequestOrigin.FOREGROUND_CHAT)
            val provRegistered = store.buildProvider(
                origin = ModelRequestOrigin.FOREGROUND_CHAT,
                taskAuthorization = taskRegistered,
                dispatchTestHooks = hooks
            )!!
            val inFlightJob = async(Dispatchers.IO) { provRegistered.complete(req("case6-registered-fail")) }
            assertTrue("Permit must reach REGISTERED state", registeredLatch.await(5, TimeUnit.SECONDS))

            secretPrefs.mutateMemoryEvenOnCommitFailure = true
            secretPrefs.failNextCommit = true
            assertTrue(store.saveConfig(baseCfg, "sk-p381-v9-inflight-fail").isFailure)
            failureDoneLatch.countDown()

            val registeredRes = inFlightJob.await()
            assertTrue("Already-registered permit must be cancelled on persistence failure: $registeredRes", registeredRes is ModelResult.Failure)
            assertEquals(ModelErrorType.AUTHORIZATION_REVOKED, (registeredRes as ModelResult.Failure).error.type)
            assertEquals("Zero extra HTTP requests after persistence failure", 1, server.hits.get())
            assertEquals("Zero active permits leaked", 0, policy.activePermitCount())
        }
    }

    // =========================================================================
    // P1-01 Section 5.2: All 7 APP Instance Generation Precision Race & Legacy Tests
    // =========================================================================
    private class MockBusinessApp(
        val appId: String = "paos.notes",
        initialGeneration: String? = "inst-gen-A"
    ) {
        val currentGeneration = AtomicReference<String?>(initialGeneration)
        val writtenItems = CopyOnWriteArrayList<String>()
        private val idempotencyRecords = ConcurrentHashMap<String, JsonObject>()
        @Volatile var failDescribeCalls: Boolean = false
        @Volatile var delayWriteMs: Long = 0L

        fun clearAppData(newGeneration: String? = "inst-gen-B") {
            writtenItems.clear()
            idempotencyRecords.clear()
            currentGeneration.set(newGeneration)
        }

        val writeDescriptor = ToolDescriptor(
            name = "notes.create",
            description = "Create a note",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("title"))))
                put("properties", buildJsonObject {
                    put("title", buildJsonObject { put("type", "string"); put("minLength", 1) })
                })
            },
            outputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("noteId"))))
                put("properties", buildJsonObject {
                    put("noteId", buildJsonObject { put("type", "string") })
                })
            },
            requiredPermissions = listOf("notes.write"),
            sideEffect = SideEffect.WRITE,
            idempotency = IdempotencySpec(required = true, scope = "caller_and_tool"),
            outputDataClassification = DataClassification.METADATA
        )

        val dispatcher: AapDispatcher = AapDispatcher(
            appInfo = AppDescribeResult(
                appId = appId,
                appName = "Mock Notes",
                appVersion = "0.1.3",
                supportedProtocolVersions = listOf(AapConstants.PROTOCOL_VERSION),
                instanceGeneration = initialGeneration
            ),
            handlers = listOf(
                object : AapToolHandler {
                    override val descriptor: ToolDescriptor = writeDescriptor
                    override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                        if (delayWriteMs > 0L) delay(delayWriteMs)
                        val key = context.idempotencyKey!!
                        val existing = idempotencyRecords[key]
                        if (existing != null) {
                            return ToolExecutionOutcome(output = existing, replayed = true)
                        }
                        val title = context.arguments["title"]!!.jsonPrimitive.content
                        writtenItems.add(title)
                        val out = buildJsonObject { put("noteId", "n-${writtenItems.size}") }
                        idempotencyRecords[key] = out
                        return ToolExecutionOutcome(output = out, replayed = false)
                    }
                }
            ),
            instanceGenerationProvider = { currentGeneration.get() }
        )

        val transport: AapTransport = object : AapTransport {
            private val delegate = InMemoryAapTransport(dispatcher)
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String {
                if (failDescribeCalls && requestJson.contains(AapConstants.METHOD_APP_DESCRIBE)) {
                    throw RuntimeException("Simulated transient describe Binder failure")
                }
                return delegate.sendRaw(requestJson, caller, timeoutMs)
            }
        }
    }

    private suspend fun buildGatewayHarness(
        app: MockBusinessApp,
        approvalGate: ApprovalGate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
                ApprovalReceipt(
                    approvalId = request.approvalId,
                    decision = ApprovalDecision.APPROVED,
                    approvedRunId = request.runId,
                    approvedTrustScopeKey = request.trustRef.grantScopeKey,
                    approvedToolName = request.aapToolName,
                    approvedCanonicalArgsHash = request.canonicalArgsHash,
                    approvedCallerNamespace = request.callerNamespace
                )
        }
    ): Triple<PhoneGateway, GatewayAgentToolExecutor, SecureToolExecutor> {
        val discovery = object : EndpointDiscovery {
            override suspend fun discover(): DiscoveryResult {
                return DiscoveryResult(
                    trustedEndpoints = listOf(
                        DiscoveredEndpoint(
                            endpointKey = "pkg=com.paos.notes/NotesAgentService",
                            packageName = "com.paos.notes",
                            serviceName = "NotesAgentService",
                            verifiedUid = 10001,
                            certSha256 = "b".repeat(64),
                            transport = app.transport
                        )
                    ),
                    rejectedEndpoints = emptyList()
                )
            }
        }
        val permStore = InMemoryPermissionStore()
        val gateway = PhoneGateway(
            discovery = discovery,
            permissionStore = permStore,
            historyStore = InMemoryCallHistoryStore(),
            identityRegistryStore = InMemoryAppIdentityRegistryStore()
        )
        val discovered = gateway.rescanApps().first()
        permStore.grant(discovered.identity, "notes.write")
        val gwExec = GatewayAgentToolExecutor(gateway)
        val secure = SecureToolExecutor(
            toolExecutor = gwExec,
            approvalGate = approvalGate,
            pendingWriteJournal = InMemoryPendingWriteJournal(),
            remoteOperationLedger = InMemoryRemoteOperationLedger()
        )
        return Triple(gateway, gwExec, secure)
    }

    private val remoteCaller = TrustedCallerPrincipal(
        sourceKind = CallSourceKind.REMOTE_DEVICE,
        deviceId = "mac-race-test",
        deviceName = "MacBook",
        certSha256 = "c".repeat(64)
    )

    @Test
    fun p101_allSevenInstanceGenerationPrecisionRaceAndLegacyAppScenarios(): Unit = runBlocking {
        // Race 1: Gateway queryLiveAppInstanceGeneration passes -> APP wipes RIGHT BEFORE Binder dispatch!
        // Target APP's AapDispatcher MUST reject with APP_INSTANCE_CHANGED and ZERO business writes!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-race1-A")
            val (gateway, _, secure) = buildGatewayHarness(app)
            val tool = secure.listAuthorizedTools().first()
            gateway.onBeforeToolCallDispatchForTests = { _, _ ->
                // Simulate pm clear occurring AFTER Gateway & SecureToolExecutor checked generation A!
                app.clearAppData("inst-race1-B")
            }
            val res = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r1",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race1_Should_Not_Write") },
                    clientOperationId = "op-race1-001"
                )
            )
            assertEquals("APP_INSTANCE_CHANGED", res.toolResult.errorType)
            assertEquals("Target APP MUST NOT execute write after instance changed mid-dispatch!", 0, app.writtenItems.size)
        }

        // Race 2: Binder request already constructed with expectedAppInstanceGeneration=A -> APP wipes before execution!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-race2-A")
            val (gateway, _, _) = buildGatewayHarness(app)
            // Directly invoke callTool with expectedAppInstanceGeneration = "inst-race2-A" after APP wiped to B!
            app.clearAppData("inst-race2-B")
            val callRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject { put("title", "Race2_Should_Not_Write") },
                idempotencyKey = "k-race2-000001",
                expectedAppInstanceGeneration = "inst-race2-A"
            )
            assertTrue(callRes.envelope.isError)
            assertEquals("APP_INSTANCE_CHANGED", callRes.envelope.error?.data?.errorType)
            assertEquals("Target APP AapDispatcher MUST reject stale expectedAppInstanceGeneration with 0 writes", 0, app.writtenItems.size)
        }

        // Race 3: Target APP data cleared WHILE waiting for user approval -> rejected with 0 writes!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-race3-A")
            val approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                    // Clear target APP while approval dialog is open on screen!
                    app.clearAppData("inst-race3-B")
                    return ApprovalReceipt(
                        approvalId = request.approvalId,
                        decision = ApprovalDecision.APPROVED,
                        approvedRunId = request.runId,
                        approvedTrustScopeKey = request.trustRef.grantScopeKey,
                        approvedToolName = request.aapToolName,
                        approvedCanonicalArgsHash = request.canonicalArgsHash,
                        approvedCallerNamespace = request.callerNamespace
                    )
                }
            }
            val (_, _, secure) = buildGatewayHarness(app, approvalGate)
            val tool = secure.listAuthorizedTools().first()
            val res = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r3",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race3_ClearedDuringApproval") },
                    clientOperationId = "op-race3-001"
                )
            )
            assertEquals("APP_INSTANCE_CHANGED", res.toolResult.errorType)
            assertEquals("Zero writes permitted if APP wiped during approval", 0, app.writtenItems.size)
        }

        // Race 4: Live instance query fails while stale cached DiscoveredApp.instanceGeneration exists -> NO cache fallback!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-race4-A")
            val (_, gwExec, secure) = buildGatewayHarness(app)
            val tool = secure.listAuthorizedTools().first()
            // First write succeeds on generation A
            val first = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r4a",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race4_First") },
                    clientOperationId = "op-race4-001"
                )
            )
            assertTrue(first.toolResult.isSuccess)
            assertEquals(1, app.writtenItems.size)

            // Now live describe fails (e.g., transient IPC error) — stale cache still says "inst-race4-A"!
            app.failDescribeCalls = true
            assertNull(
                "GatewayAgentToolExecutor.queryAppInstanceGeneration MUST NOT fall back to cached generation!",
                gwExec.queryAppInstanceGeneration(tool.trustRef)
            )
            val replay = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r4b",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race4_First") },
                    clientOperationId = "op-race4-001"
                )
            )
            assertFalse("Replay MUST be refused when live generation query fails", replay.toolResult.isSuccess)
            assertEquals("APP_INSTANCE_CHANGED", replay.toolResult.errorType)
            assertEquals(1, app.writtenItems.size)
        }

        // Race 5: Original write times out (OUTCOME_UNKNOWN), then target APP wipes -> retry refused with 0 new writes!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-race5-A")
            app.delayWriteMs = 400L
            val (_, _, secure) = buildGatewayHarness(app)
            val tool = secure.listAuthorizedTools().first()
            val timedOut = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r5a",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race5_Slow") },
                    clientOperationId = "op-race5-001",
                    timeoutMs = 80L
                )
            )
            assertTrue("Expected timeout OUTCOME_UNKNOWN", timedOut.outcomeUncertain)
            delay(450L) // let original slow write finish, then wipe APP!
            app.clearAppData("inst-race5-B")
            app.delayWriteMs = 0L

            val retryAfterWipe = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r5b",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Race5_Slow") },
                    clientOperationId = "op-race5-001"
                )
            )
            assertFalse(retryAfterWipe.toolResult.isSuccess)
            assertEquals("APP_INSTANCE_CHANGED", retryAfterWipe.toolResult.errorType)
            assertEquals("New wiped APP instance MUST receive 0 writes on retry after timeout!", 0, app.writtenItems.size)
        }

        // Race 6: Legacy APP without instanceGeneration (null) -> initial approved write works, automatic replay CONSERVATIVELY REFUSED!
        run {
            val legacyApp = MockBusinessApp(initialGeneration = null)
            val (_, _, secure) = buildGatewayHarness(legacyApp)
            val tool = secure.listAuthorizedTools().first()
            val initial = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r6a",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Legacy_Initial") },
                    clientOperationId = "op-legacy-001"
                )
            )
            assertTrue("Initial approved write on legacy APP remains compatible", initial.toolResult.isSuccess)
            assertEquals(1, legacyApp.writtenItems.size)

            // Subsequent automatic replay on legacy APP (no instanceGeneration & UNKNOWN presence) MUST be conservatively refused!
            val replay = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r6b",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Legacy_Initial") },
                    clientOperationId = "op-legacy-001"
                )
            )
            assertFalse("Legacy APP without instanceGeneration must NOT allow unverified automatic replay", replay.toolResult.isSuccess)
            assertEquals("MANUAL_VERIFICATION_REQUIRED", replay.toolResult.errorType)
            assertEquals(1, legacyApp.writtenItems.size)
        }

        // Race 7: Normal APP restart / upgrade keeping SAME instanceGeneration -> legitimate idempotent replay SUCCEEDS with 0 duplicates!
        run {
            val app = MockBusinessApp(initialGeneration = "inst-stable-v1")
            val (_, _, secure) = buildGatewayHarness(app)
            val tool = secure.listAuthorizedTools().first()
            val first = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r7a",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Stable_Idempotent_Note") },
                    clientOperationId = "op-stable-001"
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, first.toolResult.status)
            assertEquals(1, app.writtenItems.size)

            // Same operationId with SAME instanceGeneration -> legitimate idempotent replay!
            val replay = secure.execute(
                SecureToolExecutionRequest(
                    runId = "r7b",
                    caller = remoteCaller,
                    trustRef = tool.trustRef,
                    aapToolName = "notes.create",
                    modelAlias = "notes__create",
                    arguments = buildJsonObject { put("title", "Stable_Idempotent_Note") },
                    clientOperationId = "op-stable-001"
                )
            )
            assertEquals(ToolExecutionStatus.REPLAYED, replay.toolResult.status)
            assertEquals("Legitimate replay must NOT duplicate business record", 1, app.writtenItems.size)
        }
    }
}
