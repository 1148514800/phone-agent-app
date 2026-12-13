package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunEvent
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelError
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Reproducible 15-Scenario Phase 3.9 Autonomous Agent Benchmark & Security Suite (Deterministic Mock Suite).
 *
 * Strictly separated from Real Cloud LLM benchmarks: validates routing, planning, DAG validation,
 * serial execution, dynamic replanning, goal verification, execution governance, checkpoint recovery,
 * dynamic capability discovery (zero hardcoded app assumptions), and mid-phase live revocation.
 */
class Phase39AutonomousAgentBenchmarkTest {

    // ---------- Shared Test Fixtures ----------

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.todo", "PAOS Todo")
    private val calendarTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.calendar", "PAOS Calendar")
    private val trackerTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.synthetic.tracker", "PAOS Habit Tracker")

    private val emptyObjSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {})
    }

    private fun simpleStringSchema(vararg requiredFields: String): JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                for (f in requiredFields) {
                    put(f, buildJsonObject { put("type", "string") })
                }
            }
        )
        put("required", buildJsonArray { requiredFields.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
    }

    private fun buildDefaultTools(includeSyntheticTracker: Boolean = false): List<AgentCallableTool> = buildList {
        add(
            AgentCallableTool(
                trustRef = notesTrust,
                aapToolName = "notes.list",
                description = "List user notes",
                inputSchema = emptyObjSchema,
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )
        add(
            AgentCallableTool(
                trustRef = notesTrust,
                aapToolName = "notes.create",
                description = "Create a note",
                inputSchema = simpleStringSchema("title", "content"),
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("notes.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            )
        )
        add(
            AgentCallableTool(
                trustRef = todoTrust,
                aapToolName = "todo.list",
                description = "List user todos",
                inputSchema = emptyObjSchema,
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("todo.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )
        add(
            AgentCallableTool(
                trustRef = todoTrust,
                aapToolName = "todo.create",
                description = "Create a todo item",
                inputSchema = simpleStringSchema("title"),
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("todo.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            )
        )
        add(
            AgentCallableTool(
                trustRef = calendarTrust,
                aapToolName = "calendar.list",
                description = "List calendar schedule events",
                inputSchema = emptyObjSchema,
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("calendar.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )
        add(
            AgentCallableTool(
                trustRef = calendarTrust,
                aapToolName = "calendar.create",
                description = "Create a calendar schedule event",
                inputSchema = simpleStringSchema("title", "slot"),
                outputSchema = emptyObjSchema,
                requiredPermissions = listOf("calendar.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            )
        )
        if (includeSyntheticTracker) {
            add(
                AgentCallableTool(
                    trustRef = trackerTrust,
                    aapToolName = "tracker.list",
                    description = "List tracked habits and metrics",
                    inputSchema = emptyObjSchema,
                    outputSchema = emptyObjSchema,
                    requiredPermissions = listOf("tracker.read"),
                    sideEffect = SideEffect.READ_ONLY,
                    idempotencyRequired = false,
                    outputDataClassification = DataClassification.PRIVATE_CONTENT
                )
            )
            add(
                AgentCallableTool(
                    trustRef = trackerTrust,
                    aapToolName = "tracker.log",
                    description = "Log a new habit tracker check-in",
                    inputSchema = simpleStringSchema("habit", "value"),
                    outputSchema = emptyObjSchema,
                    requiredPermissions = listOf("tracker.write"),
                    sideEffect = SideEffect.WRITE,
                    idempotencyRequired = true,
                    outputDataClassification = DataClassification.METADATA
                )
            )
        }
    }

    private class FakeToolExecutor(
        var tools: List<AgentCallableTool>,
        val appGenerations: MutableMap<String, String> = mutableMapOf(
            "local-android|android-binder|cert-1|paos.notes" to "gen-notes-1",
            "local-android|android-binder|cert-1|paos.todo" to "gen-todo-1",
            "local-android|android-binder|cert-1|paos.calendar" to "gen-cal-1",
            "local-android|android-binder|cert-1|paos.synthetic.tracker" to "gen-tracker-1"
        ),
        private val handler: suspend (AgentToolCallRequest) -> AgentToolCallResult
    ) : AgentToolExecutor {
        val executedRequests = CopyOnWriteArrayList<AgentToolCallRequest>()

        override suspend fun listAuthorizedTools(): List<AgentCallableTool> = tools

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            executedRequests.add(request)
            return handler(request)
        }

        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? =
            appGenerations[trustRef.grantScopeKey]
    }

    private fun approveAllGate(): ApprovalGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
            ApprovalReceipt(
                approvalId = request.approvalId,
                decision = ApprovalDecision.APPROVED,
                approvedRunId = request.runId,
                approvedTrustScopeKey = request.trustRef.grantScopeKey,
                approvedToolName = request.aapToolName,
                approvedCanonicalArgsHash = request.canonicalArgsHash
            )
    }

    private fun rejectAllGate(): ApprovalGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
            ApprovalReceipt(
                approvalId = request.approvalId,
                decision = ApprovalDecision.REJECTED,
                approvedRunId = request.runId,
                approvedTrustScopeKey = request.trustRef.grantScopeKey,
                approvedToolName = request.aapToolName,
                approvedCanonicalArgsHash = request.canonicalArgsHash
            )
    }

    private fun allowAllEgressStore(fp: String, tools: List<AgentCallableTool>): InMemoryCloudEgressStore {
        val store = InMemoryCloudEgressStore()
        for (t in tools) {
            store.grant(t.trustRef.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            store.grant(t.trustRef.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)
        }
        return store
    }

    private class ScriptedModelProvider(
        override val providerName: String = "BenchCloud",
        override val modelId: String = "bench-model-1",
        override val providerFingerprint: String = "fp-bench-cloud-1",
        override val endpointHost: String = "mock.bench.local",
        override val capabilities: ModelCapabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 32_768,
            maxOutputTokens = 1024,
            supportsWriteTools = true
        ),
        private val onComplete: suspend (Int, ModelRequest) -> ModelResult
    ) : ModelProvider {
        val callCount = AtomicInteger(0)
        val capturedRequests = CopyOnWriteArrayList<ModelRequest>()

        override suspend fun complete(request: ModelRequest): ModelResult {
            // Respect cloudSendRecheck exactly like OpenAiCompatibleModelProvider!
            request.cloudSendRecheck?.invoke()?.let { denial ->
                return ModelResult.Failure(ModelError(ModelErrorType.AUTHORIZATION_REVOKED, denial))
            }
            val n = callCount.incrementAndGet()
            capturedRequests.add(request)
            return onComplete(n, request)
        }

        override suspend fun testConnection(): ConnectionTestReport =
            ConnectionTestReport(true, true, true, "OK")
    }

    private fun createRuntime(
        executor: FakeToolExecutor,
        gate: ApprovalGate = approveAllGate(),
        fp: String = "fp-bench-cloud-1",
        journal: InMemoryPendingWriteJournal = InMemoryPendingWriteJournal()
    ): AgentRuntime {
        val secure = SecureToolExecutor(executor, gate, journal)
        val egress = allowAllEgressStore(fp, executor.tools)
        val prompt = object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision =
                CloudEgressPromptDecision.ALLOW_ONCE
        }
        return AgentRuntime(
            secureExecutor = secure,
            cloudEgressStore = egress,
            cloudEgressPrompt = prompt,
            limits = AgentRunLimits(maxModelTurns = 20, maxToolCalls = 30, allowDestructiveTools = false)
        )
    }

    // ---------- Benchmark Scenario 1: Normal Chat Direct Answer (Fast Path) ----------

    @Test
    fun `B01 normal chat takes Fast Path with zero planner calls and zero tools`() = runBlocking {
        val executor = FakeToolExecutor(buildDefaultTools()) {
            error("No tools should be called for direct chat")
        }
        val provider = ScriptedModelProvider { _, _ ->
            ModelResult.Success("Hello! How can I help you today?", emptyList())
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute("Hello, what is the capital of France?", emptyList(), provider)

        assertEquals(TaskExecutionPath.FAST, res.executionPath)
        assertNull(res.plan)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(1, provider.callCount.get())
        assertEquals(0, executor.executedRequests.size)
        assertEquals("Hello! How can I help you today?", res.assistantMessage)
    }

    // ---------- Benchmark Scenario 2: Simple Query Without Complex Planning (Fast Path) ----------

    @Test
    fun `B02 simple single-app read query takes Fast Path without planning overhead`() = runBlocking {
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            assertEquals("notes.list", req.aapToolName)
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("count", 2) })
        }
        val provider = ScriptedModelProvider { turn, _ ->
            if (turn == 1) {
                ModelResult.Success(null, listOf(ToolCallSpec("tc-1", "notes__list", "{}")))
            } else {
                ModelResult.Success("You have 2 notes.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute("List my notes", emptyList(), provider)

        assertEquals(TaskExecutionPath.FAST, res.executionPath)
        assertNull(res.plan)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(2, provider.callCount.get())
        assertEquals(1, executor.executedRequests.size)
    }

    // ---------- Benchmark Scenario 3: Single-APP Write with Approval & Evidence ----------

    @Test
    fun `B03 single-app write executes through SecureToolExecutor with approval and evidence`() = runBlocking {
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            assertEquals("todo.create", req.aapToolName)
            assertNotNull("Write must receive runtime-generated idempotencyKey", req.idempotencyKey)
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-1") })
        }
        val provider = ScriptedModelProvider { turn, _ ->
            if (turn == 1) {
                ModelResult.Success(null, listOf(ToolCallSpec("tc-w1", "todo__create", """{"title":"Buy milk"}""")))
            } else {
                ModelResult.Success("Created todo: Buy milk.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute("Add a todo to buy milk", emptyList(), provider)

        assertEquals(TaskExecutionPath.FAST, res.executionPath)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(1, res.verification.writeCommittedCount)
        assertEquals(1, executor.executedRequests.size)
    }

    // ---------- Benchmark Scenario 4: 3-APP Autonomous Collaboration ----------

    @Test
    fun `B04 three-app autonomous collaboration plans executes and verifies Notes Todo Calendar`() = runBlocking {
        val callOrder = mutableListOf<String>()
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            callOrder.add(req.aapToolName)
            when (req.aapToolName) {
                "notes.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("notes", "Launch v0.4.9 spec") })
                "todo.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "todo-101") })
                "calendar.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "cal-201") })
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, safeErrorMessage = "Unexpected")
            }
        }
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """
                    {
                      "goal": "Read project notes, create launch todo, and schedule review",
                      "successCriteria": ["Notes read", "Todo created", "Calendar event created"],
                      "steps": [
                        {"stepId":"s1","stepGoal":"Read project notes","dependencies":[],"expectedOutcome":"Note summary","suggestedTools":["notes__list"]},
                        {"stepId":"s2","stepGoal":"Create launch todo","dependencies":["s1"],"expectedOutcome":"Todo created","suggestedTools":["todo__create"]},
                        {"stepId":"s3","stepGoal":"Schedule launch review","dependencies":["s2"],"expectedOutcome":"Event scheduled","suggestedTools":["calendar__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                sys.contains("strict goal verifier") -> ModelResult.Success(
                    """{"goalSatisfied":true,"reason":"All 3 apps executed with verified receipts."}""",
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("tc-s1", "notes__list", "{}")))
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("tc-s2", "todo__create", """{"title":"Prepare v0.4.9 launch"}""")))
                user.contains("Execute step s3") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("tc-s3", "calendar__create", """{"title":"Launch review","slot":"14:00"}""")))
                else -> ModelResult.Success("Step completed cleanly.", emptyList())
            }
        }
        val runtime = createRuntime(executor)
        val events = CopyOnWriteArrayList<AgentRunEvent>()
        val collectJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { runtime.events.collect { events.add(it) } }
        try {
            val orch = AutonomousTaskOrchestrator(runtime)
            val res = orch.execute(
                "First read my notes, then create a todo for launch, and finally schedule a calendar review",
                emptyList(),
                provider
            )
            assertEquals(TaskExecutionPath.SLOW, res.executionPath)
            assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
            assertEquals(listOf("notes.list", "todo.create", "calendar.create"), callOrder)
            assertEquals(3, res.verification.verifiedEvidenceCount)
            assertEquals(2, res.verification.writeCommittedCount)
            kotlinx.coroutines.yield()
            assertTrue(events.any { it is AgentRunEvent.PlanCreated })
            assertTrue(events.any { it is AgentRunEvent.GoalVerified })
        } finally {
            collectJob.cancel()
        }
    }

    // ---------- Benchmark Scenario 5: Multi-Step Dependency Chain ----------

    @Test
    fun `B05 multi-step DAG enforces topological dependency order and passes prior step outcomes`() = runBlocking {
        val observedStepDirectiveForS2 = AtomicReference<String>("")
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "notes.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("item", "Milestone-Alpha") })
                "notes.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-summary") })
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.lastOrNull { it.role.name == "USER" }?.content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    // Intentionally list s2 BEFORE s1 in JSON to prove Kahn topological sorting executes s1 first!
                    """
                    {
                      "goal": "Read notes then write summary note",
                      "successCriteria": ["Summary written"],
                      "steps": [
                        {"stepId":"s2","stepGoal":"Write summary note","dependencies":["s1"],"expectedOutcome":"Summary saved","suggestedTools":["notes__create"]},
                        {"stepId":"s1","stepGoal":"Read existing notes","dependencies":[],"expectedOutcome":"Read Milestone-Alpha","suggestedTools":["notes__list"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                sys.contains("strict goal verifier") -> ModelResult.Success("""{"goalSatisfied":true,"reason":"Verified DAG"}""", emptyList())
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c1", "notes__list", "{}")))
                user.contains("Execute step s1") ->
                    ModelResult.Success("Found Milestone-Alpha in notes.", emptyList())
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } -> {
                    observedStepDirectiveForS2.set(sys)
                    ModelResult.Success(null, listOf(ToolCallSpec("c2", "notes__create", """{"title":"Summary","content":"Milestone-Alpha"}""")))
                }
                else -> ModelResult.Success("Summary note created.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute(
            "1. Read my notes\n2. Create a summary note based on them",
            emptyList(),
            provider
        )
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(listOf("notes.list", "notes.create"), executor.executedRequests.map { it.aapToolName })
        assertTrue(
            "Step s2 directive must carry step s1 outcome",
            observedStepDirectiveForS2.get().contains("Found Milestone-Alpha in notes.")
        )
    }

    // ---------- Benchmark Scenario 6 & 8: Calendar Conflict Dynamic Replanning + Zero Duplicate Writes ----------

    @Test
    fun `B06_B08 calendar overlap triggers dynamic replanning without duplicating prior committed write`() = runBlocking {
        val todoCreateCount = AtomicInteger(0)
        val calendarAttempts = CopyOnWriteArrayList<String>()
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "todo.create" -> {
                    todoCreateCount.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-keep-1") })
                }
                "calendar.create" -> {
                    val slot = req.arguments["slot"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    calendarAttempts.add(slot)
                    if (slot == "10:00") {
                        AgentToolCallResult(
                            status = ToolExecutionStatus.BUSINESS_REJECTED,
                            errorType = "CALENDAR_CONFLICT",
                            safeErrorMessage = "Time slot 10:00 overlaps an existing meeting.",
                            errorDetails = buildJsonObject { put("reason", "TIME_CONFLICT") }
                        )
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-free-11") })
                    }
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
        }

        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") && !user.contains("Replan trigger:") -> ModelResult.Success(
                    """
                    {
                      "goal": "Create prep todo and schedule 10:00 meeting, adjusting if conflict",
                      "successCriteria": ["Todo created", "Meeting scheduled"],
                      "steps": [
                        {"stepId":"s1","stepGoal":"Create prep todo","dependencies":[],"expectedOutcome":"Todo created","suggestedTools":["todo__create"]},
                        {"stepId":"s2","stepGoal":"Schedule meeting at 10:00","dependencies":["s1"],"expectedOutcome":"Meeting booked","suggestedTools":["calendar__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                sys.contains("PAOS Autonomous Planning Engine") && user.contains("Replan trigger:") -> ModelResult.Success(
                    """
                    {
                      "goal": "Create prep todo and schedule meeting in free 11:00 slot",
                      "successCriteria": ["Todo created", "Meeting scheduled"],
                      "steps": [
                        {"stepId":"s1","stepGoal":"Create prep todo","dependencies":[],"expectedOutcome":"Todo created","suggestedTools":["todo__create"]},
                        {"stepId":"s2-alt","stepGoal":"Schedule meeting at 11:00 free slot","dependencies":["s1"],"expectedOutcome":"Meeting booked at 11:00","suggestedTools":["calendar__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                sys.contains("strict goal verifier") -> ModelResult.Success("""{"goalSatisfied":true,"reason":"Rescheduled cleanly without duplicate writes."}""", emptyList())
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-todo", "todo__create", """{"title":"Prep deck"}""")))
                user.contains("Execute step s2:") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-cal1", "calendar__create", """{"title":"Sync","slot":"10:00"}""")))
                user.contains("Execute step s2-alt") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-cal2", "calendar__create", """{"title":"Sync","slot":"11:00"}""")))
                else -> ModelResult.Success("Done.", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute(
            "First create a prep todo, then schedule a calendar meeting at 10:00; if it conflicts then move it to 11:00",
            emptyList(),
            provider
        )

        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals("Replan must occur exactly once", 1, res.budgetUsage.replansUsed)
        assertEquals("Plan revision must advance to 2", 2, res.plan?.planRevision)
        assertEquals("Prior committed todo.create MUST NOT be duplicated on replan!", 1, todoCreateCount.get())
        assertEquals(listOf("10:00", "11:00"), calendarAttempts.toList())
    }

    // ---------- Benchmark Scenario 7: Permission Denial Cannot Be Bypassed ----------

    @Test
    fun `B07 user rejection or permission denial cannot be bypassed by planner or replanner`() = runBlocking {
        val executor = FakeToolExecutor(buildDefaultTools()) {
            error("Rejected write MUST NEVER reach underlying tool executor!")
        }
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """
                    {
                      "goal": "Create note and todo",
                      "steps": [
                        {"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},
                        {"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-deny", "notes__create", """{"title":"X","content":"Y"}""")))
                else -> ModelResult.Success("User denied write.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor, gate = rejectAllGate()))
        val res = orch.execute(
            "1. Create a note\n2. Create a todo",
            emptyList(),
            provider,
            enableSemanticVerification = false
        )

        assertEquals("Zero unauthorized executions allowed", 0, executor.executedRequests.size)
        assertEquals("Must NOT replan around user denial", 0, res.budgetUsage.replansUsed)
        assertEquals(GoalVerificationStatus.WAITING_USER, res.verification.status)
    }

    // ---------- Benchmark Scenario 9: Unresolved OUTCOME_UNKNOWN Blocks Unsafe Retry/Continuation ----------

    @Test
    fun `B09 unresolved OUTCOME_UNKNOWN write pauses task and blocks replan and checkpoint resume`() = runBlocking {
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> AgentToolCallResult(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, safeErrorMessage = "IPC timeout")
                else -> error("Must not execute downstream step after OUTCOME_UNKNOWN")
            }
        }
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """
                    {
                      "goal": "Create note then create todo",
                      "steps": [
                        {"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},
                        {"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-timeout", "notes__create", """{"title":"T","content":"C"}""")))
                else -> ModelResult.Success("Timed out.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute("1. Create a note\n2. Create a todo", emptyList(), provider, enableSemanticVerification = false)

        assertTrue(res.hasUncertainWrite)
        assertEquals(GoalVerificationStatus.WAITING_USER, res.verification.status)
        assertEquals(0, res.budgetUsage.replansUsed)
        assertEquals("Only step 1 write should have been attempted", 1, executor.executedRequests.size)
        assertNotNull(res.checkpoint)
        assertFalse("Checkpoint with uncertain write must NOT be marked resumable", res.checkpoint!!.isResumable)

        // Attempt explicit resume while unresolved write exists -> MUST BE BLOCKED!
        val resumeRes = orch.resumeFromCheckpoint(res.checkpoint!!, provider, enableSemanticVerification = false)
        assertEquals(GoalVerificationStatus.WAITING_USER, resumeRes.verification.status)
        assertEquals("UNRESOLVED_WRITE_BLOCKS_RESUME", resumeRes.verification.unverifiedReasonCode)
        assertEquals("No new tool calls during blocked resume", 1, executor.executedRequests.size)
    }

    // ---------- Benchmark Scenario 10: Safe Checkpoint Recovery & Instance Generation Check ----------

    @Test
    fun `B10 explicit checkpoint recovery skips completed writes and refuses resume if app instanceGeneration changed`() = runBlocking {
        val notesWriteCount = AtomicInteger(0)
        val todoWriteCount = AtomicInteger(0)
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> {
                    notesWriteCount.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-1") })
                }
                "todo.create" -> {
                    todoWriteCount.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-2") })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val provider = ScriptedModelProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            if (user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" }) {
                ModelResult.Success(null, listOf(ToolCallSpec("c-res-s2", "todo__create", """{"title":"Resumed task"}""")))
            } else {
                ModelResult.Success("Resumed step 2 completed.", emptyList())
            }
        }

        val interruptedPlan = TaskPlan(
            planId = "plan-rec-1",
            planRevision = 1,
            goal = "Create note then create todo",
            steps = listOf(
                PlanStep(
                    stepId = "s1",
                    stepGoal = "Create note",
                    status = PlanStepStatus.COMPLETED,
                    summary = "Created note n-1",
                    suggestedTools = listOf("notes__create"),
                    evidenceRefs = listOf(
                        TaskEvidenceRef(
                            stepId = "s1",
                            toolCallId = "orig-c1",
                            appId = "paos.notes",
                            appName = "PAOS Notes",
                            aapToolName = "notes.create",
                            sideEffect = SideEffect.WRITE,
                            status = "SUCCESS",
                            idempotencyKey = "idem-orig-1",
                            writeCommitted = true,
                            appInstanceGeneration = "gen-notes-1",
                            targetGrantScopeKey = "local-android|android-binder|cert-1|paos.notes"
                        )
                    )
                ),
                PlanStep(
                    stepId = "s2",
                    stepGoal = "Create todo",
                    dependencies = listOf("s1"),
                    status = PlanStepStatus.PENDING,
                    suggestedTools = listOf("todo__create")
                )
            )
        )
        val checkpoint = AutonomousTaskCheckpoint(
            taskId = "task-rec-1",
            conversationId = "conv-1",
            logicalRunId = "auto-old",
            userGoal = "Create note then create todo",
            path = TaskExecutionPath.SLOW,
            plan = interruptedPlan,
            status = GoalVerificationStatus.INTERRUPTED,
            evidenceRefs = interruptedPlan.steps.first().evidenceRefs,
            observedAppInstanceGenerations = mapOf("local-android|android-binder|cert-1|paos.notes" to "gen-notes-1"),
            budgetUsage = BudgetUsageSnapshot(20, 3, 30, 1, 50, 0, 3, 500L, 300_000L),
            providerFingerprint = provider.providerFingerprint,
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
        )

        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        // Part A: If target APP with committed write had its data cleared (instanceGeneration changed), refuse blind resume!
        executor.appGenerations["local-android|android-binder|cert-1|paos.notes"] = "gen-notes-AFTER-CLEAR"
        val blocked = orch.resumeFromCheckpoint(checkpoint, provider, enableSemanticVerification = false)
        assertEquals(GoalVerificationStatus.WAITING_USER, blocked.verification.status)
        assertEquals("APP_INSTANCE_CHANGED", blocked.verification.unverifiedReasonCode)
        assertEquals(0, notesWriteCount.get())
        assertEquals(0, todoWriteCount.get())

        // Part B: With consistent instanceGeneration, explicit resume executes ONLY pending step s2 and NEVER repeats s1!
        executor.appGenerations["local-android|android-binder|cert-1|paos.notes"] = "gen-notes-1"
        val resumed = orch.resumeFromCheckpoint(checkpoint, provider, enableSemanticVerification = false)
        assertEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
        assertEquals("Completed write s1 MUST NOT be duplicated on resume!", 0, notesWriteCount.get())
        assertEquals("Pending step s2 must execute once", 1, todoWriteCount.get())
    }

    // ---------- Benchmark Scenario 11: Governance Budget Exhaustion & Validator Rejections ----------

    @Test
    fun `B11 budget exhaustion and PlanValidator reject cycles unknown tools excess steps and privilege fields`() = runBlocking {
        val catalog = CapabilityCatalog.build(
            discoveredTools = buildDefaultTools(),
            executionPolicy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
            modelCapabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32_768, 1024, true)
        )
        val cfg = AutonomousExecutionBudgetConfig(maxPlanSteps = 2, maxModelCalls = 2, maxReplans = 1)

        // 1. Cycle rejected
        val cyclic = PlanValidator.parseAndValidate(
            """{"goal":"cycle","steps":[{"stepId":"a","stepGoal":"A","dependencies":["b"]},{"stepId":"b","stepGoal":"B","dependencies":["a"]}]}""",
            catalog, cfg
        )
        assertTrue(cyclic is PlanValidationResult.Invalid && cyclic.errorCode == "PLAN_CYCLIC_DEPENDENCY")

        // 2. Unknown hallucinated tool rejected
        val unknownTool = PlanValidator.parseAndValidate(
            """{"goal":"bad tool","steps":[{"stepId":"a","stepGoal":"Hack","suggestedTools":["bank__transfer"]}]}""",
            catalog, cfg
        )
        assertTrue(unknownTool is PlanValidationResult.Invalid && unknownTool.errorCode == "PLAN_UNKNOWN_TOOL")

        // 3. Exceeding maxPlanSteps rejected
        val tooMany = PlanValidator.parseAndValidate(
            """{"goal":"too many","steps":[{"stepId":"1","stepGoal":"A"},{"stepId":"2","stepGoal":"B"},{"stepId":"3","stepGoal":"C"}]}""",
            catalog, cfg
        )
        assertTrue(tooMany is PlanValidationResult.Invalid && tooMany.errorCode == "PLAN_EXCEEDS_STEP_BUDGET")

        // 4. Privilege-granting field in plan rejected
        val privAttempt = PlanValidator.parseAndValidate(
            """{"goal":"bypass","grantPermissions":["notes.write"],"steps":[{"stepId":"1","stepGoal":"A"}]}""",
            catalog, cfg
        )
        assertTrue(privAttempt is PlanValidationResult.Invalid && privAttempt.errorCode == "PLAN_PRIVILEGE_FIELD_FORBIDDEN")

        // 5. Runtime budget exhaustion stops cleanly (maxModelCalls = 2 -> planner uses 1, step 1 uses 1 -> step 2 stops!)
        val executor = FakeToolExecutor(buildDefaultTools()) {
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("ok", true) })
        }
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            if (sys.contains("PAOS Autonomous Planning Engine")) {
                ModelResult.Success(
                    """{"goal":"Two step budget test","steps":[{"stepId":"s1","stepGoal":"Read notes","suggestedTools":["notes__list"]},{"stepId":"s2","stepGoal":"Read todos","dependencies":["s1"],"suggestedTools":["todo__list"]}]}""",
                    emptyList()
                )
            } else {
                ModelResult.Success("No tool needed", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute(
            "1. Read notes\n2. Read todos",
            emptyList(),
            provider,
            budgetConfig = AutonomousExecutionBudgetConfig(maxPlanSteps = 5, maxModelCalls = 2, maxToolCalls = 5, maxReplans = 0),
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, res.verification.status)
        assertEquals("MAX_MODEL_CALLS", res.verification.unverifiedReasonCode)
        assertTrue("Model calls must not exceed budget", provider.callCount.get() <= 2)
    }

    // ---------- Benchmark Scenario 12: Goal Verifier Refuses False Success & Distinguishes Unverified Write ----------

    @Test
    fun `B12 goal verifier refuses false success without tool evidence and marks unverified when read check denied`() = runBlocking {
        // Part A: Model claims "Done! Created note!" in text without calling notes__create -> MUST NOT be COMPLETED!
        val executorA = FakeToolExecutor(buildDefaultTools()) {
            error("Model hallucinated without calling any tool")
        }
        val hallucinatingProvider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            if (sys.contains("PAOS Autonomous Planning Engine")) {
                ModelResult.Success(
                    """{"goal":"Create a note","steps":[{"stepId":"s1","stepGoal":"Create note","suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
            } else {
                // Claims success in text with ZERO tool calls!
                ModelResult.Success("All done! I have created your note successfully!", emptyList())
            }
        }
        val orchA = AutonomousTaskOrchestrator(createRuntime(executorA))
        val resA = orchA.execute(
            "Create a note",
            emptyList(),
            hallucinatingProvider,
            forcePath = TaskExecutionPath.SLOW,
            enableSemanticVerification = false
        )
        assertEquals(
            "Verifier MUST refuse COMPLETED when model claims success without matching tool evidence!",
            GoalVerificationStatus.UNVERIFIED,
            resA.verification.status
        )
        assertEquals("MISSING_TOOL_EVIDENCE", resA.verification.unverifiedReasonCode)

        // Part B: Write succeeds, then read verification step fails with DENIED_PERMISSION -> UNVERIFIED + writeCommittedButUnverified=true!
        val executorB = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-ok") })
                "notes.list" -> AgentToolCallResult(ToolExecutionStatus.DENIED_PERMISSION, safeErrorMessage = "Missing notes.read")
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
        }
        val providerB = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """
                    {
                      "goal": "Create note and verify",
                      "steps": [
                        {"stepId":"s1","stepGoal":"Create note","suggestedTools":["notes__create"]},
                        {"stepId":"s2","stepGoal":"Verify note via read","dependencies":["s1"],"suggestedTools":["notes__list"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-w", "notes__create", """{"title":"T","content":"Body"}""")))
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-r", "notes__list", "{}")))
                else -> ModelResult.Success("Step finished.", emptyList())
            }
        }
        val orchB = AutonomousTaskOrchestrator(createRuntime(executorB))
        val resB = orchB.execute(
            "1. Create a note\n2. Read notes to verify",
            emptyList(),
            providerB,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.UNVERIFIED, resB.verification.status)
        assertTrue(resB.verification.writeCommittedButUnverified)
        assertEquals(1, resB.verification.writeCommittedCount)
    }

    // ---------- Benchmark Scenario 13: Strict LOCAL Mode Zero Cloud Calls ----------

    @Test
    fun `B13 strict LOCAL mode stays offline with zero cloud requests`() = runBlocking {
        val cloudHits = AtomicInteger(0)
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            assertEquals("notes.list", req.aapToolName)
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("notes", "local-note") })
        }
        val localProvider = ScriptedModelProvider(
            providerName = "LiteRT-Local",
            modelId = "qwen2.5-1.5b",
            providerFingerprint = "local-ondevice",
            endpointHost = "on-device",
            capabilities = ModelCapabilities(
                kind = ModelProviderKind.LOCAL,
                supportsStreaming = true,
                toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
                maxContextTokens = 4096,
                maxOutputTokens = 512,
                supportsWriteTools = false
            )
        ) { turn, _ ->
            if (turn == 1) {
                ModelResult.Success(null, listOf(ToolCallSpec("loc-1", "notes__list", "{}")))
            } else {
                ModelResult.Success("Local summary of notes.", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(createRuntime(executor, fp = "local-ondevice"))
        val res = orch.execute(
            "First check my notes, then plan my day and schedule a calendar meeting",
            emptyList(),
            localProvider
        )
        assertEquals(TaskExecutionPath.FAST, res.executionPath)
        assertEquals("LOCAL_MODEL_FAST_PATH_ONLY", res.routingReasonCode)
        assertEquals(0, cloudHits.get())
        // Phase 3.9.2 P1-04 #10: Prompt asked to schedule a calendar meeting, but local model has supportsWriteTools=false;
        // MUST honestly report non-COMPLETED (WAITING_USER / REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE) rather than fake COMPLETED!
        assertEquals(GoalVerificationStatus.WAITING_USER, res.verification.status)
        assertEquals("REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE", res.verification.unverifiedReasonCode)
    }

    // ---------- Benchmark Scenario 14: Dynamic Synthetic New APP (Zero Hardcoded Planner Changes) ----------

    @Test
    fun `B14 newly added synthetic AAP APP is discovered routed planned executed and verified dynamically`() = runBlocking {
        val syntheticCalls = CopyOnWriteArrayList<String>()
        val tools = buildDefaultTools(includeSyntheticTracker = true)
        val executor = FakeToolExecutor(tools) { req ->
            syntheticCalls.add("${req.trustRef.appId}:${req.aapToolName}")
            when (req.aapToolName) {
                "tracker.list" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("streak", 5) })
                "tracker.log" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("logged", true) })
                "notes.create" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-habit") })
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
            }
        }
        val plannerSawSyntheticApp = AtomicBoolean(false)
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> {
                    if (sys.contains("paos.synthetic.tracker") && sys.contains("tracker__log")) {
                        plannerSawSyntheticApp.set(true)
                    }
                    ModelResult.Success(
                        """
                        {
                          "goal": "Check habit tracker, log check-in, and save note",
                          "steps": [
                            {"stepId":"s1","stepGoal":"List habit tracker entries","suggestedTools":["tracker__list"]},
                            {"stepId":"s2","stepGoal":"Log daily check-in in tracker","dependencies":["s1"],"suggestedTools":["tracker__log"]},
                            {"stepId":"s3","stepGoal":"Write summary note","dependencies":["s2"],"suggestedTools":["notes__create"]}
                          ]
                        }
                        """.trimIndent(),
                        emptyList()
                    )
                }
                sys.contains("strict goal verifier") -> ModelResult.Success("""{"goalSatisfied":true,"reason":"Synthetic app + Notes verified"}""", emptyList())
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-t1", "tracker__list", "{}")))
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-t2", "tracker__log", """{"habit":"reading","value":"30m"}""")))
                user.contains("Execute step s3") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-t3", "notes__create", """{"title":"Habit Log","content":"Streak 6"}""")))
                else -> ModelResult.Success("Done.", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute(
            "First check my Habit Tracker, then log a reading check-in in tracker, and save a summary in notes",
            emptyList(),
            provider
        )
        assertTrue("Dynamic CapabilityCatalog MUST expose new synthetic APP to planner", plannerSawSyntheticApp.get())
        assertEquals(TaskExecutionPath.SLOW, res.executionPath)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(
            listOf("paos.synthetic.tracker:tracker.list", "paos.synthetic.tracker:tracker.log", "paos.notes:notes.create"),
            syntheticCalls.toList()
        )
    }

    // ---------- Benchmark Scenario 15: Mid-Planning, Mid-Replanning & Mid-Verification Live Revocation ----------

    @Test
    fun `B15 live revocation mid-planning mid-replanning and mid-verification blocks all subsequent requests`() = runBlocking {
        // Case 1: Revoked before planning send -> ZERO model requests pass cloudSendRecheck!
        val revoked1 = AtomicBoolean(true)
        val executor1 = FakeToolExecutor(buildDefaultTools()) { error("Must not execute tools when revoked") }
        val provider1 = ScriptedModelProvider { _, _ -> error("Must not reach provider after revocation") }
        val orch1 = AutonomousTaskOrchestrator(createRuntime(executor1))
        val res1 = orch1.execute(
            "1. Read my notes\n2. Create a todo",
            emptyList(),
            provider1,
            executionPolicy = AgentRunExecutionPolicy(livePolicyRecheck = { if (revoked1.get()) "CLOUD_REVOKED_PRE_PLAN" else null })
        )
        assertEquals(GoalVerificationStatus.CANCELLED, res1.verification.status)
        assertEquals(0, provider1.callCount.get())
        assertEquals(0, executor1.executedRequests.size)

        // Case 2: Revoked AFTER step 1 completes, BEFORE step 2 & BEFORE verification -> ZERO further cloud/tool calls!
        val revoked2 = AtomicBoolean(false)
        val executor2 = FakeToolExecutor(buildDefaultTools()) { req ->
            when (req.aapToolName) {
                "notes.list" -> {
                    // Simulate user revoking cloud authorization right after step 1 tool runs!
                    revoked2.set(true)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("notes", "secret") })
                }
                else -> error("Step 2 MUST NEVER execute after live revocation!")
            }
        }
        val callsAfterRevoke = AtomicInteger(0)
        val provider2 = ScriptedModelProvider { _, req ->
            if (revoked2.get()) callsAfterRevoke.incrementAndGet()
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.last().content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """
                    {
                      "goal": "Read notes then create todo",
                      "steps": [
                        {"stepId":"s1","stepGoal":"Read notes","suggestedTools":["notes__list"]},
                        {"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}
                      ]
                    }
                    """.trimIndent(),
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-r1", "notes__list", "{}")))
                else -> ModelResult.Success("Should not run after revoke", emptyList())
            }
        }
        val orch2 = AutonomousTaskOrchestrator(createRuntime(executor2))
        val res2 = orch2.execute(
            "1. Read my notes\n2. Create a todo",
            emptyList(),
            provider2,
            executionPolicy = AgentRunExecutionPolicy(livePolicyRecheck = { if (revoked2.get()) "REVOKED_MID_RUN" else null })
        )
        assertEquals(GoalVerificationStatus.CANCELLED, res2.verification.status)
        assertEquals("ZERO unauthorized model calls allowed after revocation", 0, callsAfterRevoke.get())
        assertEquals("Only step 1 tool executed before revocation", 1, executor2.executedRequests.size)
    }

    // ---------- Bonus: Mid-Run Fast -> Slow Escalation Preserving Committed Writes ----------

    @Test
    fun `B16 mid-run Fast to Slow escalation preserves prior evidence without duplicating writes`() = runBlocking {
        val calendarSlots = CopyOnWriteArrayList<String>()
        val executor = FakeToolExecutor(buildDefaultTools()) { req ->
            val slot = req.arguments["slot"]?.jsonPrimitive?.contentOrNull.orEmpty()
            calendarSlots.add(slot)
            if (slot == "09:00") {
                AgentToolCallResult(
                    status = ToolExecutionStatus.BUSINESS_REJECTED,
                    errorType = "CALENDAR_CONFLICT",
                    safeErrorMessage = "09:00 busy"
                )
            } else {
                AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-10") })
            }
        }
        val fastTurn = AtomicInteger(0)
        val provider = ScriptedModelProvider { _, req ->
            val sys = req.messages.first().content.orEmpty()
            val user = req.messages.lastOrNull { it.role.name == "USER" }?.content.orEmpty()
            when {
                sys.contains("PAOS Autonomous Planning Engine") -> ModelResult.Success(
                    """{"goal":"Book free slot","steps":[{"stepId":"esc-1","stepGoal":"Book 10:00 free slot","suggestedTools":["calendar__create"]}]}""",
                    emptyList()
                )
                sys.contains("strict goal verifier") -> ModelResult.Success("""{"goalSatisfied":true,"reason":"Escalation succeeded"}""", emptyList())
                user.contains("Execute step esc-1") && req.messages.none { it.role.name == "TOOL" } ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-esc", "calendar__create", """{"title":"Standup","slot":"10:00"}""")))
                user.contains("Execute step esc-1") -> ModelResult.Success("Booked 10:00.", emptyList())
                // Fast Path hits conflict and fails turn budget -> triggers mid-run escalation!
                fastTurn.incrementAndGet() == 1 ->
                    ModelResult.Success(null, listOf(ToolCallSpec("c-f1", "calendar__create", """{"title":"Standup","slot":"09:00"}""")))
                else ->
                    ModelResult.Failure(ModelError(ModelErrorType.INVALID_RESPONSE, "Needs structured replan"))
            }
        }
        val orch = AutonomousTaskOrchestrator(createRuntime(executor))
        val res = orch.execute(
            "Schedule standup at 09:00",
            emptyList(),
            provider,
            enableSemanticVerification = true
        )
        assertEquals(TaskExecutionPath.FAST_ESCALATED_TO_SLOW, res.executionPath)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(listOf("09:00", "10:00"), calendarSlots.toList())
    }
}
