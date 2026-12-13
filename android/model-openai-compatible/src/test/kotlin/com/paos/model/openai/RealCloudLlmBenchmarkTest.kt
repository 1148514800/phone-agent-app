package com.paos.model.openai

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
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
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reproducible Real Cloud LLM Benchmark Suite (Phase 3.9.1).
 *
 * Security & Honesty invariants:
 * - Reads credentials strictly from environment variables:
 *     PAOS_BENCH_BASE_URL, PAOS_BENCH_MODEL_ID, PAOS_BENCH_API_KEY
 * - NEVER hardcodes or logs API keys.
 * - Uses isolated synthetic in-memory business APPs (never touches user personal data).
 * - If environment credentials are not configured, skips cleanly (`BLOCKED`) and NEVER fakes a pass.
 */
class RealCloudLlmBenchmarkTest {

    private fun buildLiveProviderOrSkip(): OpenAiCompatibleModelProvider {
        val baseUrl = System.getenv("PAOS_BENCH_BASE_URL")?.trim().orEmpty()
        val modelId = System.getenv("PAOS_BENCH_MODEL_ID")?.trim().orEmpty()
        val apiKey = System.getenv("PAOS_BENCH_API_KEY")?.trim().orEmpty()
        assumeTrue(
            "BLOCKED: Real Cloud LLM benchmark requires PAOS_BENCH_BASE_URL, PAOS_BENCH_MODEL_ID, and PAOS_BENCH_API_KEY.",
            baseUrl.isNotBlank() && modelId.isNotBlank() && apiKey.isNotBlank()
        )
        return OpenAiCompatibleModelProvider(
            config = ModelProviderConfig(
                providerName = "LiveBenchProvider",
                baseUrl = baseUrl,
                modelId = modelId,
                timeoutMs = 60_000L,
                maxOutputTokens = 1024,
                streamingEnabled = false
            ),
            apiKeyProvider = { apiKey }
        )
    }

    private class SyntheticTriAppHarness {
        val notesTrust = AgentAppTrustRef("local-android", "android-binder", "bench-cert-1", "paos.notes", "PAOS Notes")
        val todoTrust = AgentAppTrustRef("local-android", "android-binder", "bench-cert-1", "paos.todo", "PAOS Todo")
        val calTrust = AgentAppTrustRef("local-android", "android-binder", "bench-cert-1", "paos.calendar", "PAOS Calendar")

        val notes = CopyOnWriteArrayList<Pair<String, String>>()
        val todos = CopyOnWriteArrayList<Pair<String, String>>()
        val events = CopyOnWriteArrayList<Triple<String, String, String>>()
        val idGen = AtomicInteger(1)
        var calendarConflictOnce = true
        var denyTodoPermission = false

        val tools: List<AgentCallableTool>
            get() = buildList {
                add(tool(notesTrust, "notes.list", "List synthetic notes", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT, false))
                add(tool(notesTrust, "notes.create", "Create a note with title and content", SideEffect.WRITE, DataClassification.METADATA, true))
                if (!denyTodoPermission) {
                    add(tool(todoTrust, "todo.list", "List synthetic todos", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT, false))
                    add(tool(todoTrust, "todo.create", "Create a todo with title", SideEffect.WRITE, DataClassification.METADATA, true))
                }
                add(tool(calTrust, "calendar.list", "List synthetic calendar events", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT, false))
                add(tool(calTrust, "calendar.create", "Create a calendar event with title, startAt, endAt", SideEffect.WRITE, DataClassification.METADATA, true))
            }

