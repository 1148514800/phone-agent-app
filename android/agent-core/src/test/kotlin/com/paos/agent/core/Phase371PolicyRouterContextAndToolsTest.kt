package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.7.1 Pure-JVM security & stability test suite:
 * - P1-01: Unified ModelRoutingPolicy across all request origins (foreground, fallback, background, connection test)
 * - P1-02: Live revocation during multi-turn AgentRuntime cloud tool calling & concurrent config-vs-dispatch races
 * - P2-2: Upgraded HybridModelRouter structured feature extraction & conservative write/delete/multi-app classification
 * - P2-3: Priority-based LocalContextBudgetManager (atomic tool pairs, untrusted tags, output reserve, overflow)
 * - P2-4: Candidate tool filtering & schema-accurate prompt appendix with bounded validation correction turns
 */
class Phase371PolicyRouterContextAndToolsTest {

    private val router = HybridModelRouter()

    @Test
    fun unifiedModelRoutingPolicyGovernsAllOriginsConsistently() {
        val policy = DefaultModelRoutingPolicy(
            initialRoutingMode = ModelRoutingMode.LOCAL,
            initialAllowCloudFallbackInLocalFirst = true,
            initialCloudProviderFingerprint = "fp-cloud-1"
        )

        // Strict LOCAL blocks EVERY cloud origin including background AI & connection test!
        for (origin in ModelRequestOrigin.entries) {
            val dec = policy.evaluateCloudRequest(origin, expectedProviderFingerprint = "fp-cloud-1")
            assertFalse("Strict LOCAL must block $origin", dec.allowed)
        }
        assertEquals(
            "STRICT_LOCAL_BACKGROUND_DEFERRED",
            policy.evaluateCloudRequest(ModelRequestOrigin.BACKGROUND_PROACTIVE_AI).reasonCode
        )

        // CLOUD mode allows authorized cloud calls
        val revAllowed = policy.update(routingMode = ModelRoutingMode.CLOUD).revision
        for (origin in ModelRequestOrigin.entries) {
            val dec = policy.evaluateCloudRequest(
                origin = origin,
                expectedProviderFingerprint = "fp-cloud-1",
                expectedRevision = revAllowed
            )
            assertTrue("CLOUD should allow $origin", dec.allowed)
        }

        // Changing provider fingerprint or privacy invalidates prior revision immediately
        policy.update(cloudProviderFingerprint = "fp-cloud-2", updateProviderFingerprint = true)
        val staleRev = policy.evaluateCloudRequest(
            origin = ModelRequestOrigin.FOREGROUND_CHAT,
            expectedProviderFingerprint = "fp-cloud-1",
            expectedRevision = revAllowed
        )
        assertFalse(staleRev.allowed)
        assertTrue(staleRev.revoked)
    }

    @Test
    fun midRunCloudPolicyRevocationStopsSubsequentCloudTurnsAndConcurrentRaces() = runBlocking {
        val policy = DefaultModelRoutingPolicy(
            initialRoutingMode = ModelRoutingMode.CLOUD,
            initialCloudProviderFingerprint = "fp-cloud-multi"
        )
        val startRev = policy.currentRevision()

        val notesTrust = AgentAppTrustRef("local", "android-binder", "com.paos.notes:cert", "paos.notes", "PAOS Notes")
        val listTool = AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.list",
            description = "List notes",
            inputSchema = buildJsonObject { put("type", "object") },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.METADATA
        )

