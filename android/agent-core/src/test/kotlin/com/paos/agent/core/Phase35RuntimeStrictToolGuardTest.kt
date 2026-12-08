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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.5 Section 2.1 defense-in-depth tests in AgentRuntime:
 * Ensures NO tool is dispatched when finishReason is abnormal/contradictory,
 * argumentsJson is blank, or tool_call IDs are duplicated within the batch.
 */
class Phase35RuntimeStrictToolGuardTest {

    private val ref = AgentAppTrustRef(
        deviceId = "local-android",
        transportKind = "binder",
        principalId = "pkg=com.paos.notes;cert=abc",
        appId = "paos.notes",
        appName = "PAOS Notes"
    )

    private val readTool = AgentCallableTool(
        trustRef = ref,
        aapToolName = "notes.list",
        description = "List notes",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", true)
        },
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("notes.read"),
        sideEffect = SideEffect.READ_ONLY,
        idempotencyRequired = false,
        outputDataClassification = DataClassification.PRIVATE_CONTENT
    )

    private fun runtimeWithCountingExecutor(): Pair<AgentRuntime, AtomicInteger> {
        val executions = AtomicInteger(0)
        val exec = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(readTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                executions.incrementAndGet()
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, output = buildJsonObject { put("ok", true) })
            }
        }
        val runtime = AgentRuntime(
            toolExecutor = exec,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = ApprovalReceipt(
                    approvalId = request.approvalId,
                    decision = ApprovalDecision.REJECTED,
                    approvedRunId = request.runId,
                    approvedTrustScopeKey = request.trustRef.grantScopeKey,
                    approvedToolName = request.aapToolName,
                    approvedCanonicalArgsHash = request.canonicalArgsHash
                )
            },
            cloudEgressStore = InMemoryCloudEgressStore()
        )
        return runtime to executions
    }

    private fun fakeProvider(result: ModelResult) = object : ModelProvider {
        override val providerName = "Fake"
        override val modelId = "fake-1"
        override val providerFingerprint = "fp-fake-1"
        override val endpointHost = "127.0.0.1"
        override suspend fun complete(request: ModelRequest) = result
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
    }

    @Test
    fun `AgentRuntime blocks tool dispatch on abnormal finishReason and duplicate batch ids`() = runBlocking {
        val abnormalResults = listOf(
            ModelResult.Success(null, listOf(ToolCallSpec("tc-1", "notes__list", "{}")), finishReason = "length"),
            ModelResult.Success(null, listOf(ToolCallSpec("tc-1", "notes__list", "{}")), finishReason = "content_filter"),
            ModelResult.Success(null, listOf(ToolCallSpec("tc-1", "notes__list", "{}")), finishReason = "stop"),
            ModelResult.Success(null, listOf(ToolCallSpec("tc-1", "notes__list", "{}")), finishReason = null),
            ModelResult.Success(null, emptyList(), finishReason = "tool_calls"),
            ModelResult.Success(
                null,
                listOf(
                    ToolCallSpec("dup-1", "notes__list", "{}"),
                    ToolCallSpec("dup-1", "notes__list", "{}")
                ),
                finishReason = "tool_calls"
            )
        )

        for (bad in abnormalResults) {
            val (runtime, executions) = runtimeWithCountingExecutor()
            val runRes = runtime.executeRun("list my notes", emptyList(), fakeProvider(bad))
            assertEquals("Expected FAILED for abnormal model turn: $bad", RunState.FAILED, runRes.finalState)
            assertEquals("Zero tools may be dispatched for abnormal turn: $bad", 0, executions.get())
        }
    }

    @Test
    fun `AgentRuntime rejects blank tool arguments instead of defaulting to empty object`() = runBlocking {
        val (runtime, executions) = runtimeWithCountingExecutor()
        var turn = 0
        val provider = object : ModelProvider {
            override val providerName = "Fake"
            override val modelId = "fake-2"
            override val providerFingerprint = "fp-fake-2"
            override val endpointHost = "127.0.0.1"
            override suspend fun complete(request: ModelRequest): ModelResult {
                turn += 1
                return if (turn == 1) {
                    ModelResult.Success(
                        assistantText = null,
                        toolCalls = listOf(ToolCallSpec("tc-blank", "notes__list", "   ")),
                        finishReason = "tool_calls"
                    )
                } else {
                    ModelResult.Success("Could not run tool due to blank arguments.", emptyList(), finishReason = "stop")
                }
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val res = runtime.executeRun("list notes", emptyList(), provider)
        assertEquals(0, executions.get())
        assertTrue(res.toolRecords.any { it.status == "INVALID_ARGUMENTS" })
    }
}