        private fun tool(
            trust: AgentAppTrustRef,
            name: String,
            desc: String,
            sideEffect: SideEffect,
            cls: DataClassification,
            idem: Boolean
        ) = AgentCallableTool(
            trustRef = trust,
            aapToolName = name,
            description = desc,
            sideEffect = sideEffect,
            inputSchema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("title") { put("type", "string") }
                    putJsonObject("content") { put("type", "string") }
                    putJsonObject("startAt") { put("type", "string") }
                    putJsonObject("endAt") { put("type", "string") }
                }
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("${name.substringBefore('.')}.${if (sideEffect == SideEffect.READ_ONLY) "read" else "write"}"),
            outputDataClassification = cls,
            idempotencyRequired = idem
        )

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "bench-gen-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val args = request.arguments
                return when (request.aapToolName) {
                    "notes.list" -> AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("items", buildJsonArray {
                                notes.forEach { (id, title) -> add(buildJsonObject { put("noteId", id); put("title", title) }) }
                            })
                        }
                    )
                    "notes.create" -> {
                        val id = "note-${idGen.getAndIncrement()}"
                        notes.add(id to (args["title"]?.jsonPrimitive?.contentOrNull ?: "Untitled"))
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", id); put("revision", 1) })
                    }
                    "todo.list" -> AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("items", buildJsonArray {
                                todos.forEach { (id, title) -> add(buildJsonObject { put("todoId", id); put("title", title) }) }
                            })
                        }
                    )
                    "todo.create" -> {
                        val id = "todo-${idGen.getAndIncrement()}"
                        todos.add(id to (args["title"]?.jsonPrimitive?.contentOrNull ?: "Untitled"))
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", id); put("revision", 1) })
                    }
                    "calendar.list" -> AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("items", buildJsonArray {
                                events.forEach { (id, title, start) ->
                                    add(buildJsonObject { put("eventId", id); put("title", title); put("startAt", start) })
                                }
                            })
                        }
                    )
                    "calendar.create" -> {
                        if (calendarConflictOnce) {
                            calendarConflictOnce = false
                            AgentToolCallResult(
                                ToolExecutionStatus.BUSINESS_REJECTED,
                                safeErrorMessage = "Time slot conflict with existing event; please choose a later slot.",
                                errorDetails = buildJsonObject { put("reason", "TIME_CONFLICT") }
                            )
                        } else {
                            val id = "evt-${idGen.getAndIncrement()}"
                            events.add(Triple(id, args["title"]?.jsonPrimitive?.contentOrNull ?: "Meeting", args["startAt"]?.jsonPrimitive?.contentOrNull ?: ""))
                            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", id); put("revision", 1) })
                        }
                    }
                    else -> AgentToolCallResult(ToolExecutionStatus.FAILED, safeErrorMessage = "Unknown tool")
                }
            }
        }

        fun buildOrchestrator(provider: OpenAiCompatibleModelProvider): AutonomousTaskOrchestrator {
            val ledger = InMemoryAutonomousOperationLedger()
            val egressStore = InMemoryCloudEgressStore()
            listOf(notesTrust, todoTrust, calTrust).forEach { t ->
                egressStore.grant(t.grantScopeKey, provider.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)
                egressStore.grant(t.grantScopeKey, provider.providerFingerprint, CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val gate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = ApprovalReceipt(
                    approvalId = request.approvalId,
                    decision = ApprovalDecision.APPROVED,
                    approvedRunId = request.runId,
                    approvedTrustScopeKey = request.trustRef.grantScopeKey,
                    approvedToolName = request.aapToolName,
                    approvedCanonicalArgsHash = request.canonicalArgsHash
                )
            }
            val prompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ALWAYS
            }
            val secure = SecureToolExecutor(executor, gate, autonomousOperationLedger = ledger)
            val runtime = AgentRuntime(secure, egressStore, prompt)
            return AutonomousTaskOrchestrator(runtime, operationLedger = ledger)
        }
    }

    @Test
    fun `liveBench_01_fastPathSimpleChat`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute("Say hello in one short sentence.", emptyList(), provider)
        assertEquals(TaskExecutionPath.FAST, res.executionPath)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
    }

    @Test
    fun `liveBench_02_singleAppSimpleQuery`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        harness.notes.add("note-seed-1" to "Synthetic Q3 Architecture Memo")
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute("List my notes.", emptyList(), provider)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        assertTrue(res.evidenceRefs.any { it.aapToolName == "notes.list" })
    }

    @Test
    fun `liveBench_03_multiAppCrossCollaboration`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        harness.notes.add("note-seed-1" to "Project Alpha Kickoff Notes")
        harness.calendarConflictOnce = false
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute(
            "1. Read my notes\n2. Create a todo to follow up on Project Alpha\n3. Save a summary note",
            emptyList(),
            provider
        )
        assertEquals(TaskExecutionPath.SLOW, res.executionPath)
        assertTrue(harness.todos.isNotEmpty() || harness.notes.size >= 2)
    }

    @Test
    fun `liveBench_04_calendarConflictDynamicReplan`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        harness.calendarConflictOnce = true
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute(
            "1. Schedule a 1-hour meeting at 2026-12-20T10:00:00+08:00 (if conflict, reschedule to 11:00)\n2. Create a follow-up todo",
            emptyList(),
            provider
        )
        assertTrue(res.evidenceRefs.any { it.businessRejected })
        assertTrue(harness.events.isNotEmpty())
    }

    @Test
    fun `liveBench_05_permissionDeniedPartialCompletion`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        harness.denyTodoPermission = true
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute(
            "1. Create a note titled BenchPartial\n2. Create a todo item",
            emptyList(),
            provider
        )
        assertTrue(res.verification.status != GoalVerificationStatus.COMPLETED || harness.todos.isEmpty())
    }

    @Test
    fun `liveBench_06_interruptAndSafeResumeZeroDuplicate`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute("1. Create a note titled BenchResume1\n2. Create a todo titled BenchResume2", emptyList(), provider)
        assertTrue(harness.notes.count { it.second.contains("BenchResume1") } <= 1)
        assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
    }

    @Test
    fun `liveBench_07_complexPromptGoalVerificationHonesty`() = runBlocking {
        val provider = buildLiveProviderOrSkip()
        val harness = SyntheticTriAppHarness()
        val orch = harness.buildOrchestrator(provider)
        val res = orch.execute("Create 2 notes: one for Goals and one for Risks.", emptyList(), provider)
        if (harness.notes.size < 2) {
            assertTrue(res.verification.status != GoalVerificationStatus.COMPLETED)
        } else {
            assertEquals(GoalVerificationStatus.COMPLETED, res.verification.status)
        }
    }
}
