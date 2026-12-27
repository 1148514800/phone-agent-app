package com.paos.agent.core

import com.paos.agent.core.autonomous.AutonomousOperationContext
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.LedgerErrorKind
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import com.paos.protocol.TraceResult
import com.paos.protocol.traceStage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/** A synthetic provider commits by original key before choosing how to deliver the response. */
class WriteReceiptRecoveryTest {
    private val trust = AgentAppTrustRef("local-android", "android-binder", "fixture-signer", "sample.books", "Books")
    private val definition = AgentCallableTool(
        trust, "books.create", "Create", buildJsonObject { put("type", "object") },
        buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf(JsonPrimitive("id"))))
            put("properties", buildJsonObject { put("id", buildJsonObject { put("type", "string") }) })
        },
        listOf("books.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT, "g1"
    )
    private var live = definition
    private val db = mutableMapOf<String, JsonObject>()
    private val calls = mutableListOf<AgentToolCallRequest>()
    private val journal = InMemoryPendingWriteJournal()
    private val ledger = InMemoryAutonomousOperationLedger()
    private val operation = AutonomousOperationContext("task", "s1", "op1", 1, ledger)
    private val request = SecureToolExecutionRequest(
        caller = TrustedCallerPrincipal.localAgent(), runId = "r", trustRef = trust,
        aapToolName = definition.aapToolName, expectedToolDefinition = definition,
        arguments = buildJsonObject { put("title", "private-fixture") }, autonomousContext = operation
    )
    private var response: suspend (AgentToolCallResult) -> AgentToolCallResult = { it }
    private var presence = IdempotencyRecordPresence.UNKNOWN
    private var connected = true
    private var authorized = true
    private var revokeDuringProbe = false
    private var stallProbe = false
    private val preparations = mutableListOf<Set<String>?>()
    private val transport = object : AgentToolExecutor {
        override val supportsTargetedDiscovery = true
        override suspend fun prepareLocalApps(appIds: Set<String>?) {
            preparations += appIds
            connected = true
        }
        override suspend fun listAuthorizedTools() = if (connected && authorized) listOf(live) else emptyList()
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = live.appInstanceGeneration
        override suspend fun checkIdempotencyRecordPresence(
            trustRef: AgentAppTrustRef, aapToolName: String, idempotencyKey: String
        ): IdempotencyRecordPresence {
            if (stallProbe) delay(1_000)
            if (revokeDuringProbe) authorized = false
            return presence
        }
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            calls += request
            val key = request.idempotencyKey
            if (key == null) return response(AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {}))
            val replay = key in db
            val receipt = db.getOrPut(key) {
                buildJsonObject { put("id", "b1"); put("revision", 1); put("registered", false) }
            }
            return response(AgentToolCallResult(
                if (replay) ToolExecutionStatus.REPLAYED else ToolExecutionStatus.SUCCESS, receipt
            ))
        }
    }
    private val gate = object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
    }
    private val secure = SecureToolExecutor(transport, gate, journal, autonomousOperationLedger = ledger)

    private suspend fun row() = (ledger.listForTask("task") as LedgerReadResult.Success).value.single()

    private suspend fun pending(): PendingWriteRetry {
        response = { AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN) }
        val result = secure.execute(request)
        response = { it }
        return checkNotNull(result.pendingWriteRetry)
    }

    @Test fun exceptionAfterCommitDoesNotLoseOriginalKeyOrCreateAgain() = runBlocking {
        response = { error("private-fixture") }
        val result = secure.execute(request)
        assertEquals(ToolExecutionStatus.OUTCOME_UNKNOWN, result.toolResult.status)
        assertFalse(result.toolResult.safeErrorMessage.orEmpty().contains("private-fixture"))
        assertFalse(journal.load().toString().contains("private-fixture"))
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, row().state)
        val retry = checkNotNull(result.pendingWriteRetry)
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", secure.execute(request.copy(runId = "other")).blockedStatus)
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        response = { it }
        val clicks = List(2) { async { secure.retryUnresolvedWrite(retry) } }.awaitAll()
        assertEquals(1, clicks.count { it.status == ToolExecutionStatus.REPLAYED })
        assertEquals(1, clicks.count { it.errorType == "UNRESOLVED_WRITE_EXPIRED" })
        assertEquals(1, db.size)
        assertEquals(3, calls.size)
        assertTrue(calls.all { it.expectedToolDefinitionHash == definition.toolDefinitionHash() })
        assertTrue(calls.all { it.idempotencyKey == retry.idempotencyKey && it.expectedAppInstanceGeneration == "g1" })
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row().state)
        assertEquals("b1", row().businessObjectId)
        assertFalse(row().cloudEgressApproved)
        assertNull(row().businessOutcome) // No alarm interpretation of an unrelated "registered" field.
        assertNull(journal.load())
    }

    @Test fun successWithMissingMalformedOrContradictoryReceiptCannotConfirm() = runBlocking {
        response = { it.copy(output = null) }
        val retry = checkNotNull(secure.execute(request).pendingWriteRetry)
        response = { it.copy(output = buildJsonObject { put("id", 42) }) }
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        response = { it.copy(errorType = "EXECUTION_FAILED") }
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        response = { it.copy(output = null, remoteEgressDenied = true) }
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, row().state)
        assertEquals(retry.idempotencyKey, journal.load()?.idempotencyKey)
        assertEquals(1, db.size)
    }

    @Test fun retryChecksOriginalAuthorizationDefinitionAndInstanceBeforeDelivery() = runBlocking {
        val retry = pending()
        for (forged in listOf(
            retry.copy(callerNamespace = "local:debug"), retry.copy(approvedOutputSchema = null),
            retry.copy(approvedDataClassification = null), retry.copy(approvedSideEffect = SideEffect.DESTRUCTIVE)
        )) assertEquals("UNRESOLVED_WRITE_MISMATCH", secure.retryUnresolvedWrite(forged).errorType)
        live = definition.copy(requiredPermissions = listOf("books.write", "books.admin"))
        assertEquals("TOOL_DEFINITION_CHANGED", secure.retryUnresolvedWrite(retry).errorType)
        live = definition.copy(appInstanceGeneration = "g2")
        assertEquals("APP_INSTANCE_CHANGED", secure.retryUnresolvedWrite(retry).errorType)
        assertEquals(1, calls.size)
        assertTrue(secure.hasUnresolvedWrite())
    }

    @Test fun damagedOrReplacedOperationLedgerIsDetectedBeforeRedelivery() = runBlocking {
        val retry = pending()
        ledger.failOnReadKind = LedgerErrorKind.READ_ERROR
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        ledger.failOnReadKind = null
        secure.autonomousOperationLedger = InMemoryAutonomousOperationLedger()
        assertTrue(secure.retryUnresolvedWrite(retry).isOutcomeUncertain)
        assertEquals(1, calls.size)
        assertTrue(secure.hasUnresolvedWrite())
    }

    @Test fun localRetryReservesOnlyTheManifestCheckAndKeepsBusinessDeadline() = runBlocking {
        val retry = pending()
        assertEquals(ToolExecutionStatus.REPLAYED, secure.retryUnresolvedWrite(retry).status)
        val sent = calls.last()
        assertEquals(retry.idempotencyKey, sent.idempotencyKey)
        assertEquals(retry.approvedToolHash, sent.expectedToolDefinitionHash)
        assertEquals(com.paos.protocol.AapConstants.DEFAULT_TIMEOUT_MS, sent.timeoutMs)
        assertEquals(sent.timeoutMs, sent.verificationBudgetMs)
        assertEquals(1, db.size)
    }

    @Test fun sameKeyRecoveryPreparesOnlyTheLostEndpoint() = runBlocking {
        val retry = pending()
        connected = false
        assertEquals(ToolExecutionStatus.REPLAYED, secure.retryUnresolvedWrite(retry).status)
        assertEquals(listOf(setOf(trust.appId)), preparations)
        assertEquals(1, db.size)
    }

    @Test fun revocationDuringIdempotencyCheckPreventsRedelivery() = runBlocking {
        val retry = pending()
        revokeDuringProbe = true
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, secure.retryUnresolvedWrite(retry).status)
        assertTrue(secure.hasUnresolvedWrite())
        assertEquals(1, calls.size)
        assertTrue(preparations.isEmpty())
    }

    @Test fun explicitRecordLossBlocksEvenWhenInstanceGenerationStillMatches() = runBlocking {
        val retry = pending()
        presence = IdempotencyRecordPresence.MISSING
        assertEquals("MANUAL_VERIFICATION_REQUIRED", secure.retryUnresolvedWrite(retry).errorType)
        assertTrue(secure.hasUnresolvedWrite())
        assertEquals(1, calls.size)
    }

    @Test fun timedOutProbeIsNotAnUnsupportedProbeEvenWithMatchingGeneration() = runBlocking {
        val bounded = SecureToolExecutor(transport, gate, journal, defaultToolTimeoutMs = 50, autonomousOperationLedger = ledger)
        response = { AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN) }
        val pending = checkNotNull(bounded.execute(request).pendingWriteRetry)
        response = { it }
        stallProbe = true
        assertEquals("MANUAL_VERIFICATION_REQUIRED", bounded.retryUnresolvedWrite(pending).errorType)
        assertTrue(bounded.hasUnresolvedWrite())
        assertEquals(1, calls.size)
    }

    @Test fun inFlightOrUncertainOperationsCannotBeReplacedByPreparingAgain() = runBlocking {
        val retry = pending()
        val conflict = row().copy(state = AutonomousOperationState.PREPARED, idempotencyKey = "new-key")
        assertFalse(ledger.recordPrepared(conflict))
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, row().state)
        assertEquals(retry.idempotencyKey, row().idempotencyKey)
        assertTrue(secure.retryUnresolvedWrite(retry).isSuccess)
        assertFalse(ledger.recordPrepared(conflict))
        assertEquals(1, db.size)
    }

    @Test fun restartUsesJournalOnlyAsBarrierNeverAsAuthority() = runBlocking {
        val retry = pending()
        val restarted = SecureToolExecutor(transport, gate, journal, autonomousOperationLedger = ledger)
        assertEquals("UNRESOLVED_WRITE_MISMATCH", restarted.retryUnresolvedWrite(retry).errorType)
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", restarted.execute(request).blockedStatus)
        assertEquals(1, calls.size)
        assertTrue(restarted.hasUnresolvedWrite())
    }

    @Test fun cancellationAfterCommitKeepsTheUnresolvedBarrier() = runBlocking {
        response = { throw CancellationException() }
        try {
            secure.execute(request)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, row().state)
            assertEquals(calls.single().idempotencyKey, journal.load()?.idempotencyKey)
            assertTrue(secure.hasUnresolvedWrite())
        }
    }

    @Test fun readTimeoutAndConnectionLossDoNotInventUnknownWrite() = runBlocking {
        live = definition.copy(aapToolName = "books.list", sideEffect = SideEffect.READ_ONLY, idempotencyRequired = false)
        val read = request.copy(aapToolName = live.aapToolName, expectedToolDefinition = live, timeoutMs = 50)
        response = { delay(2_000); it }
        val timeout = secure.execute(read)
        assertFalse(timeout.outcomeUncertain)
        assertEquals("EXECUTION_TIMEOUT", timeout.toolResult.errorType)
        response = { AgentToolCallResult(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, errorType = "EXECUTION_TIMEOUT") }
        assertFalse(secure.execute(read).outcomeUncertain)
        response = { error("disconnected") }
        val failed = secure.execute(read)
        assertFalse(failed.isSuccess)
        assertFalse(failed.outcomeUncertain)
        assertFalse(secure.hasUnresolvedWrite())
        assertTrue(db.isEmpty())
    }

    private val peerRequest = request.copy(
        autonomousContext = null, clientOperationId = "original-device-op",
        caller = TrustedCallerPrincipal.remoteDevice("paired", "Fixture", "ab".repeat(32))
    )

    @Test fun remoteConfirmationFailureKeepsJournalUntilOriginalKeyConfirmed() = runBlocking {
        val rows = InMemoryRemoteOperationLedger()
        var confirmationAvailable = false
        val flaky = object : RemoteOperationLedger by rows {
            override fun save(record: PersistedRemoteOpRecord) =
                (confirmationAvailable || record.state != "CONFIRMED_SUCCESS") && rows.save(record)
        }
        val server = SecureToolExecutor(transport, gate, journal, remoteOperationLedger = flaky)
        val first = server.execute(peerRequest)
        assertEquals("OPERATION_EVIDENCE_PERSIST_FAILED", first.blockedStatus)
        assertNotNull(journal.load())
        confirmationAvailable = true
        assertEquals(ToolExecutionStatus.REPLAYED, server.execute(peerRequest).toolResult.status)
        assertNull(journal.load())
        assertEquals(1, db.size)
        assertEquals(1, calls.map { it.idempotencyKey }.distinct().size)
    }

    @Test fun lateReplyCannotRecreateRevokedRemoteRecord() = runBlocking {
        val rows = InMemoryRemoteOperationLedger()
        val server = SecureToolExecutor(transport, gate, journal, remoteOperationLedger = rows)
        response = { server.cancelPendingRequestsForDevice(peerRequest.caller.deviceId); it }
        val op = checkNotNull(server.execute(peerRequest).pendingWriteRetry)
        assertNull(rows.find(op.callerNamespace, trust.grantScopeKey, op.aapToolName, op.idempotencyKey))
        assertEquals("MANUAL_VERIFICATION_REQUIRED", server.retryUnresolvedWrite(op).errorType)
        assertTrue(server.hasUnresolvedWrite())
        assertEquals(1, calls.size)
    }

    @Test fun dismissingUnknownRemoteWriteDoesNotAuthorizeAutomaticReplay() = runBlocking {
        response = { AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN) }
        val op = checkNotNull(secure.execute(peerRequest).pendingWriteRetry)
        assertTrue(secure.dismissUnresolvedWrite(op.operationId))
        val result = secure.execute(peerRequest)
        assertEquals("MANUAL_VERIFICATION_REQUIRED", result.blockedStatus)
        assertEquals(1, calls.size)
    }

    @Test fun authenticatedRemoteReceiptWithheldByEgressIsACommitWithoutOutput() = runBlocking {
        live = definition.copy(trustRef = trust.copy(deviceId = "peer", transportKind = "https-mtls"))
        response = { it.copy(output = null, remoteEgressDenied = true) }
        val res = secure.execute(request.copy(trustRef = live.trustRef, expectedToolDefinition = live))
        assertTrue(res.toolResult.remoteEgressDenied)
        assertTrue(res.isSuccess)
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row().state)
        assertFalse(row().cloudEgressApproved)
        assertTrue(row().cloudEgressBlocked)
        assertNull(journal.load())
    }

    @Test fun approvalPausesButGuardsAndLedgerConsumeTheSameRemainingBudget() = runBlocking {
        var now = 0L
        var waited = 0L
        val clock = ActiveDeadline(1_000, { waited += it }) { now }
        val delayed = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                now += 4_000_000_000L
                return request.approve()
            }
        }
        val executor = SecureToolExecutor(transport, delayed, journal, autonomousOperationLedger = ledger)
        val receipt = withContext(clock) {
            executor.execute(request.copy(
                timeoutMs = 500, verificationBudgetMs = 4_000,
                verifySources = { now += 300_000_000; true }
            ))
        }
        assertTrue(receipt.isSuccess)
        assertEquals(4_000_000_000L, waited)
        assertEquals(300L, clock.elapsedMs())
        assertEquals(500L, calls.single().timeoutMs)
        assertEquals(200L, calls.single().verificationBudgetMs)
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row().state)
    }

    @Test fun exhaustedAfterApprovalIsNotAnUnknownOrDispatchedWrite() = runBlocking {
        var now = 0L
        val result = withContext(ActiveDeadline(100) { now }) {
            secure.execute(request.copy(verifySources = { now += 105_000_000; true }))
        }
        assertFalse(result.isSuccess)
        assertFalse(result.outcomeUncertain)
        assertFalse(secure.hasUnresolvedWrite())
        assertTrue(calls.isEmpty() && db.isEmpty())
    }

    @Test fun slowInventoryTerminatesOnceBeforeAnyModelOrCall() = runBlocking {
        val slow = object : AgentToolExecutor by transport {
            override suspend fun prepareLocalApps(appIds: Set<String>?) { delay(5_000) }
        }
        val runtime = AgentRuntime(slow, gate, InMemoryCloudEgressStore(), limits = AgentRunLimits(maxRunActiveDurationMs = 50))
        val events = async(start = CoroutineStart.UNDISPATCHED) { runtime.events.take(2).toList() }
        val model = object : ModelProvider {
            override val providerName = "Test"
            override val modelId = "Test"
            override val providerFingerprint = "Test"
            override val endpointHost = "test.invalid"
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "test")
            override suspend fun complete(request: ModelRequest): ModelResult = error("unexpected inference")
        }
        val result = runtime.executeRun("Set an alarm", emptyList(), model)
        assertEquals(RunState.FAILED, result.finalState)
        assertEquals(RunState.FAILED, runtime.status.value.state)
        assertEquals(0, result.totalModelTurns)
        assertTrue(withTimeout(1_000) { events.await() }.last() is AgentRunEvent.RunFailed)
        assertTrue(calls.isEmpty())
    }

    @Test fun traceIsBoundedAndScopedToItsOwnTaskIncludingAsyncFailures() = runBlocking {
        val trace = TaskTrace()
        withContext(trace) {
            withContext(Dispatchers.Default) {
                assertSame(trace, TaskTrace.current())
                runCatching { traceStage(TraceStage.MODEL) { throw CancellationException("private-fixture") } }
            }
            repeat(1_050) { traceStage(TraceStage.GOAL) { Unit } }
        }
        assertNull(TaskTrace.current())
        assertEquals(1024, trace.snapshot().size)
        assertEquals(27, trace.dropped)
        assertEquals(TraceResult.CANCELLED, trace.snapshot().first().result)
        assertFalse(trace.snapshot().toString().contains("private-fixture"))
    }

    @Test fun replyDeliveredDuringTimeoutStillNeedsAValidWriteReceipt() = runBlocking {
        // A non-cancellable adapter may finish during timeout cancellation.
        response = { receipt ->
            try { delay(2_000); receipt } catch (_: CancellationException) { receipt }
        }
        val result = secure.execute(request.copy(timeoutMs = 80))
        assertTrue(result.isSuccess)
        assertEquals(1, calls.size)
        assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row().state)
        assertFalse(secure.hasUnresolvedWrite())
    }

    @Test fun replyWithoutEvidenceDuringTimeoutRemainsUnknown() = runBlocking {
        response = { receipt ->
            try { delay(2_000); receipt } catch (_: CancellationException) { receipt.copy(output = null) }
        }
        val result = secure.execute(request.copy(timeoutMs = 80))
        assertTrue(result.outcomeUncertain)
        assertEquals(1, db.size)
        assertEquals(AutonomousOperationState.OUTCOME_UNKNOWN, row().state)
        assertEquals(calls.single().idempotencyKey, journal.load()?.idempotencyKey)
    }
}
