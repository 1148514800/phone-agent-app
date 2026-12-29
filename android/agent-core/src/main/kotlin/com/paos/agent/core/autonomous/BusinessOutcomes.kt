package com.paos.agent.core.autonomous

import com.paos.agent.core.AlarmEvidence
import com.paos.agent.core.CalendarRequest
import com.paos.agent.core.CapabilityDemand
import com.paos.agent.core.ToolExecutionRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Local, bounded receipt evidence, independent of IPC success and the user's egress grant.
 * Only enum names enter the encrypted ledger. No label, time, raw issue or model prose.
 */
@Serializable
enum class BusinessOutcome(val verified: Boolean, private val zh: String, private val en: String) {
    ALARM_REGISTERED(true, "闹钟已保存并向系统注册。", "Alarm saved and registered with Android."),
    ALARM_DISABLED(true, "闹钟已保存，处于停用状态。", "Alarm saved and disabled."),
    ALARM_DELETED(true, "闹钟已删除。", "Alarm deleted."),
    ALARM_EXACT_DENIED(false, "闹钟已保存，但未注册。请在系统设置中允许精确闹钟。", "Alarm saved but not registered. Allow exact alarms in system settings."),
    ALARM_NOTIFICATIONS_DISABLED(false, "闹钟已保存，但未注册。请开启闹钟通知。", "Alarm saved but not registered. Enable alarm notifications."),
    ALARM_NOTIFICATION_RISK(false, "闹钟已注册，但通知已关闭，可能无法及时操作。请开启闹钟通知。", "Alarm registered, but notification controls may be unavailable. Enable alarm notifications."),
    ALARM_NOT_REGISTERED(false, "闹钟已保存，但未能确认系统注册。请检查闹钟设置。", "Alarm saved, but registration could not be confirmed. Check alarm settings."),
    ALARM_UNVERIFIED(false, "无法核实这次闹钟变更，请在闹钟中查看，避免重复创建。", "The alarm change could not be verified. Check the app before retrying.");

    fun message(chinese: Boolean) = if (chinese) zh else en
}

/** Only known application contracts opt into additional checks. Unknown receipts never opt in by field names. */
internal object BusinessOutcomes {
    private val writes = setOf("alarm.create", "alarm.update", "alarm.set_enabled", "alarm.delete")
    fun required(app: String, name: String) = app == "paos.alarm" && name in writes
    private val alarm = Regex("""闹钟|闹铃|叫我起床|(?:点|分|半|早|后|小时|分钟|[0-9])\s*叫我|叫醒我|\balarm(?:s)?\b|\bwake me(?: up)?\b""", RegexOption.IGNORE_CASE)
    private val set = Regex("""设置|设个|设一个|定个|定一个|叫我|叫醒我|\b(?:set|wake me)\b""")
    private val toggle = Regex("""关闭|停用|禁用|启用|开启|打开|\b(?:enable|disable|turn (?:on|off))\b""")
    private val qualified = Regex("""如果|若|建议|是否|要不要|不用|不要|\b(?:if|unless|should|recommend|advice|don't)\b""")
    fun isAlarmRequest(goal: String) = alarm.containsMatchIn(goal)
    fun isExplicitSet(text: String) = isAlarmRequest(text) && set.containsMatchIn(text) &&
        (!qualified.containsMatchIn(text) || conditionalAlarm(text))
    fun isExplicitToggle(text: String) = isAlarmRequest(text) && toggle.containsMatchIn(text) && !qualified.containsMatchIn(text)

    private val ifEvent = Regex("""(?:如果|若).{0,28}(?<!没)(?<!不)有.{0,128}(?:会议|例会|日程|航班)|\bif\b.{0,36}\b(?:meeting|event)s?\b""")
    private val additionalOrNegative = Regex("""待办|笔记|没有|无日程|不要|不创建|建议|否则|不然|\b(?:no|not|don't|nothing|todo|note|advice|instead|otherwise)\b""")
    fun conditionalAlarm(goal: String): Boolean {
        if (!isAlarmRequest(goal)) return false
        val text = goal.lowercase()
        return ifEvent.containsMatchIn(text) &&
            set.containsMatchIn(text) && !additionalOrNegative.containsMatchIn(text)
    }

