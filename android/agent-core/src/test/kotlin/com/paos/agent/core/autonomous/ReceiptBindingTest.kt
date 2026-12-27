package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.RunState
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ReceiptBindingTest {
    private val update = TaskEvidenceRef(
        "s", "c", "paos.calendar", "Calendar", "calendar.update", SideEffect.WRITE, "SUCCESS",
        writeCommitted = true, targetObjectIdArg = "evt-A", businessObjectId = "evt-A",
        localVerifiedFields = mapOf("startAt" to "2030-06-02T09:15:00Z")
    )
    private fun fast(goal: String, vararg evidence: TaskEvidenceRef) = GoalVerifier().verifyFastPath(
        goal, AgentRunResult("run", RunState.COMPLETED, "Done", emptyList()), evidence.toList(), true
    )

    @Test fun objectIdsAreOpaqueAndTheArgumentsCannotOverrideAContradictoryReceipt() {
        val goal = "Update calendar event evt-ABC to 09:15"
        val correct = update.copy(targetObjectIdArg = "evt-ABC", businessObjectId = "evt-ABC")
        assertEquals(GoalVerificationStatus.COMPLETED, fast(goal, correct).status)
        for (wrong in listOf(correct.copy(businessObjectId = "evt-abc"),
            correct.copy(targetObjectIdArg = "evt-xyz"), correct.copy(businessObjectId = "evt-xyz"))) {
            assertEquals("TARGET_OBJECT_ID_MISMATCH", fast(goal, wrong).unverifiedReasonCode)
        }
    }

    @Test fun objectAndTimeMustBeSatisfiedByTheSameOperation() {
        val goal = "Update calendar event evt-target to 09:15"
        val wrongTime = update.copy(
            targetObjectIdArg = "evt-target", businessObjectId = "evt-target",
            localVerifiedFields = mapOf("startAt" to "2030-06-02T10:15:00Z")
        )
        assertEquals("BUSINESS_CONTENT_MISMATCH", fast(goal, update, wrongTime).unverifiedReasonCode)
    }

    @Test fun replayAndLedgerMirrorCannotSatisfyTwoWritesEvenWhenOnlyOneCarriesLogicalId() {
        val committed = update.copy(
            aapToolName = "calendar.create", targetObjectIdArg = null, logicalOperationId = "op", idempotencyKey = "one-key"
        )
        val mirror = committed.copy(logicalOperationId = null, status = "REPLAYED")
        for (evidence in listOf(listOf(committed, mirror), listOf(mirror, committed))) {
            val result = fast("Schedule 2 meetings", *evidence.toTypedArray())
            assertEquals(1, result.writeCommittedCount)
            assertEquals("INSUFFICIENT_WRITE_COUNT", result.unverifiedReasonCode)
        }
    }

    @Test fun contradictoryReceiptsStayUnverifiedAndAreNotCountedTwice() {
        val committed = update.copy(logicalOperationId = "op", targetGrantScopeKey = "original", appInstanceGeneration = "g1", businessRevision = 1)
        for (late in listOf(committed.copy(businessRevision = 2), committed.copy(targetGrantScopeKey = "other"),
            committed.copy(appInstanceGeneration = "g2"), committed.copy(appId = "sample.books"),
            committed.copy(localVerifiedFields = mapOf("startAt" to "2030-06-02T07:00:00Z")),
            committed.copy(businessObjectId = "evt-other"))) {
            val report = fast("Update calendar event", committed, late)
            assertEquals(GoalVerificationStatus.UNVERIFIED, report.status)
            assertEquals("CONFLICTING_WRITE_RECEIPTS", report.unverifiedReasonCode)
            assertEquals(1, report.writeCommittedCount)
        }
    }

    @Test fun objectRevisionAndExplicitRejectionChecksBelongToKnownContracts() {
        val args = buildJsonObject { put("eventId", "evt-1"); put("expectedRevision", 4) }
        fun receipt(rev: Int, id: String = "evt-1", updated: Boolean = true) = buildJsonObject {
            put("eventId", id); put("updated", updated); put("revision", rev); put("revisionMismatch", false)
        }
        assertTrue(BusinessOutcomes.consistentWrite("paos.calendar", "calendar.update", args, receipt(5)))
        for (wrong in listOf(receipt(4), receipt(5, id = "evt-2"), receipt(5, updated = false))) {
            assertFalse(BusinessOutcomes.consistentWrite("paos.calendar", "calendar.update", args, wrong))
            assertTrue(BusinessOutcomes.consistentWrite("sample.books", "calendar.update", args, wrong))
        }
    }

    @Test fun unrecognizedAppCannotClaimToHaveRegisteredAlarmOrCreatedTodo() {
        val unknown = update.copy(
            appId = "example.unknown", aapToolName = "todo.create",
            businessOutcome = BusinessOutcome.ALARM_REGISTERED
        )
        val partial = update.copy(
            appId = "paos.alarm", aapToolName = "alarm.create",
            businessOutcome = BusinessOutcome.ALARM_NOT_REGISTERED
        )
        val result = fast("Set an alarm and create a todo", unknown, partial)
        assertNotEquals(GoalVerificationStatus.COMPLETED, result.status)
        assertFalse(result.summary.contains("To-do created"))
        assertFalse(result.summary.contains("registered with Android"))
    }

    @Test fun metadataKeepsRevisionWithItsObjectAndNeverTruncatesAnIdentifier() {
        val metadata = LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(buildJsonObject {
            put("revision", 99)
            put("item", buildJsonObject { put("id", "b1"); put("revision", 2) })
        })
        assertEquals(BusinessReceiptMetadata("b1", 2), metadata)
        val tooLong = LogicalIdempotencyKeyGenerator.extractBusinessReceiptMetadata(buildJsonObject {
            put("id", "x".repeat(129)); put("revision", 2)
        })
        assertNull(tooLong.businessObjectId)
        assertNull(tooLong.businessRevision)
    }
}