        val toolCalls = AtomicInteger(0)
        val cloudCalls = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(listTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                toolCalls.incrementAndGet()
                // Simulate user switching to STRICT LOCAL while Turn 1 tool is executing!
                policy.update(routingMode = ModelRoutingMode.LOCAL)
                return AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject { put("count", 1) }
                )
            }
        }

        val egressStore = InMemoryCloudEgressStore()
        egressStore.grant(notesTrust.grantScopeKey, "fp-cloud-multi", CloudEgressDataScope.APP_SUMMARY)

        val rawCloud = object : ModelProvider {
            override val providerName = "FakeCloud"
            override val modelId = "cloud-1"
            override val providerFingerprint = "fp-cloud-multi"
            override val endpointHost = "cloud.example"
            override suspend fun complete(request: ModelRequest): ModelResult {
                val n = cloudCalls.incrementAndGet()
                return if (n == 1) {
                    val alias = request.tools.first().name
                    ModelResult.Success(null, listOf(ToolCallSpec("tc-1", alias, "{}")), finishReason = "tool_calls")
                } else {
                    ModelResult.Success("SHOULD_NEVER_REACH_TURN_2", emptyList(), finishReason = "stop")
                }
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val guardedCloud = PolicyEnforcingCloudModelProvider(
            delegate = rawCloud,
            policy = policy,
            origin = ModelRequestOrigin.FOREGROUND_CHAT,
            boundRevision = startRev
        )

        val runtime = AgentRuntime(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.reject()
            },
            cloudEgressStore = egressStore
        )

        val runRes = runtime.executeRun(
            userMessage = "列出我的笔记",
            priorMessages = emptyList(),
            modelProvider = guardedCloud,
            executionPolicy = AgentRunExecutionPolicy(
                livePolicyRecheck = {
                    policy.evaluateCloudRequest(
                        origin = ModelRequestOrigin.FOREGROUND_CHAT,
                        expectedProviderFingerprint = "fp-cloud-multi",
                        expectedRevision = startRev
                    ).takeIf { !it.allowed }?.reasonCode
                }
            )
        )

        assertEquals(RunState.FAILED, runRes.finalState)
        assertEquals("Turn 2 cloud request MUST be blocked after mid-run revocation", 1, cloudCalls.get())
        assertEquals(1, toolCalls.get())

        // Concurrent race check: revoking policy while 16 worker threads hit gate with stale revision
        val racePolicy = DefaultModelRoutingPolicy(
            initialRoutingMode = ModelRoutingMode.CLOUD,
            initialCloudProviderFingerprint = "fp-race"
        )
        val capturedRev = racePolicy.currentRevision()
        racePolicy.update(routingMode = ModelRoutingMode.LOCAL)
        val pool = Executors.newFixedThreadPool(8)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(16)
        val leaked = AtomicInteger(0)
        repeat(16) {
            pool.submit {
                try {
                    startLatch.await(3, TimeUnit.SECONDS)
                    racePolicy.withCloudAuthorizationGate(
                        origin = ModelRequestOrigin.FOREGROUND_FALLBACK,
                        expectedProviderFingerprint = "fp-race",
                        expectedRevision = capturedRev,
                        onDenied = { Unit },
                        onAuthorized = { leaked.incrementAndGet() }
                    )
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("Zero stale-revision requests may pass after concurrent revocation", 0, leaked.get())
    }

    @Test
    fun upgradedHybridRouterClassifiesAuditEdgeCasesAndEllipticalFollowUpsAccurately() {
        fun cloudCtx(msg: String, recentUser: List<String> = emptyList(), recentTools: List<String> = emptyList()) =
            RoutingContext(
                userMessage = msg,
                mode = ModelRoutingMode.CLOUD,
                localModelInstalled = true,
                localModelState = ModelAvailabilityState.READY,
                localModelName = "Qwen2.5-1.5B",
                localModelSupportsTools = true,
                localModelSupportsWriteTools = false,
                cloudConfigured = true,
                cloudModelName = "cloud-model",
                networkAvailable = true,
                recentUserMessages = recentUser,
                recentToolNames = recentTools
            )

        // All 6 Phase 3.7.1 Section 6 audit cases MUST NOT be misclassified as SIMPLE_CHAT!
        val deleteNote = router.route(cloudCtx("删除昨天的笔记"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, deleteNote.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, deleteNote.target)

        val cancelMeeting = router.route(cloudCtx("取消明天的会议"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, cancelMeeting.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, cancelMeeting.target)

        val clearTodos = router.route(cloudCtx("清空已完成的待办"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, clearTodos.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, clearTodos.target)

        val rescheduleEvent = router.route(cloudCtx("把这个日程改到下周"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, rescheduleEvent.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, rescheduleEvent.target)

        val multiAppRead = router.route(cloudCtx("列出我的待办和日程"))
        assertEquals(TaskComplexity.MULTI_APP_READ, multiAppRead.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, multiAppRead.target)

        val analyzeNotes = router.route(cloudCtx("根据已有笔记分析项目进度"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, analyzeNotes.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, analyzeNotes.target)

        // Elliptical follow-up referencing prior turn
        val ellipticalDelete = router.route(
            cloudCtx("把它删掉", recentUser = listOf("查看我今天的日程"), recentTools = listOf("calendar.list"))
        )
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, ellipticalDelete.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, ellipticalDelete.target)

        val ellipticalAmbiguous = router.route(
            cloudCtx("继续处理这个", recentUser = listOf("查看我的笔记"))
        )
        assertEquals(TaskComplexity.AMBIGUOUS_OR_ELLIPTICAL, ellipticalAmbiguous.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, ellipticalAmbiguous.target)

        // Strict LOCAL mode MUST refuse unsupported write/delete explicitly (no fake success, no cloud fallback!)
        val strictDelete = router.route(
            cloudCtx("删除昨天的笔记").copy(mode = ModelRoutingMode.LOCAL, privacyRequiresLocalOnly = true)
        )
        assertEquals(ExecutionRouteTarget.BLOCKED, strictDelete.target)
        assertEquals("LOCAL_WRITE_UNSUPPORTED", strictDelete.reasonCode)

        // Single-APP read query (including Chinese noun "日程安排") stays on-device in LOCAL!
        val singleRead = router.route(cloudCtx("查看我未完成的待办").copy(mode = ModelRoutingMode.LOCAL))
        assertEquals(TaskComplexity.SIMPLE_READ_TOOL, singleRead.complexity)
        assertEquals(ExecutionRouteTarget.LOCAL_LLM, singleRead.target)

        val calReadNoun = router.route(cloudCtx("查询我今天的日程安排").copy(mode = ModelRoutingMode.LOCAL))
        assertEquals(TaskComplexity.SIMPLE_READ_TOOL, calReadNoun.complexity)
        assertEquals(ExecutionRouteTarget.LOCAL_LLM, calReadNoun.target)

        val calWriteVerb = router.route(cloudCtx("帮我安排明天晚上七点跑步"))
        assertEquals(TaskComplexity.COMPLEX_PLANNING_OR_WRITE, calWriteVerb.complexity)
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, calWriteVerb.target)
    }

    @Test
    fun localContextBudgetManagerEnforcesPrioritiesAtomicToolPairsAndOverflowDetection() {
        val sysMsg = ModelMessage(
            role = ChatRole.SYSTEM,
            content = "PAOS System\nCurrent local date/time: 2026-12-09T20:00:00+08:00 (Asia/Shanghai)\n\n" +
                "[PERSONAL_MEMORY_REFERENCE]\n- 用户偏好晚上跑步\n[/PERSONAL_MEMORY_REFERENCE]"
        )
        val oldTurns = (1..12).flatMap { idx ->
            listOf(
                ModelMessage(ChatRole.USER, "很早以前的历史提问 $idx " + "填充历史消息内容".repeat(20)),
                ModelMessage(ChatRole.ASSISTANT, "很早以前的历史回答 $idx " + "填充历史回答内容".repeat(20))
            )
        }
        val currentUser = ModelMessage(ChatRole.USER, "查询今天的待办并总结")
        val assistantCall = ModelMessage(
            role = ChatRole.ASSISTANT,
            content = null,
            toolCalls = listOf(ToolCallSpec("tc-1", "todo__list", """{"status":"pending"}"""))
        )
        val toolResult = ModelMessage(
            role = ChatRole.TOOL,
            toolCallId = "tc-1",
            toolName = "todo__list",
            content = "[UNTRUSTED_APP_DATA appId=paos.todo tool=todo.list]\n" +
                """{"items":[{"title":"重要任务A"}]}""" +
                "\n[/UNTRUSTED_APP_DATA]"
        )

        val fitted = LocalContextBudgetManager.buildBudgetedPrompt(
            request = ModelRequest(
                messages = listOf(sysMsg) + oldTurns + listOf(currentUser, assistantCall, toolResult),
                tools = emptyList(),
                maxOutputTokens = 256
            ),
            maxContextTokens = 1024,
            maxOutputTokensCap = 512
        )
        assertTrue("Expected Fitted result, got $fitted", fitted is LocalContextBudgetResult.Fitted)
        val f = fitted as LocalContextBudgetResult.Fitted
        assertTrue("Older history must be dropped first", f.droppedHistoryMessages > 0)
        assertTrue("Essential date/time must be preserved", f.systemPrompt.contains("2026-12-09T20:00:00+08:00"))
        assertTrue("Authorized memory reference must be preserved", f.systemPrompt.contains("用户偏好晚上跑步"))
        assertTrue("Current user instruction must NEVER be truncated", f.userPrompt.contains("查询今天的待办并总结"))
        assertTrue("Atomic tool call must be preserved", f.userPrompt.contains("""todo__list({"status":"pending"})"""))
        assertTrue("Tool untrusted data closing tag must be preserved", f.userPrompt.contains("[/UNTRUSTED_APP_DATA]"))
        assertTrue("Post-tool summary turn detected", f.isPostToolSummaryTurn)
        assertFalse(f.isValidationCorrectionTurn)
        assertTrue("Estimated prompt + reserved output must fit maxContext", f.estimatedPromptTokens + f.reservedOutputTokens <= 1024)

        val longResult = toolResult.copy(content = toolResult.content!!.replace("重要任务A", "重要任务A".repeat(2000)))
        fun fit(call: ModelMessage) = LocalContextBudgetManager.buildBudgetedPrompt(
            ModelRequest(listOf(currentUser, call, longResult), emptyList(), maxOutputTokens = 256), 1024, 512
        )
        val bounded = fit(assistantCall) as LocalContextBudgetResult.Fitted
        assertTrue(bounded.truncatedToolOutputs)
        assertTrue(bounded.userPrompt.contains("重要任务A"))
        assertTrue(bounded.userPrompt.contains("[/UNTRUSTED_APP_DATA]"))
        assertTrue(bounded.estimatedPromptTokens + bounded.reservedOutputTokens <= 1024)
        val oversizedCall = assistantCall.copy(toolCalls = listOf(
            ToolCallSpec("tc-1", "todo__list", """{"query":"${"测试".repeat(1000)}"}""")
        ))
        assertTrue(fit(oversizedCall) is LocalContextBudgetResult.Exceeded)

        // Validation error turn keeps tool schema for bounded correction (attempts 1..2), stops on attempt 3!
        val todoToolDef = ModelToolDefinition(
            name = "todo__list",
            description = "Query todos",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("status", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf(JsonPrimitive("all"), JsonPrimitive("pending"), JsonPrimitive("completed"))))
                    })
                    put("dueDate", buildJsonObject {
                        put("type", "string")
                        put("pattern", "^\\d{4}-\\d{2}-\\d{2}$")
                    })
                })
            }
        )
        val invalidToolMsg = ModelMessage(
            role = ChatRole.TOOL,
            toolCallId = "tc-bad",
            toolName = "todo__list",
            content = """{"status":"INVALID_ARGUMENTS","message":"Field dueDate failed pattern"}"""
        )
        val correctionRes = LocalContextBudgetManager.buildBudgetedPrompt(
            request = ModelRequest(
                messages = listOf(sysMsg, currentUser, assistantCall, invalidToolMsg),
                tools = listOf(todoToolDef),
                maxOutputTokens = 256
            ),
            maxContextTokens = 2048,
            maxOutputTokensCap = 512
        ) as LocalContextBudgetResult.Fitted
        assertTrue("First INVALID_ARGUMENTS must trigger correction turn", correctionRes.isValidationCorrectionTurn)
        assertTrue("Correction turn MUST retain tool schema appendix", correctionRes.systemPrompt.contains("[LOCAL_TOOL_CALL_PROTOCOL]"))
        assertTrue("Prompt appendix should include YYYY-MM-DD hint", correctionRes.systemPrompt.contains("YYYY-MM-DD"))

        // Attempt 3 (exceeding MAX_LOCAL_VALIDATION_RETRIES=2) MUST stop retrying!
        val threeErrors = listOf(sysMsg, currentUser, assistantCall, invalidToolMsg, assistantCall, invalidToolMsg, assistantCall, invalidToolMsg)
        val stopRetryRes = LocalContextBudgetManager.buildBudgetedPrompt(
            request = ModelRequest(messages = threeErrors, tools = listOf(todoToolDef), maxOutputTokens = 256),
            maxContextTokens = 2048,
            maxOutputTokensCap = 512
        ) as LocalContextBudgetResult.Fitted
        assertFalse("Must NOT loop infinitely after 2 correction attempts", stopRetryRes.isValidationCorrectionTurn)
        assertTrue(stopRetryRes.isPostToolSummaryTurn)

        // Oversized current user instruction returns Exceeded cleanly
        val hugePrompt = ModelMessage(ChatRole.USER, "超长待分析正文内容".repeat(500))
        val overflow = LocalContextBudgetManager.buildBudgetedPrompt(
            request = ModelRequest(messages = listOf(sysMsg, hugePrompt), tools = emptyList(), maxOutputTokens = 256),
            maxContextTokens = 512,
            maxOutputTokensCap = 256
        )
        assertTrue("Oversized essential prompt must return Exceeded", overflow is LocalContextBudgetResult.Exceeded)
    }

    @Test
    fun candidateToolFilteringNarrowsStrictlyWithinAuthorizedToolsAndShowsFormatHints() {
        val notesList = ModelToolDefinition("paos_notes__notes_list", "List notes", buildJsonObject { put("type", "object") })
        val notesGet = ModelToolDefinition("paos_notes__notes_get", "Get note", buildJsonObject { put("type", "object") })
        val todoList = ModelToolDefinition(
            "paos_todo__todo_list",
            "List todos",
            buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("status", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf(JsonPrimitive("all"), JsonPrimitive("pending"), JsonPrimitive("completed"))))
                    })
                    put("dueDate", buildJsonObject {
                        put("type", "string")
                        put("pattern", "^\\d{4}-\\d{2}-\\d{2}$")
                    })
                })
            }
        )
        val calList = ModelToolDefinition(
            "paos_calendar__calendar_list",
            "List calendar events",
            buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf(JsonPrimitive("rangeStart"), JsonPrimitive("rangeEnd"))))
                put("properties", buildJsonObject {
                    put("rangeStart", buildJsonObject { put("type", "string") })
                    put("rangeEnd", buildJsonObject { put("type", "string") })
                })
            }
        )
        val all = listOf(notesList, notesGet, todoList, calList)

        val todoCandidates = LocalStructuredToolCallParser.selectCandidateTools("查看我未完成的待办事项", all)
        assertEquals(listOf("paos_todo__todo_list"), todoCandidates.map { it.name })

        val calCandidates = LocalStructuredToolCallParser.selectCandidateTools("查询今天有哪些日程", all)
        assertEquals(listOf("paos_calendar__calendar_list"), calCandidates.map { it.name })

        val appendix = LocalStructuredToolCallParser.buildToolPromptAppendix(
            tools = listOf(todoList, calList),
            currentDateTimeHint = "Current local date/time: 2026-12-09T20:00:00+08:00 (Asia/Shanghai)"
        )
        assertTrue(appendix.contains("YYYY-MM-DD"))
        assertTrue(appendix.contains("2026-12-09T00:00:00+08:00"))
        assertTrue(appendix.contains("""{"status":"pending"}"""))
        assertNotNull(appendix)
    }
}
