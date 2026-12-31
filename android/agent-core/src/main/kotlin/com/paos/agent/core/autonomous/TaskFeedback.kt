package com.paos.agent.core.autonomous

import com.paos.agent.core.ToolExecutionRecord
import com.paos.protocol.SideEffect

/** UI only. Never feed a model's step summary back as evidence of a write. */
internal object TaskFeedback {
    private val lookup = Regex("""^(?:请|帮我)?(?:查询|查找|找出|报告|显示|列出|告诉我|查看|find |report |show |list |look up )""", RegexOption.IGNORE_CASE)
    private fun String.zh() = any { it in '一'..'鿿' }

    fun clarification(goal: String, reason: String, tool: String): String {
        val zh = goal.zh()
        return when {
            reason.contains("branch") -> if (zh) "请确认判断条件和对应操作。现有资料不足以确定该执行哪一步。"
                else "Please confirm the condition and action. The records do not establish which branch applies."
            reason.contains("ordered reference") -> if (zh) "请分别说明每项要使用的来源和目标字段。尚未按顺序代填。"
                else "Which source should fill each field? I could not safely infer that from the order."
            reason.contains("excerpt") -> if (zh) "请确认要引用的笔记和要点，当前摘要与原文不符。"
                else "Please confirm the note and key points. The proposed summary does not match the source."
            tool.startsWith("alarm.") -> if (zh) "请确认闹钟的日期和时间，当前建议与要求不符。"
                else "Please confirm the date and time for the alarm. The proposed time does not match."
            tool.startsWith("notes.") -> if (zh) "请确认笔记标题和正文。" else "Please confirm the note title and text."
            else -> if (zh) "请确认要修改的对象和具体内容。" else "Please confirm the item and intended change."
        }
    }

    /** On revocation/cancellation show only the commit count, never titles, IDs or model text. */
    fun stopped(goal: String, records: List<ToolExecutionRecord>): String? {
        val count = records.map { TaskEvidenceRef.fromToolRecord("stopped",it) }
            .filter { it.writeCommitted && !it.outcomeUncertain }
            .distinctBy { it.logicalOperationId ?: it.idempotencyKey ?: it.toolCallId }.size
        if (count == 0) return null
        return if (goal.zh()) "任务已停止。已有 $count 项操作确认提交，其他结果请到应用中核对。"
            else "Task stopped. $count action(s) confirmed. Check the apps for any remaining results."
    }

