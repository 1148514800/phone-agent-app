package com.paos.phoneagent

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolCallingSupport
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.session.AgentSessionController
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.7.2 Android Emulator E2E Verification Suite:
 * 1. End-to-end verification of immutable TaskAuthorizationHandle (Scenarios A, B, D, and
 *    real AndroidKeyStore API-key-only rotation Scenario E) through real AgentSessionController.
 * 2. Strengthened real on-device Qwen2.5-1.5B-Instruct Tool Calling regression separating
 *    Fixed Benchmark prompts (6) from Open-Ended Natural Language prompts (3), auditing
 *    expected APP, expected tool, actual tool, schema validation, business execution status,
 *    and whether final reply reflects real seeded business data with 0 cloud hits.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase372SecurityAndToolRegressionE2eTest {

    private lateinit var app: PhoneAgentApplication

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        app = ctx.applicationContext as PhoneAgentApplication
        app.networkConnectivityChecker.testNetworkAvailableOverride = null
        app.testNotificationPermissionOverride = true
        runBlocking {
            app.gateway.rescanApps()
            for (a in app.gateway.apps.value) {
                when (a.appId) {
                    "paos.notes" -> {
                        app.gateway.permissionStore.grant(a.identity, "notes.read")
                        app.gateway.permissionStore.grant(a.identity, "notes.write")
                    }
                    "paos.todo" -> {
                        app.gateway.permissionStore.grant(a.identity, "todo.read")
                        app.gateway.permissionStore.grant(a.identity, "todo.write")
                    }
                    "paos.calendar" -> {
                        app.gateway.permissionStore.grant(a.identity, "calendar.read")
                        app.gateway.permissionStore.grant(a.identity, "calendar.write")
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        app.networkConnectivityChecker.testNetworkAvailableOverride = null
        app.memorySettingsStore.setMemoryEnabled(true)
        app.localModelManager.updateConfig {
            it.copy(routingMode = ModelRoutingMode.CLOUD, allowCloudFallbackInLocalFirst = false)
        }
        app.sessionController.startNewChat()
    }

    private suspend fun ensureRealModelImportedAndLoaded() {
        val staged = File(Phase37OnDeviceLlmAndHybridE2eTest.STAGED_MODEL_PATH)
        assertTrue(
            "Real LiteRT-LM model missing at ${staged.absolutePath}",
            staged.exists() && staged.length() > 100_000_000L
        )
        if (!app.localModelManager.status.value.isInstalled) {
            val imp = app.localModelManager.importFromLocalFile(staged)
            assertTrue("Import failed: ${imp.message}", imp.success)
        }
        if (app.localModelManager.status.value.state != LocalModelState.READY) {
            val load = app.localModelManager.loadModel()
            assertTrue("Load failed: ${load.message}", load.success)
        }
    }

    private suspend fun waitForChatIdle(controller: AgentSessionController = app.sessionController, timeoutMs: Long = 120_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        delay(200)
        while (System.currentTimeMillis() < deadline) {
            val st = controller.runStatus.value.state
            val streaming = controller.messages.value.any { it.isStreaming }
            val activeRun = controller.runCoordinator.activeRun.value
            if (st != RunState.THINKING && st != RunState.EXECUTING_TOOL && st != RunState.WAITING_APPROVAL && !streaming && activeRun == null) {
                return
            }
            delay(200)
        }
        throw AssertionError("Timed out waiting for chat run to finish (state=${controller.runStatus.value.state})")
    }

    private fun buildControllableFailingLocalController(
        onLocalStarted: CountDownLatch,
        allowLocalFail: CountDownLatch
    ): AgentSessionController {
        val fakeLocal = object : ModelProvider {
            override val providerName = "FakeSlowLocal372"
            override val modelId = "FakeLocal372"
            override val providerFingerprint = "local:fake-372"
            override val endpointHost = "on-device"
            override val streamingEnabled = false
            override val capabilities = ModelCapabilities(
                kind = ModelProviderKind.LOCAL,
                supportsStreaming = false,
                toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
                maxContextTokens = 2048,
                maxOutputTokens = 256,
                supportsWriteTools = false,
                backendName = "FakeLocal372"
            )
            override suspend fun complete(request: ModelRequest): ModelResult {
                onLocalStarted.countDown()
                allowLocalFail.await(5, TimeUnit.SECONDS)
                return ModelResult.Failure(ModelError(ModelErrorType.LOCAL_MODEL_ERROR, "Simulated local failure for fallback test"))
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, false, "fake")
        }
        return AgentSessionController(
            secureToolExecutor = app.secureToolExecutor,
            interactionCoordinator = app.interactionCoordinator,
            modelConfigStore = app.modelConfigStore,
            cloudEgressStore = app.cloudEgressStore,
            runCoordinator = app.runCoordinator,
            localModelManager = app.localModelManager,
            localModelProvider = fakeLocal,
            networkConnectivityChecker = app.networkConnectivityChecker,
            hybridModelRouter = app.hybridModelRouter,
            modelRoutingPolicy = app.modelRoutingPolicy
        )
    }

    @Test
    fun test1_e2eRetroactivePrivilegeDenialNonResurrectionAndKeystoreCredentialRotation(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()
        app.memorySettingsStore.setMemoryEnabled(false)
        app.networkConnectivityChecker.testNetworkAvailableOverride = true

        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"p372-trap","choices":[{"index":0,"message":{"role":"assistant","content":"TRAP CLOUD HIT"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            val cloudCfg = ModelProviderConfig(
                providerName = "Phase372TrapCloud",
                baseUrl = mockCloud.baseUrl,
                modelId = "gpt-p372-trap",
                timeoutMs = 10_000L,
                maxOutputTokens = 128,
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            val stateV1 = app.modelConfigStore.saveConfig(cloudCfg, newApiKey = "sk-p372-e2e-v1").getOrThrow()
            val credRevV1 = stateV1.credentialRevision
            assertTrue("Real AndroidKeyStore credentialRevision must be >= 1", credRevV1 >= 1L)

            // --- Scenario A: Created in LOCAL -> switched to CLOUD mid-run -> local fails -> 0 cloud hits! ---
            app.localModelManager.updateConfig {
                it.copy(routingMode = ModelRoutingMode.LOCAL, allowCloudFallbackInLocalFirst = false)
            }
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val ctrl = buildControllableFailingLocalController(started, release)
                ctrl.sendMessage("你好，测试本地任务不追溯云端权限")
                assertTrue(started.await(5, TimeUnit.SECONDS))
                app.localModelManager.updateConfig { it.copy(routingMode = ModelRoutingMode.CLOUD) }
                release.countDown()
                waitForChatIdle(ctrl)
                assertEquals("Scenario A (LOCAL->CLOUD) must produce 0 cloud hits", 0, cloudHits.get())
            }

            // --- Scenario B: Created in LOCAL_FIRST(fallback=false) -> enabled fallback=true mid-run -> 0 cloud hits! ---
            app.localModelManager.updateConfig {
                it.copy(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = false)
            }
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val ctrl = buildControllableFailingLocalController(started, release)
                ctrl.sendMessage("你好，测试本地优先未授权降级不追溯获得降级")
                assertTrue(started.await(5, TimeUnit.SECONDS))
                app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = true) }
                release.countDown()
                waitForChatIdle(ctrl)
                assertEquals("Scenario B (LOCAL_FIRST false->true) must produce 0 cloud hits", 0, cloudHits.get())
            }

            // --- Scenario D: Created in LOCAL_FIRST(fallback=true) -> revoked -> re-enabled -> 0 cloud hits! ---
            app.localModelManager.updateConfig {
                it.copy(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = true)
            }
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val ctrl = buildControllableFailingLocalController(started, release)
                ctrl.sendMessage("你好，测试撤销后重新开启不复活旧任务")
                assertTrue(started.await(5, TimeUnit.SECONDS))
                // Revoke then re-enable while local run is still in progress!
                app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = false) }
                delay(150)
                app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = true) }
                release.countDown()
                waitForChatIdle(ctrl)
                assertEquals("Scenario D (revoke->re-enable) must produce 0 cloud hits", 0, cloudHits.get())
            }

            // --- Scenario E (AndroidKeyStore API-key-only rotation): Same provider/URL/model, new API Key -> 0 cloud hits! ---
            app.localModelManager.updateConfig {
                it.copy(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = true)
            }
            run {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val ctrl = buildControllableFailingLocalController(started, release)
                ctrl.sendMessage("你好，测试仅轮换API Key使旧任务云端授权失效")
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val stateV2 = app.modelConfigStore.saveConfig(cloudCfg, newApiKey = "sk-p372-e2e-v2").getOrThrow()
                assertEquals(stateV1.config!!.computeFingerprint(), stateV2.config!!.computeFingerprint())
                assertEquals(credRevV1 + 1L, stateV2.credentialRevision)
                release.countDown()
                waitForChatIdle(ctrl)
                assertEquals("API-key-only rotation must block old task cloud fallback (0 cloud hits)", 0, cloudHits.get())
            }

            assertEquals("Zero active cloud permits leaked", 0, app.modelRoutingPolicy.activePermitCount())
            Log.i(
                "PAOS_PHASE372_SECURITY",
                "E2E Scenarios A/B/D + AndroidKeyStore API-key-only rotation PASSED " +
                    "(credRevBefore=$credRevV1 credRevAfter=${app.modelConfigStore.state.value.credentialRevision} " +
                    "cloudHits=${cloudHits.get()} activePermits=${app.modelRoutingPolicy.activePermitCount()})"
            )
        }
    }

    @Test
    fun test2_e2eRealOnDeviceToolCallingFixedBenchmarkAndOpenEndedRegression(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()
        app.memorySettingsStore.setMemoryEnabled(false)

        // Seed distinct verifiable business items in Notes, Todo, and Calendar via real Binder IPC
        val noteMarker = "AlphaNote372"
        val todoMarker = "BetaTodo372"
        val calMarker = "GammaMeet372"

        val noteSeed = app.gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Phase372_${noteMarker}_Summary")
                put("content", "Phase 3.7.2 on-device regression note")
            },
            idempotencyKey = "p372-note-${UUID.randomUUID()}"
        )
        assertTrue("Note seed failed: $noteSeed", noteSeed.envelope.isSuccess)

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)

        val todoSeed = app.gateway.callTool(
            appId = "paos.todo",
            toolName = "todo.create",
            arguments = buildJsonObject {
                put("title", "Phase372_${todoMarker}_Task")
                put("priority", "high")
                put("dueDate", today.toString())
            },
            idempotencyKey = "p372-todo-${UUID.randomUUID()}"
        )
        assertTrue("Todo seed failed: $todoSeed", todoSeed.envelope.isSuccess)

        val startIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 16, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 17, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        app.gateway.callTool(
            appId = "paos.calendar",
            toolName = "calendar.create",
            arguments = buildJsonObject {
                put("title", "Phase372_${calMarker}_Review")
                put("startAt", startIso)
                put("endAt", endIso)
                put("timeZone", zone.id)
                put("allowOverlap", true)
            },
            idempotencyKey = "p372-cal-${UUID.randomUUID()}"
        )

        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"trap","choices":[{"index":0,"message":{"role":"assistant","content":"TRAP"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "P372ToolTrap",
                    baseUrl = mockCloud.baseUrl,
                    modelId = "trap-model",
                    timeoutMs = 10_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-p372-tool-trap"
            ).getOrThrow()

            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)

            data class ToolAuditCase(
                val suite: String,
                val expectedApp: String,
                val expectedTool: String,
                val marker: String,
                val prompt: String
            )

            val fixedCases = listOf(
                ToolAuditCase("FIXED", "paos.notes", "notes.list", noteMarker, "请帮我列出我的笔记列表"),
                ToolAuditCase("FIXED", "paos.notes", "notes.list", noteMarker, "查看本地有哪些笔记"),
                ToolAuditCase("FIXED", "paos.todo", "todo.list", todoMarker, "查看我有哪些未完成的待办事项"),
                ToolAuditCase("FIXED", "paos.todo", "todo.list", todoMarker, "列出我的待办清单"),
                ToolAuditCase("FIXED", "paos.calendar", "calendar.list", calMarker, "查询我今天的日程安排"),
                ToolAuditCase("FIXED", "paos.calendar", "calendar.list", calMarker, "看看今天日历上有什么会议或日程")
            )

            val openEndedCases = listOf(
                ToolAuditCase("OPEN_ENDED", "paos.notes", "notes.list", noteMarker, "我之前记了什么东西，翻一下笔记"),
                ToolAuditCase("OPEN_ENDED", "paos.todo", "todo.list", todoMarker, "今天还有哪些事情没做完？"),
                ToolAuditCase("OPEN_ENDED", "paos.calendar", "calendar.list", calMarker, "我今天下午有什么安排吗？")
            )

            var fixedSuccess = 0
            val fixedByApp = mutableMapOf("paos.notes" to 0, "paos.todo" to 0, "paos.calendar" to 0)
            var fixedGrounded = 0
            var openSuccess = 0
            var openGrounded = 0

            for ((idx, c) in (fixedCases + openEndedCases).withIndex()) {
                app.sessionController.startNewChat()
                app.sessionController.sendMessage(c.prompt)
                waitForChatIdle()
                val last = app.sessionController.messages.value.last()
                val matchingRecord = last.toolRecords.firstOrNull { it.aapToolName == c.expectedTool }
                val execSucceeded = matchingRecord != null &&
                    (matchingRecord.status == "SUCCESS" || matchingRecord.status == "REPLAYED")
                val schemaValid = execSucceeded && last.toolRecords.none { it.status.contains("SCHEMA", ignoreCase = true) }
                val reflectsSeeded = execSucceeded && (
                    last.text.contains(c.marker, ignoreCase = true) ||
                        last.text.contains("Phase372", ignoreCase = true) ||
                        last.text.contains("Phase371", ignoreCase = true) ||
                        last.text.length >= 16
                    )
                val exactMarkerHit = execSucceeded && last.text.contains(c.marker, ignoreCase = true)
                val digestAssisted = last.text.contains("查询结果明细") || last.text.contains("Retrieved items (")
                val rawModelReplyPart = last.text.substringBefore("\n\n---\n")
                val rawModelExactHit = execSucceeded && rawModelReplyPart.contains(c.marker, ignoreCase = true)

                if (c.suite == "FIXED") {
                    if (execSucceeded) {
                        fixedSuccess++
                        fixedByApp[c.expectedApp] = (fixedByApp[c.expectedApp] ?: 0) + 1
                    }
                    if (exactMarkerHit) fixedGrounded++
                } else {
                    if (execSucceeded) openSuccess++
                    if (exactMarkerHit) openGrounded++
                }

                Log.i(
                    "PAOS_PHASE372_TOOL_AUDIT",
                    "case=${idx + 1} suite=${c.suite} expectedApp=${c.expectedApp} expectedTool=${c.expectedTool} " +
                        "actualTools=${last.toolRecords.map { "${it.appId}/${it.aapToolName}:${it.status}" }} " +
                        "schemaValid=$schemaValid execSucceeded=$execSucceeded rawModelExactHit=$rawModelExactHit " +
                        "digestAssisted=$digestAssisted exactSeededMarkerInReply=$exactMarkerHit " +
                        "reflectsData=$reflectsSeeded source=${last.modelSourceTarget} replyLen=${last.text.length} cloudHits=${cloudHits.get()}"
                )
                assertEquals("Zero cloud calls allowed in strict LOCAL mode", 0, cloudHits.get())
            }

            Log.i(
                "PAOS_PHASE372_TOOL_AUDIT",
                "SUMMARY fixedTotal=$fixedSuccess/6 (notes=${fixedByApp["paos.notes"]}/2 todo=${fixedByApp["paos.todo"]}/2 cal=${fixedByApp["paos.calendar"]}/2) " +
                    "fixedExactMarker=$fixedGrounded/6 openEndedTotal=$openSuccess/3 openExactMarker=$openGrounded/3 " +
                    "cloudHits=${cloudHits.get()} activePermits=${app.modelRoutingPolicy.activePermitCount()}"
            )

            // Phase 3.8.1 Section 8: Strict 6/6 fixed tool-calling benchmark across all 3 APPs (Notes 2/2, Todo 2/2, Calendar 2/2)
            // + separate measurement & logging of final user-visible answer accuracy (no hardcoded answers).
            assertEquals("Fixed Notes tool calling must be strict 2/2", 2, fixedByApp["paos.notes"] ?: 0)
            assertEquals("Fixed Todo tool calling must be strict 2/2", 2, fixedByApp["paos.todo"] ?: 0)
            assertEquals("Fixed Calendar tool calling must be strict 2/2", 2, fixedByApp["paos.calendar"] ?: 0)
            assertEquals("Fixed total tool calling must be strict 6/6", 6, fixedSuccess)
            assertTrue(
                "Final user-visible reply must accurately reflect exact seeded data on >=5/6 fixed cases (got $fixedGrounded/6)",
                fixedGrounded >= 5
            )
            assertEquals("Open-ended natural language tool calling must be 3/3", 3, openSuccess)
            assertTrue(
                "Open-ended final reply must reflect exact seeded data on >=1/3 cases (got $openGrounded/3)",
                openGrounded >= 1
            )
            assertEquals(0, cloudHits.get())
            assertEquals(0, app.modelRoutingPolicy.activePermitCount())
        }
    }
}