    /** An empty page alone proves nothing. Require an authorized, complete result covering
     * the entire requested local day (including DST) and no other requested mutation. */
    fun emptyCalendar(
        goal: String, evidence: List<TaskEvidenceRef>, clock: Clock = Clock.systemDefaultZone()
    ): GoalVerificationReport? {
        if (!conditionalAlarm(goal) || evidence.any {
                it.writeCommitted || it.outcomeUncertain || it.permissionDenied || it.businessRejected ||
                    it.cloudEgressBlocked || it.status != "SUCCESS"
            }) return null
        val query = evidence.lastOrNull { it.appId == "paos.calendar" && it.aapToolName == "calendar.list" } ?: return null
        val empty = query.localVerifiedFields["emptyCalendar"] == "true"
        if (!query.cloudEgressApproved || !empty && query.localVerifiedFields["calendarNoMatch"] != "true") return null
        val start = runCatching { OffsetDateTime.parse(query.localVerifiedFields["rangeStart"]).toInstant() }.getOrNull() ?: return null
        val end = runCatching { OffsetDateTime.parse(query.localVerifiedFields["rangeEnd"]).toInstant() }.getOrNull() ?: return null
        val request = CalendarRequest.parse(goal, clock) ?: return null
        if (!request.conditional || request.eventId != null || !request.covers(start, end)) return null
        val tomorrow = LocalDate.now(clock).plusDays(1)
        val wholeDay = request.zone == clock.zone && request.day == tomorrow &&
            start == tomorrow.atStartOfDay(clock.zone).toInstant() &&
            end == tomorrow.plusDays(1).atStartOfDay(clock.zone).toInstant()
        val zh = goal.any { it in '一'..'龥' }
        return GoalVerificationReport(
            status = GoalVerificationStatus.COMPLETED,
            summary = when {
                empty && wholeDay && zh -> "明天没有日程，未创建闹钟。"
                empty && wholeDay -> "No events tomorrow. No alarm was created."
                zh -> "指定范围内没有匹配的日程，未创建闹钟。"
                else -> "No matching event in the requested range. No alarm was created."
            },
            verifiedEvidenceCount = evidence.size
        )
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    /**
     * Contradictions in known local contracts override a nominal success envelope.
     * Never infer semantics from an arbitrary provider's field names. A missing or
     * inconsistent reply does not prove that the mutation failed.
     */
    fun consistentWrite(app: String, name: String, args: JsonObject, output: JsonObject): Boolean {
        fun sameObject(key: String): Boolean {
            val id = args[key] as? JsonPrimitive ?: return false
            return id.isString && id.content.isNotBlank() && output[key] == id
        }
        return when (app to name) {
            "paos.notes" to "notes.delete" -> sameObject("noteId") && output.flag("deleted") == true
            "paos.todo" to "todo.delete" -> sameObject("todoId") && output.flag("deleted") == true
            "paos.calendar" to "calendar.delete" -> sameObject("eventId") && output.flag("deleted") == true
            "paos.todo" to "todo.complete" -> sameObject("todoId") && output.text("status") == "completed"
            "paos.calendar" to "calendar.update" -> sameObject("eventId") && output.flag("updated") == true &&
                output.flag("revisionMismatch") == false && nextRevision(args, output)
            "paos.calendar" to "calendar.create" -> "created" !in output ||
                (output.flag("created") == true && !output.text("eventId").isNullOrBlank() && output.number("revision") == 1L)
            else -> true
        }
    }

    private fun nextRevision(args: JsonObject, output: JsonObject): Boolean {
        val revision = output.number("revision") ?: return false
        return revision > 1L && args.number("expectedRevision") == revision - 1
    }

    /** Run on the trusted local IPC response, before egress and journal clearing, including same-key retry. */
    fun assess(app: String, name: String, args: JsonObject, output: JsonObject?): BusinessOutcome? {
        if (!required(app, name)) return null
        val unknown = BusinessOutcome.ALARM_UNVERIFIED
        val receipt = output ?: return unknown
        val id = receipt.text("id")?.takeIf { it.isNotBlank() } ?: return unknown
        val revision = receipt.number("revision") ?: return unknown
        if (receipt.text("alarmId") != id || revision <= 0L ||
            (name != "alarm.create" && (args.text("alarmId") != id || !nextRevision(args, receipt)))) return unknown

        val enabled = receipt.flag("enabled") ?: return unknown
        val registered = receipt.flag("registered") ?: return unknown
        val state = receipt.text("state")
        val issue = receipt.text("issue")
        val deleted = name == "alarm.delete"
        if (receipt.flag("deleted") != deleted || receipt.flag("saved") != !deleted) return unknown
        val expectedEnabled = when (name) {
            "alarm.delete" -> false
            "alarm.create" -> args.flag("enabled") ?: true
            "alarm.set_enabled" -> args.flag("enabled") ?: return unknown
            else -> enabled
        }
        if (expectedEnabled != enabled || receipt.flag("matchesRequest") == false) return unknown
        // An older SDK may lack the read-back flag. A negative registration is still conclusive.
        if (enabled && (!registered || issue != null || state !in setOf("SCHEDULED", "SNOOZED"))) {
            return when (issue) {
                "EXACT_DENIED" -> BusinessOutcome.ALARM_EXACT_DENIED
                "NOTIFICATIONS_DISABLED", "CHANNEL_BLOCKED" -> if (registered) {
                    BusinessOutcome.ALARM_NOTIFICATION_RISK
                } else BusinessOutcome.ALARM_NOTIFICATIONS_DISABLED
                else -> BusinessOutcome.ALARM_NOT_REGISTERED
            }
        }
        if (receipt.flag("matchesRequest") != true) return unknown
        return when {
            enabled -> BusinessOutcome.ALARM_REGISTERED
            registered || issue != null || state != "DISABLED" -> unknown
            deleted -> BusinessOutcome.ALARM_DELETED
            else -> BusinessOutcome.ALARM_DISABLED
        }
    }

    /** Only locally registered app/tool contracts can supply a goal-level verdict. */
    fun checked(app: String, name: String, outcome: BusinessOutcome?): BusinessOutcome? =
        if (required(app, name)) outcome ?: BusinessOutcome.ALARM_UNVERIFIED else null

    fun report(
        goal: String, results: List<BusinessOutcome>, committed: List<Pair<String, String>>, count: Int
    ): GoalVerificationReport? {
        if (results.isEmpty()) return null
        val problem = results.firstOrNull { !it.verified }
        return GoalVerificationReport(
            status = when (problem) {
                null -> GoalVerificationStatus.COMPLETED
                BusinessOutcome.ALARM_UNVERIFIED -> GoalVerificationStatus.UNVERIFIED
                else -> GoalVerificationStatus.PARTIALLY_COMPLETED
            },
            summary = summary(goal, results, committed),
            verifiedEvidenceCount = count,
            writeCommittedCount = committed.size,
            writeCommittedButUnverified = problem != null,
            unverifiedReasonCode = problem?.name
        )
    }

    private fun summary(goal: String, results: List<BusinessOutcome>, committedTools: Collection<Pair<String, String>>): String {
        val zh = goal.any { it in '一'..'龥' }
        val messages = mutableListOf<String>()
        for ((tool, count) in committedTools.groupingBy { it }.eachCount()) {
            val line = when (tool) {
                "paos.todo" to "todo.create" -> if (zh) "待办已创建。" else "To-do created."
                "paos.notes" to "notes.create" -> if (zh) "笔记已创建。" else "Note created."
                "paos.calendar" to "calendar.create" -> if (zh) "日程已创建。" else "Calendar event created."
                else -> continue
            }
            messages += if (count > 1) "$line ×$count" else line
        }
        for ((result, count) in results.groupingBy { it }.eachCount()) {
            val line = result.message(zh)
            messages += if (count > 1) "$line ×$count" else line
        }
        return messages.joinToString(if (zh) "" else " ")
    }

    fun clarification(goal: String, creating: Boolean): String {
        val zh = goal.any { it in '一'..'龥' }
        return if (creating) {
            if (zh) "希望哪天几点响铃？请提供明确时间，例如明天 07:00。" else "When should the alarm ring? Include the date and time, such as tomorrow at 07:00."
        } else {
            if (zh) "要操作哪个闹钟？请告诉我它现在的时间，例如 07:00。" else "Which alarm do you mean? Give its current time, such as 07:00."
        }
    }

    fun missing(goal: String, unauthorized: Boolean): String {
        val zh = goal.any { it in '一'..'龥' }
        return if (unauthorized) {
            if (zh) "未确认闹钟变更，请检查手机助手中的闹钟授权和可用权限。" else "Alarm change unconfirmed. Check Phone Agent permissions."
        } else {
            if (zh) "未确认闹钟变更，请检查闹钟和时间。" else "Alarm change unconfirmed. Check the alarm and its time."
        }
    }

    /** Keep unrelated, already committed work visible when another app rejects the request. */
    // Count source associations only in this execution. The ledger independently
    // decides whether saved objects have trustworthy registration receipts.
    fun missingAssociations(goal: String, sources: AlarmEvidence): String? {
        val progress = sources.calendarProgress(goal)?.takeUnless { it.complete } ?: return null
        val zh = goal.any { it in '一'..'龥' }
        val total = progress.matched
        return when {
            total == null || total <= 0 -> if (zh) "无法核实所有匹配日程，请确认日程范围。"
                else "Could not verify every matching event. Please confirm the calendar range."
            zh -> "共匹配 ${total} 场日程，仅核实 ${progress.committed} 场已保存闹钟。请检查其余日程。"
            else -> "Verified saved alarms for ${progress.committed} of $total events. Check the remaining events."
        }
    }

    fun requireAssociations(goal: String, sources: AlarmEvidence, report: GoalVerificationReport): GoalVerificationReport {
        if (report.status != GoalVerificationStatus.COMPLETED) return report
        val message = missingAssociations(goal, sources) ?: return report
        val committed = (sources.calendarProgress(goal)?.committed ?: 0) > 0
        return report.copy(
            status = if (committed) GoalVerificationStatus.PARTIALLY_COMPLETED else GoalVerificationStatus.UNVERIFIED,
            summary = message, unverifiedReasonCode = "ALARM_INCOMPLETE_SOURCE_SET"
        )
    }

    fun explainIncomplete(
        goal: String, evidence: List<TaskEvidenceRef>, report: GoalVerificationReport
    ): GoalVerificationReport {
        if (report.status !in setOf(GoalVerificationStatus.PARTIALLY_COMPLETED, GoalVerificationStatus.UNVERIFIED,
                GoalVerificationStatus.FAILED, GoalVerificationStatus.WAITING_USER) ||
            report.unverifiedReasonCode?.startsWith("ALARM_") == true ||
            report.unverifiedReasonCode == "OUTCOME_UNKNOWN_WRITE" ||
            report.unverifiedReasonCode == "OPERATION_LEDGER_UNAVAILABLE" ||
            report.unverifiedReasonCode == "CONFLICTING_WRITE_RECEIPTS") return report
        val alarmAttempt = evidence.any { required(it.appId, it.aapToolName) }
        if (!alarmAttempt && (!isAlarmRequest(goal) ||
                GoalRequirementExtractor.extract(goal).none { it.expectedAppIdHint == "paos.alarm" })) return report
        val committed = evidence.filter { it.writeCommitted }.distinctBy {
            it.logicalOperationId ?: it.idempotencyKey ?: "${it.stepId}/${it.toolCallId}"
        }
        val outcomes = committed.mapNotNull { checked(it.appId, it.aapToolName, it.businessOutcome) }
        val denied = evidence.any { it.permissionDenied } ||
            report.unverifiedReasonCode == "REQUIRED_PERMISSION_OR_TOOL_UNAVAILABLE"
        val saved = summary(goal, outcomes, committed.map { it.appId to it.aapToolName })
        val zh = goal.any { it in '一'..'龥' }
        val detail = when {
            outcomes.isEmpty() -> missing(goal, denied)
            denied -> if (zh) "其余操作未获授权。" else "Other actions lacked permission."
            else -> if (zh) "未能核实全部要求，请检查结果。" else "Some requested actions could not be verified."
        }
        return report.copy(summary = if (zh || saved.isBlank()) saved + detail else "$saved $detail")
    }

    fun runtimeSummary(goal: String, records: List<ToolExecutionRecord>): String? {
        val committed = records.filter { it.status == "SUCCESS" || it.status == "SUCCESS_EGRESS_DENIED" || it.status == "REPLAYED" }
        val results = committed.mapNotNull { checked(it.appId, it.aapToolName, it.businessOutcome) }
        if (results.isEmpty()) return null
        return summary(goal, results, committed.map { it.appId to it.aapToolName })
    }

    // Compare only unambiguous, explicit values. Source times in a calendar/note/photo are
    // not a requested alarm time. Derived times stay subject to the normal planner and approvals.
    private val source = Regex("""日历|日程|会议|航班|笔记|待办|行程|提前|照片|图片|\b(?:calendar|meeting|flight|note|todo|before|photo)\b""")
    private val relative = Regex("""(\d{1,4}|[一二两三四五六七八九十]{1,3})\s*分钟(?:之)?后|\bin\s+(\d{1,4})\s+min""")
    private val explicitDate = Regex("""(?<!\d)\d{4}-\d{2}-\d{2}(?!\d)""")
    private val snooze = Regex("""(?:贪睡(?:时长|时间)?(?:改为|改成|设为|设置为)?|snooze(?: time)?(?: to| for)?)\s*(5|10|15|五|十|十五)\s*(?:分钟|min)""")
    private val off = Regex("""关闭|停用|禁用|不(?:要)?开启|不(?:要)?启用|\b(?:disabled?|off|inactive)\b""")
    private val on = Regex("""开启|启用|打开|\b(?:enable|turn on)\b""")
    private val workdays = Regex("""工作日|周一到周五|周一至周五|\bweekdays?\b""")
    private val daily = Regex("""每天|每日|\bdaily\b|every day""")
    private val weekends = Regex("""周末|\bweekends?\b""")
    private val chineseDays = Regex("""每(?:周|星期)([一二三四五六日天](?:[、，,和]?(?:周|星期)?[一二三四五六日天]){0,6})(?![点时至到-])""")
    private val englishDays = Regex("""\b(monday|tuesday|wednesday|thursday|friday|saturday|sunday)s?\b""")
    private fun weekdays(text: String): Set<Int>? = when {
        workdays.containsMatchIn(text) -> (1..5).toSet()
        daily.containsMatchIn(text) -> (1..7).toSet()
        weekends.containsMatchIn(text) -> setOf(6, 7)
        "每周" in text || "每星期" in text -> chineseDays.find(text)?.groupValues?.get(1)
            ?.replace('天', '日')?.mapNotNull { ("一二三四五六日".indexOf(it) + 1).takeIf { n -> n > 0 } }?.toSet()
        "every " in text && " to " !in text && " through " !in text -> englishDays.findAll(text)
            .map { java.time.DayOfWeek.valueOf(it.groupValues[1].uppercase()).value }.toSet().ifEmpty { null }
        else -> null
    }
    private val zhTime = Regex("""(早上|上午|下午|晚上|中午|凌晨|明早|明晚)?\s*(\d{1,2}|[零一二两三四五六七八九十]{1,3})[点时](半|\d{1,2}|[零一二两三四五六七八九十]{1,3})?""")
    private val clockTime = Regex("""(?<!\d)(\d{1,2})(?:[:：](\d{2})\s*(am|pm)?|\s*(am|pm)\b)""")
    private fun number(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        val value = s.replace('两', '二')
        fun digit(part: String) = "零一二三四五六七八九".indexOf(part).takeIf { part.length == 1 && it >= 0 }
        if ('十' !in value) return digit(value)
        val tens = value.substringBefore('十').ifEmpty { "一" }
        val units = value.substringAfter('十').ifEmpty { "零" }
        return (digit(tens) ?: return null) * 10 + (digit(units) ?: return null)
    }

    // Bind a single explicitly dictated body to its named note. Do not infer
    // contents for summaries, extracted facts or open writing requests.
    private val namedCreation = Regex(
        """(?:(?:创建|添加|新建|建|记录|记)(?:一[个条份])?\s*|\b(?:create|add|save|write)\s+(?:an?\s+)?)""" +
            """(笔记|待办|日程|note|task|to-?do|(?:calendar )?event)(?:\s+(?:titled|named|called))?\s*[《「“"]([^》」”"]{1,120})[》」”"]""",
        RegexOption.IGNORE_CASE
    )
    private val titleFields = mapOf(
        "notes.create" to setOf("笔记", "note"),
        "todo.create" to setOf("待办", "task", "todo", "to-do"),
        "calendar.create" to setOf("日程", "event", "calendar event")
    )
    private val dictated = Regex("""(?:笔记|便签)\s*[《「“"]([^》」”"]{1,120})[》」”"]\s*(?:内容(?:是|为|[：:])|写上?|填入)\s*([^，,。；;\n]{1,256})(?=$|[。；;]|[，,]\s*(?:并|再|然后|同时|另外|顺便))""")
    /** Bind only the literal body of a single, already matching named creation.
     * No retargeting, no new tool call. Approval, schema, hash and ledger all see
     * the same bound arguments. An ambiguous continuation must be clarified. */
    fun bindDictation(goal: String, args: JsonObject): JsonObject {
        if (CapabilityDemand.forbidsWrites(goal)) return args
        val title = args.text("title") ?: return args
        val creation = namedCreation.findAll(goal).filter { it.groupValues[1] == "笔记" }.singleOrNull() ?: return args
        if (creation.groupValues[2] != title || args.keys != setOf("title", "content") ||
            args.text("content") == null) return args
        val match = dictated.findAll(goal).singleOrNull() ?: return args
        if (match.groupValues[1] != title || match.range.first !in creation.range) return args
        val literal = match.groupValues[2].trim()
        val tail = goal.drop(match.range.last + 1).trim()
        if (literal.isBlank() || literal.startsWith("一段") || literal.startsWith("一篇") || literal.any { it in "“”「」\"" } ||
            tail.isNotEmpty() && tail !in setOf("。", "；", ";") &&
            !Regex("""^[，,]\s*(?:并|再|然后|同时|另外|顺便)(?:加|添加|创建|新建|设置|设个)""").containsMatchIn(tail))
            return args
        return JsonObject(args + ("content" to JsonPrimitive(literal)))
    }

    fun mismatch(goal: String, app: String, name: String, args: JsonObject, clock: Clock = Clock.systemDefaultZone()): Boolean {
        val kind = titleFields[name]
        if (kind != null && app == "paos." + name.substringBefore('.') &&
            !com.paos.agent.core.ConditionEvidence.applies(goal)) {
            // This fallback only runs when there is no bound operation slot.
            // Multiple named targets are ambiguous here, not a free choice.
            val matches = namedCreation.findAll(goal).filter { it.groupValues[1].lowercase() in kind }.take(2).toList()
            if (matches.size > 1) return true
            if (matches.isNotEmpty() && matches.first().groupValues[2].trim() != args.text("title")?.trim()) return true
        }
        if (app == "paos.notes" && name == "notes.create") {
            val match = dictated.findAll(goal).singleOrNull() ?: return false
            val body = match.groupValues[2].trim().trim('“', '”', '"', '「', '」')
            return match.groupValues[1].trim() != args.text("title")?.trim() ||
                args.text("content")?.contains(body) != true
        }
        if (!required(app, name) || name == "alarm.delete") return false
        val text = goal.lowercase().substringBefore("，并").substringBefore(", and ")
        val disabled = off.containsMatchIn(text)
        if (name == "alarm.set_enabled") {
            val enabled = on.containsMatchIn(text)
            return disabled != enabled && args.flag("enabled") != enabled
        }
        if (name == "alarm.create" && (args.flag("enabled") ?: true) != !disabled) return true
        snooze.find(text)?.let { match ->
            val requested = number(match.groupValues[1])
            val configured = args.number("snoozeMinutes") ?: if (name == "alarm.create") 5L else null
            if (requested != null && requested.toLong() != configured) return true
        }
        if (source.containsMatchIn(text) && !conditionalAlarm(text)) return false
        val weekdays = weekdays(text)
        if (weekdays != null && (name == "alarm.create" || "weekdays" in args)) {
            if ((args["weekdays"] as? JsonArray)?.map { (it as? JsonPrimitive)?.intOrNull }?.toSet() != weekdays) return true
        }
        if (name == "alarm.create") {
            relative.find(text)?.let { match ->
                val minutes = number(match.groupValues[1].ifBlank { match.groupValues[2] })
                if (minutes != null && args.number("inMinutes") != minutes.toLong()) return true
            }
            val today = LocalDate.now(clock)
            val day = when {
                "明天" in text || "明早" in text || "明晚" in text || "tomorrow" in text -> today.plusDays(1).toString()
                "今天" in text || "今晚" in text || "今早" in text || "today" in text || "tonight" in text -> today.toString()
                else -> explicitDate.find(text)?.value
            }
            if (day != null && args.text("date") != day) return true
            if (day != null && (args["weekdays"] as? JsonArray)?.isNotEmpty() == true) return true
        }
        val chinese = zhTime.findAll(text).take(2).toList()
        val digital = clockTime.findAll(text).take(2).toList()
        if (chinese.size + digital.size != 1 || "刻" in text) return false
        val parts = (chinese.firstOrNull() ?: digital.first()).groupValues
        val period = if (chinese.isNotEmpty()) parts[1] else parts[3].ifEmpty { parts[4] }.ifEmpty {
            text.substring(0, digital.first().range.first).trimEnd().takeLast(2)
        }
        val hour = number(if (chinese.isNotEmpty()) parts[2] else parts[1]) ?: return false
        val minuteText = if (chinese.isNotEmpty()) parts[3] else parts[2]
        val minute = when (minuteText) { "" -> 0; "半" -> 30; else -> number(minuteText) ?: return false }
        val h = when (period) {
            "下午", "晚上", "明晚", "pm" -> hour % 12 + 12
            "凌晨", "am" -> hour % 12
            else -> hour
        }
        return (name == "alarm.create" || "hour" in args || "minute" in args) &&
            (args.number("hour") != h.toLong() || args.number("minute") != minute.toLong())
    }
}
