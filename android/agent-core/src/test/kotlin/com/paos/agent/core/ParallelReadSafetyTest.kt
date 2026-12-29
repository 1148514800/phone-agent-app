package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Count actual calls at the executor boundary independently of runtime records. */
class ParallelReadSafetyTest {
    private val input = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { put("limit", buildJsonObject { put("type", "integer") }) })
    }
    private val output = buildJsonObject { put("type", "object") }
    private val calendar = ToolCallSpec("a", "calendar__list", "{}")
    private val todo = ToolCallSpec("b", "todo__list", "{}")
    private val both = listOf(calendar, todo)

    private inner class Probe(
        classification: DataClassification = DataClassification.PUBLIC
    ) : AgentToolExecutor, ModelProvider {
        val tools = CopyOnWriteArrayList(listOf("calendar", "todo").map { name ->
            AgentCallableTool(
                AgentAppTrustRef("local-android", "android-binder", "sig", "paos.$name", name),
                "$name.list", "List $name", input, output, listOf("$name.read"),
                SideEffect.READ_ONLY, false, classification, "generation-1"
            )
        })
        val actual = CopyOnWriteArrayList<String>()
        val requests = mutableListOf<ModelRequest>()
        var turns = listOf(both)
        var beforeAnswer: () -> Unit = {}
        var read: suspend (AgentToolCallRequest) -> AgentToolCallResult = { success(it) }
        fun success(req: AgentToolCallRequest) = AgentToolCallResult(ToolExecutionStatus.SUCCESS,
            buildJsonObject { put("id", "private-" + req.aapToolName) })
        override suspend fun listAuthorizedTools() = tools.toList()
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            actual += request.aapToolName
            return read(request)
        }
        override val providerName = "ReadTest"
        override val modelId = "synthetic"
        override val providerFingerprint = "fp"
        override val endpointHost = "fixture.local"
        override val capabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD, supportsStreaming = false, toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 16384, maxOutputTokens = 2048, supportsWriteTools = true
        )
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        override suspend fun complete(request: ModelRequest): ModelResult {
            requests += request
            val calls = turns.getOrNull(requests.lastIndex) ?: run {
                beforeAnswer()
                return ModelResult.Success("Done", emptyList())
            }
            return ModelResult.Success(null, calls)
        }
        suspend fun run(
            prompt: CloudEgressPrompt = DenyByDefaultEgressPrompt,
            limits: AgentRunLimits = AgentRunLimits(),
            policy: AgentRunExecutionPolicy = AgentRunExecutionPolicy.INTERACTIVE_DEFAULT
        ): AgentRunResult = AgentRuntime(this, object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = error("Unexpected write")
        }, InMemoryCloudEgressStore(), prompt, limits).executeRun(
            userMessage = "Show my calendar and todos", priorMessages = emptyList(),
            modelProvider = this, executionPolicy = policy
        )
    }

    @Test fun blankArgumentsNeverReachExecutor() = runBlocking {
        for (extra in listOf(emptyList(), listOf(todo))) {
            val p = Probe()
            p.turns = listOf(listOf(calendar.copy(argumentsJson = "  ")) + extra)
            val r = p.run()
            assertEquals("INVALID_ARGUMENTS", r.toolRecords.first().status)
            assertEquals(extra.map { "todo.list" }, p.actual)
        }
    }

    @Test fun duplicateIdNeverDispatchesSecondToolOrMixesReceipts() = runBlocking {
        val p = Probe()
        p.turns = listOf(listOf(calendar, todo.copy(id = calendar.id)))
        val r = p.run()
        assertEquals(RunState.FAILED, r.finalState)
        assertTrue(r.errorMessage.orEmpty().contains("INVALID_TOOL_CALL_BATCH"))
        assertTrue(p.actual.isEmpty())
    }

    @Test fun malformedJsonAndInvalidSchemaNeverReachExecutor() = runBlocking {
        for (invalid in listOf("[", "null", "[]", """{"limit":"not an integer"}""")) {
            for (extra in listOf(emptyList(), listOf(todo))) {
                val p = Probe()
                p.turns = listOf(listOf(calendar.copy(argumentsJson = invalid)) + extra)
                val result = p.run()
                assertEquals(extra.map { "todo.list" }, p.actual)
                assertEquals("INVALID_ARGUMENTS", result.toolRecords.first().status)
            }
        }
    }

    @Test fun taskScopeAndCallBudgetCannotBeBypassedBySecondChild() = runBlocking {
        val scoped = Probe()
        val binding = AgentRunExecutionPolicy().bindingKeyFor(scoped.tools[0])
        scoped.run(policy = AgentRunExecutionPolicy(allowedToolBindings = setOf(binding)))
        assertEquals(listOf("calendar.list"), scoped.actual)
        val capped = Probe()
        val r = capped.run(limits = AgentRunLimits(maxToolCalls = 1))
        assertEquals(listOf("calendar.list"), capped.actual)
        assertEquals(1, r.totalToolCalls)
    }

    @Test fun reusedIdAcrossTurnsIsNeverExecutedTwice() = runBlocking {
        val p = Probe()
        p.turns = listOf(listOf(calendar), both)
        val r = p.run()
        assertEquals(listOf("calendar.list", "todo.list"), p.actual)
        assertEquals(listOf("SUCCESS", "DUPLICATE_TOOL_CALL_ID", "SUCCESS"), r.toolRecords.map { it.status })
    }

    @Test fun oneFailedChildDoesNotEraseItsSiblingOrClaimItsSuccess() = runBlocking {
        val p = Probe()
        p.read = { if (it.aapToolName == "calendar.list") error("offline") else p.success(it) }
        val r = p.run()
        assertEquals(2, p.actual.size)
        assertEquals(listOf("FAILED", "SUCCESS"), r.toolRecords.map { it.status })
        assertFalse(p.requests.last().messages.toString().contains("private-calendar"))
        assertTrue(p.requests.last().messages.toString().contains("private-todo"))
    }

    @Test fun finishedReadLosesAuthorityWhileWaitingForSibling() = runBlocking {
        for (change in listOf("grant", "generation", "schema", "route", "regrant")) {
            val p = Probe()
            val ready = CompletableDeferred<Unit>()
            var connected = true
            var epoch = 0
            p.read = { req ->
                if (req.aapToolName == "calendar.list") {
                    val original = epoch
                    ready.complete(Unit)
                    p.success(req).copy(readRouteCurrent = { connected }, readGrantCurrent = { original == epoch })
                } else {
                    ready.await()
                    when (change) {
                        "grant" -> p.tools.removeAt(0)
                        "generation" -> p.tools[0] = p.tools[0].copy(appInstanceGeneration = "generation-2")
                        "schema" -> p.tools[0] = p.tools[0].copy(inputSchema = output)
                        "route" -> connected = false
                        "regrant" -> epoch++
                    }
                    p.success(req)
                }
            }
            val r = p.run()
            assertEquals(2, p.actual.size)
            assertEquals(change, listOf("STALE_READ", "SUCCESS"), r.toolRecords.map { it.status })
            assertFalse(p.requests.last().messages.toString().contains("private-calendar"))
        }
    }

    @Test fun lateReadTimeoutDoesNotLeakResultsIntoCurrentOrNextRun() = runBlocking {
        val p = Probe()
        p.read = {
            if (it.aapToolName == "calendar.list") withContext(NonCancellable) { delay(220) }
            p.success(it)
        }
        val result = p.run(limits = AgentRunLimits(toolTimeoutMs = 60L))
        assertEquals(2, p.actual.size)
        assertEquals(listOf("FAILED", "SUCCESS"), result.toolRecords.map { it.status })
        assertFalse(p.requests.last().messages.toString().contains("private-calendar"))
        val later = p.run()
        assertTrue(later.toolRecords.isEmpty())
        assertFalse(p.requests.last().messages.toString().contains("private-calendar"))
    }

    @Test fun cancellationRetainsReturnedAndInterruptedCallsWithoutEvidence() = runBlocking {
        val p = Probe()
        val ready = CompletableDeferred<Unit>()
        p.read = {
            if (it.aapToolName == "calendar.list") {
                ready.complete(Unit)
                p.success(it)
            } else {
                ready.await()
                throw CancellationException("cancelled while second peer was reading")
            }
        }
        val result = p.run()
        assertEquals(2, p.actual.size)
        assertEquals(RunState.CANCELLED, result.finalState)
        assertEquals(listOf("READ_RETURNED_UNUSED", "READ_INTERRUPTED"), result.toolRecords.map { it.status })
        assertEquals(2, result.totalToolCalls)
        assertEquals(1, p.requests.size)
    }

    @Test fun orderedDisclosureRejectsOnlyDeniedPayload() = runBlocking {
        val p = Probe(DataClassification.PRIVATE_CONTENT)
        val prompts = mutableListOf<String>()
        val r = p.run(object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                prompts += request.aapToolName
                return if (prompts.size == 1) CloudEgressPromptDecision.DENY else CloudEgressPromptDecision.ALLOW_ONCE
            }
        })
        assertEquals(listOf("calendar.list", "todo.list"), prompts)
        assertEquals(2, p.actual.size)
        assertEquals(listOf("CLOUD_EGRESS_DENIED", "SUCCESS"), r.toolRecords.map { it.status })
        assertFalse(p.requests.last().messages.toString().contains("private-calendar"))
        assertTrue(p.requests.last().messages.toString().contains("private-todo"))
    }

    @Test fun revokedDuringDisclosureIsNotConsumedOrSent() = runBlocking {
        val p = Probe(DataClassification.PRIVATE_CONTENT)
        val result = p.run(object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                p.tools.clear()
                return CloudEgressPromptDecision.ALLOW_ONCE
            }
        })
        assertEquals(RunState.FAILED, result.finalState)
        assertEquals(2, p.actual.size)
        assertEquals(2, result.toolRecords.count { it.status == "READ_RETURNED_UNUSED" })
        assertEquals(1, p.requests.size)
    }

    @Test fun regrantDuringFirstOrSiblingDisclosureCannotRestoreOriginalRead() = runBlocking {
        for (at in listOf("calendar.list", "todo.list")) {
            val p = Probe(DataClassification.PRIVATE_CONTENT)
            var epoch = 0
            p.read = { req ->
                val original = epoch
                p.success(req).copy(readGrantCurrent = { req.aapToolName != "calendar.list" || original == epoch })
            }
            val result = p.run(object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                    if (request.aapToolName == at) epoch++
                    return CloudEgressPromptDecision.ALLOW_ONCE
                }
            })
            assertEquals(RunState.FAILED, result.finalState)
            assertEquals(2, p.actual.size)
            assertEquals(2, result.toolRecords.size)
            assertTrue(result.toolRecords.none { it.status == "SUCCESS" || it.cloudEgressApproved })
            assertEquals(1, p.requests.size)
            assertEquals(1, epoch)
        }
    }

    @Test fun modelCannotPublishAnAnswerAfterAppConsentOrConnectionChangedInFlight() = runBlocking {
        for (revoke in listOf(true, false)) {
            val p = Probe()
            p.turns = listOf(listOf(calendar))
            var current = true
            p.read = { req -> p.success(req).copy(
                readGrantCurrent = { !revoke || current }, readRouteCurrent = { revoke || current }
            ) }
            p.beforeAnswer = { current = false }
            val result = p.run()
            assertEquals(2, p.requests.size)
            assertEquals(listOf("calendar.list"), p.actual)
            assertEquals("STALE_READ", result.toolRecords.single().status)
            assertEquals(RunState.FAILED, result.finalState)
            assertNull(result.assistantMessage)
            assertNull(result.partialAssistantText)
        }
    }

    @Test fun firstGrantMayExpireWhileFinalRouteOfSiblingIsBeingChecked() = runBlocking {
        val p = Probe()
        var original = true
        var terminal = false
        p.beforeAnswer = { terminal = true }
        p.read = { req -> p.success(req).copy(
            readGrantCurrent = { req.aapToolName != "calendar.list" || original },
            readRouteCurrent = {
                if (terminal && req.aapToolName == "todo.list") original = false
                true
            }
        ) }
        val result = p.run()
        assertFalse(original)
        assertEquals(2, p.actual.size)
        assertEquals(2, result.toolRecords.count { it.status == "STALE_READ" })
        assertEquals(RunState.FAILED, result.finalState)
        assertNull(result.assistantMessage)
    }

    @Test fun earlierStepRevokedThenRegrantedBlocksLaterModelUse() = runBlocking {
        val prior = AlarmEvidence()
        val p = Probe()
        val policy = AgentRunExecutionPolicy(alarmEvidence = prior)
        p.turns = listOf(listOf(calendar))
        var epoch = 0
        p.read = { req ->
            val original = epoch
            p.success(req).copy(readGrantCurrent = { original == epoch })
        }
        assertEquals("SUCCESS", p.run(policy = policy).toolRecords.single().status)
        epoch++
        p.requests.clear()
        p.actual.clear()
        val rejected = p.run(policy = policy)
        assertEquals(RunState.FAILED, rejected.finalState)
        assertTrue(p.requests.isEmpty())
        assertTrue(p.actual.isEmpty())
        assertEquals("SUCCESS", p.run().toolRecords.single().status)
        assertEquals(listOf("calendar.list"), p.actual)
    }

    @Test fun firstRouteDiesDuringSecondPromptNoBatchDataIsSent() = runBlocking {
        val p = Probe(DataClassification.PRIVATE_CONTENT)
        var connected = true
        p.read = { req -> p.success(req).copy(readRouteCurrent = { req.aapToolName != "calendar.list" || connected }) }
        val result = p.run(object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                if (request.aapToolName == "todo.list") connected = false
                return CloudEgressPromptDecision.ALLOW_ONCE
            }
        })
        assertEquals(2, result.toolRecords.size)
        assertEquals(2, p.actual.size)
        assertEquals(RunState.FAILED, result.finalState)
        assertEquals(1, p.requests.size)
        assertTrue(result.toolRecords.none { it.status == "SUCCESS" })
    }
}
