package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM security tests for Phase 3.5 Section 4.2, Section 7, and Section 8:
 * - Background read-only policy blocks WRITE, DESTRUCTIVE, remote device, and out-of-scope tools in code.
 * - Background task cloud egress never inherits foreground chat grants and blocks SENSITIVE data.
 * - Live policy revocation aborts mid-run before subsequent model/tool/egress steps.
 */
class Phase35ProactiveReadOnlyPolicyTest {

    private val localNotesRef = AgentAppTrustRef("local-android", "binder", "pkg=com.paos.notes", "paos.notes", "PAOS Notes")
    private val localTodoRef = AgentAppTrustRef("local-android", "binder", "pkg=com.paos.todo", "paos.todo", "PAOS Todo")
    private val localCalRef = AgentAppTrustRef("local-android", "binder", "pkg=com.paos.calendar", "paos.calendar", "PAOS Calendar")
    private val remoteMacRef = AgentAppTrustRef("mac-1", "https_mtls", "cert=mac", "paos.desktop", "Mac Desktop", "Mac")

    private fun tool(
        ref: AgentAppTrustRef,
        name: String,
        sideEffect: SideEffect,
        classification: DataClassification = DataClassification.PRIVATE_CONTENT
    ) = AgentCallableTool(
        trustRef = ref,
        aapToolName = name,
        description = name,
        inputSchema = buildJsonObject { put("type", "object"); put("additionalProperties", true) },
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("perm"),
        sideEffect = sideEffect,
        idempotencyRequired = sideEffect != SideEffect.READ_ONLY,
        outputDataClassification = classification
    )

