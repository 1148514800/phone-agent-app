package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.RunState
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GoalVerifierRegressionTest {
    private val verifier = GoalVerifier()
    private val event = TaskEvidenceRef(
        "s1", "calendar-call", "paos.calendar", "Calendar", "calendar.create", SideEffect.WRITE,
        "SUCCESS", writeCommitted = true, localVerifiedFields = mapOf(
            "startAt" to "2026-12-15T09:15:00+08:00",
            "endAt" to "2026-12-15T09:45:00+08:00"
        )
    )

    private fun fast(goal: String, vararg evidence: TaskEvidenceRef) = verifier.verifyFastPath(
        goal, AgentRunResult("run", RunState.COMPLETED, "Done", emptyList()),
        evidence.toList(), hasAuthorizedWriteTools = true
    )

    private fun planned(vararg evidence: TaskEvidenceRef, budgetReason: String? = null) = runBlocking {
        verifier.verify(
            userGoal = "Schedule a meeting",
            plan = TaskPlan("p", 1, "Schedule a meeting", listOf(
                PlanStep("s1", "Create event", status = PlanStepStatus.COMPLETED, suggestedTools = listOf("calendar__create"))
            )),
            evidenceRefs = evidence.toList(), hasUncertainWrite = false, cancelled = false, interrupted = false,
            budgetExhaustedReason = budgetReason, modelProvider = null, budget = ExecutionBudgetTracker(), livePolicyRecheck = null
        )
    }

    @Test
    fun scheduleAsANounDoesNotRequireWriteAccess() {
        for (query in listOf("Tell me my piano practice schedule", "Check my piano practice schedule again", "Show our team schedule for today")) {
            assertEquals(query, emptyList<GoalRequirement>(), GoalRequirementExtractor.extract(query))
        }
        for (command in listOf("Schedule piano practice", "Check my notes and schedule a meeting", "Update my team schedule")) {
            assertEquals(command, SideEffect.WRITE, GoalRequirementExtractor.extract(command).single().expectedSideEffect)
        }
    }

    @Test
    fun startTimeMatchesMinutesAndDateButNotOffsetOrEndTime() {
        assertEquals(GoalVerificationStatus.COMPLETED, fast("安排2026-12-15 9:15的会议", event).status)
        assertEquals(GoalVerificationStatus.COMPLETED, fast("Schedule 9:15 meeting", event).status)
        for (goal in listOf(
            "安排明天09:25的会议", "安排 09:45 会议", "安排 08:00 会议",
            "安排2026-12-15T09:30的会议", "安排2026-12-16 9:15的会议"
        )) {
            assertEquals(goal, "BUSINESS_CONTENT_MISMATCH", fast(goal, event).unverifiedReasonCode)
        }
    }

    @Test
    fun optionalConflictSlotAllowsSameDayRescheduling() {
        val goal = "安排 2026-12-15 10:00 日程，如果冲突就调整到空闲时间"
        assertEquals(GoalVerificationStatus.COMPLETED, fast(goal, event).status)
        assertEquals("BUSINESS_CONTENT_MISMATCH", fast(goal.replace("12-15", "12-16"), event).unverifiedReasonCode)
    }

    @Test
    fun quantitiesDistinguishDurationsFromMultipleOperations() {
        for (goal in listOf("Schedule 10:30 meeting", "Schedule 2 hours for a meeting", "安排2个小时的会议", "安排两个小时的会议")) {
            assertEquals(goal, 1, GoalRequirementExtractor.buildOperationQuotas(goal)["paos.calendar|CREATE"])
        }
        assertEquals(2, GoalRequirementExtractor.buildOperationQuotas("保存两条笔记")["paos.notes|CREATE"])
        assertEquals("INSUFFICIENT_WRITE_COUNT", fast("Schedule 3 meetings", event).unverifiedReasonCode)
    }

    @Test
    fun explicitNegativeStatusOverridesCompletionToolName() {
        val todo = TaskEvidenceRef("s1", "todo-call", "paos.todo", "Todo", "todo.complete", SideEffect.WRITE, "SUCCESS", writeCommitted = true)
        val goal = "把待办标记为完成"
        assertEquals(GoalVerificationStatus.COMPLETED, fast(goal, todo).status)
        assertEquals(GoalVerificationStatus.COMPLETED, fast(goal, todo.copy(localVerifiedFields = mapOf("status" to "completed"))).status)
        for (fields in listOf(mapOf("status" to "pending"), mapOf("completed" to "false"))) {
            assertEquals("BUSINESS_CONTENT_MISMATCH", fast(goal, todo.copy(localVerifiedFields = fields)).unverifiedReasonCode)
        }
    }

    @Test
    fun equalFailuresStraddlingSuccessStillLeaveAnUnrecoveredFailure() {
        val failed = event.copy(toolCallId = "retry", status = "FAILED", writeCommitted = false)
        assertEquals("FAST_PATH_TOOL_FAILURE", fast("Schedule a meeting", failed, event, failed).unverifiedReasonCode)
        assertEquals("PARTIAL_STEP_TOOL_FAILURE", planned(failed, event, failed).unverifiedReasonCode)
        assertEquals(GoalVerificationStatus.COMPLETED, planned(failed, failed, event).status)
        assertEquals(GoalVerificationStatus.COMPLETED, fast("Schedule a meeting", failed, event).status)
    }

    @Test
    fun exhaustedBudgetWithoutAnyFailedStepIsNotAReadDenial() {
        val report = planned(event, budgetReason = "MODEL_CALL_LIMIT")
        assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED, report.status)
        assertEquals("MODEL_CALL_LIMIT", report.unverifiedReasonCode)
    }
}
