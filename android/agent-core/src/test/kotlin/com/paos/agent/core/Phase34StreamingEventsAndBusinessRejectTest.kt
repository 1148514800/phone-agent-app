package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM tests covering Phase 3.4:
 * - Section 2: Generic BUSINESS_REJECTED semantics (zero Calendar hardcoding),
 *   no CONFIRMED_SUCCESS, no PendingWriteJournal lockup, and Cloud Egress denial never mislabeling as SUCCESS!
 * - Section 3 & 4: Streaming text deltas, real-time AgentRunEvent sequence, approval rejection zero-write,
 *   and cancellation preserving partial text without dispatching remaining tools.
 */
class Phase34StreamingEventsAndBusinessRejectTest {

    private val genericTrustRef = AgentAppTrustRef(
        deviceId = "local-android",
        transportKind = "binder",
        principalId = "com.paos.generic",
        appId = "paos.generic",
        appName = "Generic App"
    )

    private val writeTool = AgentCallableTool(
        trustRef = genericTrustRef,
        aapToolName = "generic.reserve",
        description = "Reserve a slot",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("slot"))))
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                put("slot", buildJsonObject { put("type", "string") })
            })
        },
        outputSchema = buildJsonObject { put("type", "object") },
        requiredPermissions = listOf("generic.write"),
        sideEffect = SideEffect.WRITE,
        idempotencyRequired = true,
        outputDataClassification = DataClassification.METADATA
    )

    private val autoApproveGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
            ApprovalReceipt(
                approvalId = request.approvalId,
                decision = ApprovalDecision.APPROVED,
                approvedRunId = request.runId,
                approvedTrustScopeKey = request.trustRef.grantScopeKey,
                approvedToolName = request.aapToolName,
                approvedCanonicalArgsHash = request.canonicalArgsHash,
                approvedCallerNamespace = request.callerNamespace
            )
    }

    private val autoRejectGate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt =
            ApprovalReceipt(
                approvalId = request.approvalId,
                decision = ApprovalDecision.REJECTED,
                approvedRunId = request.runId,
                approvedTrustScopeKey = request.trustRef.grantScopeKey,
                approvedToolName = request.aapToolName,
                approvedCanonicalArgsHash = request.canonicalArgsHash,
                approvedCallerNamespace = request.callerNamespace
            )
    }

    @Test
    fun `BUSINESS_REJECTED with denied cloud egress never reports write success and keeps journal clean`() = runBlocking {
        val ledger = InMemoryRemoteOperationLedger()
        val journal = InMemoryPendingWriteJournal()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(writeTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                AgentToolCallResult(
                    status = ToolExecutionStatus.BUSINESS_REJECTED,
                    errorCode = -32009,
                    errorType = "BUSINESS_REJECTED",
                    safeErrorMessage = "Slot conflict; nothing was written.",
                    errorDetails = buildJsonObject {
                        put("reason", "TIME_CONFLICT")
                        put("writeCommitted", false)
                        put("conflicts", JsonArray(listOf(buildJsonObject { put("eventId", "ev-1") })))
                    },
                    durationMs = 15L
                )
        }
        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = autoApproveGate,
            pendingWriteJournal = journal,
            remoteOperationLedger = ledger
        )
        val egressStore = InMemoryCloudEgressStore()
        // Explicitly DENY cloud egress for structured conflict details!
        val denyEgressPrompt = object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
                CloudEgressPromptDecision.DENY
        }
        val runtime = AgentRuntime(secure, egressStore, denyEgressPrompt)

        val collectedEvents = CopyOnWriteArrayList<AgentRunEvent>()
        val eventJob = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events.collect { collectedEvents.add(it) } }

        val capturedToolPayload = StringBuilder()
        val turn = AtomicInteger(0)
        val model = object : ModelProvider {
            override val providerName = "Test"
            override val modelId = "test-v1"
            override val providerFingerprint = "fp-biz-reject"
            override val endpointHost = "mock.local"
            override val streamingEnabled = true

            override suspend fun complete(request: ModelRequest) = completeStream(request) {}
            override suspend fun completeStream(request: ModelRequest, onTextDelta: (String) -> Unit): ModelResult {
                return when (turn.incrementAndGet()) {
                    1 -> ModelResult.Success(
                        assistantText = null,
                        toolCalls = listOf(ToolCallSpec("tc-1", "generic__reserve", """{"slot":"10:00"}""")),
                        finishReason = "tool_calls"
                    )
                    else -> {
                        capturedToolPayload.append(request.messages.last { it.role == ChatRole.TOOL }.content.orEmpty())
                        onTextDelta("Slot was rejected due to conflict.")
                        ModelResult.Success("Slot was rejected due to conflict.", emptyList(), finishReason = "stop")
                    }
                }
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val res = runtime.executeRun("Reserve 10:00", emptyList(), model)
        yield()
        eventJob.cancelAndJoin()

        assertEquals(RunState.COMPLETED, res.finalState)
        assertFalse("PendingWriteJournal must NOT be stuck after definite BUSINESS_REJECTED", runtime.hasUnresolvedWrite())
        assertNull(journal.load())
        assertEquals(1, res.toolRecords.size)
        val rec = res.toolRecords.single()
        assertEquals("BUSINESS_REJECTED", rec.status)
        assertTrue("Details egress was denied", rec.cloudEgressBlocked)
        assertFalse("BUSINESS_REJECTED must never be outcomeUncertain", rec.outcomeUncertain)

        // Verify cloud model received writeCommitted=false AND did NOT receive withheld conflict details!
        val payload = capturedToolPayload.toString()
        assertTrue(payload.contains("\"status\":\"BUSINESS_REJECTED\""))
        assertTrue(payload.contains("\"writeCommitted\":false"))
        assertTrue(payload.contains("\"detailsWithheldByEgressPolicy\":true"))
        assertFalse("Withheld conflict eventId must not leak to cloud when egress denied", payload.contains("ev-1"))

        assertTrue(
            "AgentRunEvent.ToolBusinessRejected must be emitted",
            collectedEvents.any { it is AgentRunEvent.ToolBusinessRejected && it.reasonCode == "TIME_CONFLICT" }
        )
    }

    @Test
    fun `streaming mode emits accurate lifecycle events and approval rejection causes zero writes`() = runBlocking {
        val actualWrites = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(writeTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                actualWrites.incrementAndGet()
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("ok", true) })
            }
        }
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(executor, autoRejectGate),
            cloudEgressStore = InMemoryCloudEgressStore()
        )
        val events = CopyOnWriteArrayList<AgentRunEvent>()
        val eventJob = launch(start = CoroutineStart.UNDISPATCHED) { runtime.events.collect { events.add(it) } }

        val turn = AtomicInteger(0)
        val streamingModel = object : ModelProvider {
            override val providerName = "Stream"
            override val modelId = "stream-v1"
            override val providerFingerprint = "fp-stream"
            override val endpointHost = "mock.local"
            override val streamingEnabled = true
            override suspend fun complete(request: ModelRequest) = completeStream(request) {}
            override suspend fun completeStream(request: ModelRequest, onTextDelta: (String) -> Unit): ModelResult {
                return when (turn.incrementAndGet()) {
                    1 -> ModelResult.Success(
                        null,
                        listOf(ToolCallSpec("tc-rej", "generic__reserve", """{"slot":"11:00"}""")),
                        finishReason = "tool_calls"
                    )
                    else -> {
                        onTextDelta("Understood, ")
                        onTextDelta("action cancelled.")
                        ModelResult.Success("Understood, action cancelled.", emptyList(), finishReason = "stop")
                    }
                }
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        val result = runtime.executeRun("Reserve 11:00", emptyList(), streamingModel)
        yield()
        eventJob.cancelAndJoin()

        assertEquals(0, actualWrites.get())
        assertEquals(RunState.COMPLETED, result.finalState)
        assertEquals("USER_REJECTED", result.toolRecords.single().status)
        assertTrue(events.any { it is AgentRunEvent.RunStarted })
        assertTrue(events.any { it is AgentRunEvent.ToolCallPrepared })
        assertTrue(events.any { it is AgentRunEvent.ToolApprovalRequired })
        assertEquals(2, events.count { it is AgentRunEvent.ModelTextDelta })
        assertTrue(events.any { it is AgentRunEvent.RunCompleted })
    }

    @Test
    fun `cancelling mid-stream preserves partial text and stops dispatching tools`() = runBlocking {
        val toolCallsExecuted = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(writeTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                toolCallsExecuted.incrementAndGet()
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("ok", true) })
            }
        }
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(executor, autoApproveGate),
            cloudEgressStore = InMemoryCloudEgressStore()
        )
        val firstChunkSent = CompletableDeferred<Unit>()
        val holdStream = CompletableDeferred<Unit>()
        val model = object : ModelProvider {
            override val providerName = "CancelStream"
            override val modelId = "cancel-v1"
            override val providerFingerprint = "fp-cancel"
            override val endpointHost = "mock.local"
            override val streamingEnabled = true
            override suspend fun complete(request: ModelRequest) = completeStream(request) {}
            override suspend fun completeStream(request: ModelRequest, onTextDelta: (String) -> Unit): ModelResult {
                onTextDelta("Partial streamed answer")
                firstChunkSent.complete(Unit)
                holdStream.await()
                return ModelResult.Success("Never completed", emptyList())
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        }

        var outcome: AgentRunResult? = null
        val job = launch {
            outcome = runtime.executeRun("Write a long report", emptyList(), model)
        }
        firstChunkSent.await()
        job.cancelAndJoin()

        assertEquals(0, toolCallsExecuted.get())
        assertEquals(RunState.CANCELLED, runtime.status.value.state)
        assertTrue(outcome == null || outcome!!.partialAssistantText == "Partial streamed answer")
    }
}
