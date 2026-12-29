package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Only the app transport and user decision are test doubles. All dispatch,
 * read-back, authorization, retry and journal decisions run in the real executor. */
class SourceReadChecksTest {
    private val schema = buildJsonObject { put("type", "object") }
    private val read = AgentCallableTool(
        AgentAppTrustRef("local-android", "android-binder", "calendar-app", "paos.calendar", "Calendar"),
        "calendar.list", "Read appointments", schema, schema, listOf("calendar.read"),
        SideEffect.READ_ONLY, false, DataClassification.PRIVATE_CONTENT, appInstanceGeneration = "calendar-1"
    )
    private val write = AgentCallableTool(
        AgentAppTrustRef("local-android", "android-binder", "alarm-app", "paos.alarm", "Alarm"),
        "alarm.create", "Create alarm", schema, schema, listOf("alarm.write"),
        SideEffect.WRITE, true, DataClassification.METADATA, appInstanceGeneration = "alarm-1"
    )
    private val alarm = buildJsonObject { put("date", "2030-06-02"); put("hour", 7); put("minute", 0) }
    private fun query(offset: Int) = buildJsonObject {
        put("rangeStart", "2030-06-02T00:00:00Z")
        put("rangeEnd", "2030-06-03T00:00:00Z")
        put("offset", offset)
    }

    private fun page(id: String, revision: Int) = buildJsonObject {
        put("items", buildJsonArray {
            add(buildJsonObject { put("eventId", id); put("revision", revision); put("startAt", "2030-06-02T08:00:00Z") })
        })
    }

    private val checks = SourceReadChecks()
    private val journal = InMemoryPendingWriteJournal()
    private val data = mutableMapOf(query(0) to page("a", 1), query(1) to page("b", 1))
    private val calls = mutableListOf<AgentToolCallRequest>()
    private val writes get() = calls.filter { it.aapToolName == write.aapToolName }
    private var active: AgentCallableTool? = read
    private var activeWrite: AgentCallableTool? = write
    private var providerGeneration = read.appInstanceGeneration
    private var targetGeneration = write.appInstanceGeneration
    private var onApproval: () -> Unit = {}
    private var onRead: () -> Unit = {}
    private var writeStatus = ToolExecutionStatus.SUCCESS
    private var approvals = 0
    private var memoryAuthorized = true

