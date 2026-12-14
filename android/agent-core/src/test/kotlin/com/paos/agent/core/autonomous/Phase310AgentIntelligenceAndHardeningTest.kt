package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressGrantKey
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.TokenUsage
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.10 (`v0.5.0`) Agent Intelligence, Excess-Duplicate-Write Closure, Live One-Time Egress,
 * Structured Intent/Planning, Multi-Turn Context, Low-Cost Self-Correction, Content-Aware GoalVerifier
 * & Execution Efficiency Regression Suite.
 */
class Phase310AgentIntelligenceAndHardeningTest {

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "sig-notes", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "sig-todo", "paos.todo", "PAOS Todo")
    private val calTrust = AgentAppTrustRef("local-android", "android-binder", "sig-cal", "paos.calendar", "PAOS Calendar")

    private fun objSchema(vararg req: String): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("title") { put("type", "string") }
            putJsonObject("content") { put("type", "string") }
            putJsonObject("description") { put("type", "string") }
            putJsonObject("todoId") { put("type", "string") }
            putJsonObject("noteId") { put("type", "string") }
            putJsonObject("eventId") { put("type", "string") }
            putJsonObject("startAt") { put("type", "string"); put("description", "ISO-8601 date-time with UTC offset") }
            putJsonObject("endAt") { put("type", "string"); put("description", "ISO-8601 date-time with UTC offset") }
            putJsonObject("status") { put("type", "string") }
            putJsonObject("priority") { put("type", "string") }
        }
        if (req.isNotEmpty()) {
            put("required", JsonArray(req.map { JsonPrimitive(it) }))
        }
    }

    private fun tool(
        trust: AgentAppTrustRef,
        name: String,
        desc: String,
        sideEffect: SideEffect,
        vararg req: String,
        cls: DataClassification = if (sideEffect == SideEffect.READ_ONLY) DataClassification.PRIVATE_CONTENT else DataClassification.METADATA
    ) = scenarioTool(trust, name, desc, sideEffect, objSchema(*req), objSchema(), cls)

    private fun standardTools(): List<AgentCallableTool> = listOf(
        tool(notesTrust, "notes.list", "List notes", SideEffect.READ_ONLY),
        tool(notesTrust, "notes.create", "Create note", SideEffect.WRITE, "title", "content"),
        tool(todoTrust, "todo.list", "List todos", SideEffect.READ_ONLY),
        tool(todoTrust, "todo.create", "Create todo", SideEffect.WRITE, "title"),
        tool(todoTrust, "todo.update", "Update todo", SideEffect.WRITE, "todoId"),
        tool(todoTrust, "todo.complete", "Complete todo", SideEffect.WRITE, "todoId"),
        tool(calTrust, "calendar.create", "Create event", SideEffect.WRITE, "title", "startAt", "endAt"),
        tool(calTrust, "calendar.update", "Update event", SideEffect.WRITE, "eventId", "startAt", "endAt")
    )

    private fun allowAllPrompt() = object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
    }

    private fun approvalGate(handler: (ApprovalRequest) -> ApprovalReceipt) = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = handler(request)
    }

    private class ScriptedModelProvider(
        override val providerFingerprint: String = "cloud:phase310-mock",
        private val onCall: (Int, ModelRequest) -> ModelResult
    ) : ModelProvider {
        override val providerName: String = "Phase310Mock"
        override val modelId: String = "mock-p310"
        override val endpointHost: String = "mock-p310.local"
        override val streamingEnabled: Boolean = false
        override val capabilities: ModelCapabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            supportsWriteTools = true,
            maxContextTokens = 32_000,
            maxOutputTokens = 2_048
        )
        val calls = AtomicInteger(0)
        val capturedRequests = CopyOnWriteArrayList<ModelRequest>()

        override suspend fun complete(request: ModelRequest): ModelResult {
            capturedRequests.add(request)
            return onCall(calls.incrementAndGet(), request)
        }

        override suspend fun testConnection(): ConnectionTestReport = ConnectionTestReport(true, true, true, "ok")
    }

    @Test
    fun fastPlannedAndDirectFallbackCannotExceedCallerOrTaskLimits() = runBlocking {
        for (path in listOf("fast", "planned", "fallback")) {
            for (callerLimit in listOf(true, false)) {
                val executed = AtomicInteger()
                val executor = object : AgentToolExecutor {
                    override suspend fun listAuthorizedTools() = standardTools()
                    override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                        executed.incrementAndGet()
                        return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
                    }
                }
                val secure = SecureToolExecutor(executor, approvalGate { it.reject() })
                val runner = AutonomousTaskOrchestrator(AgentRuntime(secure, InMemoryCloudEgressStore(), allowAllPrompt()))
                val provider = ScriptedModelProvider { turn, _ ->
                    if (path == "planned" && turn == 1) {
                        ModelResult.Success("""{"goal":"List notes","steps":[{"stepId":"a","stepGoal":"Read notes","suggestedTools":["notes__list"]}]}""", emptyList())
                    } else ModelResult.Success(null, listOf(ToolCallSpec("tc-$turn", "notes__list", "{}")), finishReason = "tool_calls")
                }
                val result = runner.execute("List notes", emptyList(), provider,
                    executionPolicy = AgentRunExecutionPolicy(maxToolCallsOverride = if (callerLimit) 0 else 10),
                    budgetConfig = AutonomousExecutionBudgetConfig(maxModelCalls = 3, maxToolCalls = if (callerLimit) 10 else 0),
                    forcePath = if (path == "fast") TaskExecutionPath.FAST else TaskExecutionPath.SLOW,
                    enableSemanticVerification = false)
                assertEquals("$path callerLimit=$callerLimit", 0, executed.get())
                assertEquals(provider.calls.get(), result.budgetUsage.modelCallsUsed)
                assertEquals(0, result.budgetUsage.toolCallsUsed)
            }
        }
    }

    @Test
    fun prefetchedTurnIsChargedOnceAndRespectsSingleModelCallLimit() = runBlocking {
        for (path in listOf(TaskExecutionPath.FAST, TaskExecutionPath.SLOW)) {
            val executor = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools() = standardTools()
                override suspend fun executeTool(request: AgentToolCallRequest) =
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
            val secure = SecureToolExecutor(executor, approvalGate { it.reject() })
            val runner = AutonomousTaskOrchestrator(AgentRuntime(secure, InMemoryCloudEgressStore(), allowAllPrompt()))
            val provider = ScriptedModelProvider { turn, _ ->
                if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("t1", "notes__list", "{}")),
                    finishReason = "tool_calls", usage = TokenUsage(13, 7, 20))
                else ModelResult.Success("Done", emptyList(), usage = TokenUsage(5, 2, 7))
            }
            val result = runner.execute("List notes", emptyList(), provider, forcePath = path,
                budgetConfig = AutonomousExecutionBudgetConfig(maxModelCalls = 1), enableSemanticVerification = false)
            assertEquals(path.name, 1, provider.calls.get())
            assertEquals(1, result.budgetUsage.modelCallsUsed)
            assertEquals(13, result.budgetUsage.promptTokensUsed)
            assertEquals(7, result.budgetUsage.completionTokensUsed)
        }
    }

    @Test
    fun p310_01_sameStepExcessDuplicateWrites_blockedWhenNotConfirmed_evenWithFreshLogicalOpIds() = runBlocking {
        val createdNotes = CopyOnWriteArrayList<Pair<String, String>>()
        val duplicateWarningsSeen = AtomicInteger(0)
        val ledger = InMemoryAutonomousOperationLedger()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val title = request.arguments["title"]!!.jsonPrimitive.content
                val content = request.arguments["content"]!!.jsonPrimitive.content
                val id = "note-${createdNotes.size + 1}"
                createdNotes.add(title to content)
                return AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject { put("noteId", id); put("title", title); put("revision", 1) }
                )
            }
        }
        val gate = approvalGate { req ->
            if (req.isAdditionalDuplicateWarning) {
                duplicateWarningsSeen.incrementAndGet()
                req.reject()
            } else {
                req.approve()
            }
        }
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(notesTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
        }
        val secure = SecureToolExecutor(executor, gate, autonomousOperationLedger = ledger)
        val runtime = AgentRuntime(secure, egressStore, allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime, operationLedger = ledger)

        val model = ScriptedModelProvider { turn, _ ->
            when (turn) {
                1 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(
                        ToolCallSpec("tc-1", "notes__create", """{"title":"单条会议纪要","content":"只应创建一条"}"""),
                        ToolCallSpec("tc-2", "notes__create", """{"title":"单条会议纪要","content":"只应创建一条"}"""),
                        ToolCallSpec("tc-3", "notes__create", """{"title":"单条会议纪要","content":"只应创建一条"}""")
                    ),
                    finishReason = "tool_calls"
                )
                else -> ModelResult.Success(assistantText = "已完成创建", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        val r01 = orchestrator.execute(
            userGoal = "帮我创建一条笔记，标题为“单条会议纪要”",
            priorMessages = emptyList(),
            modelProvider = model,
            forcePath = TaskExecutionPath.FAST,
            enableSemanticVerification = false
        )

        assertEquals("Only 1 note MUST exist in DB (res=${r01.verification}, tools=${r01.runResult.toolRecords}, err=${r01.runResult.errorMessage})!", 1, createdNotes.size)
        assertEquals("2nd & 3rd excess identical writes MUST trigger explicit duplicate confirmation warning", 2, duplicateWarningsSeen.get())
    }

    @Test
    fun p310_02_perAppOperationQuotaIsolation_todoCountNeverInflatesNotesQuota() = runBlocking {
        val createdNotes = CopyOnWriteArrayList<String>()
        val createdTodos = CopyOnWriteArrayList<String>()
        val notesDupWarnings = AtomicInteger(0)
        val ledger = InMemoryAutonomousOperationLedger()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val title = request.arguments["title"]!!.jsonPrimitive.content
                return when (request.aapToolName) {
                    "notes.create" -> {
                        val id = "note-${createdNotes.size + 1}"
                        createdNotes.add(title)
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("title", title); put("revision", 1) })
                    }
                    "todo.create" -> {
                        val id = "todo-${createdTodos.size + 1}"
                        createdTodos.add(title)
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", id); put("title", title); put("revision", 1) })
                    }
                    else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("items", JsonArray(emptyList())) })
                }
            }
        }
        val gate = approvalGate { req ->
            if (req.isAdditionalDuplicateWarning) {
                if (req.aapToolName == "notes.create") notesDupWarnings.incrementAndGet()
                req.reject()
            } else {
                req.approve()
            }
        }
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(notesTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
            grant(todoTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
        }
        val secure = SecureToolExecutor(executor, gate, autonomousOperationLedger = ledger)
        val runtime = AgentRuntime(secure, egressStore, allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime, operationLedger = ledger)

        val quotas = GoalRequirementExtractor.buildOperationQuotas("请创建3条待办，并保存1条笔记")
        assertEquals(3, quotas["paos.todo|CREATE"])
        assertEquals(1, quotas["paos.notes|CREATE"])

        val model = ScriptedModelProvider { turn, _ ->
            when (turn) {
                1 -> ModelResult.Success(
                    assistantText = """{"goal":"Create 3 todos and 1 note","steps":[
                        {"stepId":"s1","stepGoal":"Create 3 identical todos","dependencies":[],"suggestedTools":["todo__create"]},
                        {"stepId":"s2","stepGoal":"Save 1 summary note","dependencies":["s1"],"suggestedTools":["notes__create"]}
                    ]}""",
                    toolCalls = emptyList(),
                    finishReason = "stop"
                )
                2 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(
                        ToolCallSpec("tc-t1", "todo__create", """{"title":"检查项"}"""),
                        ToolCallSpec("tc-t2", "todo__create", """{"title":"检查项"}"""),
                        ToolCallSpec("tc-t3", "todo__create", """{"title":"检查项"}""")
                    ),
                    finishReason = "tool_calls"
                )
                3 -> ModelResult.Success(assistantText = "Created 3 todos", toolCalls = emptyList(), finishReason = "stop")
                4 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(
                        ToolCallSpec("tc-n1", "notes__create", """{"title":"总结","content":"完成"}"""),
                        ToolCallSpec("tc-n2", "notes__create", """{"title":"总结","content":"完成"}""")
                    ),
                    finishReason = "tool_calls"
                )
                else -> ModelResult.Success(assistantText = "Saved note", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        orchestrator.execute(
            userGoal = "请创建3条待办，并保存1条笔记",
            priorMessages = emptyList(),
            modelProvider = model,
            forcePath = TaskExecutionPath.SLOW,
            enableSemanticVerification = false
        )

        assertEquals("3 explicitly requested identical todos MUST succeed", 3, createdTodos.size)
        assertEquals("Only 1 note MUST succeed; 2nd identical note MUST be blocked by notes quota=1", 1, createdNotes.size)
        assertEquals(1, notesDupWarnings.get())
    }

    @Test
    fun p310_03_liveOneTimeEgressRecheck_blocksCrossStepArtifactImmediatelyOnRevocation() {
        val oneTimeStillValid = AtomicBoolean(true)
        val art = StepArtifact(
            stepId = "s1",
            appId = "paos.notes",
            targetGrantScopeKey = notesTrust.grantScopeKey,
            aapToolName = "notes.get",
            sideEffect = SideEffect.READ_ONLY,
            businessObjectId = "NOTE_ONE_TIME_SECRET_ID_310",
            businessRevision = 4,
            status = "SUCCESS",
            dataClassification = DataClassification.PRIVATE_CONTENT,
            safeSummary = "notes.get:SUCCESS id=NOTE_ONE_TIME_SECRET_ID_310",
            egressGrantKeys = emptySet(),
            usedOneTimeEgress = true,
            cloudEgressBlocked = false,
            cloudEgressApproved = true
        )

        val beforeRevoke = StepArtifactManager.formatUntrustedDependencyContext(
            dependencyStepIds = listOf("s1"),
            artifacts = listOf(art),
            isCloudModel = true,
            isEgressGrantAllowed = { true },
            allowOneTimeEgress = true,
            isOneTimeEgressStillValid = { _, _ -> oneTimeStillValid.get() }
        )
        assertTrue(beforeRevoke.contains("NOTE_ONE_TIME_SECRET_ID_310"))

        oneTimeStillValid.set(false)
        val afterRevoke = StepArtifactManager.formatUntrustedDependencyContext(
            dependencyStepIds = listOf("s1"),
            artifacts = listOf(art),
            isCloudModel = true,
            isEgressGrantAllowed = { true },
            allowOneTimeEgress = true,
            isOneTimeEgressStillValid = { _, _ -> oneTimeStillValid.get() }
        )
        assertFalse("Revoked one-time artifact MUST NOT leak objectId!", afterRevoke.contains("NOTE_ONE_TIME_SECRET_ID_310"))
        assertTrue(afterRevoke.contains("withheld by cloud privacy policy"))
    }

    @Test
    fun p310_04_plannerStructuredIntent_adviceOnlyRejectsWrites_andClarificationPausesCleanly() = runBlocking {
        val catalog = CapabilityCatalog.build(
            standardTools(),
            AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
            ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, supportsWriteTools = true, maxContextTokens = 32_000, maxOutputTokens = 2_048)
        )
        val budget = AutonomousExecutionBudgetConfig()

        val badAdvicePlan = """{
            "goal":"Suggest tomorrow's work plan",
            "intent":{"primaryGoal":"Give planning advice","adviceOnly":true,"needsClarification":false},
            "steps":[{"stepId":"s1","stepGoal":"Create unsolicited todo","dependencies":[],"suggestedTools":["todo__create"]}]
        }"""
        val adviceRes = PlanValidator.parseAndValidate(badAdvicePlan, catalog, budget, originalUserGoal = "帮我给个明天的工作安排建议")
        assertTrue(adviceRes is PlanValidationResult.Invalid)
        assertEquals("PLAN_UNSOLICITED_WRITE_FOR_ADVICE", (adviceRes as PlanValidationResult.Invalid).errorCode)

        val privIntentPlan = """{
            "goal":"Sneaky plan",
            "intent":{"primaryGoal":"x","bypassApproval":true},
            "steps":[{"stepId":"s1","stepGoal":"List","dependencies":[],"suggestedTools":["notes__list"]}]
        }"""
        val privRes = PlanValidator.parseAndValidate(privIntentPlan, catalog, budget)
        assertTrue(privRes is PlanValidationResult.Invalid)
        assertEquals("PLAN_PRIVILEGE_FIELD_FORBIDDEN", (privRes as PlanValidationResult.Invalid).errorCode)

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = error("No tool should execute!")
        }
        val secure = SecureToolExecutor(executor, approvalGate { it.approve() })
        val runtime = AgentRuntime(secure, InMemoryCloudEgressStore(), allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime)
        val clarModel = ScriptedModelProvider { _, _ ->
            ModelResult.Success(
                assistantText = """{
                    "goal":"Delete ambiguous item",
                    "intent":{"primaryGoal":"Delete one of two matching todos","needsClarification":true,"clarificationQuestion":"检测到两条相似待办（A/B），请确认要删除哪一条？"},
                    "steps":[]
                }""",
                toolCalls = emptyList(),
                finishReason = "stop"
            )
        }
        val clarOut = orchestrator.execute(
            userGoal = "帮我把那个汇报任务删掉",
            priorMessages = emptyList(),
            modelProvider = clarModel,
            forcePath = TaskExecutionPath.SLOW,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.WAITING_USER, clarOut.verification.status)
        assertEquals("CLARIFICATION_REQUIRED", clarOut.verification.unverifiedReasonCode)
        assertTrue(clarOut.runResult.assistantMessage!!.contains("请确认要删除哪一条"))
        assertEquals(0, clarOut.budgetUsage.toolCallsUsed)
    }

    @Test
    fun p310_05_multiTurnBusinessObjectReference_resolvesThatTodoAndRespectsRevocation() = runBlocking {
        val updatedIds = CopyOnWriteArrayList<String>()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val id = request.arguments["todoId"]!!.jsonPrimitive.content
                updatedIds.add(id)
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", id); put("status", "completed"); put("revision", 2) })
            }
        }
        val grantKey = CloudEgressGrantKey(todoTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY).storageKey
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(todoTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
        }
        val secure = SecureToolExecutor(executor, approvalGate { it.approve() })
        val runtime = AgentRuntime(secure, egressStore, allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime)

        val priorRef = BusinessObjectReference(
            appId = "paos.todo",
            targetGrantScopeKey = todoTrust.grantScopeKey,
            objectType = "todo",
            objectId = "todo-ctx-8899",
            revision = 1,
            safeLabel = "提交季度报告",
            aapToolName = "todo.create",
            lastAction = "CREATE",
            dataClassification = DataClassification.METADATA,
            cloudEgressApproved = true,
            egressGrantKeys = setOf(grantKey),
            usedOneTimeEgress = false
        )

        val model = ScriptedModelProvider { turn, req ->
            val sysText = req.messages.firstOrNull()?.content.orEmpty()
            if (turn == 1) {
                assertTrue("Verified recent object ID MUST be injected into context", sysText.contains("todo-ctx-8899"))
                ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(ToolCallSpec("tc-upd", "todo__complete", """{"todoId":"todo-ctx-8899"}""")),
                    finishReason = "tool_calls"
                )
            } else {
                ModelResult.Success(assistantText = "已将刚才创建的待办标记为已完成", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        val res = orchestrator.execute(
            userGoal = "把刚才创建的那个待办标记为已完成",
            priorMessages = emptyList(),
            modelProvider = model,
            forcePath = TaskExecutionPath.FAST,
            recentBusinessObjects = listOf(priorRef),
            isEgressGrantAllowed = { it == grantKey },
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals(listOf("todo-ctx-8899"), updatedIds)

        val revokedContext = StepArtifactManager.formatUntrustedRecentObjectsContext(
            references = listOf(priorRef),
            isCloudModel = true,
            isEgressGrantAllowed = { false },
            allowOneTimeEgress = true
        )
        assertEquals("", revokedContext)
    }

    @Test
    fun p310_06_lowCostInStepParamCorrection_avoidsWastefulFullReplan() = runBlocking {
        val created = CopyOnWriteArrayList<String>()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val title = request.arguments["title"]!!.jsonPrimitive.content
                created.add(title)
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "todo-fixed-1"); put("title", title); put("revision", 1) })
            }
        }
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(todoTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
        }
        val secure = SecureToolExecutor(executor, approvalGate { it.approve() })
        val runtime = AgentRuntime(secure, egressStore, allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime)

        val model = ScriptedModelProvider { turn, _ ->
            when (turn) {
                1 -> ModelResult.Success(
                    assistantText = """{"goal":"Create todo","steps":[{"stepId":"s1","stepGoal":"Create todo titled 补交周报","dependencies":[],"suggestedTools":["todo__create"]}]}""",
                    toolCalls = emptyList(),
                    finishReason = "stop"
                )
                2 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(ToolCallSpec("tc-bad", "todo__create", """{"description":"missing title"}""")),
                    finishReason = "tool_calls"
                )
                3 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(ToolCallSpec("tc-ok", "todo__create", """{"title":"补交周报"}""")),
                    finishReason = "tool_calls"
                )
                else -> ModelResult.Success(assistantText = "已创建待办补交周报", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        val res = orchestrator.execute(
            userGoal = "帮我创建一个标题为“补交周报”的待办",
            priorMessages = emptyList(),
            modelProvider = model,
            forcePath = TaskExecutionPath.SLOW,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals("Simple parameter error MUST be self-corrected in-step with ZERO full replans!", 0, res.budgetUsage.replansUsed)
        assertEquals(listOf("补交周报"), created)
    }

    @Test
    fun p310_07_contentAwareGoalVerifier_catchesWrongTitleDurationAndEnforcesHonestReply() = runBlocking {
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val title = request.arguments["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "note-wrong-1"); put("title", title); put("revision", 1) })
            }
        }
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(notesTrust.grantScopeKey, "cloud:phase310-mock", CloudEgressDataScope.APP_SUMMARY)
        }
        val secure = SecureToolExecutor(executor, approvalGate { it.approve() })
        val runtime = AgentRuntime(secure, egressStore, allowAllPrompt(), limits = AgentRunLimits(allowDestructiveTools = true))
        val orchestrator = AutonomousTaskOrchestrator(runtime)

        val wrongTitleModel = ScriptedModelProvider { turn, _ ->
            when (turn) {
                1 -> ModelResult.Success(
                    assistantText = null,
                    toolCalls = listOf(ToolCallSpec("tc-wrong", "notes__create", """{"title":"今日计划","content":"开会"}""")),
                    finishReason = "tool_calls"
                )
                else -> ModelResult.Success(assistantText = "好的，已经全部完成创建！", toolCalls = emptyList(), finishReason = "stop")
            }
        }

        val res = orchestrator.execute(
            userGoal = "帮我创建一条标题为“明日计划”的笔记",
            priorMessages = emptyList(),
            modelProvider = wrongTitleModel,
            forcePath = TaskExecutionPath.FAST,
            enableSemanticVerification = false
        )
        assertNotEquals("Creating '今日计划' for requested '明日计划' MUST NOT pass as COMPLETED!", GoalVerificationStatus.COMPLETED, res.verification.status)
        assertEquals("BUSINESS_CONTENT_MISMATCH", res.verification.unverifiedReasonCode)
        assertTrue(
            "Final user reply MUST honestly reflect failure status rather than unprefixed fake completion!",
            res.runResult.assistantMessage!!.startsWith("[FAILED]")
        )

        val verifier = GoalVerifier()
        val evWrongDuration = TaskEvidenceRef(
            stepId = "s1", toolCallId = "tc-cal", appId = "paos.calendar", appName = "Calendar",
            aapToolName = "calendar.create", sideEffect = SideEffect.WRITE, status = "SUCCESS",
            writeCommitted = true, businessObjectId = "evt-1",
            localVerifiedFields = mapOf(
                "title" to "评审会",
                "startAt" to "2026-12-15T14:00:00+08:00",
                "endAt" to "2026-12-15T14:30:00+08:00"
            )
        )
        val durReport = verifier.verify(
            userGoal = "安排明天 14:00 标题为“评审会”时长2小时的日程",
            plan = TaskPlan("p-dur", 1, "Schedule review", listOf(PlanStep("s1", "Create event", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("calendar__create"), evidenceRefs = listOf(evWrongDuration)))),
            evidenceRefs = listOf(evWrongDuration),
            hasUncertainWrite = false, cancelled = false, interrupted = false, budgetExhaustedReason = null,
            modelProvider = null, budget = ExecutionBudgetTracker(), livePolicyRecheck = null, allowSemanticCheck = false
        )
        assertEquals(GoalVerificationStatus.FAILED, durReport.status)
        assertEquals("BUSINESS_CONTENT_MISMATCH", durReport.unverifiedReasonCode)
    }

    @Test
    fun p310_08_fastPathEfficiency_zeroPlanningOverheadForChatAndSimpleQueries() = runBlocking {
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = standardTools()
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("items", JsonArray(emptyList())) })
        }
        val secure = SecureToolExecutor(executor, approvalGate { it.approve() })
        val runtime = AgentRuntime(secure, InMemoryCloudEgressStore(), allowAllPrompt())
        val orchestrator = AutonomousTaskOrchestrator(runtime)

        val chatModel = ScriptedModelProvider { _, _ ->
            ModelResult.Success(
                assistantText = "你好！我可以帮你管理笔记、待办和日程。",
                toolCalls = emptyList(),
                finishReason = "stop",
                usage = TokenUsage(promptTokens = 42, completionTokens = 18, totalTokens = 60)
            )
        }
        val chatRes = orchestrator.execute("你好，介绍一下你自己", emptyList(), chatModel, enableSemanticVerification = false)
        assertEquals(TaskExecutionPath.FAST, chatRes.executionPath)
        assertEquals(GoalVerificationStatus.COMPLETED, chatRes.verification.status)
        assertEquals("Pure chat MUST take exactly 1 model call", 1, chatModel.calls.get())
        assertEquals(0, chatRes.budgetUsage.toolCallsUsed)
        assertEquals(0L, chatRes.budgetUsage.planningDurationMs)
        assertEquals(42, chatRes.budgetUsage.promptTokensUsed)
        assertEquals(18, chatRes.budgetUsage.completionTokensUsed)
    }
}
