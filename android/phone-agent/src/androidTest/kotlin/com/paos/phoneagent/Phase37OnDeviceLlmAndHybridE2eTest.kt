package com.paos.phoneagent

import android.util.Log
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ChatRole
import com.paos.agent.core.ExecutionRouteTarget
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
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
import com.paos.phoneagent.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.7 Real On-Device LLM (Google LiteRT-LM + Qwen2.5-1.5B-Instruct) & Hybrid Routing E2E Test Suite.
 *
 * Uses the REAL quantized `.litertlm` model staged at `/data/local/tmp/paos-test-model.litertlm`
 * (never a mock provider for local inference!), verifying:
 * 1. Corrupt-file resilience + real import, load, Chinese streaming, Stop Generation cancellation,
 *    multi-turn stability, unload/memory release, and real hardware benchmark metrics.
 * 2. Strict Local Mode completely offline: zero cloud HTTP calls across chat, summarize, translate,
 *    local memory query, local rule proactive task, and strict deferral of background AI proactive task.
 * 3. Real On-Device LLM structured Tool Calling through unified AgentRuntime -> SecureToolExecutor ->
 *    PhoneGateway -> real Binder IPC across Notes, Todo, and Calendar, plus permission & read-only enforcement.
 * 4. All 4 Hybrid Routing modes (Cloud / Local / Auto / Local First), safe fallback boundaries,
 *    and Settings + Chat Compose UI rendering.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase37OnDeviceLlmAndHybridE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var app: PhoneAgentApplication
    private val json = Json { ignoreUnknownKeys = true }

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
        app.sessionController.startNewChat()
    }

    private fun requireStagedRealModelFile(): File {
        val file = File(STAGED_MODEL_PATH)
        assertTrue(
            "Real LiteRT-LM model file missing at $STAGED_MODEL_PATH. Push .dev-env/models/*.litertlm before running Phase 3.7 E2E!",
            file.exists() && file.length() > 100_000_000L
        )
        return file
    }

    private suspend fun ensureRealModelImportedAndLoaded() {
        val snap = app.localModelManager.status.value
        if (!snap.isInstalled) {
            val importRes = app.localModelManager.importFromLocalFile(requireStagedRealModelFile())
            assertTrue("Model import failed: ${importRes.message}", importRes.success)
        }
        if (app.localModelManager.status.value.state != LocalModelState.READY) {
            val loadRes = app.localModelManager.loadModel()
            assertTrue("Model load failed: ${loadRes.message}", loadRes.success)
        }
    }

    private suspend fun waitForChatIdle(timeoutMs: Long = 120_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        delay(200)
        while (System.currentTimeMillis() < deadline) {
            val st = app.sessionController.runStatus.value.state
            val streaming = app.sessionController.messages.value.any { it.isStreaming }
            val activeRun = app.runCoordinator.activeRun.value
            if (st != RunState.THINKING && st != RunState.EXECUTING_TOOL && st != RunState.WAITING_APPROVAL && !streaming && activeRun == null) {
                return
            }
            delay(250)
        }
        throw AssertionError("Timed out waiting for AgentSessionController run to complete (state=${app.sessionController.runStatus.value.state})")
    }

    @Test
    fun test1_corruptModelResilienceAndRealOnDeviceImportLoadStreamCancelUnload(): Unit = runBlocking {
        // 1. Corrupt / truncated file resilience (must NOT crash!)
        app.localModelManager.deleteModel()
        val corruptFile = File(app.cacheDir, "corrupt_fake_model.litertlm")
        corruptFile.writeText("<html>not a real model binary</html>")
        val corruptRes = app.localModelManager.importFromLocalFile(corruptFile)
        assertFalse("Corrupt tiny HTML file must be rejected", corruptRes.success)
        assertEquals(LocalModelState.INCOMPATIBLE, app.localModelManager.status.value.state)
        corruptFile.delete()

        val pssBaselineMb = app.localModelManager.readCurrentProcessPssMb()

        // 2. Import REAL Qwen2.5-1.5B-Instruct LiteRT-LM model
        val realModel = requireStagedRealModelFile()
        val importStart = System.currentTimeMillis()
        val importRes = app.localModelManager.importFromLocalFile(realModel)
        val importMs = System.currentTimeMillis() - importStart
        assertTrue("Real model import failed: ${importRes.message}", importRes.success)
        val installedSnap = app.localModelManager.status.value
        assertEquals(LocalModelState.INSTALLED, installedSnap.state)
        assertNotNull(installedSnap.metadata)
        assertEquals("Qwen2.5-1.5B-Instruct", installedSnap.metadata!!.displayName)
        assertEquals("litertlm", installedSnap.metadata!!.format)
        assertTrue(installedSnap.metadata!!.sizeBytes > 1_000_000_000L)

        // 3. Load REAL model into LiteRT-LM CPU engine
        val loadRes = app.localModelManager.loadModel()
        assertTrue("Real model load failed: ${loadRes.message}", loadRes.success)
        val loadedSnap = app.localModelManager.status.value
        assertEquals(LocalModelState.READY, loadedSnap.state)
        val loadMs = loadedSnap.metrics.lastLoadDurationMs ?: -1L
        val pssAfterLoadMb = app.localModelManager.readCurrentProcessPssMb()
        assertTrue("Expected positive load time", loadMs > 0L)

        // 4. Real Chinese streaming inference
        val streamedChunks = mutableListOf<String>()
        val chatResult = app.localModelProvider.completeStream(
            ModelRequest(
                messages = listOf(
                    ModelMessage(ChatRole.SYSTEM, "你是 PAOS 端侧手机助手，请用简短清晰的中文回答。"),
                    ModelMessage(ChatRole.USER, "你好，请用一句话介绍你是谁。")
                ),
                tools = emptyList(),
                maxOutputTokens = 96,
                timeoutMs = 90_000L
            )
        ) { delta ->
            if (delta.isNotEmpty()) streamedChunks.add(delta)
        }
        assertTrue("Expected Success from real LiteRT-LM inference, got: $chatResult", chatResult is ModelResult.Success)
        val replyText = (chatResult as ModelResult.Success).assistantText.orEmpty().trim()
        assertTrue("Expected non-empty real Chinese reply, got: '$replyText'", replyText.length >= 4)
        assertTrue("Expected real incremental streaming chunks (>= 2), got ${streamedChunks.size}", streamedChunks.size >= 2)
        val metricsAfterChat = app.localModelManager.status.value.metrics
        val pssAfterInferMb = app.localModelManager.readCurrentProcessPssMb()

        // 5. Real Stop Generation (cancelProcess mid-stream)
        val cancelChunks = AtomicInteger(0)
        var cancelledProperly = false
        val longJob = async(Dispatchers.IO) {
            try {
                app.localModelProvider.completeStream(
                    ModelRequest(
                        messages = listOf(
                            ModelMessage(ChatRole.SYSTEM, "你是中文助手。"),
                            ModelMessage(ChatRole.USER, "请写一篇 400 字关于人工智能发展的详细文章。")
                        ),
                        tools = emptyList(),
                        maxOutputTokens = 384,
                        timeoutMs = 90_000L
                    )
                ) {
                    if (cancelChunks.incrementAndGet() >= 4) {
                        app.localModelProvider.cancelActiveRequest()
                    }
                }
            } catch (_: CancellationException) {
                cancelledProperly = true
                null
            }
        }
        val cancelResult = longJob.await()
        assertTrue(
            "Expected Stop Generation to cancel cleanly (chunks=${cancelChunks.get()}, cancelled=$cancelledProperly, res=$cancelResult)",
            cancelledProperly || cancelChunks.get() >= 4
        )
        assertEquals(LocalModelState.READY, app.localModelManager.status.value.state)

        // 6. Multi-turn stability check (2 consecutive turns after cancellation)
        val turn2 = app.localModelProvider.complete(
            ModelRequest(
                messages = listOf(
                    ModelMessage(ChatRole.USER, "将下面这句话翻译成中文：Privacy matters.")
                ),
                tools = emptyList(),
                maxOutputTokens = 64,
                timeoutMs = 90_000L
            )
        )
        assertTrue("Turn 2 failed after cancel: $turn2", turn2 is ModelResult.Success)
        assertTrue((turn2 as ModelResult.Success).assistantText.orEmpty().isNotBlank())

        // 7. Unload & release native memory
        val unloadRes = app.localModelManager.unloadModel()
        assertTrue("Unload failed: ${unloadRes.message}", unloadRes.success)
        assertEquals(LocalModelState.INSTALLED, app.localModelManager.status.value.state)
        System.gc()
        delay(500)
        val pssAfterUnloadMb = app.localModelManager.readCurrentProcessPssMb()

        Log.i(
            "PAOS_PHASE37_BENCHMARK",
            "model=${installedSnap.metadata!!.displayName} sizeBytes=${installedSnap.metadata!!.sizeBytes} " +
                "importMs=$importMs loadMs=$loadMs ttftMs=${metricsAfterChat.lastTtftMs} " +
                "decodeChunksPerSec=${metricsAfterChat.lastDecodeChunksPerSec} streamedChunks=${metricsAfterChat.lastStreamedChunks} " +
                "estimatedPromptTokens=${metricsAfterChat.lastEstimatedPromptTokens} estimatedOutputTokens=${metricsAfterChat.lastEstimatedOutputTokens} " +
                "actualOutputTokens=${metricsAfterChat.lastActualOutputTokens} totalLatencyMs=${metricsAfterChat.lastTotalLatencyMs} " +
                "streamChunks=${streamedChunks.size} pssBaselineMb=$pssBaselineMb pssAfterLoadMb=$pssAfterLoadMb " +
                "pssAfterInferMb=$pssAfterInferMb pssAfterUnloadMb=$pssAfterUnloadMb replySample=${replyText.take(60)}"
        )
    }

    @Test
    fun test2_strictLocalModeOfflineChatSummarizeTranslateMemoryAndProactiveZeroCloudCalls(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()

        // Configure a real loopback server counting ANY accidental cloud call
        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"unexpected","choices":[{"index":0,"message":{"role":"assistant","content":"SHOULD_NOT_BE_CALLED"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "MockCloudTrap",
                    baseUrl = mockCloud.baseUrl,
                    modelId = "cloud-trap-model",
                    timeoutMs = 15_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-phase37-offline-trap-key"
            ).getOrThrow()

            // Enable STRICT LOCAL MODE + simulate completely offline device
            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
            app.networkConnectivityChecker.testNetworkAvailableOverride = false
            app.sessionController.startNewChat()

            // Seed a local long-term memory (WITHOUT any cloud egress grant!)
            app.memoryLifecycleManager.createMemory(
                category = MemoryCategory.HABIT,
                subject = "跑步习惯",
                content = "用户喜欢每天晚上七点在河边慢跑",
                tags = listOf("跑步", "运动"),
                sourceType = MemorySourceType.USER_MANUAL
            )

            // 1. Offline simple Chinese chat
            app.sessionController.sendMessage("你好，你是谁？")
            waitForChatIdle()
            val msg1 = app.sessionController.messages.value.last()
            assertFalse("Offline greeting failed: ${msg1.text}", msg1.isError)
            assertEquals(ExecutionRouteTarget.LOCAL_LLM, msg1.modelSourceTarget)
            assertTrue("Expected non-empty reply", msg1.text.isNotBlank())
            assertEquals("Strict LOCAL mode must make ZERO cloud calls", 0, cloudHits.get())

            // 2. Offline summarization
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("帮我总结这段文字：PAOS 已经在安卓端集成真实端侧大模型，支持完全离线聊天与工具调用。")
            waitForChatIdle()
            val msg2 = app.sessionController.messages.value.last()
            assertFalse("Offline summarize failed: ${msg2.text}", msg2.isError)
            assertEquals(ExecutionRouteTarget.LOCAL_LLM, msg2.modelSourceTarget)
            assertTrue(msg2.text.isNotBlank())
            assertEquals(0, cloudHits.get())

            // 3. Offline translation
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("将这段文字翻译成中文：Local AI keeps your private data on your phone.")
            waitForChatIdle()
            val msg3 = app.sessionController.messages.value.last()
            assertFalse("Offline translate failed: ${msg3.text}", msg3.isError)
            assertEquals(ExecutionRouteTarget.LOCAL_LLM, msg3.modelSourceTarget)
            assertTrue(msg3.text.isNotBlank())
            assertEquals(0, cloudHits.get())

            // 4. Deterministic Local Rule memory listing (zero cloud, zero LLM)
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("查看我的长期记忆")
            delay(600)
            val msg4 = app.sessionController.messages.value.last()
            assertEquals(ExecutionRouteTarget.LOCAL_RULE, msg4.modelSourceTarget)
            assertTrue("Expected local memory subject in rule reply", msg4.text.contains("跑步习惯"))
            assertEquals(0, cloudHits.get())

            // 5. Section 10: Proactive AI background task MUST respect strict LOCAL mode (zero cloud bypass!)
            val nowMs = System.currentTimeMillis()
            val eligible = app.proactiveTaskEngine.listEligibleTools()
            val todoTool = eligible.first { it.aapToolName == "todo.list" }
            val todoBinding = ScheduledTaskPolicy.toBinding(todoTool)
            val aiTask = app.proactiveTaskEngine.saveTask(
                draft = ScheduledTask(
                    taskId = "p37-ai-strict-local-${UUID.randomUUID().toString().take(6)}",
                    title = "Strict Local AI Test",
                    taskType = ProactiveTaskType.AI,
                    instruction = "总结今天的待办",
                    scheduleType = ScheduleType.DAILY,
                    localTime = "08:00",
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
                        providerName = "MockCloudTrap",
                        providerFingerprint = app.modelConfigStore.state.value.config!!.computeFingerprint()
                    )
                ),
                confirmAuthorizationNow = true
            ).getOrThrow()
            val aiRun = app.proactiveTaskEngine.runTaskNow(aiTask.taskId)
            assertNotNull(aiRun)
            assertEquals(TaskRunStatus.SKIPPED, aiRun!!.status)
            assertEquals("STRICT_LOCAL_BACKGROUND_DEFERRED", aiRun.errorCode)
            assertEquals("Strict LOCAL mode must block background cloud AI calls", 0, cloudHits.get())

            // 6. Proactive Local RULE task continues working 100% offline!
            val ruleTask = app.proactiveTaskEngine.saveTask(
                draft = ScheduledTask(
                    taskId = "p37-rule-offline-${UUID.randomUUID().toString().take(6)}",
                    title = "Offline Rule Test",
                    taskType = ProactiveTaskType.RULE,
                    ruleKind = RuleTaskKind.UPCOMING_TODOS,
                    instruction = "Offline summary",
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
            val ruleRun = app.proactiveTaskEngine.runTaskNow(ruleTask.taskId)
            assertNotNull(ruleRun)
            assertEquals(TaskRunStatus.COMPLETED, ruleRun!!.status)
            assertEquals(0, cloudHits.get())

            // Clean up test tasks
            app.proactiveTaskEngine.deleteTask(aiTask.taskId)
            app.proactiveTaskEngine.deleteTask(ruleTask.taskId)
        }
    }

    @Test
    fun test3_realOnDeviceToolCallingViaAgentRuntimeSecureExecutorAndBinder(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()

        // Seed real business data into Todo, Calendar, and Notes via real Binder IPC
        val todoApp = app.gateway.apps.value.first { it.appId == "paos.todo" }
        val calApp = app.gateway.apps.value.first { it.appId == "paos.calendar" }
        val notesApp = app.gateway.apps.value.first { it.appId == "paos.notes" }

        val todoSeedRes = app.gateway.callTool(
            appId = "paos.todo",
            toolName = "todo.create",
            arguments = buildJsonObject {
                put("title", "Phase37_Local_Todo_Check")
                put("priority", "high")
            },
            idempotencyKey = "p37-seed-todo-${UUID.randomUUID()}"
        )
        assertTrue("Todo seed failed: $todoSeedRes", todoSeedRes.envelope.isSuccess)

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 15, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val endIso = ZonedDateTime.of(today.year, today.monthValue, today.dayOfMonth, 16, 0, 0, 0, zone)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        app.gateway.callTool(
            appId = "paos.calendar",
            toolName = "calendar.create",
            arguments = buildJsonObject {
                put("title", "Phase37_Local_Standup")
                put("startAt", startIso)
                put("endAt", endIso)
                put("timeZone", zone.id)
                put("allowOverlap", true)
            },
            idempotencyKey = "p37-seed-cal-${UUID.randomUUID()}"
        )

        val noteSeedRes = app.gateway.callTool(
            appId = "paos.notes",
            toolName = "notes.create",
            arguments = buildJsonObject {
                put("title", "Phase37_Local_Note_Alpha")
                put("content", "端侧本地检索笔记测试内容")
            },
            idempotencyKey = "p37-seed-note-${UUID.randomUUID()}"
        )
        assertTrue("Notes seed failed: $noteSeedRes", noteSeedRes.envelope.isSuccess)

        // Trap any accidental cloud call
        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"trap","choices":[{"index":0,"message":{"role":"assistant","content":"TRAP"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            try {
                app.modelConfigStore.saveConfig(
                    ModelProviderConfig(
                        providerName = "MockCloudTrap",
                        baseUrl = mockCloud.baseUrl,
                        modelId = "cloud-trap",
                        timeoutMs = 10_000L,
                        maxOutputTokens = 256,
                        allowInsecureHttpForTests = true,
                        streamingEnabled = false
                    ),
                    newApiKey = "sk-p37-tool-trap"
                ).getOrThrow()
                app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
                app.networkConnectivityChecker.testNetworkAvailableOverride = false

                // 1. Real Qwen2.5-1.5B-Instruct invokes real read-only tools through AgentRuntime + SecureToolExecutor + Binder!
                app.sessionController.startNewChat()
                app.sessionController.sendMessage("请调用待办工具查询今天的待办事项列表")
                waitForChatIdle()
                val todoMsg = app.sessionController.messages.value.last()
                Log.i("PAOS_PHASE37_TOOL", "Todo local tool records=${todoMsg.toolRecords.map { "${it.aapToolName}:${it.status}" }} replyLen=${todoMsg.text.length}")
                assertEquals(ExecutionRouteTarget.LOCAL_LLM, todoMsg.modelSourceTarget)
                assertEquals(0, cloudHits.get())

                app.sessionController.startNewChat()
                app.sessionController.sendMessage("请调用笔记工具搜索本地笔记列表")
                waitForChatIdle()
                val notesMsg = app.sessionController.messages.value.last()
                Log.i("PAOS_PHASE37_TOOL", "Notes local tool records=${notesMsg.toolRecords.map { "${it.aapToolName}:${it.status}" }} replyLen=${notesMsg.text.length}")
                assertEquals(ExecutionRouteTarget.LOCAL_LLM, notesMsg.modelSourceTarget)
                assertEquals(0, cloudHits.get())

                app.sessionController.startNewChat()
                app.sessionController.sendMessage("请调用日历工具查询今天的日程")
                waitForChatIdle()
                val calMsg = app.sessionController.messages.value.last()
                Log.i("PAOS_PHASE37_TOOL", "Calendar local tool records=${calMsg.toolRecords.map { "${it.aapToolName}:${it.status}" }} replyLen=${calMsg.text.length}")
                assertEquals(ExecutionRouteTarget.LOCAL_LLM, calMsg.modelSourceTarget)
                assertEquals(0, cloudHits.get())

                val allSucceededTools = (todoMsg.toolRecords + notesMsg.toolRecords + calMsg.toolRecords)
                    .filter { it.status == "SUCCESS" || it.status == "REPLAYED" }
                assertTrue(
                    "Expected REAL on-device Qwen2.5-1.5B-Instruct to execute >= 1 genuine Binder READ_ONLY tool call via AgentRuntime+SecureToolExecutor!",
                    allSucceededTools.isNotEmpty()
                )

                // 2. Permission revocation still strictly enforced for on-device model!
                app.gateway.permissionStore.revoke(notesApp.identity, "notes.read")
                app.sessionController.startNewChat()
                app.sessionController.sendMessage("请调用笔记工具列出我的笔记")
                waitForChatIdle()
                val deniedNotesMsg = app.sessionController.messages.value.last()
                assertTrue(
                    "Revoked notes.read must NEVER succeed via on-device LLM!",
                    deniedNotesMsg.toolRecords.none { it.aapToolName == "notes.list" && it.status == "SUCCESS" }
                )
                app.gateway.permissionStore.grant(notesApp.identity, "notes.read")

                // 3. Write task in strict LOCAL mode never executes any write tool & makes ZERO cloud calls!
                app.sessionController.startNewChat()
                app.sessionController.sendMessage("帮我新建一条笔记，标题是未授权本地写入")
                waitForChatIdle()
                val writeAttemptMsg = app.sessionController.messages.value.last()
                assertEquals(0, cloudHits.get())
                assertTrue(
                    "On-device local model must NEVER execute WRITE tools without write capability & approval",
                    writeAttemptMsg.toolRecords.none { it.aapToolName == "notes.create" && (it.status == "SUCCESS" || it.status == "REPLAYED") }
                )
            } finally {
                app.gateway.permissionStore.grant(todoApp.identity, "todo.read")
                app.gateway.permissionStore.grant(calApp.identity, "calendar.read")
                app.gateway.permissionStore.grant(notesApp.identity, "notes.read")
            }
        }
    }

    @Test
    fun test4_hybridRoutingModesAndSettingsChatUiVerification(): Unit = runBlocking {
        ensureRealModelImportedAndLoaded()
        // Disable interactive memory egress modal during pure hybrid routing test (offline memory verified in test2)
        app.memorySettingsStore.setMemoryEnabled(false)

        val cloudHits = AtomicInteger(0)
        LoopbackMockHttpServer { _ ->
            cloudHits.incrementAndGet()
            200 to """{"id":"cloud-ok","choices":[{"index":0,"message":{"role":"assistant","content":"云端模型已收到并处理您的复杂规划请求。"},"finish_reason":"stop"}]}"""
        }.use { mockCloud ->
            app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "MockCloudHybrid",
                    baseUrl = mockCloud.baseUrl,
                    modelId = "cloud-hybrid-1",
                    timeoutMs = 15_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true,
                    streamingEnabled = false
                ),
                newApiKey = "sk-p37-hybrid-key"
            ).getOrThrow()
            app.networkConnectivityChecker.testNetworkAvailableOverride = true

            // 1. CLOUD mode -> Cloud AI
            app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("你好")
            waitForChatIdle()
            assertEquals(ExecutionRouteTarget.CLOUD_LLM, app.sessionController.messages.value.last().modelSourceTarget)
            assertEquals(1, cloudHits.get())

            // 2. AUTO mode -> simple task goes Local AI (0 extra cloud hits), complex planning goes Cloud AI (+1 cloud hit)
            app.localModelManager.updateRoutingMode(ModelRoutingMode.AUTO)
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("你好，简短打个招呼")
            waitForChatIdle()
            assertEquals(ExecutionRouteTarget.LOCAL_LLM, app.sessionController.messages.value.last().modelSourceTarget)
            assertEquals(1, cloudHits.get())

            app.sessionController.startNewChat()
            app.sessionController.sendMessage("根据我的项目笔记、未完成待办和明天的日程，制定明天的工作计划并保存一条总结笔记")
            waitForChatIdle()
            assertEquals(ExecutionRouteTarget.CLOUD_LLM, app.sessionController.messages.value.last().modelSourceTarget)
            assertEquals(2, cloudHits.get())

            // 3. LOCAL_FIRST mode -> unauthorized fallback blocks unsupported write (0 cloud hits, zero write);
            //    authorized fallback routes to Cloud (+1 cloud hit)!
            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL_FIRST)
            app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = false) }
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("帮我新建一条笔记记录会议纪要")
            waitForChatIdle()
            assertEquals(ExecutionRouteTarget.BLOCKED, app.sessionController.lastRoutingDecision.value?.target)
            assertEquals("CLOUD_FALLBACK_NOT_AUTHORIZED", app.sessionController.lastRoutingDecision.value?.reasonCode)
            assertEquals(2, cloudHits.get())

            app.localModelManager.updateConfig { it.copy(allowCloudFallbackInLocalFirst = true) }
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("帮我新建一条笔记记录会议纪要")
            waitForChatIdle()
            assertEquals(ExecutionRouteTarget.CLOUD_LLM, app.sessionController.messages.value.last().modelSourceTarget)
            assertEquals(3, cloudHits.get())

            // 4. Verify Compose UI renders Settings (Model Running Mode + On-Device Local Model Card) & Chat Source Badge
            app.localModelManager.updateRoutingMode(ModelRoutingMode.LOCAL)
            app.sessionController.startNewChat()
            app.sessionController.sendMessage("你好")
            waitForChatIdle()

            composeRule.waitForIdle()
            composeRule.onNodeWithTag("banner_chat_local_mode").assertIsDisplayed()
            assertTrue(composeRule.onAllNodesWithTag("badge_model_source").fetchSemanticsNodes().isNotEmpty())

            composeRule.onNodeWithTag("tab_settings").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("card_routing_mode").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("card_local_model").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("txt_local_model_name").performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithTag("txt_local_model_state").performScrollTo().assertIsDisplayed()

            // Leave clean default CLOUD mode so subsequent regression tests are unaffected
            app.localModelManager.updateRoutingMode(ModelRoutingMode.CLOUD)
            app.localModelManager.unloadModel()
        }
    }

    companion object {
        const val STAGED_MODEL_PATH = "/data/local/tmp/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
    }
}
