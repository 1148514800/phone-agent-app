package com.paos.agent.core.autonomous

import com.paos.agent.core.*
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class FastCommitEscalationTest {
    @Test
    fun committedBatchCannotBeRepeatedUnderNewStepAndRephrasedArguments() = runBlocking {
        val rows = CopyOnWriteArrayList<Pair<String, String>>()
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("title") { put("type", "string") } }
        }
        val tools = listOf("notes", "todo").map { app ->
            val ref = AgentAppTrustRef("local-android", "android-binder", "cert-$app", "paos.$app", app)
            scenarioTool(ref, "$app.create", "Create $app", SideEffect.WRITE, schema, schema, DataClassification.PUBLIC)
        }
        val partial = AgentRunExecutionPolicy(committedFastApps = setOf("paos.notes"), verificationGoal = "Create a note and a todo")
        assertTrue(!partial.isToolAllowed(tools[0]))
        assertTrue(partial.isToolAllowed(tools[1]))
        assertTrue(!partial.copy(verificationGoal = "Create a note").isToolAllowed(tools[1]))
        assertTrue(!partial.copy(readOnlyOnly = true).isToolAllowed(tools[1]))
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "generation"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                rows.add(request.aapToolName to request.arguments.getValue("title").toString())
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("id", "object-${rows.size}")
                    put("revision", 1)
                })
            }
        }
        val ledger = InMemoryAutonomousOperationLedger()
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
                },
                pendingWriteJournal = InMemoryPendingWriteJournal(),
                autonomousOperationLedger = ledger
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ALWAYS
            }
        )
        var attemptedReplay = false
        val provider = object : ModelProvider {
            override val providerName = "fixture"
            override val modelId = "replay"
            override val providerFingerprint = "replay"
            override val endpointHost = "mock.local"
            override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32000, 2048)
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
            private var turn = 0
            override suspend fun complete(request: ModelRequest): ModelResult = when (++turn) {
                1 -> batch("Original")
                2 -> ModelResult.Success(
                    """{"goal":"Wrap up","steps":[{"stepId":"fast-prior","stepGoal":"Prior actions","dependencies":[],"suggestedTools":[]},{"stepId":"wrap","stepGoal":"Verify the results","dependencies":["fast-prior"],"suggestedTools":[]}]}""",
                    emptyList()
                )
                3 -> {
                    attemptedReplay = true
                    batch("Rephrased")
                }
                else -> ModelResult.Success("Done.", emptyList())
            }

            private fun batch(title: String) = ModelResult.Success(null, listOf(
                ToolCallSpec("note-$turn", "notes__create", """{"title":"$title"}"""),
                ToolCallSpec("todo-$turn", "todo__create", """{"title":"$title"}""")
            ))
        }

        val result = AutonomousTaskOrchestrator(runtime, operationLedger = ledger)
            .execute("Record this thought", emptyList(), provider, enableSemanticVerification = false)
        assertEquals(TaskExecutionPath.FAST_ESCALATED_TO_SLOW, result.executionPath)
        assertTrue(attemptedReplay)
        assertEquals(listOf("notes.create" to "\"Original\"", "todo.create" to "\"Original\""), rows.toList())
        assertEquals(2, result.evidenceRefs.count { it.writeCommitted })
        assertTrue(result.evidenceRefs.filter { it.writeCommitted }.all { it.stepId == "fast-prior" })
    }
}
