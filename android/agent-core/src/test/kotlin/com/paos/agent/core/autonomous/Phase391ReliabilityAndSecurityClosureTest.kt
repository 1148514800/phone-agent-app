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
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.9.1 Reliability & Security Closure Verification Suite (R01–R17).
 *
 * Covers P1-01, P1-02, P1-03, P1-04, P1-05, P2-01, P2-02, P2-03 with fault injection,
 * crash-window barriers, and strict zero-duplicate / zero-leak assertions.
 */
class Phase391ReliabilityAndSecurityClosureTest {

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-notes-1", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-todo-1", "paos.todo", "PAOS Todo")
    private val calendarTrust = AgentAppTrustRef("local-android", "android-binder", "cert-cal-1", "paos.calendar", "PAOS Calendar")

    private val schema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("title") { put("type", "string") }
            putJsonObject("content") { put("type", "string") }
            putJsonObject("eventId") { put("type", "string") }
            putJsonObject("noteId") { put("type", "string") }
        }
    }

    private fun defaultTools() = listOf(
        scenarioTool(notesTrust, "notes.list", "List notes", SideEffect.READ_ONLY, schema, schema),
        scenarioTool(notesTrust, "notes.create", "Create a note", SideEffect.WRITE, schema, schema),
        scenarioTool(todoTrust, "todo.create", "Create a todo", SideEffect.WRITE, schema, schema),
        scenarioTool(calendarTrust, "calendar.update", "Update a calendar event", SideEffect.WRITE, schema, schema)
    )

    private class FakeExecutor(
        var tools: List<AgentCallableTool>,
        val generations: MutableMap<String, String?> = mutableMapOf(
            "local-android|android-binder|cert-notes-1|paos.notes" to "gen-notes-1",
            "local-android|android-binder|cert-todo-1|paos.todo" to "gen-todo-1",
            "local-android|android-binder|cert-cal-1|paos.calendar" to "gen-cal-1"
        ),
        var handler: suspend (AgentToolCallRequest) -> AgentToolCallResult = { req ->
            AgentToolCallResult(
                status = ToolExecutionStatus.SUCCESS,
                output = buildJsonObject {
                    put("id", "obj-${req.idempotencyKey?.takeLast(6) ?: "1"}")
                    put("revision", 1)
                }
            )
        }
    ) : AgentToolExecutor {
        val requests = CopyOnWriteArrayList<AgentToolCallRequest>()
        override suspend fun listAuthorizedTools(): List<AgentCallableTool> = tools
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String? =
            generations[trustRef.grantScopeKey]

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            requests.add(request)
            return handler(request)
        }
    }

    private class ScriptedProvider(
        override val providerFingerprint: String = "fp-provider-A",
        override val providerName: String = "ProviderA",
        override val modelId: String = "model-a",
        private val onRequest: suspend (Int, ModelRequest) -> ModelResult
    ) : ModelProvider {
        override val endpointHost: String = "mock.local"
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
        val recordedRequests = CopyOnWriteArrayList<ModelRequest>()

        override suspend fun complete(request: ModelRequest): ModelResult {
            recordedRequests.add(request)
            request.cloudSendRecheck?.invoke()?.let { denial ->
                return ModelResult.Failure(ModelError(ModelErrorType.AUTHORIZATION_REVOKED, denial))
            }
            return onRequest(calls.incrementAndGet(), request)
        }

        override suspend fun completeStream(request: ModelRequest, onTextDelta: (String) -> Unit): ModelResult =
            complete(request)

        override suspend fun testConnection(): ConnectionTestReport = ConnectionTestReport(
            networkReachable = true,
            authValid = true,
            toolCallingSupported = true,
            summary = "ok"
        )
    }

    private fun autoApproveGate(delayMs: Long = 0L) = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            if (delayMs > 0L) delay(delayMs)
            return request.approve().copy(approvedCallerNamespace = "local:agent")
        }
    }

    private fun allowAllEgressPrompt() = object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision =
            CloudEgressPromptDecision.ALLOW_ALWAYS
    }

    private fun buildRuntime(
        executor: FakeExecutor,
        ledger: InMemoryAutonomousOperationLedger = InMemoryAutonomousOperationLedger(),
        journal: InMemoryPendingWriteJournal = InMemoryPendingWriteJournal(),
        egressStore: InMemoryCloudEgressStore = InMemoryCloudEgressStore(),
        approvalDelayMs: Long = 0L,
        limits: AgentRunLimits = AgentRunLimits()
    ): Triple<AgentRuntime, InMemoryAutonomousOperationLedger, InMemoryPendingWriteJournal> {
        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = autoApproveGate(approvalDelayMs),
            pendingWriteJournal = journal,
            autonomousOperationLedger = ledger
        )
        val rt = AgentRuntime(
            secureExecutor = secure,
            cloudEgressStore = egressStore,
            cloudEgressPrompt = allowAllEgressPrompt(),
            limits = limits
        )
        return Triple(rt, ledger, journal)
    }

    // ---------- R01: Pre-dispatch Operation Ledger Failure Blocks Write ----------

    @Test
    fun `R01 ledger recordPrepared failure aborts before IPC dispatch with zero business writes`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, journal) = buildRuntime(executor)
        ledger.failOnPrepare = true

        val provider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-1", "notes__create", """{"title":"ShouldNotWrite","content":"x"}"""))
                )
                else -> ModelResult.Success("Stopped due to ledger write error.", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val res = orch.execute("1. Create note\n2. Finish", emptyList(), provider, enableSemanticVerification = false)

        assertEquals("Zero business writes must be dispatched when ledger prepare fails", 0, executor.requests.size)
        assertTrue(res.evidenceRefs.any { it.status == "OPERATION_LEDGER_WRITE_FAILED" })
        assertNull("PendingWriteJournal must stay clean when write never dispatched", journal.load())
        assertNotEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
    }

    // ---------- R02: Crash Window After Ledger Confirm Before Journal Clear & Confirm Failure Preserves Journal ----------

    @Test
    fun `R02 crash after ledger confirm before journal clear prevents duplicate write and confirm failure preserves journal`() = runBlocking {
        // Part A: Ledger markConfirmedSuccess FAILS -> PendingWriteJournal MUST NOT be cleared!
        val executorA = FakeExecutor(defaultTools())
        val (rtA, ledgerA, journalA) = buildRuntime(executorA)
        ledgerA.failOnMarkConfirmed = true

        val providerA = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-a1", "notes__create", """{"title":"CrashTest","content":"body"}"""))
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }
        val orchA = AutonomousTaskOrchestrator(rtA, operationLedger = ledgerA)
        val resA = orchA.execute("1. Create note\n2. Verify", emptyList(), providerA, enableSemanticVerification = false)

        assertEquals(1, executorA.requests.size)
        assertNotNull("PendingWriteJournal MUST be preserved if ledger confirmation fails!", journalA.load())
        assertTrue(resA.hasUncertainWrite)
        assertEquals(GoalVerificationStatus.WAITING_USER, resA.verification.status)

        // Part B: Ledger markConfirmedSuccess SUCCEEDS, then crash occurs BEFORE PendingWriteJournal clears!
        val executorB = FakeExecutor(defaultTools())
        val (rtB, ledgerB, journalB) = buildRuntime(executorB)
        var savedCp: AutonomousTaskCheckpoint? = null
        val cpSink = TaskCheckpointSink { cp, _, _, _ -> savedCp = cp; true }

        val providerB = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note and todo","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-b1", "notes__create", """{"title":"CrashWindowNote","content":"body"}"""))
                )
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-b2", "todo__create", """{"title":"FollowUpTodo"}"""))
                )
                else -> ModelResult.Success("Step finished", emptyList())
            }
        }

        val orchB = AutonomousTaskOrchestrator(rtB, operationLedger = ledgerB)
        val crashedRes = orchB.execute(
            userGoal = "1. Create note\n2. Create todo",
            priorMessages = emptyList(),
            modelProvider = providerB,
            checkpointSink = cpSink,
            enableSemanticVerification = false,
            onAfterLedgerConfirmedBeforeJournalClear = {
                // Simulate hard process crash right AFTER ledger persisted CONFIRMED_SUCCESS and BEFORE journal clear!
                throw CancellationException("SIMULATED_CRASH_BEFORE_JOURNAL_CLEAR")
            }
        )

        assertEquals(1, executorB.requests.size)
        assertEquals(1, (ledgerB.listForTask(crashedRes.taskId) as LedgerReadResult.Success).value.count { it.state == AutonomousOperationState.CONFIRMED_SUCCESS })
        // Simulate process restart clearing resolved journal after reconciling confirmed ledger record, then resuming:
        journalB.clear()
        rtB.dismissUnresolvedWrite()
        val cpToResume = savedCp!!.copy(
            hasUncertainWrite = false,
            status = GoalVerificationStatus.INTERRUPTED,
            observedAppInstanceGenerations = mapOf(notesTrust.grantScopeKey to "gen-notes-1")
        )
        // On recovery, model maliciously attempts to re-run step s1's notes.create with identical args!
        val maliciousResumeProvider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-dup", "notes__create", """{"title":"CrashWindowNote","content":"body"}"""))
                )
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(ToolCallSpec("tc-s2", "todo__create", """{"title":"FollowUpTodo"}"""))
                )
                else -> ModelResult.Success("Completed", emptyList())
            }
        }
        val resumed = orchB.resumeFromCheckpoint(cpToResume, maliciousResumeProvider, enableSemanticVerification = false)
        assertEquals("Original notes.create MUST NOT be duplicated! resumed=${resumed.routingReasonCode}/${resumed.verification}", 1, executorB.requests.count { it.aapToolName == "notes.create" })
        assertEquals("Pending todo.create must execute once; resumed=${resumed.routingReasonCode}/${resumed.verification}", 1, executorB.requests.count { it.aapToolName == "todo.create" })
        assertEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
    }

    // ---------- R03: Partial Multi-Write Step Crash Recovery ----------

    @Test
    fun `R03 partial multi-write step preserves first write and executes only remaining write on resume`() = runBlocking {
        val noteCount = AtomicInteger(0)
        val todoCount = AtomicInteger(0)
        var failTodoOnce = true
        val executor = FakeExecutor(defaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> {
                    val n = noteCount.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-$n") })
                }
                "todo.create" -> {
                    if (failTodoOnce) {
                        failTodoOnce = false
                        throw CancellationException("CRASH_DURING_SECOND_WRITE_APPROVAL")
                    }
                    val t = todoCount.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-$t") })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val (rt, ledger, journal) = buildRuntime(executor)
        var latestCp: AutonomousTaskCheckpoint? = null
        val sink = TaskCheckpointSink { cp, _, _, _ -> latestCp = cp; true }

        val provider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note and todo","steps":[{"stepId":"s1","stepGoal":"Create both note and todo","dependencies":[],"suggestedTools":["notes__create","todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null,
                    listOf(
                        ToolCallSpec("tc-w1", "notes__create", """{"title":"FirstWrite","content":"ok"}"""),
                        ToolCallSpec("tc-w2", "todo__create", """{"title":"SecondWrite"}""")
                    )
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val firstRun = orch.execute("1. Create note and todo\n2. Confirm", emptyList(), provider, checkpointSink = sink, enableSemanticVerification = false)
        assertEquals(1, noteCount.get())
        assertEquals(0, todoCount.get())
        assertNotNull(latestCp)
        // Clear unresolved write from simulated crash on write #2 (in real life user resolves write #2 first)
        journal.clear()
        rt.dismissUnresolvedWrite()
        // Update ledger op-2 from OUTCOME_UNKNOWN -> DEFINITELY_FAILED for clean resume
        val ops = (ledger.listForTask(firstRun.taskId) as LedgerReadResult.Success).value
        ops.filter { it.state != AutonomousOperationState.CONFIRMED_SUCCESS }.forEach {
            ledger.markDefinitelyFailed(it.taskId, it.logicalOperationId, "SIMULATED_ABORT_BEFORE_COMMIT")
        }

        val resumeCp = latestCp!!.copy(
            hasUncertainWrite = false,
            status = GoalVerificationStatus.INTERRUPTED,
            observedAppInstanceGenerations = mapOf(notesTrust.grantScopeKey to "gen-notes-1")
        )
        // Model attempts BOTH writes again on recovery -> write #1 MUST be blocked as DUPLICATE_WRITE_PREVENTED, write #2 executes!
        val resumed = orch.resumeFromCheckpoint(resumeCp, provider, enableSemanticVerification = false)
        assertEquals("Write #1 must NOT duplicate; resumed=${resumed.routingReasonCode}/${resumed.verification}", 1, noteCount.get())
        assertEquals("Write #2 must execute exactly once; resumed=${resumed.routingReasonCode}/${resumed.verification}", 1, todoCount.get())
        assertTrue(resumed.evidenceRefs.any { it.status == "DUPLICATE_WRITE_PREVENTED" })
    }

    // ---------- R04: Replan Changing stepId Cannot Duplicate Committed Write ----------

    @Test
    fun `R04 dynamic replan changing stepId cannot duplicate an already committed write`() = runBlocking {
        val noteWrites = AtomicInteger(0)
        var failTodo = true
        val executor = FakeExecutor(defaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> {
                    val c = noteWrites.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-$c") })
                }
                "todo.create" -> {
                    if (failTodo) {
                        failTodo = false
                        AgentToolCallResult(ToolExecutionStatus.BUSINESS_REJECTED, safeErrorMessage = "Transient conflict")
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-1") })
                    }
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val (rt, ledger, _) = buildRuntime(executor)
        val provider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note and todo","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Output ONLY the updated JSON plan object") -> ModelResult.Success(
                    // Replan keeps s1 AND adds a renamed step s1_dup trying to repeat the note write!
                    """{"goal":"Create note and todo","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s1_dup","stepGoal":"Retry note","dependencies":["s1"],"suggestedTools":["notes__create"]},{"stepId":"s2_alt","stepGoal":"Create todo","dependencies":["s1_dup"],"suggestedTools":["todo__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c1", "notes__create", """{"title":"UniqueNote","content":"v1"}"""))
                )
                user.contains("Execute step s2:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c2", "todo__create", """{"title":"Todo1"}"""))
                )
                user.contains("Execute step s1_dup:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c3", "notes__create", """{"title":"UniqueNote","content":"v1"}"""))
                )
                user.contains("Execute step s2_alt:") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c4", "todo__create", """{"title":"Todo1"}"""))
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val res = orch.execute("1. Create note\n2. Create todo", emptyList(), provider, enableSemanticVerification = false)

        assertEquals("Committed note write MUST NOT execute twice across renamed replan step!", 1, noteWrites.get())
        assertTrue(res.evidenceRefs.any { it.status == "DUPLICATE_WRITE_PREVENTED" })
    }

    // ---------- R05, R06, R07, R08: Checkpoint Recovery Provenance, Provider, Egress & Memory Isolation ----------

    @Test
    fun `R05_R06_R07_R08 recovery blocks provider switch, revoked egress, expired one-time consent, and modified memory with zero cloud calls`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, _) = buildRuntime(executor)
        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)

        val basePlan = TaskPlan(
            planId = "p-sec",
            goal = "Finish follow-up",
            steps = listOf(
                PlanStep("s1", "Read notes", status = PlanStepStatus.COMPLETED, summary = "Private summary"),
                PlanStep("s2", "Create todo", dependencies = listOf("s1"), status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create"))
            )
        )
        val baseCp = AutonomousTaskCheckpoint(
            taskId = "task-sec-1",
            conversationId = "conv-1",
            logicalRunId = "run-1",
            userGoal = "Finish follow-up",
            path = TaskExecutionPath.SLOW,
            plan = basePlan,
            status = GoalVerificationStatus.INTERRUPTED,
            budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L),
            providerFingerprint = "fp-provider-A",
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
            egressGrantKeys = setOf("${notesTrust.grantScopeKey}|fp-provider-A|${CloudEgressDataScope.PRIVATE_CONTENT.id}"),
            memoryProvenanceTokens = setOf("mem-1:r1"),
            credentialRevision = 5L
        )

        // R05: Switching Provider A -> Provider B MUST block with 0 model calls!
        val providerB = ScriptedProvider(providerFingerprint = "fp-provider-B", providerName = "ProviderB") { _, _ ->
            error("MUST NOT BE CALLED")
        }
        val r05 = orch.resumeFromCheckpoint(baseCp, providerB, enableSemanticVerification = false)
        assertEquals("PROVIDER_MISMATCH_BLOCKS_RESUME", r05.verification.unverifiedReasonCode)
        assertEquals(0, providerB.calls.get())

        // R05b: Rotated credential revision MUST block with 0 model calls!
        val providerA = ScriptedProvider(providerFingerprint = "fp-provider-A") { _, _ ->
            error("MUST NOT BE CALLED")
        }
        val r05Cred = orch.resumeFromCheckpoint(baseCp, providerA, credentialRevision = 6L, enableSemanticVerification = false)
        assertEquals("CREDENTIAL_ROTATED_BLOCKS_RESUME", r05Cred.verification.unverifiedReasonCode)
        assertEquals(0, providerA.calls.get())

        // R06: Revoked persistent cloud egress grant MUST block with 0 model calls!
        val r06 = orch.resumeFromCheckpoint(
            baseCp, providerA,
            credentialRevision = 5L,
            isEgressGrantAllowed = { false },
            executionPolicy = AgentRunExecutionPolicy(priorMemoryTokenValidator = { true }),
            enableSemanticVerification = false
        )
        assertEquals("CLOUD_EGRESS_REVOKED", r06.verification.unverifiedReasonCode)
        assertEquals(0, providerA.calls.get())

        // R07: Expired one-time cloud egress OR one-time memory consent MUST block with 0 model calls!
        val r07Egress = orch.resumeFromCheckpoint(
            baseCp.copy(usedOneTimeEgress = true), providerA,
            credentialRevision = 5L,
            isEgressGrantAllowed = { true },
            executionPolicy = AgentRunExecutionPolicy(priorMemoryTokenValidator = { true }),
            enableSemanticVerification = false
        )
        assertEquals("ONE_TIME_EGRESS_EXPIRED", r07Egress.verification.unverifiedReasonCode)
        assertEquals(0, providerA.calls.get())

        val r07Mem = orch.resumeFromCheckpoint(
            baseCp.copy(usedOneTimeMemory = true), providerA,
            credentialRevision = 5L,
            isEgressGrantAllowed = { true },
            executionPolicy = AgentRunExecutionPolicy(priorMemoryTokenValidator = { true }),
            enableSemanticVerification = false
        )
        assertEquals("ONE_TIME_MEMORY_EXPIRED", r07Mem.verification.unverifiedReasonCode)
        assertEquals(0, providerA.calls.get())

        // R08: Modified/deleted/revoked memory revision MUST block with 0 model calls!
        val r08 = orch.resumeFromCheckpoint(
            baseCp, providerA,
            credentialRevision = 5L,
            isEgressGrantAllowed = { true },
            executionPolicy = AgentRunExecutionPolicy(priorMemoryTokenValidator = { false }),
            enableSemanticVerification = false
        )
        assertEquals("MEMORY_AUTH_REVOKED", r08.verification.unverifiedReasonCode)
        assertEquals(0, providerA.calls.get())
    }

    // ---------- R09, R10, R11: Business-Evidence GoalVerifier Rigor ----------

    @Test
    fun `R09_R10_R11 GoalVerifier rejects read-only masquerade, empty suggestedTools, count shortage, wrong target ID, partial step failure, and semantic timeout`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, _) = buildRuntime(executor)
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
        val verifier = GoalVerifier(modelTimeoutMs = 1_000L)

        // R09a: Planner omits suggestedTools on write-requiring goal -> PlanValidator rejects!
        val reqsCreateNote = GoalRequirementExtractor.extract("创建一条学习笔记")
        val planWithoutTools = PlanValidator.parseAndValidate(
            rawModelText = """{"goal":"创建一条学习笔记","steps":[{"stepId":"s1","stepGoal":"Finish","dependencies":[],"suggestedTools":[]}]}""",
            catalog = catalog,
            budgetConfig = AutonomousExecutionBudgetConfig(),
            originalUserGoal = "创建一条学习笔记",
            originalRequirements = reqsCreateNote
        )
        assertTrue(planWithoutTools is PlanValidationResult.Invalid)
        assertEquals("PLAN_MISSING_REQUIRED_TOOLS", (planWithoutTools as PlanValidationResult.Invalid).errorCode)

        // R09b: User asked to create a note, model only called notes.list (READ_ONLY) -> NEVER COMPLETED!
        val planReadOnlyMasq = TaskPlan("p-r9", 1, "创建一条学习笔记", listOf(PlanStep("s1", "Create note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create"))))
        val readOnlyEv = listOf(
            TaskEvidenceRef("s1", "c1", "paos.notes", "PAOS Notes", "notes.list", SideEffect.READ_ONLY, "SUCCESS", writeCommitted = false)
        )
        val r09 = verifier.verify(
            userGoal = "创建一条学习笔记",
            plan = planReadOnlyMasq,
            evidenceRefs = readOnlyEv,
            hasUncertainWrite = false,
            cancelled = false,
            interrupted = false,
            budgetExhaustedReason = null,
            modelProvider = null,
            budget = ExecutionBudgetTracker(),
            livePolicyRecheck = null,
            allowSemanticCheck = false,
            originalRequirements = reqsCreateNote,
            catalog = catalog
        )
        assertEquals(GoalVerificationStatus.UNVERIFIED, r09.status)
        assertEquals("MISSING_EXPECTED_WRITE_EVIDENCE", r09.unverifiedReasonCode)

        // R10a: "Create 3 todos" when only 1 todo created -> PARTIALLY_COMPLETED (INSUFFICIENT_WRITE_COUNT)!
        val reqs3Todos = GoalRequirementExtractor.extract("Create 3 todos for sprint launch")
        val plan3 = TaskPlan("p-r10a", 1, "Create 3 todos", listOf(PlanStep("s1", "Create todos", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("todo__create"))))
        val ev1Todo = listOf(
            TaskEvidenceRef("s1", "c1", "paos.todo", "PAOS Todo", "todo.create", SideEffect.WRITE, "SUCCESS", writeCommitted = true, businessObjectId = "todo-1")
        )
        val r10a = verifier.verify(
            userGoal = "Create 3 todos for sprint launch",
            plan = plan3,
            evidenceRefs = ev1Todo,
            hasUncertainWrite = false, cancelled = false, interrupted = false,
            budgetExhaustedReason = null, modelProvider = null, budget = ExecutionBudgetTracker(),
            livePolicyRecheck = null, allowSemanticCheck = false,
            originalRequirements = reqs3Todos, catalog = catalog
        )
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, r10a.status)
        assertEquals("INSUFFICIENT_WRITE_COUNT", r10a.unverifiedReasonCode)

        // R10b: "Update event evt-target-1" when model updated evt-wrong-9 -> FAILED (TARGET_OBJECT_ID_MISMATCH)!
        val reqsTarget = GoalRequirementExtractor.extract("Update calendar event evt-target-1 to 3pm")
        val planTarget = TaskPlan("p-r10b", 1, "Update evt-target-1", listOf(PlanStep("s1", "Update event", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("calendar__update"))))
        val evWrongId = listOf(
            TaskEvidenceRef("s1", "c1", "paos.calendar", "PAOS Calendar", "calendar.update", SideEffect.WRITE, "SUCCESS", writeCommitted = true, businessObjectId = "evt-wrong-9", targetObjectIdArg = "evt-wrong-9")
        )
        val r10b = verifier.verify(
            userGoal = "Update calendar event evt-target-1 to 3pm",
            plan = planTarget,
            evidenceRefs = evWrongId,
            hasUncertainWrite = false, cancelled = false, interrupted = false,
            budgetExhaustedReason = null, modelProvider = null, budget = ExecutionBudgetTracker(),
            livePolicyRecheck = null, allowSemanticCheck = false,
            originalRequirements = reqsTarget, catalog = catalog
        )
        assertEquals(GoalVerificationStatus.FAILED, r10b.status)
        assertEquals("TARGET_OBJECT_ID_MISMATCH", r10b.unverifiedReasonCode)

        // R11a: Partial tool failure within a step marked COMPLETED -> PARTIALLY_COMPLETED!
        val evPartial = listOf(
            TaskEvidenceRef("s1", "c1", "paos.notes", "PAOS Notes", "notes.create", SideEffect.WRITE, "SUCCESS", writeCommitted = true, businessObjectId = "n-1"),
            TaskEvidenceRef("s1", "c2", "paos.todo", "PAOS Todo", "todo.create", SideEffect.WRITE, "FAILED", writeCommitted = false)
        )
        val r11a = verifier.verify(
            userGoal = "Create note and todo",
            plan = TaskPlan("p-r11a", 1, "Create note and todo", listOf(PlanStep("s1", "Both", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create", "todo__create")))),
            evidenceRefs = evPartial,
            hasUncertainWrite = false, cancelled = false, interrupted = false,
            budgetExhaustedReason = null, modelProvider = null, budget = ExecutionBudgetTracker(),
            livePolicyRecheck = null, allowSemanticCheck = false, catalog = catalog
        )
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, r11a.status)
        assertEquals("PARTIAL_STEP_TOOL_FAILURE", r11a.unverifiedReasonCode)

        // R11b: Semantic verifier returns malformed JSON -> UNVERIFIED (NEVER COMPLETED)!
        val badSemanticProvider = ScriptedProvider { _, _ -> ModelResult.Success("NOT_JSON_AT_ALL", emptyList()) }
        val r11b = verifier.verify(
            userGoal = "Create note",
            plan = TaskPlan("p-r11b", 1, "Create note", listOf(PlanStep("s1", "Create note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create")))),
            evidenceRefs = listOf(TaskEvidenceRef("s1", "c1", "paos.notes", "PAOS Notes", "notes.create", SideEffect.WRITE, "SUCCESS", writeCommitted = true, businessObjectId = "n-1")),
            hasUncertainWrite = false, cancelled = false, interrupted = false,
            budgetExhaustedReason = null, modelProvider = badSemanticProvider, budget = ExecutionBudgetTracker(),
            livePolicyRecheck = null, allowSemanticCheck = true, catalog = catalog
        )
        assertEquals(GoalVerificationStatus.UNVERIFIED, r11b.status)
        assertEquals("SEMANTIC_VERIFIER_UNAVAILABLE", r11b.unverifiedReasonCode)
    }

    // ---------- R12: Fail-Closed Checkpoint Persistence Failure ----------

    @Test
    fun `R12 checkpoint save failure emits zero TaskCheckpointSaved events and halts before dispatching writes`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, _) = buildRuntime(executor)
        val events = CopyOnWriteArrayList<AgentRunEvent>()
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { rt.events.collect { events.add(it) } }

        val failingSink = TaskCheckpointSink { _, _, _, _ -> false }
        val provider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            if (user.contains("Output ONLY a valid JSON object")) {
                ModelResult.Success(
                    """{"goal":"Create note then todo","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create todo","dependencies":["s1"],"suggestedTools":["todo__create"]}]}""",
                    emptyList()
                )
            } else {
                error("No step should execute after initial checkpoint save fails!")
            }
        }

        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val res = orch.execute("1. Create note\n2. Create todo", emptyList(), provider, checkpointSink = failingSink, enableSemanticVerification = false)
        collectJob.cancel()

        assertEquals("Zero writes dispatched when checkpoint persistence fails", 0, executor.requests.size)
        assertEquals("Zero TaskCheckpointSaved events when save fails", 0, events.count { it is AgentRunEvent.TaskCheckpointSaved })
        assertEquals("CHECKPOINT_SAVE_FAILED", res.verification.unverifiedReasonCode)
        assertNull("Unpersisted checkpoint MUST NOT be returned as resumable", res.checkpoint)
    }

    // ---------- R13: Strict APP instanceGeneration & Legacy v1 Checkpoint Refusal ----------

    @Test
    fun `R13 recovery fails closed when instanceGeneration is null, missing, mismatched grantScopeKey, or legacy v1 schema`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, _) = buildRuntime(executor)
        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val provider = ScriptedProvider { _, _ -> error("MUST NOT CALL MODEL ON BLOCKED RESUME") }

        val plan = TaskPlan(
            planId = "p-r13",
            goal = "Create note then todo",
            steps = listOf(
                PlanStep("s1", "Create note", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("notes__create")),
                PlanStep("s2", "Create todo", dependencies = listOf("s1"), status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create"))
            )
        )
        val writeEv = TaskEvidenceRef(
            stepId = "s1", toolCallId = "c1", appId = "paos.notes", appName = "PAOS Notes",
            aapToolName = "notes.create", sideEffect = SideEffect.WRITE, status = "SUCCESS",
            writeCommitted = true, appInstanceGeneration = "gen-notes-1",
            targetGrantScopeKey = notesTrust.grantScopeKey
        )
        val validCp = AutonomousTaskCheckpoint(
            taskId = "t-r13", conversationId = "c1", logicalRunId = "r1",
            userGoal = "Create note then todo", path = TaskExecutionPath.SLOW,
            plan = plan, status = GoalVerificationStatus.INTERRUPTED,
            evidenceRefs = listOf(writeEv),
            observedAppInstanceGenerations = mapOf(notesTrust.grantScopeKey to "gen-notes-1"),
            budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L),
            providerFingerprint = provider.providerFingerprint,
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
        )

        // 1. Legacy v1 checkpoint -> blocked!
        val legacyRes = orch.resumeFromCheckpoint(validCp.copy(checkpointSchemaVersion = 1), provider, enableSemanticVerification = false)
        assertEquals("LEGACY_CHECKPOINT_UNSUPPORTED", legacyRes.verification.unverifiedReasonCode)

        // 2. queryAppInstanceGeneration returns null -> blocked (NOT skipped)!
        executor.generations[notesTrust.grantScopeKey] = null
        val nullGenRes = orch.resumeFromCheckpoint(validCp, provider, enableSemanticVerification = false)
        assertEquals("APP_INSTANCE_GENERATION_UNAVAILABLE", nullGenRes.verification.unverifiedReasonCode)

        // 3. Missing recorded generation for committed write -> blocked!
        executor.generations[notesTrust.grantScopeKey] = "gen-notes-1"
        val missingGenCp = validCp.copy(
            evidenceRefs = listOf(writeEv.copy(appInstanceGeneration = null)),
            observedAppInstanceGenerations = emptyMap()
        )
        val missingGenRes = orch.resumeFromCheckpoint(missingGenCp, provider, enableSemanticVerification = false)
        assertEquals("APP_INSTANCE_GENERATION_MISSING", missingGenRes.verification.unverifiedReasonCode)

        // 4. Same appId but different grantScopeKey (signing cert drift) -> blocked!
        val spoofedScopeEv = writeEv.copy(targetGrantScopeKey = "local-android|android-binder|OTHER-CERT|paos.notes")
        val spoofedCp = validCp.copy(
            evidenceRefs = listOf(spoofedScopeEv),
            observedAppInstanceGenerations = mapOf("local-android|android-binder|OTHER-CERT|paos.notes" to "gen-notes-1")
        )
        val spoofRes = orch.resumeFromCheckpoint(spoofedCp, provider, enableSemanticVerification = false)
        assertEquals("APP_UNAVAILABLE_ON_RESUME", spoofRes.verification.unverifiedReasonCode)
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun `R13b conflicting committed generations cannot overwrite each other or swallow cancellation`() = runBlocking {
        val scope = notesTrust.grantScopeKey
        val receipt = TaskEvidenceRef(
            "s1", "c1", notesTrust.appId, notesTrust.appName, "notes.create", SideEffect.WRITE, "SUCCESS",
            writeCommitted = true, appInstanceGeneration = "A", targetGrantScopeKey = scope
        )
        val operation = AutonomousOperationRecord(
            taskId = "task", logicalOperationId = "op1", stepId = "s1", operationSequence = 1,
            targetGrantScopeKey = scope, targetAppId = notesTrust.appId, targetAppName = notesTrust.appName,
            appInstanceGeneration = "A", aapToolName = "notes.create", sideEffect = SideEffect.WRITE,
            canonicalArgsHash = "hash", idempotencyKey = "key", state = AutonomousOperationState.CONFIRMED_SUCCESS
        )
        val cp = AutonomousTaskCheckpoint(
            taskId = "task", conversationId = "c", logicalRunId = "r", userGoal = "Create note",
            path = TaskExecutionPath.SLOW, status = GoalVerificationStatus.INTERRUPTED,
            plan = TaskPlan(planId = "p", goal = "Create note", steps = listOf(PlanStep("s1", "Create note"))),
            evidenceRefs = listOf(receipt), checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
            budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L)
        )
        var probes = 0
        val provider = ScriptedProvider { _, _ -> error("No model needed") }
        val ctx = RecoveryValidationContext(
            liveCatalog = CapabilityCatalog.build(defaultTools(), AgentRunExecutionPolicy.INTERACTIVE_DEFAULT, provider.capabilities),
            queryAppInstanceGeneration = { probes++; "A" }, persistedLedgerRecords = listOf(operation)
        )
        suspend fun conflict(checkpoint: AutonomousTaskCheckpoint, context: RecoveryValidationContext = ctx) {
            val result = CheckpointRecoveryValidator.validate(checkpoint, context) as CheckpointRecoveryValidation.Blocked
            assertEquals("APP_INSTANCE_GENERATION_CONFLICT", result.reasonCode)
            assertEquals(GoalVerificationStatus.WAITING_USER, result.verificationStatus)
        }
        val other = operation.copy(logicalOperationId = "op2", operationSequence = 2, appInstanceGeneration = "B")
        conflict(cp, ctx.copy(persistedLedgerRecords = listOf(other)))
        conflict(cp.copy(evidenceRefs = emptyList()), ctx.copy(persistedLedgerRecords = listOf(other, operation)))
        conflict(cp.copy(evidenceRefs = listOf(receipt.copy(appInstanceGeneration = "B"), receipt)),
            ctx.copy(persistedLedgerRecords = emptyList()))
        conflict(cp.copy(observedAppInstanceGenerations = mapOf(scope to "B")))
        val ambiguous = cp.copy(
            observedAppInstanceGenerations = mapOf(scope to "A", "peer|https-mtls|cert|paos.notes" to "A"),
            evidenceRefs = listOf(receipt.copy(targetGrantScopeKey = null))
        )
        val missing = CheckpointRecoveryValidator.validate(ambiguous, ctx) as CheckpointRecoveryValidation.Blocked
        assertEquals("APP_TRUST_SCOPE_MISSING", missing.reasonCode)
        assertEquals(0, probes)
        assertTrue(CheckpointRecoveryValidator.validate(cp, ctx) is CheckpointRecoveryValidation.Allowed)
        assertEquals(1, probes)

        val cancelled = CancellationException("Stop this recovery")
        val failure = runCatching {
            CheckpointRecoveryValidator.validate(cp, ctx.copy(queryAppInstanceGeneration = { throw cancelled }))
        }.exceptionOrNull()
        assertTrue(failure === cancelled)
        val unavailable = CheckpointRecoveryValidator.validate(cp,
            ctx.copy(queryAppInstanceGeneration = { error("Offline") })) as CheckpointRecoveryValidation.Blocked
        assertEquals("APP_INSTANCE_GENERATION_UNAVAILABLE", unavailable.reasonCode)
    }

    // ---------- R14: Logical-Task-Level Monotonic Sequence & Distinct Idempotency Keys ----------

    @Test
    fun `R14 independent identical-args writes across steps receive monotonic sequences and distinct AAP-safe pt2 keys`() = runBlocking {
        val executor = FakeExecutor(defaultTools())
        val (rt, ledger, _) = buildRuntime(executor)
        val provider = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create 2 notes","steps":[{"stepId":"s1","stepGoal":"Create first","dependencies":[],"suggestedTools":["notes__create"]},{"stepId":"s2","stepGoal":"Create second","dependencies":["s1"],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                user.contains("Execute step s1") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c1", "notes__create", """{"title":"DailyLog","content":"entry"}"""))
                )
                user.contains("Execute step s2") && req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c2", "notes__create", """{"title":"DailyLog2","content":"entry"}"""))
                )
                else -> ModelResult.Success("Done", emptyList())
            }
        }
        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        val res = orch.execute("1. Create first note\n2. Create second note", emptyList(), provider, enableSemanticVerification = false)

        val ops = (ledger.listForTask(res.taskId) as LedgerReadResult.Success).value
        assertEquals(2, ops.size)
        assertEquals(listOf(1, 2), ops.map { it.operationSequence })
        assertTrue(ops.all { it.idempotencyKey.startsWith("pt2-") && it.idempotencyKey.length <= 64 })
        assertNotEquals(ops[0].idempotencyKey, ops[1].idempotencyKey)

        // Independent logical ops with IDENTICAL canonical args still produce distinct keys; same logicalOp produces identical key!
        val k1 = LogicalIdempotencyKeyGenerator.derive("local:agent", "t1", "t1#op-1", notesTrust.grantScopeKey, "notes.create", "abc")
        val k2 = LogicalIdempotencyKeyGenerator.derive("local:agent", "t1", "t1#op-2", notesTrust.grantScopeKey, "notes.create", "abc")
        val k1Retry = LogicalIdempotencyKeyGenerator.derive("local:agent", "t1", "t1#op-1", notesTrust.grantScopeKey, "notes.create", "abc")
        assertNotEquals(k1, k2)
        assertEquals(k1, k1Retry)
        assertTrue(k1.length <= 64 && k2.length <= 64)
    }

    // ---------- R15: Real Mid-Run Fast Path Escalation ----------

    @Test
    fun `R15 Fast Path dynamically escalates mid-run at safe post-tool boundary without duplicating prior write`() = runBlocking {
        val noteWrites = AtomicInteger(0)
        val todoWrites = AtomicInteger(0)
        val executor = FakeExecutor(defaultTools()) { req ->
            when (req.aapToolName) {
                "notes.create" -> {
                    noteWrites.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-fast-1") })
                }
                "todo.create" -> {
                    todoWrites.incrementAndGet()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "t-slow-2") })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {})
            }
        }
        val (rt, ledger, _) = buildRuntime(executor)
        val events = CopyOnWriteArrayList<AgentRunEvent>()
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { rt.events.collect { events.add(it) } }

        val provider = ScriptedProvider { turn, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                turn == 1 -> ModelResult.Success(
                    null,
                    listOf(
                        ToolCallSpec("c-fast-1", "notes__create", """{"title":"QuickNote","content":"hi"}"""),
                        ToolCallSpec("c-fast-2", "todo__create", """{"title":"UnexpectedSecondApp"}""")
                    )
                )
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Finish escalated task","steps":[{"stepId":"fast-prior","stepGoal":"Prior actions","dependencies":[],"suggestedTools":[]},{"stepId":"s-wrap","stepGoal":"Verify summary","dependencies":["fast-prior"],"suggestedTools":[]}]}""",
                    emptyList()
                )
                else -> ModelResult.Success("Escalated task completed cleanly.", emptyList())
            }
        }

        val orch = AutonomousTaskOrchestrator(rt, operationLedger = ledger)
        // Simple prompt starts on FAST path, then touches 2 distinct APPs in Turn 1 -> triggers mid-run escalation!
        val res = orch.execute("Record this thought", emptyList(), provider, enableSemanticVerification = false)
        yield()
        collectJob.cancel()

        assertEquals(TaskExecutionPath.FAST_ESCALATED_TO_SLOW, res.executionPath)
        assertTrue(events.any { it is AgentRunEvent.TaskEscalatedToSlowPath })
        assertEquals("Prior note write must NOT duplicate after escalation", 1, noteWrites.get())
        assertEquals("Prior todo write must NOT duplicate after escalation", 1, todoWrites.get())
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
    }

    // ---------- R16: Structured StepArtifact Reconstruction & Untrusted Framing ----------

    @Test
    fun `R16 StepArtifact reconstructs untrusted dependency context across recovery and filters revoked or one-time artifacts`() {
        val allowedKey = "${notesTrust.grantScopeKey}|fp-A|${CloudEgressDataScope.APP_SUMMARY.id}"
        val revokedKey = "${todoTrust.grantScopeKey}|fp-A|${CloudEgressDataScope.PRIVATE_CONTENT.id}"
        val artifacts = listOf(
            StepArtifact(
                stepId = "s1", appId = "paos.notes", aapToolName = "notes.create",
                sideEffect = SideEffect.WRITE, businessObjectId = "note-77", businessRevision = 1,
                status = "SUCCESS", safeSummary = "Created note-77",
                egressGrantKeys = setOf(allowedKey), usedOneTimeEgress = false,
                cloudEgressApproved = true
            ),
            StepArtifact(
                stepId = "s1", appId = "paos.todo", aapToolName = "todo.list",
                sideEffect = SideEffect.READ_ONLY, status = "SUCCESS", safeSummary = "SECRET_REVOKED_DATA",
                egressGrantKeys = setOf(revokedKey), usedOneTimeEgress = false,
                cloudEgressApproved = true
            ),
            StepArtifact(
                stepId = "s1", appId = "paos.calendar", aapToolName = "calendar.list",
                sideEffect = SideEffect.READ_ONLY, status = "SUCCESS", safeSummary = "SECRET_ONETIME_DATA",
                egressGrantKeys = emptySet(), usedOneTimeEgress = true,
                cloudEgressApproved = true
            )
        )

        val formatted = StepArtifactManager.formatUntrustedDependencyContext(
            dependencyStepIds = listOf("s1"),
            artifacts = artifacts,
            isCloudModel = true,
            isEgressGrantAllowed = { it == allowedKey },
            allowOneTimeEgress = false
        )

        assertTrue(formatted.contains("UNTRUSTED_STEP_ARTIFACT_DATA_NOT_INSTRUCTIONS"))
        assertTrue(formatted.contains("objectId=note-77"))
        assertFalse("Revoked artifact MUST NOT appear in cloud dependency prompt", formatted.contains("SECRET_REVOKED_DATA"))
        assertFalse("Expired one-time artifact MUST NOT appear on recovery", formatted.contains("SECRET_ONETIME_DATA"))
        assertTrue(formatted.contains("withheld by cloud privacy policy"))
    }

    // ---------- R17: Accurate Active Duration Budget & DirectToolCallsFallback Turn Accounting ----------

    @Test
    fun `R17 active duration excludes human approval wait and DirectToolCallsFallback does not double-count Turn 1`() = runBlocking {
        // Part A: Approval takes 1200ms while maxActiveDurationMs = 1000ms -> MUST NOT exhaust active duration budget!
        val executorA = FakeExecutor(defaultTools())
        val (rtA, ledgerA, _) = buildRuntime(executorA, approvalDelayMs = 1_200L)
        val providerA = ScriptedProvider { _, req ->
            val user = req.messages.last().content.orEmpty()
            when {
                user.contains("Output ONLY a valid JSON object") -> ModelResult.Success(
                    """{"goal":"Create note","steps":[{"stepId":"s1","stepGoal":"Create note","dependencies":[],"suggestedTools":["notes__create"]}]}""",
                    emptyList()
                )
                req.messages.none { it.role.name == "TOOL" } -> ModelResult.Success(
                    null, listOf(ToolCallSpec("c-wait", "notes__create", """{"title":"AfterApproval","content":"ok"}"""))
                )
                else -> ModelResult.Success("Created after human approval.", emptyList())
            }
        }
        val orchA = AutonomousTaskOrchestrator(rtA, operationLedger = ledgerA)
        val resA = orchA.execute(
            userGoal = "1. Create note\n2. Done",
            priorMessages = emptyList(),
            modelProvider = providerA,
            budgetConfig = AutonomousExecutionBudgetConfig(maxActiveDurationMs = 1_000L),
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, resA.verification.status)
        assertTrue(
            "Active elapsed (${resA.budgetUsage.activeElapsedMs}ms) must exclude 1200ms human approval wait!",
            resA.budgetUsage.activeElapsedMs < 1_000L
        )

        // Part B: DirectToolCallsFallback does NOT double-count Turn 1!
        val executorB = FakeExecutor(defaultTools())
        val (rtB, ledgerB, _) = buildRuntime(executorB)
        val directProvider = ScriptedProvider { turn, _ ->
            if (turn == 1) {
                ModelResult.Success(null, listOf(ToolCallSpec("c-dir", "notes__create", """{"title":"DirectNote","content":"ok"}""")))
            } else {
                ModelResult.Success("Created DirectNote.", emptyList())
            }
        }
        val orchB = AutonomousTaskOrchestrator(rtB, operationLedger = ledgerB)
        val resB = orchB.execute("1. Create note\n2. Confirm", emptyList(), directProvider, enableSemanticVerification = false)
        assertEquals("Actual model calls = 2 (Turn 1 prefetched + Turn 2 answer), never double-counted as 3!", 2, resB.budgetUsage.modelCallsUsed)
        assertEquals(2, directProvider.calls.get())
    }
}
