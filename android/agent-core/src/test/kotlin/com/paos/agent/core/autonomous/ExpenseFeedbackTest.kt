package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionRecord
import com.paos.protocol.SideEffect
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Test

class ExpenseFeedbackTest {
    private fun saved(amount: String = "45", currency: String = "CNY"): TaskEvidenceRef {
        val output = buildJsonObject {
            put("amount",amount)
            put("currency",currency)
            put("category","transport")
            put("date","2026-12-26")
            put("note","do not echo")
            put("approvedHash","never echo")
        }
        val row = ToolExecutionRecord("c","paos.expense","Expense","expense.create",
            "expense__create",SideEffect.WRITE,listOf("amount"),"SUCCESS",
            businessObjectId = "r", verifiedBusinessFields = EntryFeedback.project(output))
        return TaskEvidenceRef.fromToolRecord("step",row)
    }

    private fun answer(row: TaskEvidenceRef, state: GoalVerificationStatus = GoalVerificationStatus.COMPLETED) =
        TaskFeedback.reply("请记账午饭48元",GoalVerificationReport(state,"model"),listOf(row),"已记账 48 元")

    @Test fun usesFinalVerifiedFieldsOnlyAndOmitsFromCheckpoints() {
        val row = saved()
        check(answer(row) == "已记账 CNY 45.00\n交通 · 2026-12-26 · PAOS Expense")
        check("USD 9.90" in answer(saved("9.9","USD")))
        check("JPY 128\n" in answer(saved("128","JPY")))
        check("128.1" !in answer(saved("128.1","JPY")))
        check("45.00" in answer(row.copy(cloudEgressBlocked = true, status = "SUCCESS_EGRESS_DENIED"),
            GoalVerificationStatus.PARTIALLY_COMPLETED))
        check(row.localVerifiedFields.keys == setOf("amount","currency","category","date"))
        val checkpoint = Json.encodeToString(row)
        check("2026-12-26" !in checkpoint && "transport" !in checkpoint && "CNY" !in checkpoint)
    }

    @Test fun unknownAndDeclinedNeverEchoModelOrReceipt() {
        val unknown = saved().copy(outcomeUncertain = true, writeCommitted = false, status = "OUTCOME_UNKNOWN")
        val declined = saved().copy(writeCommitted = false, status = "BUSINESS_REJECTED",businessRejected = true)
        for (row in listOf(unknown,declined)) {
            val reply = answer(row, GoalVerificationStatus.FAILED)
            check("已记账" !in reply && "45" !in reply && "48" !in reply)
        }
        check("未知" in answer(unknown,GoalVerificationStatus.WAITING_USER))
        check("拒绝" in answer(declined,GoalVerificationStatus.FAILED))
    }

    @Test fun userCancellationIsNotAnErrorOrSuccess() {
        val base = AgentRunResult("run",RunState.FAILED,null,emptyList())
        for (refused in listOf(true,false)) {
            val result = EntryFeedback.cancelled(base,"请记账",refused)
            check(result.finalState == RunState.CANCELLED && result.partialAssistantText == result.assistantMessage)
            check((if (refused) "拒绝" else "取消") in result.assistantMessage.orEmpty())
            check(!result.hasUncertainWrite && !result.hadSideEffects)
            check(EntryFeedback.cancelled(base.copy(hasUncertainWrite = true),"请记账",refused).finalState != RunState.CANCELLED)
        }
    }
}
