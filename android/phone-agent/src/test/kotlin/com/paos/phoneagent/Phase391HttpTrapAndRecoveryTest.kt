package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.BudgetUsageSnapshot
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStep
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.agent.core.autonomous.TaskPlan
import com.paos.memory.InMemoryMemoryRepository
import com.paos.memory.MemoryCategory
import com.paos.memory.MemoryEntry
import com.paos.memory.MemoryLifecycleManager
import com.paos.memory.MemorySourceType
import com.paos.memory.MemoryStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSecretStore
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSharedPreferences
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.SessionNoticeCode
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.9.1 Real Loopback HTTP Trap & Session Controller Security Closure Tests (R18–R20).
 *
 * Uses REAL loopback ServerSocket HTTP Trap + real `OpenAiCompatibleModelProvider` +
 * real `AgentSessionController` to assert ZERO unauthorized HTTP requests and honest verification status propagation.
 */
class Phase391HttpTrapAndRecoveryTest {

    private class HttpTrapServer(
        private val responder: (Int, String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${server.localPort}/v1"
        val requestCount = AtomicInteger(0)
        val capturedBodies = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)

        private val thread = Thread {
            while (running.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val r = reader.read(buf, read, contentLength - read)
                        if (r <= 0) break
                        read += r
                    }
                    val body = String(buf, 0, read)
                    val n = requestCount.incrementAndGet()
                    capturedBodies.add(body)
                    val (code, resp) = responder(n, body)
                    val respBytes = resp.toByteArray(Charsets.UTF_8)
                    val header = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(header.toByteArray(Charsets.UTF_8))
                    out.write(respBytes)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(500) }
        }
    }

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-notes-1", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-todo-1", "paos.todo", "PAOS Todo")

    private fun testTools(): List<AgentCallableTool> = listOf(
        AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.list",
            description = "List notes",
            sideEffect = SideEffect.READ_ONLY,
            inputSchema = buildJsonObject { put("type", "object"); putJsonObject("properties") {} },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.read"),
            outputDataClassification = DataClassification.PRIVATE_CONTENT,
            idempotencyRequired = false
        ),
        AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.create",
            description = "Create note",
            sideEffect = SideEffect.WRITE,
            inputSchema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("title") { put("type", "string") } }
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("notes.write"),
            outputDataClassification = DataClassification.METADATA,
            idempotencyRequired = true
        ),
        AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.create",
            description = "Create todo",
            sideEffect = SideEffect.WRITE,
            inputSchema = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("title") { put("type", "string") } }
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.write"),
            outputDataClassification = DataClassification.METADATA,
            idempotencyRequired = true
        )
    )

    private fun fakeExecutor(
        onExec: (AgentToolCallRequest) -> AgentToolCallResult = {
            AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("id", "obj-1"); put("revision", 1) })
        }
    ): AgentToolExecutor = object : AgentToolExecutor {
        override suspend fun listAuthorizedTools(): List<AgentCallableTool> = testTools()
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-${trustRef.appId}-1"
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = onExec(request)
    }

    private suspend fun waitForCompletion(controller: AgentSessionController, timeoutMs: Long = 8_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = controller.runStatus.value.state
            val streaming = controller.messages.value.any { it.isStreaming }
            if (controller.lastAutonomousResult.value != null && !streaming &&
                st != RunState.THINKING && st != RunState.EXECUTING_TOOL
            ) {
                return
            }
            delay(25L)
        }
    }

    // ---------- R18: Real HTTP Trap — Switching Cloud Provider A -> Provider B Blocks Resume with 0 HTTP Hits ----------

    @Test
    fun `R18 real HTTP trap proves Provider B receives zero requests when resuming Provider A checkpoint`() = runBlocking {
        val trapProviderB = HttpTrapServer { _, _ ->
            200 to """{"id":"leak","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"LEAKED"}}]}"""
        }
        trapProviderB.use { trap ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val configStore = ModelConfigStore(
                context = null,
                secretStore = FakeSecretStore(),
                routingPolicy = policy,
                prefsOverride = FakeSharedPreferences()
            )
            val egressStore = InMemoryCloudEgressStore()
            val coordinator = SharedUiInteractionCoordinator()
            val secure = SecureToolExecutor(fakeExecutor(), coordinator)

            val cfgB = ModelProviderConfig(
                providerName = "ProviderB",
                baseUrl = trap.baseUrl,
                modelId = "model-b",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            configStore.saveConfig(cfgB, "sk-trap-provider-b-12345").getOrThrow()

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            val checkpointFromProviderA = AutonomousTaskCheckpoint(
                taskId = "task-r18-cross-provider",
                conversationId = "conv-r18",
                logicalRunId = "auto-prov-a",
                userGoal = "Summarize SECRET_PROVIDER_A_GOAL and create todo",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    planId = "plan-r18",
                    goal = "Summarize SECRET_PROVIDER_A_GOAL and create todo",
                    steps = listOf(
                        PlanStep("s1", "Read notes", status = PlanStepStatus.COMPLETED, summary = "SECRET_PROVIDER_A_SUMMARY"),
                        PlanStep("s2", "Create todo", dependencies = listOf("s1"), status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create"))
                    )
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                budgetUsage = BudgetUsageSnapshot(20, 1, 30, 1, 50, 0, 3, 100L, 300_000L),
                providerFingerprint = "fp-original-provider-A",
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
            )

            controller.resumeRecoverableCheckpoint(checkpointFromProviderA)
            controller.awaitActiveRunForTests()

            assertEquals("Provider B trap server MUST receive ZERO HTTP requests!", 0, trap.requestCount.get())
            assertEquals("PROVIDER_MISMATCH_BLOCKS_RESUME", controller.lastAutonomousResult.value?.verification?.unverifiedReasonCode)
            assertEquals(SessionNoticeCode.CHECKPOINT_RESUME_BLOCKED, controller.lastErrorNotice.value?.code)
        }
    }

    // ---------- R19: Real HTTP Trap — Mid-task Egress Revocation Before Semantic Verification & Revoked Memory Before Resume ----------

    @Test
    fun `R19 real HTTP trap blocks cloud egress revocation before semantic verification and blocks modified memory on resume with zero HTTP leaks`() = runBlocking {
        val egressStore = InMemoryCloudEgressStore()
        var revokeOnToolComplete = false
        var activeFp = ""
        val trap = HttpTrapServer { _, body ->
            when {
                body.contains("Output ONLY a valid JSON object") -> 200 to """
                    {"id":"r19-plan","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"Read notes then verify\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"Read notes\",\"dependencies\":[],\"suggestedTools\":[\"notes__list\"]}]}"}}]}
                """.trimIndent()
                body.contains("Execute step s1") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"r19-s1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c-r19","type":"function","function":{"name":"notes__list","arguments":"{}"}}]}}]}
                """.trimIndent()
                body.contains("strict goal verifier") -> 200 to """
                    {"id":"r19-ver","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"ok\"}"}}]}
                """.trimIndent()
                else -> {
                    // Right as step s1 produces its final answer, revoke cloud egress for Notes BEFORE semantic verification runs!
                    if (revokeOnToolComplete) {
                        egressStore.revoke(notesTrust.grantScopeKey, activeFp, CloudEgressDataScope.PRIVATE_CONTENT)
                    }
                    200 to """{"id":"r19-done","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Read notes ok"}}]}"""
                }
            }
        }
        trap.use { server ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val configStore = ModelConfigStore(
                context = null,
                secretStore = FakeSecretStore(),
                routingPolicy = policy,
                prefsOverride = FakeSharedPreferences()
            )
            val coordinator = SharedUiInteractionCoordinator()
            val secure = SecureToolExecutor(fakeExecutor(), coordinator)

            val cfg = ModelProviderConfig(
                providerName = "TrapR19",
                baseUrl = server.baseUrl,
                modelId = "mock-r19",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            configStore.saveConfig(cfg, "sk-trap-r19-secret").getOrThrow()
            activeFp = cfg.computeFingerprint()
            egressStore.grant(notesTrust.grantScopeKey, activeFp, CloudEgressDataScope.PRIVATE_CONTENT)
            revokeOnToolComplete = true

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            controller.sendMessage("1. Read notes\n2. Summarize")
            controller.awaitActiveRunForTests()

            assertFalse(
                "Semantic verifier HTTP request MUST be blocked after cloud egress revocation!",
                server.capturedBodies.any { it.contains("strict goal verifier") }
            )
            val ver = controller.lastAutonomousResult.value?.verification
            assertNotNull(ver)
            assertEquals(GoalVerificationStatus.CANCELLED, ver!!.status)
            assertEquals("POLICY_REVOKED", ver.unverifiedReasonCode)

            // Part B: Modified memory revision blocks checkpoint resume with ZERO HTTP requests!
            val callsBeforeMemResume = server.requestCount.get()
            val memRepo = InMemoryMemoryRepository()
            val memManager = MemoryLifecycleManager(memRepo)
            val now = System.currentTimeMillis()
            memRepo.saveNew(
                MemoryEntry(
                    memoryId = "mem-r19",
                    category = MemoryCategory.PREFERENCE,
                    subject = "Schedule pref",
                    content = "Updated preference r2",
                    sourceType = MemorySourceType.USER_MANUAL,
                    dataClassification = DataClassification.PRIVATE_CONTENT,
                    status = MemoryStatus.ACTIVE,
                    revision = 2, // Checkpoint relied on r1!
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now
                )
            )
            val memController = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                memoryManager = memManager,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )
            val memCp = AutonomousTaskCheckpoint(
                taskId = "task-r19-mem",
                conversationId = "conv-r19-mem",
                logicalRunId = "auto-mem-1",
                userGoal = "Create todo using memory",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    planId = "p-mem",
                    goal = "Create todo using memory",
                    steps = listOf(PlanStep("s1", "Create todo", status = PlanStepStatus.PENDING, suggestedTools = listOf("todo__create")))
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                budgetUsage = BudgetUsageSnapshot(20, 1, 30, 0, 50, 0, 3, 50L, 300_000L),
                providerFingerprint = activeFp,
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
                memoryProvenanceTokens = setOf("mem-r19:r1")
            )
            memController.resumeRecoverableCheckpoint(memCp)
            memController.awaitActiveRunForTests()

            assertEquals("Modified memory revision MUST block resume with ZERO HTTP calls!", callsBeforeMemResume, server.requestCount.get())
            assertEquals("MEMORY_AUTH_REVOKED", memController.lastAutonomousResult.value?.verification?.unverifiedReasonCode)
        }
    }

    // ---------- R20: Real HTTP Trap — Honest UNVERIFIED Status Propagation & Fast Path Hallucination Rejection ----------

    @Test
    fun `R20 Fast Path external write hallucination without real tool write reports UNVERIFIED honestly`() = runBlocking {
        val trap = HttpTrapServer { _, _ ->
            // Model hallucinates "I created your note!" WITHOUT calling notes.create!
            200 to """{"id":"r20-halluc","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done! I created your note successfully."}}]}"""
        }
        trap.use { server ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val configStore = ModelConfigStore(
                context = null,
                secretStore = FakeSecretStore(),
                routingPolicy = policy,
                prefsOverride = FakeSharedPreferences()
            )
            val egressStore = InMemoryCloudEgressStore()
            val coordinator = SharedUiInteractionCoordinator()
            val secure = SecureToolExecutor(fakeExecutor(), coordinator)

            val cfg = ModelProviderConfig(
                providerName = "TrapR20",
                baseUrl = server.baseUrl,
                modelId = "mock-r20",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            configStore.saveConfig(cfg, "sk-trap-r20-secret").getOrThrow()

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            controller.sendMessage("Create a note titled HallucinationCheck")
            controller.awaitActiveRunForTests()

            val res = controller.lastAutonomousResult.value
            assertNotNull(res)
            assertEquals(TaskExecutionPath.FAST, res!!.executionPath)
            assertEquals(
                "Hallucinated write with zero tool calls MUST be reported as UNVERIFIED, never COMPLETED!",
                GoalVerificationStatus.UNVERIFIED,
                res.verification.status
            )
            assertEquals("REQUIRED_WRITE_NOT_EXECUTED", res.verification.unverifiedReasonCode)
            assertEquals(GoalVerificationStatus.UNVERIFIED.name, res.runResult.verificationStatus)
        }
    }
}
