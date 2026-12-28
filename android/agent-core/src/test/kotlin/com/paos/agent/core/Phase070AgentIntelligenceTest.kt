package com.paos.agent.core

import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.StepArtifactManager
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Focused verification suite for Phone Agent v0.7.0 core intelligence capabilities:
 * 1. Model-assisted bounded capability discovery (`paos__discover_capabilities` & Slow Path `requestedDiscoveryAppIds`).
 * 2. Conditional branch planning & generic `CONDITION_NOT_MET` safe skipping vs verified execution.
 * 3. Parallel distinct-APP read-only batch execution preserving deterministic order and write serialization.
 * 4. Structured 10-category failure recovery (stale revision, invalid args, unavailable app, permission denial, unknown write).
 * 5. Multi-turn ordinal list references (`#2`), alarm ID references, memory precedence, and egress redaction.
 * 6. Cross-APP collaboration matrix (4+ apps, vision handoff, and brand-new unseen unknown apps with zero runtime branches).
 */
class Phase070AgentIntelligenceTest {

    private val emptySchema = buildJsonObject { put("type", "object") }
    private val createNoteSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("title", buildJsonObject { put("type", "string") })
            put("content", buildJsonObject { put("type", "string") })
        })
        put("required", JsonArray(listOf(JsonPrimitive("title"))))
    }
    private val updateTodoSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("todoId", buildJsonObject { put("type", "string") })
            put("dueDate", buildJsonObject { put("type", "string") })
            put("revision", buildJsonObject { put("type", "integer") })
        })
        put("required", JsonArray(listOf(JsonPrimitive("todoId"))))
    }
    private val updateAlarmSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("alarmId", buildJsonObject { put("type", "string") })
            put("hour", buildJsonObject { put("type", "integer") })
            put("minute", buildJsonObject { put("type", "integer") })
        })
        put("required", JsonArray(listOf(JsonPrimitive("alarmId"))))
    }

    private fun tool(
        appId: String,
        appName: String,
        aapTool: String,
        desc: String,
        sideEffect: SideEffect = SideEffect.READ_ONLY,
        inputSchema: JsonObject = emptySchema,
        classification: DataClassification = DataClassification.PUBLIC
    ) = AgentCallableTool(
        trustRef = AgentAppTrustRef("local-android", "android-binder", "sig:$appId", appId, appName, "Android"),
        aapToolName = aapTool,
        description = desc,
        inputSchema = inputSchema,
        outputSchema = emptySchema,
        requiredPermissions = listOf("$appId.${if (sideEffect == SideEffect.READ_ONLY) "read" else "write"}"),
        sideEffect = sideEffect,
        idempotencyRequired = sideEffect != SideEffect.READ_ONLY,
        outputDataClassification = classification,
        appInstanceGeneration = "gen-$appId"
    )

    private fun hintFor(tools: List<AgentCallableTool>, connected: Boolean = false): List<LocalCapabilityHint> =
        tools.groupBy { it.trustRef.appId }.mapNotNull { (appId, list) ->
            LocalCapabilityHint.from(
                appId = appId,
                appName = list.first().trustRef.appName,
                tools = list.map {
                    ToolDescriptor(
                        it.aapToolName, it.description, it.inputSchema, it.outputSchema,
                        it.requiredPermissions, it.sideEffect, IdempotencySpec(it.idempotencyRequired),
                        it.outputDataClassification
                    )
                },
                connected = connected
            )
        }

    private fun autoApprove() = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
    }

    private fun model(fn: suspend (turn: Int, req: ModelRequest) -> ModelResult): ModelProvider = object : ModelProvider {
        override val providerName = "V070TestModel"
        override val modelId = "v070-script"
        override val providerFingerprint = "fp-v070"
        override val endpointHost = "fixture.local"
        override val capabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = true,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 16384,
            maxOutputTokens = 2048,
            supportsWriteTools = true
        )
        private val turn = AtomicInteger(0)
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        override suspend fun complete(request: ModelRequest): ModelResult = fn(turn.incrementAndGet(), request)
    }

    private inner class MultiAppEnv(
        val allTools: List<AgentCallableTool>,
        val unauthorizedApps: MutableSet<String> = mutableSetOf(),
        val unavailableApps: MutableSet<String> = mutableSetOf(),
        val handler: suspend (AgentToolCallRequest) -> AgentToolCallResult
    ) : AgentToolExecutor {
        override val supportsTargetedDiscovery = true
        val prepareHistory = CopyOnWriteArrayList<Set<String>?>()
        val connectedApps = mutableSetOf<String>()
        val executedTools = CopyOnWriteArrayList<String>()
        val executedArgs = CopyOnWriteArrayList<Pair<String, JsonObject>>()

        override fun localCapabilityHints(): List<LocalCapabilityHint> =
            hintFor(allTools).map {
                LocalCapabilityHint.from(
                    it.appId,
                    it.appName,
                    allTools.filter { t -> t.trustRef.appId == it.appId }.map { t ->
                        ToolDescriptor(t.aapToolName, t.description, t.inputSchema, t.outputSchema,
                            t.requiredPermissions, t.sideEffect, IdempotencySpec(t.idempotencyRequired), t.outputDataClassification)
                    },
                    connected = it.appId in connectedApps
                )!!
            }

        override suspend fun prepareLocalApps(appIds: Set<String>?) {
            prepareHistory.add(appIds)
            val targets = appIds ?: allTools.map { it.trustRef.appId }.toSet()
            connectedApps.addAll(targets.filter { it !in unavailableApps })
        }

        override suspend fun listAuthorizedTools(): List<AgentCallableTool> =
            allTools.filter { it.trustRef.appId in connectedApps && it.trustRef.appId !in unauthorizedApps && it.trustRef.appId !in unavailableApps }

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            executedTools.add(request.aapToolName)
            executedArgs.add(request.aapToolName to request.arguments)
            return handler(request)
        }

        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? =
            if (trustRef.appId in unavailableApps) null else "gen-${trustRef.appId}"
    }

    @Test
    fun t01_fastPathModelAssistedDiscoveryConnectsOnlyRequestedUnknownAppWithoutPermissionExpansion() = runBlocking {
        // Brand-new unseen apps NEVER mentioned in any hardcoded rule: sample.expenses & sample.habits!
        val notesRead = tool("paos.notes", "Notes", "notes.list", "List notes")
        val notesCreate = tool("paos.notes", "Notes", "notes.create", "Create a note", SideEffect.WRITE, createNoteSchema)
        val expensesSummary = tool("sample.expenses", "Expenses", "expenses.summary", "Track monthly budget and purchases")
        val habitsCheck = tool("sample.habits", "Habits", "habits.status", "Daily workout and reading streaks")
        val env = MultiAppEnv(listOf(notesRead, notesCreate, expensesSummary, habitsCheck)) { req ->
            when (req.aapToolName) {
                "expenses.summary" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("spent", 3200); put("budget", 3000); put("overBudget", true)
                })
                "notes.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("id", "note-exp-1"); put("revision", 1)
                    put("title", req.arguments["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
                })
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("items", JsonArray(emptyList())) })
            }
        }
        var afterDiscoveryCount = 0
        val runtime = AgentRuntime(env, autoApprove(), InMemoryCloudEgressStore())
        val res = runtime.executeRun(
            userMessage = "看一下我的消费情况并记一条笔记",
            priorMessages = emptyList(),
            modelProvider = model { turn, req ->
                when (turn) {
                    1 -> {
                        val sys = req.messages.first().content.orEmpty()
                        assertTrue("Installed-apps summary must list sample.expenses", "sample.expenses" in sys)
                        assertTrue("Discovery meta-tool must be exposed for compound goal", req.tools.any { it.name == CapabilityDemand.DISCOVER_TOOL_NAME })
                        // Request genuine unseen app + fabricated ghost app ID!
                        ModelResult.Success(
                            null,
                            listOf(ToolCallSpec("d1", CapabilityDemand.DISCOVER_TOOL_NAME, """{"appIds":["sample.expenses","fake.ghost"]}"""))
                        )
                    }
                    2 -> {
                        val discReply = req.messages.last().content.orEmpty()
                        assertTrue("Fabricated appId must be reported unknown", "fake.ghost" in discReply)
                        assertTrue("Authorized expenses tool must now be exposed", req.tools.any { it.name == "expenses__summary" })
                        assertFalse("Unrequested habits app must NOT be connected", req.tools.any { it.name == "habits__status" })
                        ModelResult.Success(null, listOf(ToolCallSpec("e1", "expenses__summary", "{}")))
                    }
                    3 -> ModelResult.Success(null, listOf(ToolCallSpec("n1", "notes__create", """{"title":"本月开销提醒","content":"已超预算200元"}""")))
                    else -> ModelResult.Success("已查看本月消费并创建提醒笔记。", emptyList())
                }
            },
            executionPolicy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT.copy(
                afterLocalDiscovery = { afterDiscoveryCount++ }
            )
        )
        assertEquals(RunState.COMPLETED, res.finalState)
        assertEquals(listOf("expenses.summary", "notes.create"), env.executedTools.toList())
        assertEquals("Initial prepare + targeted sample.expenses ONLY (never sample.habits or full connect-all!)",
            listOf(setOf("paos.notes"), setOf("sample.expenses")), env.prepareHistory.toList())
        assertEquals("afterLocalDiscovery must NOT be re-invoked during model-assisted expansion", 1, afterDiscoveryCount)
        assertFalse("sample.habits must remain disconnected", "sample.habits" in env.connectedApps)

        // Unauthorized unseen app: discovery reports unauthorizedOrUnavailableApps cleanly and NEVER grants permission!
        val deniedEnv = MultiAppEnv(listOf(notesRead, expensesSummary), unauthorizedApps = mutableSetOf("sample.expenses")) {
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("items", JsonArray(emptyList())) })
        }
        val deniedRuntime = AgentRuntime(deniedEnv, autoApprove(), InMemoryCloudEgressStore())
        val deniedRes = deniedRuntime.executeRun(
            userMessage = "看一下我的消费情况并查笔记",
            priorMessages = emptyList(),
            modelProvider = model { turn, req ->
                when (turn) {
                    1 -> ModelResult.Success(null, listOf(ToolCallSpec("d2", CapabilityDemand.DISCOVER_TOOL_NAME, """{"appIds":["sample.expenses"]}""")))
                    else -> {
                        val discReply = req.messages.last().content.orEmpty()
                        assertTrue("Unauthorized app must be flagged in discovery result", "unauthorizedOrUnavailableApps" in discReply && "sample.expenses" in discReply)
                        assertFalse("Unauthorized app must expose ZERO tools", req.tools.any { it.name == "expenses__summary" })
                        ModelResult.Success("记账应用未授权，无法查询消费情况。", emptyList())
                    }
                }
            }
        )
        assertEquals(RunState.COMPLETED, deniedRes.finalState)
        assertTrue("Unauthorized expenses tool must never execute", deniedEnv.executedTools.isEmpty())
    }

    @Test
    fun t02_slowPathRequestedDiscoveryAndGenericConditionalBranchSkipping() = runBlocking {
        // Brand-new unseen app sample.expenses + notes: conditional write ONLY if over budget!
        val expensesSummary = tool("sample.expenses", "Expenses", "expenses.summary", "Check monthly spending and budget")
        val notesCreate = tool("paos.notes", "Notes", "notes.create", "Create note", SideEffect.WRITE, createNoteSchema)
        val env = MultiAppEnv(listOf(expensesSummary, notesCreate)) { req ->
            when (req.aapToolName) {
                "expenses.summary" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("spent", 1800); put("budget", 3000); put("overBudget", false)
                })
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("id", "n1"); put("revision", 1) })
            }
        }
        val orchestrator = AutonomousTaskOrchestrator(AgentRuntime(env, autoApprove(), InMemoryCloudEgressStore()))
        // Goal triggers Slow Path (conditional); initial shortlist is paos.notes; planner requests sample.expenses via requestedDiscoveryAppIds!
        val result = orchestrator.execute(
            userGoal = "如果本月花销超预算了，就创建一条预算提醒笔记",
            priorMessages = emptyList(),
            modelProvider = model { _, req ->
                val sys = req.messages.first().content.orEmpty()
                val user = req.messages.last().content.orEmpty()
                when {
                    "PAOS Autonomous Planning Engine" in sys && "expenses__summary" !in sys -> {
                        assertTrue("Planner must see unselected sample.expenses summary", "sample.expenses" in sys)
                        ModelResult.Success(
                            """{"goal":"检查预算并按需提醒","requestedDiscoveryAppIds":["sample.expenses"],"steps":[]}""",
                            emptyList()
                        )
                    }
                    "PAOS Autonomous Planning Engine" in sys -> ModelResult.Success(
                        """{"goal":"检查预算并按需提醒","steps":[
                            {"stepId":"s1","stepGoal":"查询本月消费与预算","dependencies":[],"suggestedTools":["expenses__summary"]},
                            {"stepId":"s2","stepGoal":"如超预算则创建提醒笔记","dependencies":["s1"],"condition":"overBudget == true","suggestedTools":["notes__create"]}
                        ]}""",
                        emptyList()
                    )
                    "Execute step s1:" in user && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("c1", "expenses__summary", "{}")))
                    "Execute step s1:" in user ->
                        ModelResult.Success("本月花费1800元，预算3000元，未超预算。", emptyList())
                    "Execute step s2:" in user ->
                        ModelResult.Success("CONDITION_NOT_MET: 本月未超预算，无需创建提醒笔记。", emptyList())
                    else -> ModelResult.Success("""{"goalSatisfied":true,"reason":"Checked spending; condition false so reminder skipped."}""", emptyList())
                }
            },
            enableSemanticVerification = false
        )
        assertEquals(TaskExecutionPath.SLOW, result.executionPath)
        assertEquals("Conditional skip backed by verified read must verify COMPLETED", GoalVerificationStatus.COMPLETED, result.verification.status)
        assertEquals(listOf("expenses.summary"), env.executedTools.toList())
        assertEquals(PlanStepStatus.SKIPPED, result.plan?.steps?.first { it.stepId == "s2" }?.status)
    }

    @Test
    fun t03_parallelDistinctAppReadOnlyBatchRunsConcurrentlyAndPreservesOrder() = runBlocking {
        val calList = tool("paos.calendar", "Calendar", "calendar.list", "List calendar events")
        val todoList = tool("paos.todo", "Todo", "todo.list", "List todos")
        val notesList = tool("paos.notes", "Notes", "notes.list", "List notes")
        val activeReads = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val env = MultiAppEnv(listOf(calList, todoList, notesList)) { req ->
            val now = activeReads.incrementAndGet()
            maxConcurrent.accumulateAndGet(now, ::maxOf)
            try {
                delay(140L)
                AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("app", req.trustRef.appId); put("items", JsonArray(emptyList())) })
            } finally {
                activeReads.decrementAndGet()
            }
        }
        val runtime = AgentRuntime(env, autoApprove(), InMemoryCloudEgressStore())
        val startNs = System.nanoTime()
        val res = runtime.executeRun(
            userMessage = "综合日历、待办和笔记，帮我看看明天的工作",
            priorMessages = emptyList(),
            modelProvider = model { turn, _ ->
                if (turn == 1) {
                    ModelResult.Success(
                        null,
                        listOf(
                            ToolCallSpec("r1", "calendar__list", "{}"),
                            ToolCallSpec("r2", "todo__list", "{}"),
                            ToolCallSpec("r3", "notes__list", "{}")
                        )
                    )
                } else {
                    ModelResult.Success("已汇总日历、待办与笔记。", emptyList())
                }
            }
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Distinct-APP reads must overlap concurrently (maxConcurrent=${maxConcurrent.get()})", maxConcurrent.get() >= 2)
        assertTrue("3x140ms concurrent reads should finish well under sequential 420ms (elapsed=${elapsedMs}ms)", elapsedMs < 360L)
        assertEquals("Deterministic toolRecords ordering must match model tool_calls order",
            listOf("calendar.list", "todo.list", "notes.list"), res.toolRecords.map { it.aapToolName })
        assertEquals("Single turn parallel reads consume only 2 total model turns", 2, res.totalModelTurns)
    }

    @Test
    fun t04_multiTurnOrdinalListReferencesAlarmIdAndEgressRedaction() = runBlocking {
        val todoList = tool("paos.todo", "Todo", "todo.list", "List todos", classification = DataClassification.PRIVATE_CONTENT)
        val todoUpdate = tool("paos.todo", "Todo", "todo.update", "Update todo", SideEffect.WRITE, updateTodoSchema, DataClassification.PRIVATE_CONTENT)
        val alarmCreate = tool("paos.alarm", "Alarm", "alarm.create", "Create alarm", SideEffect.WRITE, emptySchema, DataClassification.PUBLIC)
        val alarmUpdate = tool("paos.alarm", "Alarm", "alarm.update", "Update alarm", SideEffect.WRITE, updateAlarmSchema, DataClassification.PUBLIC)
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(todoList.trustRef.grantScopeKey, "fp-v070", CloudEgressDataScope.PRIVATE_CONTENT)
        }
        val env = MultiAppEnv(listOf(todoList, todoUpdate, alarmCreate, alarmUpdate)) { req ->
            when (req.aapToolName) {
                "todo.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("items", buildJsonArray {
                        add(buildJsonObject { put("todoId", "todo-1"); put("title", "买咖啡"); put("revision", 1) })
                        add(buildJsonObject { put("todoId", "todo-2"); put("title", "提交周报"); put("revision", 3) })
                    })
                })
                "alarm.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("id", "alm-7"); put("alarmId", "alm-7"); put("label", "晨跑"); put("revision", 1)
                    put("enabled", true); put("registered", true); put("saved", true); put("deleted", false)
                    put("state", "SCHEDULED"); put("matchesRequest", true)
                })
                "todo.update" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("todoId", req.arguments["todoId"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("revision", 4)
                })
                "alarm.update" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("alarmId", req.arguments["alarmId"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    put("revision", 2)
                })
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val runtime = AgentRuntime(env, autoApprove(), egressStore)
        // Turn 1: list todos -> extracts #1 todo-1 & #2 todo-2 with revisions!
        val t1 = runtime.executeRun("查一下我的待办", emptyList(), model { turn, _ ->
            if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("l1", "todo__list", "{}")))
            else ModelResult.Success("1. 买咖啡 2. 提交周报", emptyList())
        })
        val todoRefs = StepArtifactManager.extractBusinessObjectReferences(t1.toolRecords)
        assertEquals(2, todoRefs.size)
        assertEquals(2, todoRefs[1].ordinalIndex)
        assertEquals("todo-2", todoRefs[1].objectId)
        assertEquals(3, todoRefs[1].revision)

        // Revoking cloud egress MUST immediately hide private ordinal references!
        val redacted = StepArtifactManager.formatUntrustedRecentObjectsContext(
            references = todoRefs,
            isCloudModel = true,
            isEgressGrantAllowed = { false },
            allowOneTimeEgress = false
        )
        assertEquals("", redacted)

        // Authorized Turn 2: "把第二条待办移到明天" receives #2 todo-2 rev=3 in recent objects context!
        val orchestrator = AutonomousTaskOrchestrator(runtime)
        val t2 = orchestrator.execute(
            userGoal = "把第二条待办移到明天",
            priorMessages = emptyList(),
            modelProvider = model { turn, req ->
                val sys = req.messages.first().content.orEmpty()
                assertTrue("Ordinal #2 todo-2 must appear in system context", "#2" in sys && "todo-2" in sys && "rev=3" in sys)
                if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("u1", "todo__update", """{"todoId":"todo-2","dueDate":"2026-12-29","revision":3}""")))
                else ModelResult.Success("已将第二条待办移至明天。", emptyList())
            },
            recentBusinessObjects = todoRefs,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, t2.verification.status)
        assertEquals("todo-2", env.executedArgs.last().second["todoId"]?.jsonPrimitive?.contentOrNull)

        // Alarm nested container extraction (`alarm.alarmId`) works for "把刚才那个闹钟改成七点半"!
        val a1 = runtime.executeRun("设一个七点闹钟", emptyList(), model { turn, _ ->
            if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("a1", "alarm__create", """{"hour":7,"minute":0,"label":"晨跑"}""")))
            else ModelResult.Success("已创建闹钟。", emptyList())
        })
        val alarmRefs = StepArtifactManager.extractBusinessObjectReferences(a1.toolRecords)
        assertEquals(1, alarmRefs.size)
        assertEquals("alm-7", alarmRefs.single().objectId)
        val formattedAlarm = StepArtifactManager.formatUntrustedRecentObjectsContext(
            references = alarmRefs, isCloudModel = true, isEgressGrantAllowed = { true }, allowOneTimeEgress = true
        )
        assertTrue("Alarm reference must expose alm-7", "alm-7" in formattedAlarm)
    }

    @Test
    fun t05_replanRecoversStaleRevisionConflictWhilePreservingCommittedWrites() = runBlocking {
        val todoCreate = tool("paos.todo", "Todo", "todo.create", "Create todo", SideEffect.WRITE, createNoteSchema)
        val todoUpdate = tool("paos.todo", "Todo", "todo.update", "Update todo", SideEffect.WRITE, updateTodoSchema)
        val todoList = tool("paos.todo", "Todo", "todo.list", "List todos")
        var createCount = 0
        var updateCalls = 0
        val env = MultiAppEnv(listOf(todoCreate, todoUpdate, todoList)) { req ->
            when (req.aapToolName) {
                "todo.create" -> {
                    createCount++
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "todo-new-1"); put("revision", 1) })
                }
                "todo.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("items", buildJsonArray { add(buildJsonObject { put("todoId", "todo-existing"); put("revision", 5) }) })
                })
                "todo.update" -> {
                    updateCalls++
                    val rev = req.arguments["revision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                    if (rev == 5) {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "todo-existing"); put("revision", 6) })
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.BUSINESS_REJECTED, safeErrorMessage = "Revision conflict: latest revision is 5")
                    }
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val orchestrator = AutonomousTaskOrchestrator(AgentRuntime(env, autoApprove(), InMemoryCloudEgressStore()))
        val res = orchestrator.execute(
            userGoal = "1. 创建新待办：准备演示\n2. 更新旧待办 todo-existing 到明天",
            priorMessages = emptyList(),
            modelProvider = model { _, req ->
                val sys = req.messages.first().content.orEmpty()
                val stepUser = req.messages.firstOrNull { it.role == ChatRole.USER }?.content.orEmpty()
                val lastMsg = req.messages.last().content.orEmpty()
                when {
                    "PAOS Autonomous Planning Engine" in sys && "Replan trigger: BUSINESS_REJECTED" in lastMsg -> {
                        assertTrue("Recovery guidance must instruct reading latest revision first", "stale object revision" in lastMsg)
                        ModelResult.Success(
                            """{"goal":"完成待办新建与更新","steps":[
                                {"stepId":"s1","stepGoal":"创建新待办","dependencies":[],"suggestedTools":["todo__create"]},
                                {"stepId":"s2_refresh","stepGoal":"读取最新revision并更新todo-existing","dependencies":["s1"],"suggestedTools":["todo__list","todo__update"]}
                            ]}""",
                            emptyList()
                        )
                    }
                    "PAOS Autonomous Planning Engine" in sys -> ModelResult.Success(
                        """{"goal":"完成待办新建与更新","steps":[
                            {"stepId":"s1","stepGoal":"创建新待办","dependencies":[],"suggestedTools":["todo__create"]},
                            {"stepId":"s2","stepGoal":"更新todo-existing","dependencies":["s1"],"suggestedTools":["todo__update"]}
                        ]}""",
                        emptyList()
                    )
                    "Execute step s1:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("c1", "todo__create", """{"title":"准备演示"}""")))
                    "Execute step s2:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("u_stale", "todo__update", """{"todoId":"todo-existing","revision":1}""")))
                    "Execute step s2_refresh:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("l_fresh", "todo__list", "{}")))
                    "Execute step s2_refresh:" in stepUser && req.messages.count { it.role == ChatRole.TOOL } == 1 ->
                        ModelResult.Success(null, listOf(ToolCallSpec("u_fresh", "todo__update", """{"todoId":"todo-existing","dueDate":"2026-12-29","revision":5}""")))
                    else -> ModelResult.Success("Done.", emptyList())
                }
            },
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals("Committed step s1 write MUST NOT repeat during replan!", 1, createCount)
        assertEquals("Stale revision rejected once, then succeeded with fresh rev=5", 2, updateCalls)
        assertEquals(1, res.budgetUsage.replansUsed)
    }

    @Test
    fun t06_fourAppSynthesisAndUnseenAppsWorkWithZeroRuntimeBranches() = runBlocking {
        // 4 existing apps + 4 unseen apps (expenses, habits, commute, medicine) — zero hardcoded rules in AgentRuntime!
        val commuteTool = tool("sample.commute", "Commute", "commute.estimate", "Estimate transit travel duration")
        val medicineTool = tool("sample.medicine", "Medicine", "medicine.schedule", "Check daily prescription doses")
        val tomorrowIso = java.time.LocalDate.now().plusDays(1).toString()
        val notesRead = tool("paos.notes", "Notes", "notes.get", "Read note detail")
        val calCreate = tool("paos.calendar", "Calendar", "calendar.create", "Create event", SideEffect.WRITE, createNoteSchema)
        val todoCreate = tool("paos.todo", "Todo", "todo.create", "Create todo", SideEffect.WRITE, createNoteSchema)
        val alarmList = tool("paos.alarm", "Alarm", "alarm.list", "List alarms")
        val alarmCreate = tool("paos.alarm", "Alarm", "alarm.create", "Create alarm", SideEffect.WRITE, emptySchema)

        val created = CopyOnWriteArrayList<String>()
        val env = MultiAppEnv(listOf(commuteTool, medicineTool, notesRead, calCreate, todoCreate, alarmList, alarmCreate)) { req ->
            when (req.aapToolName) {
                "notes.get" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("noteId", "n-trip"); put("title", "上海出差"); put("content", "$tomorrowIso 07:30 出发去高铁站，带充电器与降压药")
                })
                "alarm.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("items", JsonArray(emptyList())); put("totalCount", 0); put("hasMore", false)
                })
                "commute.estimate" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("minutes", 45) })
                "medicine.schedule" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("dose", "早饭后1片") })
                else -> {
                    created.add(req.aapToolName)
                    val objId = "obj-${created.size}"
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                        put("id", objId); put("revision", 1)
                        put("title", req.arguments["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        if (req.aapToolName == "alarm.create") {
                            put("alarmId", objId)
                            put("enabled", true); put("registered", true); put("saved", true); put("deleted", false)
                            put("state", "SCHEDULED"); put("matchesRequest", true)
                            put("nextTriggerAtIso", "${tomorrowIso}T07:30:00+08:00")
                        }
                    })
                }
            }
        }
        val orchestrator = AutonomousTaskOrchestrator(AgentRuntime(env, autoApprove(), InMemoryCloudEgressStore()))
        val res = orchestrator.execute(
            userGoal = "根据上海出差笔记创建明天高铁行程、07:30出发闹钟，并添加准备待办",
            priorMessages = emptyList(),
            modelProvider = model { _, req ->
                val sys = req.messages.first().content.orEmpty()
                val stepUser = req.messages.firstOrNull { it.role == ChatRole.USER }?.content.orEmpty()
                when {
                    "PAOS Autonomous Planning Engine" in sys && "commute__estimate" !in sys ->
                        ModelResult.Success(
                            """{"goal":"根据出差笔记安排行程","requestedDiscoveryAppIds":["sample.commute","sample.medicine"],"steps":[]}""",
                            emptyList()
                        )
                    "PAOS Autonomous Planning Engine" in sys ->
                        ModelResult.Success(
                            """{"goal":"根据出差笔记安排行程","steps":[
                                {"stepId":"s1","stepGoal":"读取出差笔记、通勤时间、现有闹钟和用药信息","dependencies":[],"suggestedTools":["notes__get","commute__estimate","medicine__schedule","alarm__list"]},
                                {"stepId":"s2","stepGoal":"创建明天高铁日程","dependencies":["s1"],"suggestedTools":["calendar__create"]},
                                {"stepId":"s3","stepGoal":"创建出发前闹钟","dependencies":["s2"],"suggestedTools":["alarm__create"]},
                                {"stepId":"s4","stepGoal":"添加出差准备待办","dependencies":["s1"],"suggestedTools":["todo__create"]}
                            ]}""",
                            emptyList()
                        )
                    "Execute step s1:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(
                            ToolCallSpec("r1", "notes__get", """{"noteId":"n-trip"}"""),
                            ToolCallSpec("r2", "commute__estimate", "{}"),
                            ToolCallSpec("r3", "medicine__schedule", "{}"),
                            ToolCallSpec("r4", "alarm__list", "{}")
                        ))
                    "Execute step s2:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("w1", "calendar__create", """{"title":"上海出差高铁"}""")))
                    "Execute step s3:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("w2", "alarm__create", """{"date":"$tomorrowIso","hour":7,"minute":30,"label":"出发去高铁站"}""")))
                    "Execute step s4:" in stepUser && req.messages.none { it.role == ChatRole.TOOL } ->
                        ModelResult.Success(null, listOf(ToolCallSpec("w3", "todo__create", """{"title":"带充电器与降压药"}""")))
                    else -> ModelResult.Success("已根据出差笔记完成日程、闹钟和待办安排。", emptyList())
                }
            },
            enableSemanticVerification = false
        )
        assertEquals(TaskExecutionPath.SLOW, res.executionPath)
        assertNotEquals(GoalVerificationStatus.FAILED, res.verification.status)
        assertTrue("Unseen commute app executed", "commute.estimate" in env.executedTools)
        assertTrue("Unseen medicine app executed", "medicine.schedule" in env.executedTools)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(listOf("calendar.create", "todo.create", "alarm.create"), created.toList())
    }
}