    @Test
    fun `background read-only policy blocks write destructive remote and unauthorized tools in code`() = runBlocking {
        val allowedRead = tool(localTodoRef, "todo.list", SideEffect.READ_ONLY)
        val writeCal = tool(localCalRef, "calendar.create", SideEffect.WRITE, DataClassification.METADATA)
        val writeTodo = tool(localTodoRef, "todo.complete", SideEffect.WRITE, DataClassification.METADATA)
        val writeNotes = tool(localNotesRef, "notes.create", SideEffect.WRITE)
        val remoteTool = tool(remoteMacRef, "desktop.status", SideEffect.READ_ONLY, DataClassification.METADATA)
        val ungrantedRead = tool(localNotesRef, "notes.get", SideEffect.READ_ONLY)

        val executedTools = CopyOnWriteArrayList<String>()
        val exec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(allowedRead, writeCal, writeTodo, writeNotes, remoteTool, ungrantedRead)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                executedTools.add("${request.trustRef.appId}:${request.aapToolName}")
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, output = buildJsonObject { put("items", "[]") })
            }
        }
        val runtime = AgentRuntime(
            toolExecutor = exec,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
                    error("Background task must NEVER invoke interactive ApprovalGate!")
            },
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision =
                    error("Background task must NEVER invoke interactive CloudEgressPrompt!")
            }
        )

        val bindingKey = "${allowedRead.trustRef.grantScopeKey}|${allowedRead.aapToolName}|${allowedRead.toolDefinitionHash()}"
        val policy = AgentRunExecutionPolicy(
            readOnlyOnly = true,
            allowRemoteDevices = false,
            allowInteractivePrompts = false,
            allowedToolBindings = setOf(bindingKey),
            maxModelTurnsOverride = 4,
            maxToolCallsOverride = 10,
            taskCloudEgressEvaluator = { _, cls, _ -> cls != DataClassification.SENSITIVE }
        )

        var turn = 0
        val capturedToolSchemas = mutableListOf<String>()
        val model = object : ModelProvider {
            override val providerName = "Mock"
            override val modelId = "mock-1"
            override val providerFingerprint = "fp-1"
            override val endpointHost = "127.0.0.1"
            override suspend fun complete(request: ModelRequest): ModelResult {
                turn += 1
                if (turn == 1) {
                    capturedToolSchemas.addAll(request.tools.map { it.name })
                    return ModelResult.Success(
                        assistantText = null,
                        toolCalls = listOf(
                            ToolCallSpec("c1", "calendar__create", "{}"),
                            ToolCallSpec("c2", "todo__complete", "{}"),
                            ToolCallSpec("c3", "notes__create", "{}"),
                            ToolCallSpec("c4", "desktop__status", "{}"),
                            ToolCallSpec("c5", "notes__get", "{}"),
                            ToolCallSpec("c6", "todo__list", "{}")
                        ),
                        finishReason = "tool_calls"
                    )
                }
                return ModelResult.Success("Read-only briefing generated.", emptyList(), finishReason = "stop")
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val res = runtime.executeRun("Generate briefing", emptyList(), model, executionPolicy = policy)
        assertEquals(RunState.COMPLETED, res.finalState)
        assertEquals("Only allowed local READ_ONLY tool may be exposed to model", listOf("todo__list"), capturedToolSchemas)
        assertEquals("Only todo.list may execute; all write/remote/ungranted tools must be blocked", listOf("paos.todo:todo.list"), executedTools)
        assertEquals(5, res.toolRecords.count { it.status == "DENIED_UNREGISTERED" })
    }

    @Test
    fun `background task ignores foreground chat cloud grant and aborts on live policy revocation`() = runBlocking {
        val sensitiveTool = tool(localNotesRef, "notes.get", SideEffect.READ_ONLY, DataClassification.SENSITIVE)
        val privateTool = tool(localTodoRef, "todo.list", SideEffect.READ_ONLY, DataClassification.PRIVATE_CONTENT)

        // Foreground chat HAS cloud egress grant for todo.list, but background task does NOT!
        val fgStore = InMemoryCloudEgressStore().apply {
            grant(localTodoRef.grantScopeKey, "fp-bg", CloudEgressDataScope.PRIVATE_CONTENT)
        }

        val exec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(sensitiveTool, privateTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject { put("secret", "PRIVATE_BG_SECRET_999") }
                )
        }
        val runtime = AgentRuntime(
            toolExecutor = exec,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("no prompt")
            },
            cloudEgressStore = fgStore
        )

        val revoked = AtomicBoolean(false)
        val policy = AgentRunExecutionPolicy(
            readOnlyOnly = true,
            allowRemoteDevices = false,
            allowInteractivePrompts = false,
            livePolicyRecheck = { if (revoked.get()) "PERMISSION_REVOKED" else null },
            taskCloudEgressEvaluator = { _, _, _ -> false } // Task itself denied cloud egress!
        )

        val seenToolMessages = mutableListOf<String>()
        var turn = 0
        val model = object : ModelProvider {
            override val providerName = "Mock"
            override val modelId = "mock-bg"
            override val providerFingerprint = "fp-bg"
            override val endpointHost = "127.0.0.1"
            override suspend fun complete(request: ModelRequest): ModelResult {
                turn += 1
                if (turn == 1) {
                    return ModelResult.Success(
                        null,
                        listOf(ToolCallSpec("t1", "todo__list", "{}")),
                        finishReason = "tool_calls"
                    )
                }
                request.messages.filter { it.role == ChatRole.TOOL }.forEach { seenToolMessages.add(it.content.orEmpty()) }
                return ModelResult.Success("Done", emptyList(), finishReason = "stop")
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val res = runtime.executeRun("Check todos", emptyList(), model, executionPolicy = policy)
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Task-scoped egress denial must block upload even when foreground chat has grant", res.toolRecords.first().cloudEgressBlocked)
        assertTrue("Private content must never enter model request", seenToolMessages.none { it.contains("PRIVATE_BG_SECRET_999") })

        // Now simulate mid-run revocation -> must abort with POLICY_REVOKED before next turn
        revoked.set(true)
        val revokedRes = runtime.executeRun("Check todos again", emptyList(), model, executionPolicy = policy)
        assertEquals(RunState.FAILED, revokedRes.finalState)
        assertTrue(revokedRes.errorMessage.orEmpty().contains("POLICY_REVOKED"))
    }
}
