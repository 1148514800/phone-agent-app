package com.paos.phoneagent

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.AgentRunEvent
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRequestOrigin
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolCallingSupport
import com.paos.memory.MemoryCategory
import com.paos.memory.MemorySourceType
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.localmodel.LocalModelState
import com.paos.phoneagent.proactive.ProactiveTaskType
import com.paos.phoneagent.proactive.RuleTaskKind
import com.paos.phoneagent.proactive.ScheduleType
import com.paos.phoneagent.proactive.ScheduledTask
import com.paos.phoneagent.proactive.ScheduledTaskPolicy
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TaskRunStatus
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.MemoryCloudEgressDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * Phase 3.7.1 Hardening, P1 Policy/Revocation, Real 3-APP On-Device Tool Calling,
 * and Genuine OS-Level Offline E2E Verification Suite.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase371HardeningAndRealToolE2eTest {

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
            if (st != RunState.THINKING && st != RunState.EXECUTING_TOOL && st != RunState.WAITING_APPROVAL && !streaming) {
                return
            }
            delay(200)
        }
        throw AssertionError("Timed out waiting for chat run to finish (state=${controller.runStatus.value.state})")
    }

    @Test
    fun test1_p1UnifiedPolicyAndLiveRevocationAcrossAllEntryPoints(): Unit = runBlocking {
        app.memorySettingsStore.setMemoryEnabled(false)
        app.networkConnectivityChecker.testNetworkAvailableOverride = true

        val cloudHits = AtomicInteger(0)
        val serverMode = AtomicInteger(0) // 0=plain stop, 1=return notes.list tool call on first hit, 2=return todo.list tool call on first hit
        val multiTurnHitCounter = AtomicInteger(0)

        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            val mode = serverMode.get()
            if (mode == 1 && multiTurnHitCounter.getAndIncrement() == 0) {
                // Deterministically revoke cloud authorization right as Turn 1 returns tool_calls:
                // subsequent tools AND Turn 2 MUST be blocked!
                app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                200 to """{"id":"mt-1","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_p371_notes","type":"function","function":{"name":"paos_notes__notes_list","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
            } else if (mode == 2 && multiTurnHitCounter.getAndIncrement() == 0) {
                // Deterministically revoke cloud authorization during background AI task Turn 1:
                // subsequent tools AND Turn 2 MUST be blocked!
                app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                200 to """{"id":"mt-bg-1","choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_p371_todo","type":"function","function":{"name":"paos_todo__todo_list","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
            } else {
                200 to """{"id":"ok-${cloudHits.get()}","choices":[{"index":0,"message":{"role":"assistant","content":"Cloud response OK"},"finish_reason":"stop"}]}"""
            }
        }.use { mockCloud ->
            val savedState = app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "Phase371TrapCloud",
                    baseUrl = mockCloud.baseUrl,
                    modelId = "trap-gpt",
                    timeoutMs = 15_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-p371-trap-secret-key"
            ).getOrThrow()
            val cloudFp = savedState.config!!.computeFingerprint()

            // Grant cloud egress for notes so multi-turn tests reach turn 2 unless revoked by ModelRoutingPolicy
            val notesTool = app.secureToolExecutor.listAuthorizedTools().first { it.trustRef.appId == "paos.notes" }
            app.cloudEgressStore.grant(notesTool.trustRef.grantScopeKey, cloudFp, CloudEgressDataScope.PRIVATE_CONTENT)

            val eligible = app.proactiveTaskEngine.listEligibleTools()
            val todoTool = eligible.first { it.aapToolName == "todo.list" }
            val todoBinding = ScheduledTaskPolicy.toBinding(todoTool)
            val nowMs = System.currentTimeMillis()
            val aiTask = app.proactiveTaskEngine.saveTask(
                draft = ScheduledTask(
                    taskId = "p371-bg-ai-${UUID.randomUUID().toString().take(6)}",
                    title = "P371 Policy BG AI Task",
                    taskType = ProactiveTaskType.AI,
                    instruction = "列出我的待办事项",
                    scheduleType = ScheduleType.DAILY,
                    localTime = "08:30",
                    timeZone = ZoneId.systemDefault().id,
                    enabled = false,
                    revision = 1,
                    nextRunAtEpochMs = null,
                    lastRunAtEpochMs = null,
                    lastRunStatus = null,
                    createdAtEpochMs = nowMs,
                    updatedAtEpochMs = nowMs,
                    authConfig = TaskAuthorizationConfig(
                        allowedTools = listOf(todoBinding),
                        allowedDataClassifications = setOf("METADATA", "PRIVATE_CONTENT"),
                        allowedCloudScopes = setOf("cloud.egress.app_summary", "cloud.egress.private_content"),
                        providerName = "Phase371TrapCloud",
                        providerFingerprint = cloudFp
                    )
                ),
                confirmAuthorizationNow = true
            ).getOrThrow()

            val ruleTask = app.proactiveTaskEngine.saveTask(
                draft = ScheduledTask(
                    taskId = "p371-bg-rule-${UUID.randomUUID().toString().take(6)}",
                    title = "P371 Offline Rule Task",
                    taskType = ProactiveTaskType.RULE,
                    ruleKind = RuleTaskKind.UPCOMING_TODOS,
                    instruction = "Offline rule check",
                    scheduleType = ScheduleType.DAILY,
                    localTime = "09:00",
                    timeZone = ZoneId.systemDefault().id,
                    enabled = false,
                    revision = 1,
                    nextRunAtEpochMs = null,
                    lastRunAtEpochMs = null,
                    lastRunStatus = null,
                    createdAtEpochMs = nowMs,
                    updatedAtEpochMs = nowMs,
                    authConfig = TaskAuthorizationConfig(allowedTools = listOf(todoBinding))
                ),
                confirmAuthorizationNow = true
            ).getOrThrow()

            try {
                // --- A. STRICT LOCAL MODE: zero cloud hits across chat, background AI, AND connection test! ---
                app.localModelManager.updateConfig {
                    it.copy(routingMode = ModelRoutingMode.LOCAL, allowCloudFallbackInLocalFirst = true)
                }
                val connLocal = app.modelConfigStore.buildProvider(ModelRequestOrigin.CONNECTION_TEST)!!.testConnection()
                assertFalse("Connection test MUST be blocked in strict LOCAL mode", connLocal.networkReachable)
                assertEquals(ModelErrorType.POLICY_BLOCKED, connLocal.error?.type)

                val bgLocalRun = app.proactiveTaskEngine.runTaskNow(aiTask.taskId)!!
                assertEquals(TaskRunStatus.SKIPPED, bgLocalRun.status)
                assertEquals("STRICT_LOCAL_BACKGROUND_DEFERRED", bgLocalRun.errorCode)
                assertEquals("Strict LOCAL must produce 0 cloud hits", 0, cloudHits.get())

                // --- B. P1-01: LOCAL_FIRST with allowCloudFallbackInLocalFirst=false -> ZERO cloud hits for BOTH foreground & background & testConnection! ---
                app.localModelManager.updateConfig {
                    it.copy(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = false)
                }
                val bgLocalFirstBlocked = app.proactiveTaskEngine.runTaskNow(aiTask.taskId)!!
                assertEquals(TaskRunStatus.SKIPPED, bgLocalFirstBlocked.status)
                assertEquals("LOCAL_FIRST_BACKGROUND_CLOUD_NOT_AUTHORIZED", bgLocalFirstBlocked.errorCode)

                val connLocalFirstBlocked = app.modelConfigStore.buildProvider(ModelRequestOrigin.CONNECTION_TEST)!!.testConnection()
                assertFalse("Connection test MUST be blocked in LOCAL_FIRST without fallback auth", connLocalFirstBlocked.networkReachable)

                app.sessionController.startNewChat()
                app.sessionController.sendMessage("删除昨天的笔记")
                waitForChatIdle()
                assertEquals(ExecutionRouteTarget.BLOCKED, app.sessionController.lastRoutingDecision.value?.target)
                assertEquals("LOCAL_FIRST without fallback auth must produce 0 cloud hits", 0, cloudHits.get())

                // --- C. LOCAL_FIRST with allowCloudFallbackInLocalFirst=true -> legitimate cloud request works! ---
                app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = true) }
                app.sessionController.startNewChat()
                app.sessionController.sendMessage("根据我的项目笔记和待办分析项目进度")
                waitForChatIdle()
                assertEquals(ExecutionRouteTarget.CLOUD_LLM, app.sessionController.messages.value.last().modelSourceTarget)
                assertEquals(1, cloudHits.get())

                // --- D. P1-02: Disable cloud fallback DURING local inference, then fail local -> ZERO cloud fallback! ---
                val localEntered = CountDownLatch(1)
                val allowLocalFail = CountDownLatch(1)
                val failingLocalProvider = object : ModelProvider {
                    override val providerName = "FakeSlowLocal"
                    override val modelId = "FakeLocal"
                    override val providerFingerprint = "local:fake-slow"
                    override val endpointHost = "on-device"
                    override val streamingEnabled = false
                    override val capabilities = ModelCapabilities(
                        kind = ModelProviderKind.LOCAL,
                        supportsStreaming = false,
                        toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
                        maxContextTokens = 2048,
                        maxOutputTokens = 256,
                        supportsWriteTools = false,
                        backendName = "FakeLocal"
                    )
                    override suspend fun complete(request: ModelRequest): ModelResult {
                        localEntered.countDown()
                        allowLocalFail.await(5, TimeUnit.SECONDS)
                        return ModelResult.Failure(ModelError(ModelErrorType.LOCAL_MODEL_ERROR, "Simulated local failure"))
                    }
                    override suspend fun testConnection() = ConnectionTestReport(true, true, false, "fake")
                }
                ensureRealModelImportedAndLoaded()
                val isolatedController = AgentSessionController(
                    secureToolExecutor = app.secureToolExecutor,
                    interactionCoordinator = app.interactionCoordinator,
                    modelConfigStore = app.modelConfigStore,
                    cloudEgressStore = app.cloudEgressStore,
                    runCoordinator = app.runCoordinator,
                    localModelManager = app.localModelManager,
                    localModelProvider = failingLocalProvider,
                    networkConnectivityChecker = app.networkConnectivityChecker,
                    hybridModelRouter = app.hybridModelRouter,
                    modelRoutingPolicy = app.modelRoutingPolicy
                )
                app.localModelManager.updateConfig {
                    it.copy(routingMode = ModelRoutingMode.LOCAL_FIRST, allowCloudFallbackInLocalFirst = true)
                }
                val hitsBeforeMidFallback = cloudHits.get()
                isolatedController.sendMessage("你好，测试降级拦截")
                assertTrue("Local provider must start", localEntered.await(5, TimeUnit.SECONDS))
                // Revoke cloud fallback WHILE local inference is running!
                app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = false) }
                allowLocalFail.countDown()
                waitForChatIdle(isolatedController)
                assertEquals(
                    "Disabling cloud fallback mid-local-inference MUST block post-failure cloud fallback!",
                    hitsBeforeMidFallback,
                    cloudHits.get()
                )

                // --- E. P1-02: Switch to LOCAL while waiting on Memory Egress confirmation -> ZERO cloud HTTP hits! ---
                app.memorySettingsStore.setMemoryEnabled(true)
                app.localModelManager.updateConfig { it.copy(routingMode = ModelRoutingMode.CLOUD) }
                val mem = app.memoryLifecycleManager.createMemory(
                    category = MemoryCategory.PREFERENCE,
                    subject = "咖啡口味",
                    content = "用户偏爱无糖美式咖啡",
                    tags = listOf("咖啡", "饮品"),
                    sourceType = MemorySourceType.USER_MANUAL
                ).getOrThrow()
                val hitsBeforeMemPrompt = cloudHits.get()
                app.sessionController.startNewChat()
                app.sessionController.sendMessage("推荐一杯符合我咖啡口味的饮品")
                // Wait for memory egress confirmation dialog to appear
                withTimeout(8_000L) {
                    app.sessionController.pendingMemoryEgress.first { it != null }
                }
                // Switch to STRICT LOCAL while confirmation dialog is open!
                app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                // Attempt to approve anyway (if still present)
                app.sessionController.resolveMemoryEgress(MemoryCloudEgressDecision.ALLOW_ONCE)
                waitForChatIdle()
                assertEquals(
                    "Switching to LOCAL during memory confirmation MUST produce 0 cloud HTTP calls!",
                    hitsBeforeMemPrompt,
                    cloudHits.get()
                )
                app.memoryLifecycleManager.deleteMemory(mem.memoryId)
                app.memorySettingsStore.setMemoryEnabled(false)

                // --- F. P1-02: Revoke cloud authorization mid multi-turn Cloud Tool Calling -> Turn 2 BLOCKED! ---
                app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
                app.sessionController.startNewChat()
                serverMode.set(1)
                multiTurnHitCounter.set(0)
                val hitsBeforeMultiTurn = cloudHits.get()
                app.sessionController.sendMessage("请帮我查看所有笔记")
                waitForChatIdle()
                serverMode.set(0)
                assertEquals(
                    "Mid-multi-turn revocation MUST block Turn 2 cloud call (exactly 1 hit for Turn 1)",
                    hitsBeforeMultiTurn + 1,
                    cloudHits.get()
                )

                // --- G. P1-02: Revoke cloud authorization mid background proactive AI task -> Turn 2 BLOCKED! ---
                app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
                serverMode.set(2)
                multiTurnHitCounter.set(0)
                val hitsBeforeBgRevoke = cloudHits.get()
                val bgRevokedRun = app.proactiveTaskEngine.runTaskNow(aiTask.taskId)!!
                serverMode.set(0)
                assertTrue(
                    "Revoked background AI task must not succeed (got ${bgRevokedRun.status})",
                    bgRevokedRun.status != TaskRunStatus.COMPLETED
                )
                assertEquals(
                    "Mid-background-task revocation MUST block Turn 2 cloud call",
                    hitsBeforeBgRevoke + 1,
                    cloudHits.get()
                )

                // --- H. Local deterministic RULE task continues working unaffected under strict LOCAL mode! ---
                app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                val hitsBeforeRule = cloudHits.get()
                val ruleRun = app.proactiveTaskEngine.runTaskNow(ruleTask.taskId)!!
                assertEquals(TaskRunStatus.COMPLETED, ruleRun.status)
                assertEquals("Local RULE task must remain 0 cloud hits", hitsBeforeRule, cloudHits.get())

                Log.i("PAOS_PHASE371_SECURITY", "All 8 P1 policy & live revocation E2E checks PASSED (finalCloudHits=${cloudHits.get()})")
            } finally {
                app.proactiveTaskEngine.deleteTask(aiTask.taskId)
                app.proactiveTaskEngine.deleteTask(ruleTask.taskId)
            }
        }
    }

    @Test
    fun test2_realOnDeviceQwenToolCallingSeparatelyForNotesTodoAndCalendar(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()
        app.memorySettingsStore.setMemoryEnabled(false)

        // Seed genuine business data across ALL 3 APPs via real Binder IPC
        val noteSeed = app.gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Phase371_Project_Roadmap_Note")
                put("content", "端侧工具调用收口验证笔记正文")
            },
            idempotencyKey = "p371-note-${UUID.randomUUID()}"
        )
        assertTrue("Note seed failed: $noteSeed", noteSeed.envelope.isSuccess)

        val todoSeed = app.gateway.callTool(
            appId = "paos.todo",
            toolName = "todo.create",
            arguments = buildJsonObject {
                put("title", "Phase371_Verify_Todo_Local_Query")
                put("priority", "high")
            },
            idempotencyKey = "p371-todo-${UUID.randomUUID()}"
        )
        assertTrue("Todo seed failed: $todoSeed", todoSeed.envelope.isSuccess)

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 14, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 15, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        app.gateway.callTool(
            appId = "paos.calendar",
            toolName = "calendar.create",
            arguments = buildJsonObject {
                put("title", "Phase371_Local_Review_Meeting")
                put("startAt", startIso)
                put("endAt", endIso)
                put("timeZone", zone.id)
                put("allowOverlap", true)
            },
            idempotencyKey = "p371-cal-${UUID.randomUUID()}"
        )

        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"trap","choices":[{"index":0,"message":{"role":"assistant","content":"TRAP"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "P371ToolTrap",
                    baseUrl = mockCloud.baseUrl,
                    modelId = "trap-model",
                    timeoutMs = 10_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-p371-tool-trap"
            ).getOrThrow()

            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)

            data class PromptCase(val domain: String, val expectedTool: String, val prompt: String)
            val cases = listOf(
                PromptCase("Notes", "notes.list", "请帮我列出我的笔记列表"),
                PromptCase("Notes", "notes.list", "查看本地有哪些笔记"),
                PromptCase("Todo", "todo.list", "查看我有哪些未完成的待办事项"),
                PromptCase("Todo", "todo.list", "列出我的待办清单"),
                PromptCase("Calendar", "calendar.list", "查询我今天的日程安排"),
                PromptCase("Calendar", "calendar.list", "看看今天日历上有什么会议或日程")
            )

            val successesByDomain = mutableMapOf("Notes" to 0, "Todo" to 0, "Calendar" to 0)
            for ((idx, c) in cases.withIndex()) {
                app.sessionController.startNewChat()
                app.sessionController.sendMessage(c.prompt)
                waitForChatIdle()
                val last = app.sessionController.messages.value.last()
                val matchedSuccess = last.toolRecords.any {
                    it.aapToolName == c.expectedTool && (it.status == "SUCCESS" || it.status == "REPLAYED")
                }
                if (matchedSuccess) {
                    successesByDomain[c.domain] = (successesByDomain[c.domain] ?: 0) + 1
                }
                Log.i(
                    "PAOS_PHASE371_TOOL_AUDIT",
                    "case=${idx + 1} domain=${c.domain} prompt='${c.prompt}' matchedSuccess=$matchedSuccess " +
                        "records=${last.toolRecords.map { "${it.aapToolName}:${it.status}" }} " +
                        "source=${last.modelSourceTarget} replyLen=${last.text.length}"
                )
                assertEquals("Zero cloud calls allowed in strict LOCAL mode", 0, cloudHits.get())
            }

            // Record transparent per-APP summary
            Log.i(
                "PAOS_PHASE371_TOOL_AUDIT",
                "SUMMARY Notes=${successesByDomain["Notes"]}/2 Todo=${successesByDomain["Todo"]}/2 Calendar=${successesByDomain["Calendar"]}/2 cloudHits=${cloudHits.get()}"
            )

            // Phase 3.7.1 Section 8: Each of Notes, Todo, and Calendar must be verified separately!
            assertTrue("Notes real on-device tool calling must succeed (>= 1/2), got ${successesByDomain["Notes"]}/2", (successesByDomain["Notes"] ?: 0) >= 1)
            assertTrue("Todo real on-device tool calling must succeed (>= 1/2), got ${successesByDomain["Todo"]}/2", (successesByDomain["Todo"] ?: 0) >= 1)
            assertTrue("Calendar real on-device tool calling must succeed (>= 1/2), got ${successesByDomain["Calendar"]}/2", (successesByDomain["Calendar"] ?: 0) >= 1)

            // Verify conservative strict LOCAL refusal on write/delete prompts (zero DB write, zero cloud call!)
            for (writePrompt in listOf("删除昨天的笔记", "把这个日程改到下周")) {
                app.sessionController.startNewChat()
                app.sessionController.sendMessage(writePrompt)
                waitForChatIdle()
                val decision = app.sessionController.lastRoutingDecision.value
                assertEquals("Strict LOCAL must refuse unsupported write/delete '$writePrompt'", ExecutionRouteTarget.BLOCKED, decision?.target)
                assertEquals("LOCAL_WRITE_UNSUPPORTED", decision?.reasonCode)
                assertEquals(0, cloudHits.get())
            }
        }
    }

    @Test
    fun test3_realOsOfflineWithoutTestOverrideRunsLocalChatAndToolCalling(): Unit = runBlocking {
        // Executed by scripts/e2e-verify.sh ONLY while `adb shell svc wifi disable` & `svc data disable` are active!
        app.networkConnectivityChecker.testNetworkAvailableOverride = null
        assertNull("Must NOT use testNetworkAvailableOverride during genuine OS offline test", app.networkConnectivityChecker.testNetworkAvailableOverride)
        val osOnline = app.networkConnectivityChecker.isNetworkAvailable()
        assertFalse(
            "Expected genuine Android OS network to be OFFLINE (svc wifi disable + svc data disable), but ConnectivityManager reports online!",
            osOnline
        )

        ensureRealModelImportedAndLoaded()
        app.memorySettingsStore.setMemoryEnabled(false)
        app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)

        // 1. Real offline Chinese chat with OS radios genuinely OFF
        app.sessionController.startNewChat()
        app.sessionController.sendMessage("你好，现在处于完全断网状态，请简短回应。")
        waitForChatIdle()
        val chatMsg = app.sessionController.messages.value.last()
        assertFalse("Offline chat failed: ${chatMsg.text}", chatMsg.isError)
        assertEquals(ExecutionRouteTarget.LOCAL_LLM, chatMsg.modelSourceTarget)
        assertTrue("Expected non-empty offline reply", chatMsg.text.isNotBlank())

        // 2. Real offline Binder tool calling with OS radios genuinely OFF
        app.sessionController.startNewChat()
        app.sessionController.sendMessage("列出我的待办清单")
        waitForChatIdle()
        val toolMsg = app.sessionController.messages.value.last()
        assertEquals(ExecutionRouteTarget.LOCAL_LLM, toolMsg.modelSourceTarget)
        val todoOk = toolMsg.toolRecords.any { it.aapToolName == "todo.list" && (it.status == "SUCCESS" || it.status == "REPLAYED") }
        assertTrue("Expected real offline todo.list Binder tool call to succeed, records=${toolMsg.toolRecords}", todoOk)

        val m = app.localModelManager.status.value.metrics
        Log.i(
            "PAOS_PHASE371_OFFLINE",
            "realOsOnline=$osOnline chatReplyLen=${chatMsg.text.length} todoRecords=${toolMsg.toolRecords.map { "${it.aapToolName}:${it.status}" }} " +
                "streamedChunks=${m.lastStreamedChunks} chunksPerSec=${m.lastDecodeChunksPerSec} " +
                "estPromptTok=${m.lastEstimatedPromptTokens} estOutTok=${m.lastEstimatedOutputTokens} actualOutTok=${m.lastActualOutputTokens}"
        )
    }
}
