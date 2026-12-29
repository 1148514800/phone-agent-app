package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.CloudDispatchTestHooks
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressDataScope.PRIVATE_CONTENT
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressStore
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelRequestOrigin.BACKGROUND_PROACTIVE_AI
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PermissionStore
import com.paos.gateway.TrustedAppIdentity
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryGrant
import com.paos.memory.MemoryGrantScope
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemoryRepository
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSecretStore
import com.paos.phoneagent.security.AutonomousGrantLedger
import com.paos.phoneagent.security.GrantOrigin
import com.paos.phoneagent.security.LedgerHealth
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.security.PermissionCoordinator
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.MemoryCloudEgressDecision
import com.paos.phoneagent.session.SessionNoticeCode
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.FULL_AUTONOMOUS
import com.paos.phoneagent.ui.ExecutionAuthorityLevel.STANDARD
import com.paos.phoneagent.ui.ThemeSettingsStore
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercise the real routing policy, runtime, history and OpenAI HTTP writer, not just grant predicates. */
class Phase383AuthorityHttpTrapTest {
    private companion object {
        const val MEMORY = "MEM_ORCHID_383"
        const val NOTE = "NOTE_PRIVATE_383"
        const val DERIVED = "ASSISTANT_DERIVED_383"
        const val QUERY = "Describe the orchid collection"
        val notes = AgentAppTrustRef("local", "android-binder", "pkg=com.paos.notes;cert=testcert", "paos.notes", "Notes")
        val scopeKey = notes.grantScopeKey

        fun reply(text: String = "ok") =
            """{"choices":[{"index":0,"message":{"role":"assistant","content":"$text"},"finish_reason":"stop"}]}"""

        fun call(id: String) = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[
              {"type":"function","id":"$id","function":{"name":"notes__list","arguments":"{}"}}
            ]},"finish_reason":"tool_calls"}]}
        """.trimIndent()

        fun config(server: LoopbackModelServer, streaming: Boolean = false) = ModelProviderConfig(
            providerName = "Trap", baseUrl = server.baseUrl, modelId = "test-383",
            allowInsecureHttpForTests = true, streamingEnabled = streaming
        )
    }

    /** Pause a worker exactly at the desired operation. Never rely on a sleep to win a race. */
    private class Gate {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)

        fun pause() {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Test did not release worker" }
        }

        suspend fun whilePaused(action: suspend () -> Unit) {
            try {
                assertTrue("Worker did not reach barrier", entered.await(5, TimeUnit.SECONDS))
                action()
            } finally {
                release.countDown()
            }
        }
    }

    private class Fixture(
        val repo: MemoryRepository = InMemoryMemoryRepository(),
        val permissions: PermissionStore = InMemoryPermissionStore(),
        val cloud: CloudEgressStore = InMemoryCloudEgressStore(),
        val stopRun: () -> Unit = {}
    ) {
        val prefs = FakeSharedPreferences()
        val manager = MemoryLifecycleManager(repo)
        val settings = ThemeSettingsStore(null, prefsOverride = FakeSharedPreferences())
        val ledger by lazy { AutonomousGrantLedger(null, prefsOverride = prefs, guardOverride = FakeSharedPreferences()) }
        val coordinator by lazy { PermissionCoordinator(ledger, permissions, cloud, repo, settings, stopRun, manager) }
        val routing = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
        val models = ModelConfigStore(null, FakeSecretStore(), routing, prefsOverride = FakeSharedPreferences())
        val executions = AtomicInteger()
        val discoveries = AtomicInteger()

        suspend fun migrate() {
            assertTrue(ledger.reconcileLegacyMigrationOnStartup(false, permissions, cloud, repo).commitSucceeded)
        }

        suspend fun memory(subject: String = "Orchid collection", marker: String = MEMORY) =
            manager.createMemory(MemoryCategory.PREFERENCE, subject, "Private detail: $marker").getOrThrow()

        fun controller(cfg: ModelProviderConfig): AgentSessionController {
            models.saveConfig(cfg, "sk-test-383").getOrThrow()
            val interactions = SharedUiInteractionCoordinator { settings.authorityLevel.value }
            val schema = buildJsonObject { put("type", "object") }
            val tool = AgentCallableTool(
                trustRef = notes, aapToolName = "notes.list", description = "List notes",
                inputSchema = schema, outputSchema = schema, requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY, idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
            val executor = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools(): List<AgentCallableTool> {
                    discoveries.incrementAndGet()
                    return listOf(tool)
                }
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    executions.incrementAndGet()
                    return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("text", NOTE) })
                }
            }
            return AgentSessionController(
                secureToolExecutor = SecureToolExecutor(executor, interactions, InMemoryPendingWriteJournal()),
                interactionCoordinator = interactions, modelConfigStore = models, cloudEgressStore = cloud,
                memoryManager = manager, modelRoutingPolicy = routing, authorityLevelProvider = { settings.authorityLevel.value },
                autonomousGrantLedger = ledger, permissionCoordinator = coordinator
            )
        }
    }

    private suspend fun AgentSessionController.finishTurn(shouldComplete: Boolean = true) {
        awaitTurnIdle()
        if (shouldComplete) {
            assertNull(lastError.value)
            assertEquals(RunState.COMPLETED, runStatus.value.state)
        }
    }

    private suspend fun AgentSessionController.decideMemory(
        entry: MemoryEntry, fp: String, decision: MemoryCloudEgressDecision
    ) {
        val prompt = pendingMemoryEgress.awaitPrompt(5_000)
        assertEquals(fp, prompt.providerFingerprint)
        assertEquals(entry.memoryId, prompt.memories.single().memoryId)
        assertEquals(entry.revision, prompt.memories.single().revision)
        resolveMemoryEgress(decision)
    }

    @Test
    fun revokedButStillEnabledGrants_blockContentAndDerivedHistory_evenInFullAutonomous(): Unit = runBlocking {
        LoopbackModelServer(listOf(call("allowed"), reply(DERIVED), call("revoked"), reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            val mem = f.memory()
            f.coordinator.changeAuthority(FULL_AUTONOMOUS, emptyList()).getOrThrow()
            f.coordinator.setMemory(mem.memoryId, fp, true, mem.revision).getOrThrow()
            f.coordinator.setCloud(scopeKey, fp, PRIVATE_CONTENT, true).getOrThrow()
            val chat = f.controller(cfg)
            chat.sendMessage(QUERY)
            chat.finishTurn()
            assertEquals(2, trap.capturedBodies.size)
            assertTrue(trap.capturedBodies.first().contains(MEMORY))
            assertTrue(trap.capturedBodies.last().contains(NOTE))
            assertEquals(DERIVED, chat.messages.value.last().text)

            // Simulate the gap after the durable revocation but before physical deletion in either store.
            assertTrue(f.ledger.recordUserCloudEgressRevoked(scopeKey, fp, PRIVATE_CONTENT))
            assertTrue(f.ledger.recordUserMemoryCloudRevoked(mem.memoryId, fp))
            assertTrue(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
            assertTrue(f.repo.listAllGrants().single().enabled)
            chat.sendMessage("$QUERY and check notes again")
            val prompt = withTimeout(5_000) { chat.pendingEgress.filterNotNull().first() }
            assertEquals(PRIVATE_CONTENT, prompt.request.dataScope)
            assertEquals(scopeKey, prompt.request.trustRef.grantScopeKey)
            chat.resolveCloudEgress(CloudEgressPromptDecision.DENY)
            chat.finishTurn()
            val denied = trap.capturedBodies.drop(2)
            assertEquals(2, f.executions.get())
            assertEquals(2, denied.size)
            assertTrue(denied.first().contains("check notes again"))
            assertTrue(denied.last().contains("revoked")) // tool call id, not a skipped tool loop
            for (marker in listOf(MEMORY, NOTE, DERIVED)) assertFalse(marker, denied.any { it.contains(marker) })
        }
    }

    @Test
    fun legacyForegroundGrants_requireFreshConsentPerProviderAndRevision_backgroundGrantSurvives(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { a ->
            LoopbackModelServer(listOf(reply())).use { b ->
                val f = Fixture()
                val cfgA = config(a)
                val cfgB = config(b)
                val fpA = cfgA.computeFingerprint()
                val fpB = cfgB.computeFingerprint()
                val mem = f.memory()
                val old = f.memory("Cedar garden", "OLD_CEDAR_383")
                // v0.4.8 wrote the same ordinary PRIVATE_CONTENT row for autonomous and manual grants.
                val legacy = listOf(
                    f.manager.grantForegroundCloudAccess(mem.memoryId, fpA).getOrThrow(),
                    f.manager.grantForegroundCloudAccess(mem.memoryId, fpB).getOrThrow(),
                    f.manager.grantForegroundCloudAccess(old.memoryId, fpA).getOrThrow()
                )
                val newer = old.copy(revision = old.revision + 1, content = "NEW_CEDAR_383")
                assertTrue(f.repo.updateWithRevision(newer, old.revision)) // stale grant deliberately left behind
                val background = f.manager.setBackgroundTaskMemoryGrants("routine", 7, listOf(mem.memoryId), fpA).getOrThrow()
                assertEquals(1, background.size)
                val oldKey = AutonomousGrantLedger.memoryCloudKey(old.memoryId, fpA)
                val oldState = """{"schemaVersion":1,"initialized":true,"memoryCloudOrigins":{"$oldKey":"USER_GRANTED"}}"""
                assertTrue(f.prefs.edit().putString(AutonomousGrantLedger.KEY_LEDGER_STATE, oldState).commit())
                f.migrate()
                assertTrue(f.ledger.state.value.legacyMigrationNoticePending)
                assertFalse(f.repo.listAllGrants().any { it.enabled && it.scope == MemoryGrantScope.FOREGROUND_CLOUD })
                for (grant in legacy) {
                    val key = AutonomousGrantLedger.memoryCloudKey(grant.memoryId, grant.providerFingerprint)
                    assertEquals(GrantOrigin.LEGACY_UNVERIFIED, f.ledger.state.value.memoryCloudOrigins[key])
                }
                val chat = f.controller(cfgA)
                // Cleanup removed the rows. Full Autonomous must not treat the absence as fresh consent.
                f.coordinator.changeAuthority(FULL_AUTONOMOUS, emptyList()).getOrThrow()
                chat.sendMessage(QUERY)
                chat.finishTurn()
                assertTrue(a.capturedBodies.single().contains(QUERY))
                assertFalse(a.capturedBodies.single().contains(MEMORY))
                f.coordinator.changeAuthority(STANDARD, emptyList()).getOrThrow()
                // Reintroduce stale enabled rows: the execution boundary must not rely on migration cleanup.
                for (grant in legacy) assertTrue(f.repo.upsertGrant(grant))
                chat.sendMessage(QUERY)
                chat.decideMemory(mem, fpA, MemoryCloudEgressDecision.DENY)
                chat.finishTurn()
                chat.sendMessage("Describe the cedar garden")
                chat.decideMemory(newer, fpA, MemoryCloudEgressDecision.DENY)
                chat.finishTurn()
                assertEquals(3, a.capturedBodies.size)
                assertTrue(a.capturedBodies[1].contains(QUERY))
                assertTrue(a.capturedBodies.last().contains("cedar garden"))
                assertFalse(a.capturedBodies.any { it.contains(MEMORY) || it.contains("CEDAR_383") })

                chat.sendMessage(QUERY)
                chat.decideMemory(mem, fpA, MemoryCloudEgressDecision.ALLOW_PERSISTENT)
                chat.finishTurn()
                assertTrue(f.ledger.allowsPersistentMemory(mem.memoryId, mem.revision, fpA))
                assertFalse(f.ledger.allowsPersistentMemory(mem.memoryId, mem.revision, fpB))
                chat.sendMessage(QUERY)
                chat.finishTurn() // the freshly confirmed exact revision is reusable
                assertEquals(5, a.capturedBodies.size)
                assertTrue(a.capturedBodies.takeLast(2).all { it.contains(MEMORY) })
                val chatB = f.controller(cfgB)
                chatB.sendMessage(QUERY)
                chatB.decideMemory(mem, fpB, MemoryCloudEgressDecision.DENY)
                chatB.finishTurn()
                assertTrue(b.capturedBodies.single().contains(QUERY))
                assertFalse(b.capturedBodies.single().contains(MEMORY))
                assertEquals(background, f.repo.listGrantsForTask("routine", 7))
                val allowed = f.manager.policy.filterAuthorizedForBackgroundTask(
                    f.repo.listActive(), "routine", 7, fpA, f.repo.listAllGrants()
                ).first
                assertEquals(mem.memoryId, allowed.single().memoryId)
            }
        }
    }

    @Test
    fun earlierLedgerConsent_doesNotCoverNewRevisionEvenWithMatchingRawGrant(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            val old = f.memory()
            f.coordinator.setMemory(old.memoryId, fp, true, old.revision).getOrThrow()
            val updated = old.copy(content = "NEW_ORCHID_383", revision = old.revision + 1)
            assertTrue(f.repo.updateWithRevision(updated, old.revision))
            val raw = f.manager.grantForegroundCloudAccess(updated.memoryId, fp).getOrThrow()
            assertTrue(raw.enabled && raw.memoryRevision == updated.revision)
            assertTrue(f.ledger.allowsPersistentMemory(old.memoryId, old.revision, fp))
            assertFalse(f.ledger.allowsPersistentMemory(updated.memoryId, updated.revision, fp))

            val chat = f.controller(cfg)
            chat.sendMessage(QUERY)
            chat.decideMemory(updated, fp, MemoryCloudEgressDecision.DENY)
            chat.finishTurn()
            val body = trap.capturedBodies.single()
            assertTrue(body.contains(QUERY))
            assertFalse(body.contains(MEMORY) || body.contains(updated.content))
        }
    }

    @Test
    fun revocationWhileBuildingHistory_dropsDerivedReply_evenIfSameRevisionIsRegranted(): Unit = runBlocking {
        val gate = Gate()
        val raw = InMemoryMemoryRepository()
        val repo = object : MemoryRepository by raw {
            @Volatile var pauseRead = false
            override suspend fun listAllGrants(): List<MemoryGrant> {
                val snapshot = raw.listAllGrants()
                if (pauseRead) {
                    pauseRead = false
                    gate.pause()
                }
                return snapshot
            }
        }
        LoopbackModelServer(listOf(reply(DERIVED), reply())).use { trap ->
            val f = Fixture(repo)
            f.migrate()
            val mem = f.memory()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            f.coordinator.setMemory(mem.memoryId, fp, true, mem.revision).getOrThrow()
            val chat = f.controller(cfg)
            chat.sendMessage(QUERY)
            chat.finishTurn()
            assertTrue(trap.capturedBodies.single().contains(MEMORY))
            assertEquals(DERIVED, chat.messages.value.last().text)

            // This unrelated turn can only encounter a grant while validating the previous assistant message.
            repo.pauseRead = true
            val building = async(Dispatchers.IO) { chat.sendMessage("Explain lunar phases") }
            gate.whilePaused {
                assertTrue(f.ledger.recordUserMemoryCloudRevoked(mem.memoryId, fp))
                assertTrue(raw.listAllGrants().single().enabled)
            }
            building.await()
            chat.finishTurn(shouldComplete = false) // revoked run may abort or proceed with clean history
            assertTrue(f.ledger.recordUserMemoryCloudGranted(mem.memoryId, fp, mem.revision))
            chat.sendMessage("Describe solar eclipses")
            chat.finishTurn()
            val after = trap.capturedBodies.drop(1)
            assertTrue(after.last().contains("solar eclipses"))
            assertFalse(after.any { it.contains(MEMORY) || it.contains(DERIVED) })
        }
    }

    @Test
    fun newRunDuringCloudRevocation_rejectedWhileRawGrantIsStillReadable(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { trap ->
            val gate = Gate()
            val f = Fixture(stopRun = gate::pause)
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            f.coordinator.setCloud(scopeKey, fp, PRIVATE_CONTENT, true).getOrThrow()
            val chat = f.controller(cfg)
            val revoking = async(Dispatchers.IO) { f.coordinator.setCloud(scopeKey, fp, PRIVATE_CONTENT, false) }
            gate.whilePaused {
                assertEquals(LedgerHealth.MUTATING, f.ledger.health.value)
                assertTrue(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
                chat.sendMessage("List my notes during revoke")
                chat.finishTurn(shouldComplete = false)
                assertEquals(SessionNoticeCode.CLOUD_AUTH_REVOKED, chat.lastErrorNotice.value?.code)
                assertEquals(0, f.discoveries.get())
            }
            revoking.await().getOrThrow()
            assertFalse(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
            assertTrue(trap.capturedBodies.isEmpty())
        }
    }

    @Test
    fun cloudRevocationAfterPermit_cannotWritePreparedToolOutputToSocket(): Unit = runBlocking {
        LoopbackModelServer(listOf(call("race"), reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            f.coordinator.setCloud(scopeKey, fp, PRIVATE_CONTENT, true).getOrThrow()
            val chat = f.controller(cfg)
            val gate = Gate()
            val sends = AtomicInteger()
            chat.dispatchTestHooks = CloudDispatchTestHooks(onAfterEnterNetworkSend = {
                if (sends.incrementAndGet() == 2) gate.pause()
            })
            chat.sendMessage("List my notes")
            gate.whilePaused {
                assertEquals(1, f.executions.get())
                assertTrue(f.ledger.recordUserCloudEgressRevoked(scopeKey, fp, PRIVATE_CONTENT))
                assertTrue(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
            }
            chat.finishTurn(shouldComplete = false)
            assertEquals(RunState.FAILED, chat.runStatus.value.state)
            assertEquals(2, sends.get())
            assertTrue(trap.capturedBodies.single().contains("List my notes"))
            assertFalse(trap.capturedBodies.any { it.contains(NOTE) })
            assertEquals(0, f.routing.activePermitCount())
        }
    }

    @Test
    fun regrantAtLastCloudSendGateDoesNotReviveAPreparedBody() = runBlocking {
        LoopbackModelServer(listOf(call("old"), reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            f.coordinator.setCloud(scopeKey, fp, PRIVATE_CONTENT, true).getOrThrow()
            val original = f.ledger.epoch
            val chat = f.controller(cfg)
            val gate = Gate()
            val sends = AtomicInteger()
            chat.dispatchTestHooks = CloudDispatchTestHooks(onAfterEnterNetworkSend = {
                if (sends.incrementAndGet() == 2) gate.pause()
            })
            chat.sendMessage("List my notes")
            gate.whilePaused {
                assertEquals(1, f.executions.get())
                // Keep the backing grant unchanged. A collector cannot notice this revoke.
                assertTrue(f.ledger.recordUserCloudEgressRevoked(scopeKey, fp, PRIVATE_CONTENT))
                assertTrue(f.ledger.recordUserCloudEgressGranted(scopeKey, fp, PRIVATE_CONTENT))
                assertTrue(f.ledger.allowsPersistentCloud(scopeKey, fp, PRIVATE_CONTENT))
                assertTrue(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
                assertNotNull(f.ledger.runDenialReason(original))
            }
            chat.finishTurn(shouldComplete = false)
            assertEquals(RunState.FAILED, chat.runStatus.value.state)
            assertEquals(2, sends.get())
            assertEquals(1, trap.capturedBodies.size)
            assertFalse(trap.capturedBodies.single().contains(NOTE))
            assertEquals(0, f.routing.activePermitCount())
        }
    }

    @Test
    fun localRegrantWhileWaitingForCloudApprovalVetoesTheOldDialog() = runBlocking {
        LoopbackModelServer(listOf(call("pending"), reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val cfg = config(trap)
            val fp = cfg.computeFingerprint()
            val identity = TrustedAppIdentity(notes.deviceId, notes.transportKind, notes.principalId, notes.appId)
            f.coordinator.setLocal(identity, "notes.read", true).getOrThrow()
            val chat = f.controller(cfg)
            chat.sendMessage("List my notes")
            val dialog = withTimeout(5_000) { chat.pendingEgress.filterNotNull().first() }
            assertEquals(PRIVATE_CONTENT, dialog.request.dataScope)
            f.coordinator.setLocal(identity, "notes.read", false).getOrThrow()
            f.coordinator.setLocal(identity, "notes.read", true).getOrThrow()
            assertTrue(f.permissions.isGranted(identity, "notes.read"))
            chat.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ALWAYS)
            chat.finishTurn(shouldComplete = false)
            assertFalse(f.cloud.isAllowed(scopeKey, fp, PRIVATE_CONTENT))
            assertEquals(1, f.executions.get())
            assertEquals(1, trap.capturedBodies.size)
            assertFalse(trap.capturedBodies.single().contains(NOTE))
            assertEquals(0, f.routing.activePermitCount())
        }
    }

    @Test
    fun revokingMemoryAfterStreamPermit_blocksFirstByteAndAnyFallback(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            val mem = f.memory()
            val cfg = config(trap, streaming = true)
            val fp = cfg.computeFingerprint()
            f.coordinator.setMemory(mem.memoryId, fp, true, mem.revision).getOrThrow()
            val chat = f.controller(cfg)
            val gate = Gate()
            chat.dispatchTestHooks = CloudDispatchTestHooks(onAfterEnterNetworkSend = { gate.pause() })
            chat.sendMessage(QUERY)
            gate.whilePaused {
                assertTrue(f.ledger.recordUserMemoryCloudRevoked(mem.memoryId, fp))
                assertTrue(f.repo.listAllGrants().single().enabled)
            }
            chat.finishTurn(shouldComplete = false)
            assertEquals(RunState.FAILED, chat.runStatus.value.state)
            assertTrue(trap.capturedBodies.isEmpty())
            assertEquals(0, f.routing.activePermitCount())
        }
    }

    @Test
    fun disablingFullAutonomousWhileBackgroundRequestWaits_forbidsDispatch(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { trap ->
            val f = Fixture()
            f.migrate()
            f.coordinator.changeAuthority(FULL_AUTONOMOUS, emptyList()).getOrThrow()
            val chat = f.controller(config(trap))
            val gate = Gate()
            val epoch = f.ledger.epoch
            val provider = requireNotNull(f.models.buildProvider(
                origin = BACKGROUND_PROACTIVE_AI,
                dispatchTestHooks = CloudDispatchTestHooks(onAfterEnterNetworkSend = { gate.pause() })
            ))
            val waiting = async(Dispatchers.IO) {
                chat.sharedAgentRuntime.executeRun(
                    userMessage = "Scheduled summary", priorMessages = emptyList(), modelProvider = provider,
                    executionPolicy = AgentRunExecutionPolicy(
                        readOnlyOnly = true, allowRemoteDevices = false, allowInteractivePrompts = false,
                        taskCloudEgressEvaluator = { _, _, _ -> false },
                        livePolicyRecheck = { f.ledger.runDenialReason(epoch) }
                    )
                )
            }
            gate.whilePaused {
                assertEquals(FULL_AUTONOMOUS, f.settings.authorityLevel.value)
                f.coordinator.changeAuthority(STANDARD, emptyList()).getOrThrow()
                assertEquals(STANDARD, f.settings.authorityLevel.value)
                assertNotNull(f.ledger.runDenialReason(epoch))
            }
            val result = waiting.await()
            assertTrue(result.errorMessage.orEmpty().contains("AUTHORIZATION_REVOKED"))
            assertEquals(0, f.routing.activePermitCount())
            assertTrue(trap.capturedBodies.isEmpty())
        }
    }

    private enum class Fault(val failCommit: Boolean = true) {
        REVOKE_LOCAL, REVOKE_APP, REVOKE_CLOUD, REVOKE_ALL_CLOUD, REVOKE_MEMORY, REGRANT,
        LOCAL_STORE(false), CLOUD_STORE(false), MEMORY_STORE(false), LEDGER_AND_STORE
    }

    @Test
    fun tenPersistenceFailures_stopPreparedRequestAndRejectNewRunBeforeToolDiscovery(): Unit = runBlocking {
        LoopbackModelServer(listOf(reply())).use { trap ->
            for (fault in Fault.entries) {
                exerciseFault(fault, trap)
            }
        }
    }

    private suspend fun exerciseFault(fault: Fault, trap: LoopbackModelServer) {
        val cfg = config(trap)
        val fp = cfg.computeFingerprint()
        val identity = TrustedAppIdentity(notes.deviceId, notes.transportKind, notes.principalId, notes.appId)
        val rawLocal = InMemoryPermissionStore()
        val rawCloud = InMemoryCloudEgressStore()
        val rawMemory = InMemoryMemoryRepository()
        val stops = AtomicInteger()
        val failedWrites = AtomicInteger()
        val f = Fixture(
            permissions = object : PermissionStore by rawLocal {
                override fun revoke(identity: TrustedAppIdentity, permission: String) {
                    if (fault == Fault.LOCAL_STORE) failedWrites.incrementAndGet() else rawLocal.revoke(identity, permission)
                }
            },
            cloud = object : CloudEgressStore by rawCloud {
                override fun revoke(appGrantScopeKey: String, providerFingerprint: String, scope: CloudEgressDataScope) {
                    if (fault == Fault.CLOUD_STORE || fault == Fault.LEDGER_AND_STORE) failedWrites.incrementAndGet()
                    else rawCloud.revoke(appGrantScopeKey, providerFingerprint, scope)
                }
            },
            repo = object : MemoryRepository by rawMemory {
                override suspend fun revokeGrantById(grantId: String) {
                    // Even the coordinator's second pass over remaining rows must fail.
                    if (fault == Fault.MEMORY_STORE) failedWrites.incrementAndGet() else rawMemory.revokeGrantById(grantId)
                }
            },
            // Deliberately do not cancel here: the final HTTP recheck must also work when cancellation is late.
            stopRun = { stops.incrementAndGet() }
        )
        f.migrate()
        val c = f.coordinator
        val mem = f.memory()
        c.changeAuthority(FULL_AUTONOMOUS, emptyList()).getOrThrow()
        c.setLocal(identity, "notes.read", true).getOrThrow()
        c.setCloud(scopeKey, fp, PRIVATE_CONTENT, true).getOrThrow()
        c.setMemory(mem.memoryId, fp, true, mem.revision).getOrThrow()
        if (fault == Fault.REGRANT) c.setLocal(identity, "notes.read", false).getOrThrow()
        val beforeStops = stops.get()
        val chat = f.controller(cfg)
        val gate = Gate()
        chat.dispatchTestHooks = CloudDispatchTestHooks(onAfterEnterNetworkSend = { gate.pause() })
        chat.sendMessage(QUERY)
        gate.whilePaused {
            f.prefs.failNextCommit.set(fault.failCommit)
            val result = when (fault) {
                Fault.REVOKE_LOCAL, Fault.LOCAL_STORE -> c.setLocal(identity, "notes.read", false)
                Fault.REVOKE_APP -> c.revokeLocalApp(identity)
                Fault.REVOKE_CLOUD, Fault.CLOUD_STORE, Fault.LEDGER_AND_STORE -> c.setCloud(scopeKey, fp, PRIVATE_CONTENT, false)
                Fault.REVOKE_ALL_CLOUD -> c.revokeCloud()
                Fault.REVOKE_MEMORY, Fault.MEMORY_STORE -> c.revokeMemory(mem.memoryId, fp)
                Fault.REGRANT -> c.setLocal(identity, "notes.read", true)
            }
            assertTrue(fault.name, result.isFailure)
            assertFalse(fault.name, f.prefs.failNextCommit.get())
            assertEquals(fault.name, !fault.failCommit || fault == Fault.LEDGER_AND_STORE, failedWrites.get() > 0)
            assertTrue(fault.name, stops.get() > beforeStops)
            assertEquals(fault.name, STANDARD, f.settings.authorityLevel.value)
            assertEquals(fault.name, LedgerHealth.PERSISTENCE_UNCERTAIN, f.ledger.health.value)
            assertTrue(fault.name, c.autoGrant(emptyList()).persistenceFailed)
            assertFalse(fault.name, f.ledger.canAutoMemory(mem.memoryId, mem.revision, fp))
            assertFalse(fault.name, f.ledger.canAutoCloud(scopeKey, fp, PRIVATE_CONTENT))
        }
        chat.finishTurn(shouldComplete = false)
        assertTrue(fault.name, trap.capturedBodies.isEmpty())
        val discoveriesBefore = f.discoveries.get()
        chat.sendMessage("List notes despite stale grants")
        chat.finishTurn(shouldComplete = false)
        assertEquals(fault.name, SessionNoticeCode.CLOUD_AUTH_REVOKED, chat.lastErrorNotice.value?.code)
        assertEquals(fault.name, discoveriesBefore, f.discoveries.get())
        assertEquals(fault.name, 0, f.routing.activePermitCount())
        assertTrue(fault.name, trap.capturedBodies.isEmpty())
    }
}
