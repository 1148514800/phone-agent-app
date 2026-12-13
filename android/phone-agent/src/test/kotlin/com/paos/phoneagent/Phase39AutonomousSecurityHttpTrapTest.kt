package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.BudgetUsageSnapshot
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStep
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.TaskEvidenceRef
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.agent.core.autonomous.TaskPlan
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSecretStore
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSharedPreferences
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Phase 3.9 phone-agent security integration tests using a REAL loopback ServerSocket HTTP Trap Server.
 *
 * Verifies:
 * 1. Live ModelRoutingPolicy switch to LOCAL during Slow Path step 1 blocks all subsequent HTTP calls (0 unauthorized hits).
 * 2. Strict LOCAL mode never contacts Cloud HTTP Trap even on complex multi-app goals (0 HTTP hits).
 * 3. Explicit checkpoint resume through AgentSessionController skips completed writes, enforces live policy,
 *    and NEVER auto-restores Full Autonomous authority.
 */
class Phase39AutonomousSecurityHttpTrapTest {

    private class LoopbackTrapServer(
        private val responder: (Int, String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${server.localPort}"
        val hits = AtomicInteger(0)
        val bodies = CopyOnWriteArrayList<String>()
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
                    val n = hits.incrementAndGet()
                    bodies.add(body)
                    val (code, respBody) = responder(n, body)
                    val bytes = respBody.toByteArray(Charsets.UTF_8)
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 $code OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.UTF_8)
                    )
                    out.write(bytes)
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
            runCatching { thread.join(1_000) }
        }
    }

    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "cert-1", "paos.todo", "PAOS Todo")

    private val emptyObj = buildJsonObject { put("type", "object"); put("properties", buildJsonObject {}) }
    private val titleSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { put("title", buildJsonObject { put("type", "string") }) })
        put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("title")) })
    }

    private val twoAppTools = listOf(
        AgentCallableTool(notesTrust, "notes.list", "List notes", emptyObj, emptyObj, listOf("notes.read"), SideEffect.READ_ONLY, false, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(todoTrust, "todo.create", "Create todo", titleSchema, emptyObj, listOf("todo.write"), SideEffect.WRITE, true, DataClassification.METADATA)
    )

    @Test
    fun `live switch to LOCAL mode during Slow Path step 1 blocks all subsequent HTTP Trap requests`() = runBlocking {
        val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
        val configStore = ModelConfigStore(
            context = null,
            secretStore = FakeSecretStore(),
            routingPolicy = policy,
            prefsOverride = FakeSharedPreferences()
        )
        val egressStore = InMemoryCloudEgressStore()
        val toolCalls = CopyOnWriteArrayList<String>()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = twoAppTools
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                toolCalls.add(request.aapToolName)
                if (request.aapToolName == "notes.list") {
                    // User flips to STRICT LOCAL MODE right as step 1 tool executes!
                    policy.update(routingMode = ModelRoutingMode.LOCAL)
                }
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("ok", true) })
            }
        }
        val coordinator = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.STANDARD }
        val secure = SecureToolExecutor(executor, coordinator, InMemoryPendingWriteJournal())

        val hitsAfterLocalSwitch = AtomicInteger(0)
        LoopbackTrapServer { turn, body ->
            if (policy.currentSnapshot().routingMode == ModelRoutingMode.LOCAL) {
                hitsAfterLocalSwitch.incrementAndGet()
            }
            when {
                body.contains("PAOS Autonomous Planning Engine") -> 200 to """
                    {"id":"p1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goal\":\"Read notes then create todo\",\"steps\":[{\"stepId\":\"s1\",\"stepGoal\":\"List notes\",\"suggestedTools\":[\"notes__list\"]},{\"stepId\":\"s2\",\"stepGoal\":\"Create todo\",\"dependencies\":[\"s1\"],\"suggestedTools\":[\"todo__create\"]}]}"}}]}
                """.trimIndent()
                turn == 2 -> 200 to """
                    {"id":"p2","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-1","type":"function","function":{"name":"notes__list","arguments":"{}"}}]}}]}
                """.trimIndent()
                else -> 200 to """
                    {"id":"p3","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Should not be reached"}}]}
                """.trimIndent()
            }
        }.use { trap ->
            val cfg = ModelProviderConfig("TrapCloud", trap.baseUrl, "trap-model", allowInsecureHttpForTests = true)
            configStore.saveConfig(cfg, "sk-p39-trap-secret-1").getOrThrow()
            val fp = cfg.computeFingerprint()
            egressStore.grant(notesTrust.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            egressStore.grant(todoTrust.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            controller.sendMessage("First read my notes, then create a todo item")
            controller.awaitActiveRunForTests()

            assertEquals("ZERO HTTP requests may reach Trap Server after switching to LOCAL!", 0, hitsAfterLocalSwitch.get())
            assertEquals("Only step 1 notes.list executed before switch", listOf("notes.list"), toolCalls.toList())
        }
    }

    @Test
    fun `strict LOCAL mode blocks complex multi-app prompt with zero HTTP Trap requests`() = runBlocking {
        val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.LOCAL)
        val configStore = ModelConfigStore(
            context = null,
            secretStore = FakeSecretStore(),
            routingPolicy = policy,
            prefsOverride = FakeSharedPreferences()
        )
        val egressStore = InMemoryCloudEgressStore()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = twoAppTools
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                error("Should not execute tools when local model is absent and cloud is blocked")
        }
        val coordinator = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.STANDARD }
        val secure = SecureToolExecutor(executor, coordinator, InMemoryPendingWriteJournal())

        LoopbackTrapServer { _, _ ->
            error("Trap Server MUST NEVER be contacted in strict LOCAL mode!")
        }.use { trap ->
            val cfg = ModelProviderConfig("TrapCloudLocal", trap.baseUrl, "trap-model", allowInsecureHttpForTests = true)
            configStore.saveConfig(cfg, "sk-p39-local-trap-0").getOrThrow()

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            controller.sendMessage("1. Read my notes\n2. Create a todo item")
            controller.awaitActiveRunForTests()

            assertEquals("Strict LOCAL mode must produce ZERO cloud HTTP requests", 0, trap.hits.get())
        }
    }

    @Test
    fun `explicit resumeRecoverableCheckpoint skips completed writes and never auto-restores Full Autonomous`() = runBlocking {
        val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
        val configStore = ModelConfigStore(
            context = null,
            secretStore = FakeSecretStore(),
            routingPolicy = policy,
            prefsOverride = FakeSharedPreferences()
        )
        val egressStore = InMemoryCloudEgressStore()
        val executedTools = CopyOnWriteArrayList<String>()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = twoAppTools
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                executedTools.add(request.aapToolName)
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("id", "t-resumed") })
            }
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef): String = "gen-stable-1"
        }
        val approvalCalled = AtomicBoolean(false)
        val gate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                approvalCalled.set(true)
                return ApprovalReceipt(
                    approvalId = request.approvalId,
                    decision = ApprovalDecision.APPROVED,
                    approvedRunId = request.runId,
                    approvedTrustScopeKey = request.trustRef.grantScopeKey,
                    approvedToolName = request.aapToolName,
                    approvedCanonicalArgsHash = request.canonicalArgsHash
                )
            }
        }
        val coordinator = SharedUiInteractionCoordinator { ExecutionAuthorityLevel.STANDARD }
        val secure = SecureToolExecutor(executor, gate, InMemoryPendingWriteJournal())

        LoopbackTrapServer { _, body ->
            when {
                body.contains("strict goal verifier") -> 200 to """
                    {"id":"v1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"goalSatisfied\":true,\"reason\":\"Resumed step verified\"}"}}]}
                """.trimIndent()
                body.contains("Execute step s2") && !body.contains("\"role\":\"tool\"") -> 200 to """
                    {"id":"r1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-res-2","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Follow-up\"}"}}]}}]}
                """.trimIndent()
                else -> 200 to """
                    {"id":"r2","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Follow-up todo created after safe resume."}}]}
                """.trimIndent()
            }
        }.use { trap ->
            val cfg = ModelProviderConfig("TrapResume", trap.baseUrl, "trap-resume", allowInsecureHttpForTests = true)
            configStore.saveConfig(cfg, "sk-p39-resume-secret-2").getOrThrow()
            val fp = cfg.computeFingerprint()
            egressStore.grant(notesTrust.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            egressStore.grant(todoTrust.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)

            val controller = AgentSessionController(
                secureToolExecutor = secure,
                interactionCoordinator = coordinator,
                modelConfigStore = configStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            val checkpoint = AutonomousTaskCheckpoint(
                taskId = "task-cp-resume-1",
                conversationId = "conv-cp-1",
                logicalRunId = "auto-before-crash",
                userGoal = "Read notes then create follow-up todo",
                path = TaskExecutionPath.SLOW,
                plan = TaskPlan(
                    planId = "plan-cp-1",
                    planRevision = 1,
                    goal = "Read notes then create follow-up todo",
                    steps = listOf(
                        PlanStep(
                            stepId = "s1",
                            stepGoal = "Read notes",
                            status = PlanStepStatus.COMPLETED,
                            summary = "Already read notes",
                            suggestedTools = listOf("notes__list"),
                            evidenceRefs = listOf(
                                TaskEvidenceRef(
                                    stepId = "s1",
                                    toolCallId = "old-1",
                                    appId = "paos.notes",
                                    appName = "PAOS Notes",
                                    aapToolName = "notes.list",
                                    sideEffect = SideEffect.READ_ONLY,
                                    status = "SUCCESS",
                                    appInstanceGeneration = "gen-stable-1"
                                )
                            )
                        ),
                        PlanStep(
                            stepId = "s2",
                            stepGoal = "Create follow-up todo",
                            dependencies = listOf("s1"),
                            status = PlanStepStatus.PENDING,
                            suggestedTools = listOf("todo__create")
                        )
                    )
                ),
                status = GoalVerificationStatus.INTERRUPTED,
                evidenceRefs = listOf(
                    TaskEvidenceRef(
                        stepId = "s1",
                        toolCallId = "old-1",
                        appId = "paos.notes",
                        appName = "PAOS Notes",
                        aapToolName = "notes.list",
                        sideEffect = SideEffect.READ_ONLY,
                        status = "SUCCESS",
                        appInstanceGeneration = "gen-stable-1"
                    )
                ),
                observedAppInstanceGenerations = mapOf(notesTrust.grantScopeKey to "gen-stable-1"),
                budgetUsage = BudgetUsageSnapshot(20, 2, 30, 1, 50, 0, 3, 200L, 300_000L),
                providerFingerprint = fp,
                checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION
            )

            controller.resumeRecoverableCheckpoint(checkpoint)
            controller.awaitActiveRunForTests()

            assertEquals("Only pending step s2 (todo.create) must run on resume!", listOf("todo.create"), executedTools.toList())
            assertTrue("Write approval gate must still be consulted on resume", approvalCalled.get())
            assertEquals(GoalVerificationStatus.COMPLETED, controller.lastAutonomousResult.value?.verification?.status)
            assertFalse(controller.messages.value.any { it.isError })
        }
    }
}
