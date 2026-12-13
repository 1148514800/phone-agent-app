package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRunLimits
import com.paos.agent.core.AgentRunResult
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
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelCapabilities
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
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.9.2 Final Autonomous Agent Reliability Closure Suite (T01-T03, T06-T11).
 * (T04 & T05 live in Phase392PrivacyHttpTrapTest with real loopback HTTP Trap; T12 lives in RealCloudLlmBenchmarkTest.)
 */
class Phase392FinalReliabilityClosureTest {

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-notes-1", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-todo-1", "paos.todo", "PAOS Todo")

    private fun makeTool(
        trust: AgentAppTrustRef,
        name: String,
        sideEffect: SideEffect,
        classification: DataClassification = DataClassification.METADATA,
        idempotencyRequired: Boolean = sideEffect != SideEffect.READ_ONLY
    ) = AgentCallableTool(
        trustRef = trust,
        aapToolName = name,
        description = "Tool $name",
        sideEffect = sideEffect,
        inputSchema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("title") { put("type", "string") }
                putJsonObject("content") { put("type", "string") }
                putJsonObject("noteId") { put("type", "string") }
                putJsonObject("todoId") { put("type", "string") }
            }
        },
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("${name.substringBefore('.')}.${if (sideEffect == SideEffect.READ_ONLY) "read" else "write"}"),
        outputDataClassification = classification,
        idempotencyRequired = idempotencyRequired
    )

    private fun defaultTools() = listOf(
        makeTool(notesTrust, "notes.list", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT, false),
        makeTool(notesTrust, "notes.create", SideEffect.WRITE, DataClassification.METADATA, true),
        makeTool(notesTrust, "notes.update", SideEffect.WRITE, DataClassification.METADATA, true),
        makeTool(notesTrust, "notes.delete", SideEffect.DESTRUCTIVE, DataClassification.METADATA, true),
        makeTool(todoTrust, "todo.list", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT, false),
        makeTool(todoTrust, "todo.create", SideEffect.WRITE, DataClassification.METADATA, true),
        makeTool(todoTrust, "todo.delete", SideEffect.DESTRUCTIVE, DataClassification.METADATA, true)
    )

    private class FakeProvider(
        override val providerFingerprint: String = "fp-p392-A",
        private val responder: (Int, ModelRequest) -> ModelResult
    ) : ModelProvider {
        override val providerName: String = "FakeP392"
        override val modelId: String = "fake-p392"
        override val endpointHost: String = "fake.local"
        override val capabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            supportsWriteTools = true,
            maxContextTokens = 32_000,
            maxOutputTokens = 2_048
        )
        val calls = AtomicInteger(0)
        override suspend fun complete(request: ModelRequest): ModelResult = responder(calls.incrementAndGet(), request)
        override suspend fun testConnection() = com.paos.agent.core.ConnectionTestReport(true, true, true, "ok")
    }

    private fun buildRuntime(
        tools: List<AgentCallableTool> = defaultTools(),
        ledger: InMemoryAutonomousOperationLedger = InMemoryAutonomousOperationLedger(),
        journal: InMemoryPendingWriteJournal = InMemoryPendingWriteJournal(),
        approvalHandler: (ApprovalRequest) -> ApprovalDecision = { ApprovalDecision.APPROVED },
        onExecute: (AgentToolCallRequest) -> AgentToolCallResult
    ): Triple<AgentRuntime, InMemoryAutonomousOperationLedger, InMemoryPendingWriteJournal> {
        val exec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = onExecute(request)
        }
        val gate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
                if (approvalHandler(request) == ApprovalDecision.APPROVED) request.approve() else request.reject()
        }
        val egressStore = InMemoryCloudEgressStore().apply {
            listOf(notesTrust, todoTrust).forEach { t ->
                grant(t.grantScopeKey, "fp-p392-A", CloudEgressDataScope.APP_SUMMARY)
                grant(t.grantScopeKey, "fp-p392-A", CloudEgressDataScope.PRIVATE_CONTENT)
            }
        }
        val prompt = object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ALWAYS
        }
        val secure = SecureToolExecutor(exec, gate, pendingWriteJournal = journal, autonomousOperationLedger = ledger)
        val runtime = AgentRuntime(secure, egressStore, prompt, limits = AgentRunLimits(allowDestructiveTools = true))
        return Triple(runtime, ledger, journal)
    }

    // ---------- T01, T02, T03: Fail-Closed Operation Ledger & Terminal CONFIRMED_SUCCESS ----------

    @Test
    fun `T01_T02_T03 ledger query error or single corrupted record blocks write and recovery, and CONFIRMED_SUCCESS cannot be downgraded`() = runBlocking {
        val noteWrites = AtomicInteger(0)
        val ledger = InMemoryAutonomousOperationLedger()
        val (rt, _, _) = buildRuntime(ledger = ledger) { req ->
            noteWrites.incrementAndGet()
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-${noteWrites.get()}"); put("revision", 1) })
        }

        // Seed 1 confirmed operation into ledger
        val op1 = AutonomousOperationRecord(
            taskId = "task-ledger-1",
            logicalOperationId = "task-ledger-1#op-1",
            stepId = "s1",
            operationSequence = 1,
            targetGrantScopeKey = notesTrust.grantScopeKey,
            targetAppId = "paos.notes",
            targetAppName = "PAOS Notes",
            appInstanceGeneration = "gen-paos.notes-1",
            aapToolName = "notes.create",
            sideEffect = SideEffect.WRITE,
            canonicalArgsHash = "hash-1",
            idempotencyKey = "pt2-1111111111111111111111111111111111111111",
            state = AutonomousOperationState.CONFIRMED_SUCCESS,
            businessObjectId = "n-confirmed-1",
            businessRevision = 1,
            statusCode = "SUCCESS"
        )
        assertTrue(ledger.recordPrepared(op1))

        // T03: Terminal CONFIRMED_SUCCESS MUST NEVER be overwritten or downgraded by fail/unknown/prepare/dispatch!
        assertFalse("CONFIRMED_SUCCESS cannot be downgraded to DEFINITELY_FAILED", ledger.markDefinitelyFailed("task-ledger-1", "task-ledger-1#op-1", "ERR"))
        assertFalse("CONFIRMED_SUCCESS cannot be downgraded to OUTCOME_UNKNOWN", ledger.markOutcomeUnknown("task-ledger-1", "task-ledger-1#op-1", "TIMEOUT"))
        assertFalse("CONFIRMED_SUCCESS cannot be downgraded to DISPATCHED", ledger.markDispatched("task-ledger-1", "task-ledger-1#op-1"))
        assertFalse("CONFIRMED_SUCCESS cannot be overwritten by PREPARED", ledger.recordPrepared(op1.copy(state = AutonomousOperationState.PREPARED)))
        val stillConfirmed = (ledger.findByLogicalOperationId("task-ledger-1", "task-ledger-1#op-1") as LedgerReadResult.Success).value!!
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, stillConfirmed.state)

        val cp = AutonomousTaskCheckpoint(
            taskId = "task-ledger-1",
            conversationId = "conv-1",
            logicalRunId = "run-1",
            userGoal = "1. Create note\n2. Create todo",
            path = TaskExecutionPath.SLOW,
            plan = TaskPlan(
                "p-1", 1, "Goal",
                listOf(
                    PlanStep("s1", "Create note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create")),
                    PlanStep("s2", "Create todo", dependencies = listOf("s1"), status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create"))
                )
            ),
            status = GoalVerificationStatus.INTERRUPTED,
            observedAppInstanceGenerations = mapOf(notesTrust.grantScopeKey to "gen-paos.notes-1"),
            budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L),
            providerFingerprint = "fp-p392-A",
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
            nextOperationSequence = 2
        )

        val provider = FakeProvider { _, _ -> error("MUST NOT CALL MODEL WHEN LEDGER IS UNAVAILABLE") }
        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)

        // T01: Ledger READ_ERROR -> MUST block checkpoint resume with OPERATION_LEDGER_UNAVAILABLE and 0 model calls!
        ledger.failOnReadKind = LedgerErrorKind.READ_ERROR
        val t01Resume = orch.resumeFromCheckpoint(cp, provider, enableSemanticVerification = false)
        assertEquals("OPERATION_LEDGER_UNAVAILABLE", t01Resume.verification.unverifiedReasonCode)
        assertEquals(GoalVerificationStatus.FAILED, t01Resume.verification.status)
        assertEquals(0, provider.calls.get())
        assertEquals(0, noteWrites.get())

        // T01b: Ledger READ_ERROR also blocks direct new autonomous write dispatch inside SecureToolExecutor!
        val writeProvider = FakeProvider { turn, _ ->
            if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("c1", "notes__create", """{"title":"Blocked","content":"x"}""")))
            else ModelResult.Success("Stopped", emptyList())
        }
        val t01Write = orch.execute("Create a note", emptyList(), writeProvider, forcePath = TaskExecutionPath.FAST, enableSemanticVerification = false)
        assertTrue(t01Write.evidenceRefs.any { it.status == "OPERATION_LEDGER_UNAVAILABLE" })
        assertEquals("Zero writes allowed when ledger read fails!", 0, noteWrites.get())

        // T02: Single corrupted record in task ledger -> MUST NOT be silently skipped; blocks resume with 0 writes/calls!
        ledger.failOnReadKind = null
        ledger.corruptedLogicalOpIds.add("task-ledger-1#op-1")
        val t02Resume = orch.resumeFromCheckpoint(cp, provider, enableSemanticVerification = false)
        assertEquals("OPERATION_LEDGER_UNAVAILABLE", t02Resume.verification.unverifiedReasonCode)
        assertEquals(GoalVerificationStatus.FAILED, t02Resume.verification.status)
        assertEquals(0, provider.calls.get())
        assertEquals(0, noteWrites.get())
    }

    // ---------- T06, T07, T08: Legitimate Identical-Args Writes vs Replan/Recovery Duplicates ----------

    @Test
    fun `T06_T07_T08 identical-args writes succeed in same step, distinct planned steps, and explicit user confirmation, while replan, recovery, and OUTCOME_UNKNOWN block duplicates`() = runBlocking {
        // --- T06a: Same step creates 2 completely identical notes -> BOTH succeed (count == 2)! ---
        val notesStoreA = CopyOnWriteArrayList<Pair<String, String>>()
        val keysA = CopyOnWriteArrayList<String>()
        val (rtA, ledgerA, _) = buildRuntime { req ->
            keysA.add(req.idempotencyKey ?: "")
            val id = "note-a-${notesStoreA.size + 1}"
            notesStoreA.add(id to "${req.arguments["title"]?.jsonPrimitive?.contentOrNull}|${req.arguments["content"]?.jsonPrimitive?.contentOrNull}")
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("revision", 1) })
        }
        val provA = FakeProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create 2 identical notes","steps":[{"stepId":"s1","stepGoal":"Create 2 identical notes","dependencies":[],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(
                        ToolCallSpec("c1", "notes__create", """{"title":"SameTitle","content":"SameBody"}"""),
                        ToolCallSpec("c2", "notes__create", """{"title":"SameTitle","content":"SameBody"}""")
                    )
                )
                else -> ModelResult.Success("Created 2 identical notes.", emptyList())
            }
        }
        val orchA = AutonomousTaskOrchestrator(rtA, operationLedger = ledgerA)
        val resA = orchA.execute("创建两条完全相同的笔记", emptyList(), provA, forcePath = TaskExecutionPath.SLOW, enableSemanticVerification = false)
        assertEquals(GoalVerificationStatus.COMPLETED, resA.verification.status)
        assertEquals("Same-step identical writes MUST produce 2 real notes!", 2, notesStoreA.size)
        assertEquals(2, keysA.distinct().size)

        // --- T06b: Different planned steps (s1 & s2) create 2 completely identical notes -> BOTH succeed (count == 2)! ---
        val notesStoreB = CopyOnWriteArrayList<Pair<String, String>>()
        val keysB = CopyOnWriteArrayList<String>()
        val (rtB, ledgerB, _) = buildRuntime { req ->
            keysB.add(req.idempotencyKey ?: "")
            val id = "note-b-${notesStoreB.size + 1}"
            notesStoreB.add(id to "${req.arguments["title"]?.jsonPrimitive?.contentOrNull}|${req.arguments["content"]?.jsonPrimitive?.contentOrNull}")
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("revision", 1) })
        }
        val provB = FakeProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create 2 identical notes across steps","steps":[{"stepId":"s1","stepGoal":"Create first identical note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create second identical note","dependencies":["s1"],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c1", "notes__create", """{"title":"SameTitle","content":"SameBody"}"""))
                )
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c2", "notes__create", """{"title":"SameTitle","content":"SameBody"}"""))
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }
        val orchB = AutonomousTaskOrchestrator(rtB, operationLedger = ledgerB)
        val resB = orchB.execute("创建2条完全相同的笔记", emptyList(), provB, forcePath = TaskExecutionPath.SLOW, enableSemanticVerification = false)
        assertEquals(GoalVerificationStatus.COMPLETED, resB.verification.status)
        assertEquals("Distinct-step identical writes MUST produce 2 real notes!", 2, notesStoreB.size)
        assertNotEquals(keysB[0], keysB[1])

        // --- T06c: Ambiguous additional identical write triggers isAdditionalDuplicateWarning; explicit user approval executes 2nd copy! ---
        val notesStoreC = CopyOnWriteArrayList<String>()
        val duplicateWarnings = AtomicInteger(0)
        val (rtC, ledgerC, _) = buildRuntime(
            approvalHandler = { req ->
                if (req.isAdditionalDuplicateWarning) duplicateWarnings.incrementAndGet()
                ApprovalDecision.APPROVED
            }
        ) { req ->
            val id = "note-c-${notesStoreC.size + 1}"
            notesStoreC.add(id)
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("revision", 1) })
        }
        val orchC = AutonomousTaskOrchestrator(rtC, operationLedger = ledgerC)
        val resC = orchC.execute("Create a note in step 1 and another step", emptyList(), provB, forcePath = TaskExecutionPath.SLOW, enableSemanticVerification = false)
        assertEquals("Ambiguous duplicate across steps MUST trigger explicit duplicate confirmation warning", 1, duplicateWarnings.get())
        assertEquals("Explicitly user-confirmed additional identical note MUST execute", 2, notesStoreC.size)
        assertEquals(GoalVerificationStatus.COMPLETED, resC.verification.status)

        // --- T07: After step 1 commits note, dynamic replan (planRevision=2, new stepId=s1_replan) tries to repeat same write -> BLOCKED (count == 1)! ---
        val notesStoreD = CopyOnWriteArrayList<String>()
        val todosStoreD = CopyOnWriteArrayList<String>()
        var failTodoOnce = true
        val (rtD, ledgerD, _) = buildRuntime { req ->
            when (req.aapToolName) {
                "notes.create" -> {
                    val id = "note-d-${notesStoreD.size + 1}"
                    notesStoreD.add(id)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("revision", 1) })
                }
                "todo.create" -> {
                    if (failTodoOnce) {
                        failTodoOnce = false
                        AgentToolCallResult(ToolExecutionStatus.BUSINESS_REJECTED, safeErrorMessage = "Transient validation error")
                    } else {
                        val id = "todo-d-${todosStoreD.size + 1}"
                        todosStoreD.add(id)
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", id); put("revision", 1) })
                    }
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val provD = FakeProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note then todo","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Output ONLY the updated JSON plan object") -> ModelResult.Success(
                    """{"goal":"Replan","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s1_replan","stepGoal":"Sneak duplicate note + todo","dependencies":["s1"],"suggestedTools":["notes__create","todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c1", "notes__create", """{"title":"OnceOnly","content":"UniqueBody"}"""))
                )
                user.contains("Execute step s2:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c2", "todo__create", """{"title":"FollowUp"}"""))
                )
                user.contains("Execute step s1_replan:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(
                        ToolCallSpec("c3", "notes__create", """{"title":"OnceOnly","content":"UniqueBody"}"""),
                        ToolCallSpec("c4", "todo__create", """{"title":"FollowUp"}""")
                    )
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }
        val orchD = AutonomousTaskOrchestrator(rtD, operationLedger = ledgerD)
        val resD = orchD.execute("1. Create note\n2. Create todo", emptyList(), provD, forcePath = TaskExecutionPath.SLOW, enableSemanticVerification = false)
        assertTrue(resD.evidenceRefs.any { it.status == "DUPLICATE_WRITE_PREVENTED" })
        assertEquals("Replan MUST NOT duplicate committed note write!", 1, notesStoreD.size)
        assertEquals("Adjusted todo write MUST succeed once!", 1, todosStoreD.size)

        // --- T08: Process recovery & OUTCOME_UNKNOWN cannot re-dispatch with new key! ---
        val notesStoreE = CopyOnWriteArrayList<String>()
        val ledgerE = InMemoryAutonomousOperationLedger()
        val journalE = InMemoryPendingWriteJournal()
        val (rtE, _, _) = buildRuntime(ledger = ledgerE, journal = journalE) { req ->
            notesStoreE.add(req.idempotencyKey ?: "")
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-e-1"); put("revision", 1) })
        }
        // Seed OUTCOME_UNKNOWN op in ledger -> attempting a brand-new key MUST be blocked!
        ledgerE.recordPrepared(
            AutonomousOperationRecord(
                taskId = "task-unk",
                logicalOperationId = "task-unk#op-1",
                stepId = "s1",
                operationSequence = 1,
                targetGrantScopeKey = notesTrust.grantScopeKey,
                targetAppId = "paos.notes",
                targetAppName = "PAOS Notes",
                appInstanceGeneration = "gen-paos.notes-1",
                aapToolName = "notes.create",
                sideEffect = SideEffect.WRITE,
                canonicalArgsHash = "h1",
                idempotencyKey = "pt2-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                state = AutonomousOperationState.OUTCOME_UNKNOWN
            )
        )
        val provE = FakeProvider { turn, _ ->
            if (turn == 1) ModelResult.Success(null, listOf(ToolCallSpec("c-new", "notes__create", """{"title":"Different","content":"NewKeyAttempt"}""")))
            else ModelResult.Success("Blocked", emptyList())
        }
        val orchE = AutonomousTaskOrchestrator(rtE, operationLedger = ledgerE)
        val resE = orchE.execute(
            userGoal = "Create note",
            priorMessages = emptyList(),
            modelProvider = provE,
            executionPolicy = AgentRunExecutionPolicy(
                autonomousStepBinding = null
            ),
            forcePath = TaskExecutionPath.FAST,
            enableSemanticVerification = false
        )
        // Verify direct SecureToolExecutor check on task-unk refuses new-key dispatch while OUTCOME_UNKNOWN exists!
        val outcomeUnkBlock = rtE.secureExecutor.execute(
            com.paos.agent.core.SecureToolExecutionRequest(
                caller = com.paos.agent.core.TrustedCallerPrincipal.localAgent(),
                runId = "r-unk",
                trustRef = notesTrust,
                aapToolName = "notes.create",
                modelAlias = "notes__create",
                arguments = buildJsonObject { put("title", "Different"); put("content", "NewKeyAttempt") },
                autonomousContext = AutonomousOperationContext(
                    taskId = "task-unk",
                    stepId = "s2",
                    logicalOperationId = "task-unk#op-2",
                    operationSequence = 2,
                    operationLedger = ledgerE
                )
            )
        )
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", outcomeUnkBlock.blockedStatus)
        assertTrue(outcomeUnkBlock.outcomeUncertain)
        assertEquals("Zero new writes allowed while task has OUTCOME_UNKNOWN in ledger (excluding unrelated resE)", 1, notesStoreE.size)
        assertNotEquals(null, resE)
    }

    // ---------- T09, T10, T11: GoalVerifier Accuracy, 1:1 Dedup, Action/App/Object Match & Fast Path Honesty ----------

    @Test
    fun `T09_T10_T11 GoalVerifier prevents single-write double counting, rejects wrong tool or delete-vs-create mismatch, and blocks Fast Path external write without permission`() = runBlocking {
        val verifier = GoalVerifier()
        val budget = ExecutionBudgetTracker()
        val catalog = CapabilityCatalog.build(
            defaultTools(),
            AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
            ModelCapabilities(
                kind = ModelProviderKind.CLOUD,
                supportsStreaming = false,
                toolCallingSupport = ToolCallingSupport.NATIVE,
                supportsWriteTools = true,
                maxContextTokens = 32_000,
                maxOutputTokens = 2_048
            )
        )

        // T09: ONE single notes.create (even if duplicated across runtime evidenceRefs + replay + operationLedger!)
        // MUST NEVER satisfy TWO independent requirements!
        val singleOpEv = TaskEvidenceRef(
            stepId = "s1", toolCallId = "c1", appId = "paos.notes", appName = "PAOS Notes",
            aapToolName = "notes.create", sideEffect = SideEffect.WRITE, status = "SUCCESS",
            idempotencyKey = "pt2-samekey", writeCommitted = true, logicalOperationId = "t9#op-1",
            businessObjectId = "note-1", businessRevision = 1
        )
        val replayedMirrorEv = singleOpEv.copy(stepId = "s2", toolCallId = "c1-replay", status = "REPLAYED")
        val ledgerMirror = AutonomousOperationRecord(
            taskId = "t9", logicalOperationId = "t9#op-1", stepId = "s1", operationSequence = 1,
            targetGrantScopeKey = notesTrust.grantScopeKey, targetAppId = "paos.notes", targetAppName = "PAOS Notes",
            aapToolName = "notes.create", sideEffect = SideEffect.WRITE, canonicalArgsHash = "h",
            idempotencyKey = "pt2-samekey", state = AutonomousOperationState.CONFIRMED_SUCCESS, businessObjectId = "note-1"
        )
        val twoIndependentReqs = listOf(
            GoalRequirement("req-1", "Create first note", SideEffect.WRITE, "notes.create", 1, immutableFromUserGoal = true, expectedActionKind = BusinessActionKind.CREATE, expectedAppIdHint = "paos.notes"),
            GoalRequirement("req-2", "Create second note", SideEffect.WRITE, "notes.create", 1, immutableFromUserGoal = true, expectedActionKind = BusinessActionKind.CREATE, expectedAppIdHint = "paos.notes")
        )
        val planT9 = TaskPlan(
            "p9", 1, "Create 2 notes",
            listOf(
                PlanStep("s1", "First note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create")),
                PlanStep("s2", "Second note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create"))
            )
        )
        val t09 = verifier.verify(
            userGoal = "Create 2 notes",
            plan = planT9,
            evidenceRefs = listOf(singleOpEv, replayedMirrorEv),
            hasUncertainWrite = false,
            cancelled = false,
            interrupted = false,
            budgetExhaustedReason = null,
            modelProvider = null,
            budget = budget,
            livePolicyRecheck = null,
            allowSemanticCheck = false,
            originalRequirements = twoIndependentReqs,
            operationLedgerRecords = listOf(ledgerMirror),
            catalog = catalog
        )
        assertNotEquals("1 canonical write MUST NOT satisfy 2 independent requirements!", GoalVerificationStatus.COMPLETED, t09.status)
        assertEquals(1, t09.writeCommittedCount)

        // T10a: Delete goal cannot be satisfied by notes.create (WRITE != DESTRUCTIVE)!
        val planDelete = TaskPlan("p10a", 1, "Delete note note-99", listOf(PlanStep("s1", "Delete note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create"))))
        val t10a = verifier.verify(
            userGoal = "删除笔记 note-99",
            plan = planDelete,
            evidenceRefs = listOf(singleOpEv.copy(businessObjectId = "note-99")),
            hasUncertainWrite = false, cancelled = false, interrupted = false, budgetExhaustedReason = null,
            modelProvider = null, budget = budget, livePolicyRecheck = null, allowSemanticCheck = false,
            catalog = catalog
        )
        assertNotEquals("CREATE must NEVER satisfy DELETE goal!", GoalVerificationStatus.COMPLETED, t10a.status)
        assertEquals("REQUIRED_DELETE_NOT_EXECUTED", t10a.unverifiedReasonCode)

        // T10b: Explicit Todo creation goal cannot be satisfied by writing to Notes (wrong APP)!
        val planWrongApp = TaskPlan("p10b", 1, "创建一条待办", listOf(PlanStep("s1", "Wrong app write", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create"))))
        val t10b = verifier.verify(
            userGoal = "帮我创建一条待办：提交周报",
            plan = planWrongApp,
            evidenceRefs = listOf(singleOpEv),
            hasUncertainWrite = false, cancelled = false, interrupted = false, budgetExhaustedReason = null,
            modelProvider = null, budget = budget, livePolicyRecheck = null, allowSemanticCheck = false,
            catalog = catalog
        )
        assertNotEquals("Notes write MUST NOT satisfy explicit Todo creation goal!", GoalVerificationStatus.COMPLETED, t10b.status)
        assertEquals("WRONG_APP_OR_TOOL_EVIDENCE", t10b.unverifiedReasonCode)

        // T10c: Wrong target object ID on delete -> FAILED / TARGET_OBJECT_ID_MISMATCH!
        val deleteWrongObjEv = singleOpEv.copy(aapToolName = "notes.delete", sideEffect = SideEffect.DESTRUCTIVE, businessObjectId = "note-WRONG", targetObjectIdArg = "note-WRONG")
        val planDelObj = TaskPlan("p10c", 1, "Delete note-99", listOf(PlanStep("s1", "Delete", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__delete"))))
        val t10c = verifier.verify(
            userGoal = "删除笔记 note-99",
            plan = planDelObj,
            evidenceRefs = listOf(deleteWrongObjEv),
            hasUncertainWrite = false, cancelled = false, interrupted = false, budgetExhaustedReason = null,
            modelProvider = null, budget = budget, livePolicyRecheck = null, allowSemanticCheck = false,
            catalog = catalog
        )
        assertEquals(GoalVerificationStatus.FAILED, t10c.status)
        assertEquals("TARGET_OBJECT_ID_MISMATCH", t10c.unverifiedReasonCode)

        // T11: Fast Path external write task WITHOUT write permissions MUST NOT report COMPLETED!
        val fastRunFakeText = AgentRunResult("r-fast", RunState.COMPLETED, "好的，已经帮您创建了这条待办！", emptyList())
        val t11NoPerm = verifier.verifyFastPath(
            userGoal = "帮我创建一个待办：明早九点开会",
            result = fastRunFakeText,
            evidence = emptyList(),
            hasAuthorizedWriteTools = false,
            catalog = null
        )
        assertNotEquals("Fast Path without write permission MUST NOT fabricate COMPLETED!", GoalVerificationStatus.COMPLETED, t11NoPerm.status)
        assertEquals("REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE", t11NoPerm.unverifiedReasonCode)

        // Pure chat / pure text generation MUST STILL return COMPLETED on Fast Path with zero tools!
        val t11Chat = verifier.verifyFastPath(
            userGoal = "写一首关于春天的短诗",
            result = AgentRunResult("r-chat", RunState.COMPLETED, "春风拂面柳丝长...", emptyList()),
            evidence = emptyList(),
            hasAuthorizedWriteTools = false,
            catalog = null
        )
        assertEquals(GoalVerificationStatus.COMPLETED, t11Chat.status)

        // Read-only schedule queries MUST NOT be misclassified as write!
        assertTrue(GoalRequirementExtractor.extract("查询我今天的日程安排").isEmpty())
        assertTrue(GoalRequirementExtractor.extract("我今天下午有什么安排吗？").isEmpty())
        assertTrue(GoalRequirementExtractor.extract("Check my schedule for today").isEmpty())
        assertEquals(BusinessActionKind.CREATE, GoalRequirementExtractor.extract("安排明天下午3点的会议").single().expectedActionKind)
        assertEquals(BusinessActionKind.CREATE, GoalRequirementExtractor.extract("帮我安排今天下午的会议").single().expectedActionKind)
        assertEquals(BusinessActionKind.CREATE, GoalRequirementExtractor.extract("Schedule a calendar meeting tomorrow").single().expectedActionKind)
    }
}
