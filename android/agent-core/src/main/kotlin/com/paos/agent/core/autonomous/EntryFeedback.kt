package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentRunResult
import com.paos.agent.core.RunState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate

/** Local display only. The call site passes the output accepted by ToolReceipts,
 * never a proposal, UI input, model response or persisted draft. */
internal object EntryFeedback {
    private val categories = mapOf(
        "food" to "餐饮", "transport" to "交通", "shopping" to "购物", "entertainment" to "娱乐",
        "housing" to "居住", "daily" to "日常生活", "other" to "其他"
    )
    private val fields = listOf("amount","currency","category","date")

    fun project(output: JsonObject?): Map<String,String> {
        val row = output ?: return emptyMap()
        return fields.associateWith { key ->
            (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return emptyMap()
        }
    }

    fun receipt(entry: TaskEvidenceRef, zh: Boolean): String {
        val generic = if (zh) "已记账，请在 PAOS Expense 中核对。" else "Recorded. Review the entry in PAOS Expense."
        if (!entry.writeCommitted || entry.outcomeUncertain || entry.status !in
            setOf("SUCCESS","REPLAYED","SUCCESS_EGRESS_DENIED") || entry.businessObjectId.isNullOrBlank())
            return if (zh) "请在 PAOS Expense 中核对结果。" else "Check the outcome in PAOS Expense."
        val row = entry.localVerifiedFields
        val currency = row["currency"]?.takeIf { it in setOf("CNY","JPY","USD") } ?: return generic
        val category = row["category"]?.takeIf { it in categories } ?: return generic
        val date = runCatching { LocalDate.parse(row["date"]) }.getOrNull() ?: return generic
        val scale = if (currency == "JPY") 0 else 2
        val value = row["amount"]?.takeIf { it.length in 1..22 && it.all { c -> c in '0'..'9' || c == '.' } }
            ?.toBigDecimalOrNull()?.takeIf { it.scale() <= scale && it.signum() > 0 } ?: return generic
        val amount = "$currency ${value.setScale(scale).toPlainString()}"
        return if (zh) "已记账 $amount\n${categories.getValue(category)} · $date · PAOS Expense"
            else "Recorded $amount\n$category · $date · PAOS Expense"
    }

    fun cancelled(result: AgentRunResult, goal: String, rejected: Boolean): AgentRunResult {
        if (result.hasUncertainWrite) return result
        val text = if (goal.any { it in '一'..'鿿' }) {
            if (rejected) "已拒绝记账，未新增消费。" else "已取消记账，未新增消费。"
        } else if (rejected) "Approval declined. No expense added." else "Cancelled. No expense added."
        return result.copy(finalState = RunState.CANCELLED, assistantMessage = text,
            partialAssistantText = text, verificationStatus = GoalVerificationStatus.CANCELLED.name)
    }
}