    private val transport = object : AgentToolExecutor {
        override suspend fun listAuthorizedTools() = listOfNotNull(active, activeWrite)
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) =
            if (trustRef == read.trustRef) providerGeneration else targetGeneration

        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            calls += request
            if (request.aapToolName == read.aapToolName) {
                onRead()
                if (request.expectedAppInstanceGeneration != providerGeneration)
                    return AgentToolCallResult(ToolExecutionStatus.FAILED, errorType = "APP_INSTANCE_CHANGED")
                val page = data[request.arguments] ?: return AgentToolCallResult(ToolExecutionStatus.FAILED)
                return AgentToolCallResult(ToolExecutionStatus.SUCCESS, page)
            }
            assertEquals(write.aapToolName, request.aapToolName)
            assertNotNull(request.idempotencyKey)
            return AgentToolCallResult(writeStatus, if (writeStatus == ToolExecutionStatus.OUTCOME_UNKNOWN) null else
                buildJsonObject {
                    put("id", "one"); put("alarmId", "one"); put("revision", 1)
                    put("saved", true); put("registered", true); put("matchesRequest", true)
                    put("deleted", false); put("enabled", true); put("state", "SCHEDULED")
                })
        }
    }
    private val secure = SecureToolExecutor(transport, object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            assertEquals(write.aapToolName, request.aapToolName)
            approvals++
            onApproval()
            return request.approve()
        }
    }, journal)

    private fun request(vararg offsets: Int): SecureToolExecutionRequest {
        val requested = offsets.map { read.aapToolName to query(it) }
        val verify = checks.pin(requested, secure, "test", 2000) {
            if (memoryAuthorized) null else "MEMORY_REVOKED"
        }
        return SecureToolExecutionRequest(
            TrustedCallerPrincipal.localAgent(), "test", write.trustRef, write.aapToolName,
            arguments = alarm, expectedToolDefinition = write, verifySources = verify
        )
    }

    init {
        data.forEach { (args, output) -> checks.observe(read, args, output) }
    }

    private suspend fun assertBlocked(req: SecureToolExecutionRequest) {
        val result = secure.execute(req)
        assertEquals("SOURCE_INVALIDATED", result.blockedStatus)
        assertFalse(result.outcomeUncertain)
        assertTrue(writes.isEmpty())
        assertNull(journal.load())
        assertFalse(secure.hasUnresolvedWrite())
    }

    @Test fun replacedOrUnreachableTargetIsRejectedBeforeApproval() = runBlocking {
        targetGeneration = "new-instance"
        assertEquals("APP_INSTANCE_CHANGED", secure.execute(request(0)).blockedStatus)
        targetGeneration = null
        assertEquals("APP_UNAVAILABLE", secure.execute(request(0)).blockedStatus)
        assertEquals(0, approvals)
        assertTrue(calls.isEmpty())
        assertNull(journal.load())
    }

    @Test fun unchangedSnapshotReadsEachPageOnceBeforeTheOnlyWrite() = runBlocking {
        val outcome = secure.execute(request(0, 1, 0))
        assertTrue(outcome.isSuccess)
        assertEquals(1, approvals)
        assertEquals(listOf(query(0), query(1), alarm), calls.map { it.arguments })
        assertEquals(listOf("calendar-1", "calendar-1", "alarm-1"), calls.map { it.expectedAppInstanceGeneration })
        assertEquals(1, writes.size)
    }

    @Test fun newRevisionDuringApprovalCannotRewriteThePinnedEvidence() = runBlocking {
        onApproval = {
            data[query(1)] = page("b", 2)
            checks.observe(read, query(1), data.getValue(query(1)))
        }
        assertBlocked(request(0, 1))
        assertEquals(2, calls.size)
    }

    @Test fun insertedEarlierEventOrDeletedPageInvalidatesOrder() = runBlocking {
        onApproval = { data[query(0)] = page("new-first", 1) }
        assertBlocked(request(0, 1))
        data.remove(query(1))
        assertBlocked(request(1))
    }

    @Test fun lostSourcePermissionBeforeOrDuringRecheckCancelsDispatch() = runBlocking {
        onApproval = { active = null }
        assertBlocked(request(0))
        assertTrue(calls.isEmpty())
        onApproval = { active = read }
        onRead = { active = null }
        assertBlocked(request(0))
        assertEquals(1, calls.size)
    }

    @Test fun sameAppAndObjectsButDifferentGrantCannotBeApprovedAsTheOriginalSnapshot() = runBlocking {
        var epoch = 1
        checks.retainGrant(read) { epoch == 1 }
        onApproval = {
            epoch++
            checks.retainGrant(read) { epoch == 2 }
        }
        assertBlocked(request(0))
        assertFalse(checks.grantsCurrent())
        assertTrue(calls.isEmpty())
        val fresh = SourceReadChecks()
        fresh.retainGrant(read) { epoch == 2 }
        fresh.observe(read, query(0), data.getValue(query(0)))
        val verify = fresh.pin(listOf(read.aapToolName to query(0)), secure, "fresh", 2000)
        onApproval = {}
        assertTrue(secure.execute(request(0).copy(verifySources = verify)).isSuccess)
        assertEquals(1, writes.size)
    }

    @Test fun revocationDuringIdenticalPageRecheckDoesNotDispatchTheWrite() = runBlocking {
        var epoch = 0
        checks.retainGrant(read) { epoch == 0 }
        onRead = { epoch++ }
        assertBlocked(request(0))
        assertEquals(1, calls.size)
        assertEquals(1, approvals)
    }

    @Test fun regrantDoesNotEnableSameKeyRecoveryOnExpiredSources() = runBlocking {
        var epoch = 0
        checks.retainGrant(read) { epoch == 0 }
        writeStatus = ToolExecutionStatus.OUTCOME_UNKNOWN
        val pending = checkNotNull(secure.execute(request(0).copy(sourceGrantDenial = checks.retryGuard())).pendingWriteRetry)
        epoch++
        assertEquals("UNRESOLVED_WRITE_MISMATCH", secure.retryUnresolvedWrite(pending.copy(sourceGrantDenial = null)).errorType)
        assertEquals("SOURCE_INVALIDATED", secure.retryUnresolvedWrite(pending).errorType)
        assertEquals(pending.idempotencyKey, journal.load()?.idempotencyKey)
        assertTrue(secure.hasUnresolvedWrite())
        assertEquals(1, writes.size)
        assertEquals(2, calls.size)
    }

    @Test fun providerAndDiscoveryGenerationChangesAreBothFailClosed() = runBlocking {
        onApproval = { active = read.copy(appInstanceGeneration = "calendar-2") }
        assertBlocked(request(0))
        assertTrue(calls.isEmpty())
        onApproval = { active = read; providerGeneration = "calendar-2" }
        assertBlocked(request(0))
        assertEquals("calendar-1", calls.single().expectedAppInstanceGeneration)
    }

    @Test fun scopeAndSchemaArePartOfTheApprovedRead() = runBlocking {
        onApproval = { active = read.copy(trustRef = read.trustRef.copy(principalId = "replacement")) }
        assertBlocked(request(0))
        onApproval = { active = read.copy(outputSchema = buildJsonObject { put("type", "string") }) }
        assertBlocked(request(0))
        assertTrue(calls.isEmpty())
    }

    @Test fun missingArgumentsMissingGenerationAndClearedEvidenceNeverAuthorize() = runBlocking {
        assertBlocked(request(42))
        checks.observe(read.copy(appInstanceGeneration = null), query(0), data.getValue(query(0)))
        assertBlocked(request(0))
        checks.observe(read, query(1), null)
        assertBlocked(request(1))
        assertTrue(calls.isEmpty())
    }

    @Test fun memoryRevokedWhileReadingCalendarStopsTheWrite() = runBlocking {
        onRead = { memoryAuthorized = false }
        assertBlocked(request(0))
        assertEquals(1, calls.size)
    }

    @Test fun targetPermissionRevokedDuringSourceReadStopsWrite() = runBlocking {
        onRead = { activeWrite = null }
        val outcome = secure.execute(request(0))
        assertEquals("DENIED_PERMISSION", outcome.blockedStatus)
        assertEquals(1, calls.size)
        assertTrue(writes.isEmpty())
        assertNull(journal.load())
    }

    @Test fun retryCannotSubstituteOrDiscardTheOriginalLiveChecks() = runBlocking {
        writeStatus = ToolExecutionStatus.OUTCOME_UNKNOWN
        val pending = checkNotNull(secure.execute(request(0)).pendingWriteRetry)
        val dropped = secure.retryUnresolvedWrite(pending.copy(verifySources = null))
        val changed = secure.retryUnresolvedWrite(pending.copy(verifySources = { true }))
        assertEquals("UNRESOLVED_WRITE_MISMATCH", dropped.errorType)
        assertEquals("UNRESOLVED_WRITE_MISMATCH", changed.errorType)
        assertEquals(pending.idempotencyKey, journal.load()?.idempotencyKey)
        assertEquals(1, writes.size)
    }

    @Test fun unconfirmedWriteKeepsSameKeyAndRechecksAfterLostReply() = runBlocking {
        writeStatus = ToolExecutionStatus.OUTCOME_UNKNOWN
        val pending = checkNotNull(secure.execute(request(0)).pendingWriteRetry)
        assertEquals(pending.idempotencyKey, writes.single().idempotencyKey)
        writeStatus = ToolExecutionStatus.REPLAYED
        val replay = secure.retryUnresolvedWrite(pending)
        assertEquals(ToolExecutionStatus.REPLAYED, replay.status)
        assertEquals(1, approvals)
        assertEquals(2, calls.count { it.aapToolName == read.aapToolName })
        assertEquals(listOf(pending.idempotencyKey, pending.idempotencyKey), writes.map { it.idempotencyKey })
        assertFalse(secure.hasUnresolvedWrite())
    }

    @Test fun staleSourceNeverRedeliversAnUnconfirmedWrite() = runBlocking {
        writeStatus = ToolExecutionStatus.OUTCOME_UNKNOWN
        val pending = checkNotNull(secure.execute(request(0)).pendingWriteRetry)
        data[query(0)] = page("a", 2)
        val refused = secure.retryUnresolvedWrite(pending)
        assertEquals("SOURCE_INVALIDATED", refused.errorType)
        assertEquals(pending.idempotencyKey, journal.load()?.idempotencyKey)
        assertTrue(secure.hasUnresolvedWrite())
        assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", secure.execute(request(0)).blockedStatus)
        assertEquals(1, writes.size)
    }
}