    fun reply(
        goal: String, report: GoalVerificationReport, evidence: List<TaskEvidenceRef>, fallback: String?,
        question: String? = null
    ): String {
        val zh = goal.zh()
        val done = evidence.filter { it.writeCommitted && !it.outcomeUncertain }.distinctBy {
            it.logicalOperationId ?: it.idempotencyKey ?: "${it.stepId}/${it.toolCallId}"
        }
        val reason = report.unverifiedReasonCode
        val complete = report.status == GoalVerificationStatus.COMPLETED
        val unknown = reason == "OUTCOME_UNKNOWN_WRITE" || evidence.any { it.outcomeUncertain }
        val condition = com.paos.agent.core.ConditionEvidence.applies(goal)
        if (reason in setOf("CONFLICTING_WRITE_RECEIPTS", "OPERATION_LEDGER_UNAVAILABLE"))
            return if (zh) "暂时无法核对操作记录，请先到应用中检查，避免重复操作。" else "Cannot verify saved actions. Check the app before retrying."
        if (reason == "BUSINESS_CONTENT_MISMATCH") return if (zh)
            "[FAILED] 保存的内容与要求不符。请先核对应用中的记录，避免重复创建。"
        else "[FAILED] The saved details differ from your request. Check the app before retrying."
        if (done.isNotEmpty() && !unknown && evidence.any { it.status == "STALE_READ" || it.status == "DENIED_PERMISSION" })
            return if (zh) "已确认提交 ${done.size} 项操作。权限或来源已变化，无法继续核对。"
                else "${done.size} action(s) confirmed. Access or source changed. Further verification is unavailable."
        if (done.any { it.businessOutcome != null } && !unknown && question == null) return report.summary
        if (!complete && !unknown && done.isEmpty() && reason == "FAST_PATH_FAILED" &&
            fallback != null && com.paos.agent.core.SummaryAnswer.incomplete(fallback) &&
            evidence.all { it.sideEffect == SideEffect.READ_ONLY && !it.cloudEgressBlocked }) return fallback
        if (complete && done.isEmpty() && !unknown) return if (condition) report.summary else fallback.orEmpty()
        val lines = mutableListOf<String>()
        for ((kind, items) in done.groupBy { it.appId to it.aapToolName }) {
            val result = items.first().businessOutcome
            if (result != null) {
                lines += result.message(zh)
                continue
            }
            if (kind == ("paos.todo" to "todo.complete")) {
                lines += if (zh) "待办已标记完成。" else "To-do marked complete."
                continue
            }
            if (kind == ("paos.expense" to "expense.create")) {
                if (!unknown) lines += items.map { EntryFeedback.receipt(it, zh) }
                continue
            }
            val noun = when (kind) {
                "paos.notes" to "notes.create" -> if (zh) "笔记" else "Note"
                "paos.calendar" to "calendar.create" -> if (zh) "日程" else "Calendar event"
                "paos.todo" to "todo.create" -> if (zh) "待办" else "To-do"
                else -> continue
            }
            val count = if (items.size > 1) " ×${items.size}" else ""
            val title = items.singleOrNull()?.localVerifiedFields?.get("title")?.takeIf {
                it.length in 1..64 && it in goal && it.none(Char::isISOControl) && !items.first().cloudEgressBlocked
            }
            lines += if (zh) "${noun}已创建$count" + (title?.let { "《$it》" } ?: "") + "。"
                else "$noun created$count" + (title?.let { " “$it”" } ?: "") + "."
        }
        if (complete && lines.isEmpty() && !condition && !unknown) return report.summary
        // Keep the answer to an explicit lookup alongside the verified write.
        // Only echo labels that were actually returned AND present in the approved
        // response. Never append the model's unverified claims about side effects.
        if (complete && !condition && lookup.containsMatchIn(goal) && !fallback.isNullOrBlank()) {
            val read = evidence.singleOrNull { it.sideEffect == SideEffect.READ_ONLY && it.status == "SUCCESS" &&
                it.cloudEgressApproved && !it.cloudEgressBlocked && !it.permissionDenied && !it.outcomeUncertain }
            val labels = read?.localVerifiedFields.orEmpty().filterKeys { it.startsWith("listRef.") && it.endsWith(".label") }
                .values.filter { it.length in 2..80 && it in fallback && it.none { c -> c.isISOControl() || c in '\u202a'..'\u202e' } }
            if (labels.isNotEmpty()) lines.add(0, (if (zh) "查到" else "Found ") +
                labels.distinct().joinToString(if (zh) "、" else ", ") { "“$it”" })
        }
        val rejection = evidence.lastOrNull { it.permissionDenied || it.businessRejected || it.status.startsWith("DENIED_") }
        val detail = when {
            unknown -> if (zh) "有操作结果未知。请先核对应用记录，只重试原操作。" else "Write outcome unknown. Check the app and retry only the original action."
            question != null -> question
            complete -> if (lines.isEmpty()) report.summary else ""
            reason == "MISSING_REQUESTED_READ" -> report.summary
            rejection?.status == "USER_REJECTED" -> if (zh) "已拒绝后续操作，未执行该请求。" else "Approval denied. That action was not performed."
            rejection?.aapToolName == "expense.create" && rejection.businessRejected ->
                if (zh) "记账被拒绝。请检查账本是否已变化或当天已有同金额记录。若确为另一笔，请在重复提醒中选择另记并重新审批。"
                else "Entry rejected. Check the ledger for changes or the same amount that day. Choose a separate purchase only if appropriate, then approve again."
            rejection?.businessRejected == true -> if (zh) "应用拒绝了操作，请核对目标和内容。" else "The app rejected the action. Check the item and details."
            rejection?.status == "DENIED_UNAVAILABLE" -> {
                val app = when (rejection.appId) {
                    "paos.alarm" -> if (zh) "闹钟" else "Alarm"
                    "paos.todo" -> if (zh) "待办" else "Todo"
                    "paos.notes" -> if (zh) "笔记" else "Notes"
                    "paos.calendar" -> if (zh) "日历" else "Calendar"
                    else -> if (zh) "目标应用" else "The target app"
                }
                if (zh) "${app}暂时不可用。" else "$app is unavailable."
            }
            rejection != null || reason == "REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE" ->
                if (zh) "未获所需权限，或目标功能不可用。请检查应用授权。" else "Permission denied or capability unavailable. Check app access."
            done.isEmpty() && reason == "REQUIRED_WRITE_NOT_EXECUTED" &&
                evidence.none { it.sideEffect != SideEffect.READ_ONLY } &&
                Regex("记账|记一笔|记录一笔|记到账本里").containsMatchIn(goal) ->
                if (Regex("不要|别记|不记").containsMatchIn(goal)) "没有新增消费。"
                else "未记账。请明确一笔消费的金额、币种和类别，例如“记一笔交通消费 8 元”。"
            done.isEmpty() && reason in setOf("REQUIRED_WRITE_NOT_EXECUTED", "REQUIRED_DELETE_NOT_EXECUTED") &&
                GoalRequirementExtractor.extract(goal).any { it.expectedAppIdHint == "paos.calendar" } -> {
                if (reason == "REQUIRED_DELETE_NOT_EXECUTED")
                    if (zh) "请指定要删除的日程名称和日期。还没有删除任何日程。" else "Which event should I delete? Include its date. Nothing was deleted."
                else if (zh) "请指定要操作的日程和具体时间。" else "Which event and what time do you mean?"
            }
            condition -> clarification(goal, "branch", "")
            BusinessOutcomes.isAlarmRequest(goal) || reason?.startsWith("ALARM_") == true -> report.summary
            reason == "WRITE_COMMITTED_VERIFICATION_RESTRICTED" -> if (zh) "已保存，但隐私授权限制了后续核实。" else "Saved. Privacy settings prevented further verification."
            else -> if (zh) "未能核实全部要求，请检查应用中的结果。" else "Could not verify all requested actions. Check the app."
        }
        if (!complete && lines.isNotEmpty() && question == null) lines += if (zh) "其余步骤未完成。" else "Remaining steps are incomplete."
        if (detail.isNotBlank()) lines += detail
        return lines.joinToString("\n")
    }

    /** A model can return a tool envelope instead of an answer. Render only the
     * approved list projection. No raw bodies, keys, tool diagnostics or IDs. */
    fun listReply(goal: String, text: String, records: List<ToolExecutionRecord>): String {
        if (!text.contains("\"sourceAppId\"") && !text.contains("\"expandedAppIds\"")) return text
        val zh = goal.zh()
        val read = records.singleOrNull { it.sideEffect == SideEffect.READ_ONLY && it.status == "SUCCESS" }
        val safe = if (zh) "无法整理查询结果，请在应用中查看。" else "Could not summarize the results. Check the app."
        if (read == null || read.cloudEgressBlocked || !read.cloudEgressApproved ||
            records.any { it.sideEffect != SideEffect.READ_ONLY }) return safe
        val fields = read.verifiedBusinessFields
        return fields["listPreview"] ?: safe
    }
}
