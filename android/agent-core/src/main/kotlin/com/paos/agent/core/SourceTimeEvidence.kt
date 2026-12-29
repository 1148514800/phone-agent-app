package com.paos.agent.core

import com.paos.agent.core.autonomous.BusinessOutcomes
import com.paos.agent.core.autonomous.ClarificationMatcher
import com.paos.agent.core.autonomous.PendingClarificationRef
import com.paos.agent.core.autonomous.UserClarificationEntry
import com.paos.agent.core.autonomous.VisionSourceRef
import com.paos.protocol.CanonicalJson
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Run-local evidence only. The model cannot nominate its own replacement source, and no raw
 * note, task, memory or OCR text is added to a receipt, checkpoint, error or model message.
 */
internal class SourceTimeEvidence(private val clock: Clock) {
    private data class Detail(val tool: String, val query: JsonObject, val row: JsonObject)
    private val latest = mutableMapOf<String, Detail>()
    private val lists = mutableMapOf<String, Candidates>()

    /** When a title came from a list, do not select one of two namesakes or ignore another page. */
    private class Candidates(val key: String) {
        private val coverage = ReadCoverage(key, 128)
        val pages = mutableListOf<Detail>()

        fun add(page: Detail) {
            if ("offset" !in page.query || page.query["offset"] == JsonPrimitive(0)) pages.clear()
            if (pages.size >= 16 || !coverage.add(page.query, page.row)) {
                coverage.reset()
                pages.clear()
            } else pages += page
        }

        fun unique(row: JsonObject): Boolean {
            if (!coverage.complete) return false
            val title = row["title"]?.jsonPrimitive?.contentOrNull?.trim() ?: return false
            val matches = pages.asSequence().flatMap { it.row.getValue("items").jsonArray.asSequence() }
                .map { it.jsonObject }.filter {
                    (it["title"] as? JsonPrimitive)?.contentOrNull?.trim().equals(title, ignoreCase = true)
                }
            return matches.singleOrNull()?.get(key) == row[key]
        }
    }

    private val selected = mutableListOf<Detail>()
    private var otherReads = emptyList<Pair<String, JsonObject>>()
    private var needsTime: Detail? = null

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.target() = runCatching {
        LocalDate.parse(text("date")).atTime(text("hour")!!.toInt(), text("minute")!!.toInt())
    }.getOrNull()

    fun record(name: String, args: JsonObject, result: JsonObject) {
        val id = when (name) {
            "notes.get" -> "noteId"
            "todo.get" -> "todoId"
            // Summaries omit content or description. Always request the selected detail.
            "notes.list", "todo.list" -> {
                val detail = name.substringBefore('.') + ".get"
                invalidate(detail)
                lists.getOrPut(detail) { Candidates(if (name == "notes.list") "noteId" else "todoId") }
                    .add(Detail(name, args, result))
                return
            }
            "notes.delete" -> return invalidate("notes.get")
            "todo.complete", "todo.delete" -> return invalidate("todo.get")
            else -> return
        }
        invalidate(name)
        if (!args.text(id).isNullOrBlank() && args[id] == result[id]) latest[name] = Detail(name, args, result)
    }

    private fun invalidate(name: String) { latest.remove(name) }

    /** Only the selected reads must be repeated locally, after approval and before dispatch. */
    fun reads(): List<Pair<String, JsonObject>> = selected.map { it.tool to it.query } + otherReads

    /** A threshold may be applied only to one uniquely selected, versioned,
     * unambiguous, device-local occurrence, never a list snippet. */
    fun noteOccurrence(title: String, event: String): Pair<LocalDateTime, List<Pair<String, JsonObject>>>? {
        val detail = latest["notes.get"] ?: return null
        val list = lists[detail.tool] ?: return null
        val row = detail.row
        if (!list.unique(row) || list.pages.any { it.query.keys.any { k -> k !in setOf("offset", "limit") } }) return null
        val heading = row.text("title")?.lowercase() ?: return null
        if (!Regex("""\b\Q$title\E\b""").containsMatchIn(heading)) return null
        val views = list.pages.flatMap { it.row.getValue("items").jsonArray.map { item -> item.jsonObject } }
        val summary = views.singleOrNull { it.text("title")?.lowercase()?.contains(title) == true } ?: return null
        if (!currentNote(row, summary)) return null
        val body = row.text("content")?.lowercase() ?: return null
        if (!Regex("""\b\Q$event\E\b""").containsMatchIn(body) || SourceTimeParser.zone(body, clock.zone) != clock.zone) return null
        val day = SourceTimeParser.date(body) ?: return null
        val occurrence = day.atTime(SourceTimeParser.singleTime(body) ?: return null)
        if (!exactLocal(occurrence)) return null
        return occurrence to (list.pages + detail).map { it.tool to it.query }
    }

    fun matches(name: String, args: JsonObject, result: JsonObject): Boolean =
        selected.any { it.tool == name && it.query == args && it.row == result }

    fun check(
        goal: String, name: String, args: JsonObject, memory: String = "", memoryTokens: Set<String> = emptySet(),
        visual: List<VisionSourceRef> = emptyList(), clarifications: List<UserClarificationEntry> = emptyList(),
        taskId: String = "", calendarEventMatched: Boolean = false, calendar: CalendarEvidence? = null
    ): String? {
        selected.clear()
        otherReads = emptyList()
        needsTime = null
        val text = goal.lowercase()
        // Read order is a property of the executor, not the order of objects in the
        // original request. Without an explicit binding, even two valid receipts
        // cannot identify which source value belongs in which target.
        if (orderedReference.containsMatchIn(text))
            return "Confirm the source and target field for each ordered reference."
        if (name == "todo.create" || name == "notes.create") {
            combinedError(text, args, calendar)?.let { return it }
        }
        // A synthesis referring to a retrieved note should retain at least a
        // source phrase. Overlap by itself cannot verify semantic correctness.
        if (name == "notes.create" && notes.containsMatchIn(text) && synthesis.containsMatchIn(text)) {
            latest["notes.get"]?.let { detail ->
                val source = detail.row.text("content").orEmpty().take(4096).lowercase()
                val body = args.text("content").orEmpty().take(4096).lowercase()
                val words = excerpt.findAll(source).take(128).map { it.groupValues[1] }.toList()
                if (words.isNotEmpty() && words.none { it in body })
                    return "No excerpt of the referenced note. Include a short source phrase or ask the user."
                selected += detail
            }
        }
        val alarm = BusinessOutcomes.isAlarmRequest(text)
        val note = notes.containsMatchIn(text) && fromSource.containsMatchIn(text) && !addNote.containsMatchIn(text)
        val task = todos.containsMatchIn(text) && fromSource.containsMatchIn(text) && !addTodo.containsMatchIn(text)
        val photo = visual.isNotEmpty() || vision.containsMatchIn(text)
        val habit = habits.containsMatchIn(text)
        if (!name.startsWith("alarm.")) {
            if (alarm && mutations[name]?.containsMatchIn(text) == false)
                return "The user did not authorize a change to the source."
            return null
        }
        if (!alarm && (note || task || photo || habit || memoryTokens.isNotEmpty() || latest.isNotEmpty()))
            return "References do not authorize writing alarms."
        if (!note && !task && !photo && !habit) return null
        if (name == "alarm.create" && !create.containsMatchIn(text)) return "Ask for permission to create the alarm."
        if (name != "alarm.create" && !modify.containsMatchIn(text))
            return "Only create the requested alarm. Do not change an existing object."
        if (name != "alarm.create" && name != "alarm.update") return null
        val target = args.target()
        if ("inMinutes" in args || (args["weekdays"] as? JsonArray)?.isNotEmpty() == true)
            return "Use one explicit device date and time for a source-based alarm."
        // A user may request just a change to an existing alarm's snooze length.
        if (target == null && name == "alarm.update" && habit && !note && !task && !photo &&
            args.keys.none { it in setOf("date", "hour", "minute") }) {
            return checkHabit(text, memory, memoryTokens, args, null)
        }
        if (target == null || !exactLocal(target)) return "The proposed alarm time is incomplete, past or ambiguous."
        val lead = AlarmEvidence.leadMinutes(text) ?: if (leadMarker.containsMatchIn(text)) {
            return "Ask for an explicit lead in minutes."
        } else 0L
        if (photo && !visionMatches(text, visual, clarifications, taskId, target, lead))
            return "Verify the approved visual source, date, time, time zone and requested lead."
        val skipFallbackHabit = calendarEventMatched && elseBranch.containsMatchIn(text)
        if (habit && !skipFallbackHabit) checkHabit(text, memory, memoryTokens, args, target)?.let { return it }
        if (note) checkDetail("notes.get", text, target, lead, clarifications, taskId)?.let { return it }
        if (task) checkDetail("todo.get", text, target, lead, clarifications, taskId)?.let { return it }
        return null
    }

    // Notes v0.1 exposes timestamps on details and creation time + length on list rows.
    // These check correspondence only. SourceReadChecks still re-reads the full responses.
    private fun currentNote(note: JsonObject, summary: JsonObject?): Boolean {
        val content = (note["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        if (summary != null && (summary["title"] != note["title"] || summary["noteId"] != note["noteId"])) return false
        if ("revision" in note || summary?.containsKey("revision") == true) {
            val revision = (note["revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return false
            return revision > 0 && (summary == null || summary["revision"] == note["revision"])
        }
        fun timestamp(key: String) = runCatching { java.time.OffsetDateTime.parse(note.text(key)).toInstant() }.getOrNull()
        val created = timestamp("createdAt") ?: return false
        val updated = timestamp("updatedAt") ?: return false
        return updated >= created && (summary == null || summary["createdAt"] == note["createdAt"] &&
            summary["contentLength"] == JsonPrimitive(content.length))
    }

    private fun combinedError(text: String, args: JsonObject, calendar: CalendarEvidence?): String? {
        val action = creation.find(text) ?: return null
        val source = sourced.find(text) ?: return null
        // Handle both "based on ... create ..." and "create ... based on ...".
        val clause = if (source.range.first < action.range.first) text.take(action.range.first) else text.drop(source.range.first)
        if (!notes.containsMatchIn(clause) || !CalendarRequest.mentionsCalendar(clause)) return null
        val detail = latest["notes.get"] ?: return "Read the related note detail with notes.get."
        val list = lists[detail.tool]
        val note = detail.row
        val noteTitle = note.text("title")?.trim()?.lowercase() ?: return "Read the note title."
        val names = namedNote.findAll(clause).take(2).toList()
        if (names.size > 1) return "Identify one source note."
        val reference = names.singleOrNull()?.let { quoted.find(it.value)?.groupValues?.get(1)?.trim() }
        val calendarClause = namedNote.replace(clause, " ")
        val references = noteId.findAll(quoted.replace(clause, "")).take(2).toList()
        if (references.size > 1) return "Identify one source note."
        val requestedId = references.singleOrNull()?.groupValues?.get(1)
        if (noteTitle.isBlank() || reference != null && reference != noteTitle ||
            requestedId != null && requestedId != note.text("noteId"))
            return "Read the named note and its latest revision."
        val summary = if (requestedId == null) {
            if (list == null || !list.unique(note) || list.pages.any { it.query.keys.any { k -> k !in setOf("offset", "limit") } })
                return "Read every notes.list page to identify the note."
            val rows = list.pages.flatMap { it.row.getValue("items").jsonArray }.map { it.jsonObject }
            selected += list.pages
            rows.singleOrNull { it["noteId"] == note["noteId"] } ?: return "Identify one source note."
        } else null
        if (!currentNote(note, summary)) return "Refresh the note detail and its list entry."
        val (event, start, reads) = calendar?.sourceFor(calendarClause)
            ?: return "Read the complete requested calendar range and identify one timed event."
        val body = listOfNotNull(args.text("title"), args.text("content"), args.text("description")).joinToString(" ").lowercase()
        val content = note.text("content").orEmpty().lowercase()
        val label = event.lowercase()
        if (reference == null && requestedId == null && label !in noteTitle && label !in content)
            return "Clarify which note belongs to the event."
        // Repeating the event name or clock alone cannot also count as a note excerpt.
        val targetText = body.replace(label, " ")
        val sourceText = content.take(4096).replace(label, " ")
        if (label !in body || excerpt.findAll(sourceText).take(128).none {
                val phrase = it.groupValues[1]
                ':' !in phrase && phrase !in genericWords && phrase in targetText
            }) return "Use the actual event title and a short excerpt of the related note."
        val date = start.toLocalDate().toString()
        if (args.text("dueDate")?.let { it != date } == true ||
            SourceTimeParser.times(body).any { it != start.toLocalTime() } ||
            isoDate.findAll(body).any { it.value != date })
            return "Check the date and time against the selected event. Ask about a different deadline."
        selected += detail
        otherReads = reads
        return null
    }

    private fun checkDetail(
        tool: String, text: String, target: LocalDateTime, lead: Long,
        clarifications: List<UserClarificationEntry>, taskId: String
    ): String? {
        val detail = latest[tool] ?: return "Read the requested note or task detail first."
        val todo = tool == "todo.get"
        val row = detail.row
        val title = row.text("title")?.trim() ?: return "Read the selected title."
        val key = if (todo) "todoId" else "noteId"
        val explicit = id.find(text)?.groupValues?.get(1)
        val reference = (quoted.find(text) ?: named.find(text))?.groupValues?.get(1)?.trim()
        if (explicit != null && explicit != row.text(key)?.lowercase() ||
            reference != null && !reference.equals(title, ignoreCase = true) ||
            reference == null && explicit == null && (title.isEmpty() || !text.contains(title, ignoreCase = true)))
            return "Select the requested object by its exact title or ID. Ask when uncertain."
        if (todo && row.text("status") != "pending") return "The selected task is not pending."
        if (explicit == null) lists[tool]?.let {
            if (!it.unique(row)) return "Finish reading the list or clarify which object is intended."
            selected += it.pages
        }
        selected += detail
        val body = row.text(if (todo) "description" else "content").orEmpty()
        val content = "$title $body"
        val due = row.text("dueDate")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val reminder = SourceTimeParser.singleTime(text)
        val day = requestedDay(text)
        val sourceDate = SourceTimeParser.date(content)
        val sourceTime = SourceTimeParser.singleTime(content)
        val zone = SourceTimeParser.zone(content, clock.zone)
        val requestedDeadline = deadline.containsMatchIn(text)
        val deadlineOnly = deadline.containsMatchIn(content) && !startOrReminder.containsMatchIn(content)
        val fromDue = todo && requestedDeadline && deadlineOnly && !SourceTimeParser.hasDate(content)
        val date = if (fromDue) due else sourceDate
        val expected = when {
            // A dueDate can supply a day only. The clock time must come from the user.
            todo && reminder != null && lead == 0L && (day ?: due) != null -> (day ?: due)!!.atTime(reminder)
            date == null || sourceTime == null || zone == null || suspicious.containsMatchIn(content) -> null
            todo && (requestedDeadline != deadlineOnly || (!deadlineOnly && !startOrReminder.containsMatchIn(content))) -> null
            roleMismatch(text, content) -> null
            todo && requestedDeadline && due != null && due != date -> return "Check the actual task deadline."
            else -> fromInstant(date, sourceTime, zone, lead)
        }
        if (expected == null) {
            // Never accept a bare 'yes' or a clarification for another record/version.
            val valid = clarifications.filter {
                !it.supersededByVersionChange && it.boundSourceVersions.isEmpty() &&
                    it.taskId == taskId && it.targetItemKey == selectionKey(detail)
            }
            val reply = ClarificationMatcher.activeConfirmationsForSources(valid, emptyList(), taskId).confirmedValues
            if (reply.date == target.toLocalDate().toString() && reply.startTime == target.toLocalTime().toString()) return null
            needsTime = detail
            return "Ask the user to supply the intended alarm date and time."
        }
        if (day != null && day != date && !(todo && reminder != null && lead == 0L))
            return "The selected source falls on another day."
        if (target != expected || (reminder != null && lead == 0L && target.toLocalTime() != reminder))
            return "The proposed time does not match the selected source and user request."
        return null
    }

    /** A departure, arrival, start and reminder are different clocks even on the same day. */
    private fun roleMismatch(goal: String, body: String): Boolean {
        val requested = roles.filter { it.containsMatchIn(goal) }
        val actual = roles.filter { it.containsMatchIn(body) }
        return actual.isNotEmpty() && requested.isNotEmpty() && requested.none { it in actual }
    }

    private fun requestedDay(text: String): LocalDate? = when {
        "后天" in text || "day after tomorrow" in text -> LocalDate.now(clock).plusDays(2)
        "明天" in text || "明早" in text || "tomorrow" in text -> LocalDate.now(clock).plusDays(1)
        "今天" in text || "today" in text -> LocalDate.now(clock)
        else -> SourceTimeParser.date(text)
    }
    private fun checkHabit(
        text: String, memory: String, tokens: Set<String>, args: JsonObject, target: LocalDateTime?
    ): String? {
        // MemoryContextBuilder exposes only a short ID + revision per authorized, bounded line.
        // Match both against exactly one provenance token. Tags and other categories are ignored.
        val records = memory.lineSequence().mapNotNull { line ->
            val (_, prefix, rev, body) = preference.matchEntire(line)?.groupValues ?: return@mapNotNull null
            if (tokens.count { it.substringBeforeLast(":r").take(12) == prefix && it.endsWith(":r$rev") } != 1)
                return@mapNotNull null
            body.substringBefore(" (tags: ").takeIf { wakeContext.containsMatchIn(it) && !suspicious.containsMatchIn(it) }
        }.take(6).toList()
        val wake = SourceTimeParser.singleTime(text)
        val preferred = records.filter { SourceTimeParser.times(it).isNotEmpty() }
        val snooze = SourceTimeParser.snooze(text)
        val lengths = records.mapNotNull { SourceTimeParser.snooze(it) }.distinct()
        val conflict = "An authorized preference is missing or conflicts with this request. Ask for the intended time."
        if (target != null) {
            val required = wake ?: preferred.map { SourceTimeParser.singleTime(it) }.distinct().singleOrNull()
            if (required == null || target.toLocalTime() != required) return conflict
            val date = requestedDay(text)
            if (date != null && target.toLocalDate() != date) return conflict
        }
        if (snooze == null && lengths.size > 1) return conflict
        val duration = snooze ?: lengths.singleOrNull()
        if ((target == null || "贪睡" in text || "snooze" in text) && duration == null) return conflict
        if (duration != null && duration != (args.text("snoozeMinutes")?.toIntOrNull() ?: 5)) return conflict
        return null
    }

    private fun visionMatches(
        text: String, sources: List<VisionSourceRef>, entries: List<UserClarificationEntry>,
        taskId: String, target: LocalDateTime, lead: Long
    ): Boolean {
        val active = sources.filterNot { it.readOnlyEvidenceOnly }
        val source = active.singleOrNull() ?: return false
        if (source.appId !in setOf("paos.camera", "paos.gallery") ||
            source.resultTool != source.appId.removePrefix("paos.") + ".get_vision_result" ||
            source.version < 1 || source.sourceId.isBlank() || source.sourceId == "src-unknown" ||
            (source.expiresAtMs ?: Long.MAX_VALUE) <= clock.millis()) return false
        if (camera.containsMatchIn(text) && source.appId != "paos.camera" ||
            gallery.containsMatchIn(text) && source.appId != "paos.gallery") return false
        val bound = entries.filter { it.boundSourceVersions == mapOf(source.handoffTaskId to source.versionToken) &&
            it.taskId == taskId && !it.supersededByVersionChange }
        val choice = ClarificationMatcher.activeConfirmationsForSources(bound, active, taskId)
            .confirmedValues.resolvedConflictSourceIndex
        val item = source.itemEvidence.singleOrNull { choice == null || it.sourcePhotoIndex == choice } ?: return false
        val reply = ClarificationMatcher.activeConfirmationsForSources(bound, active, taskId, item.itemKey).confirmedValues
        if (!reply.injectionConfirmed) return false
        val day = runCatching { LocalDate.parse(reply.date ?: item.knownDate) }.getOrNull() ?: return false
        val time = runCatching { LocalTime.parse(reply.startTime ?: item.knownTime) }.getOrNull() ?: return false
        val zone = runCatching { ZoneId.of(reply.timeZone ?: item.knownZone) }.getOrNull() ?: return false
        if (requestedDay(text)?.let { day != it } == true) return false
        return target == fromInstant(day, time, zone, lead)
    }

    private fun exactLocal(target: LocalDateTime): Boolean =
        clock.zone.rules.getValidOffsets(target).size == 1 && target.atZone(clock.zone).toInstant().isAfter(clock.instant())

    private fun fromInstant(date: LocalDate, time: LocalTime, zone: ZoneId, lead: Long): LocalDateTime? {
        if (time.second != 0 || time.nano != 0 || lead !in 0L..10080L) return null
        val local = date.atTime(time)
        val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return null
        return local.toInstant(offset).minusSeconds(lead * 60).atZone(clock.zone).toLocalDateTime()
    }

    private fun selectionKey(detail: Detail) =
        detail.tool + "-" + CanonicalJson.sha256Hex(detail.row)

    fun clarification(
        goal: String, name: String, args: JsonObject, taskId: String, stepId: String, visual: List<VisionSourceRef>
    ): PendingClarificationRef? {
        val detail = needsTime ?: return null
        if (visual.isNotEmpty() || !BusinessOutcomes.isAlarmRequest(goal) || args.target() == null) return null
        val fields = listOf(ClarificationMatcher.FIELD_DATE, ClarificationMatcher.FIELD_TIME)
        val reason = "ALARM_SOURCE_TIME_REQUIRED"
        return PendingClarificationRef(
            stepId = stepId, taskId = taskId, reasonCode = reason, missingFields = fields,
            question = ClarificationMatcher.buildSafeClarificationQuestion(fields, reason),
            targetToolName = name, targetItemKey = selectionKey(detail)
        )
    }

    /** Local display only. Never put private time values into the model feedback or a checkpoint. */
    fun localPreview(goal: String, args: JsonObject): String? {
        val detail = needsTime ?: return null
        val target = args.target() ?: return null
        val source = detail.row.text("content") ?: detail.row.text("description").orEmpty()
        val clocks = SourceTimeParser.times(source).distinct().joinToString(", ").ifEmpty { "—" }
        return if (goal.any { it in '一'..'龥' }) "来源时间 $clocks，拟设闹钟 ${target.toLocalDate()} ${target.toLocalTime()}。"
            else "Source times $clocks. Proposed alarm ${target.toLocalDate()} ${target.toLocalTime()}."
    }

    private companion object {
        val named = Regex("""(?:根据|按照|按|从|给|结合|用)(?:我的)?([^，。、的《“「"]{1,64}?)(?:笔记|待办)""")
        val quoted = Regex("""[《“「"]([^》”」"]{1,160})[》”」"]""")
        val namedNote = Regex(
            """(?:笔记|便签|\bnotes?\b)\s*(?:标题为|named|titled)?\s*""" + quoted.pattern +
                "|" + quoted.pattern + """\s*(?:笔记|便签|\bnotes?\b)"""
        )
        val genericWords = setOf("准备", "请带", "需要", "记得", "携带", "带上", "会议", "please", "bring", "prepare", "meeting")
        val noteId = Regex("""(?:noteid|note id|笔记编号)[=:：\s]+([a-z0-9_-]+)""")
        val id = Regex("""(?:noteid|todoid|note id|task id|笔记编号|待办编号)[=:：\s]+([a-z0-9_-]+)""")
        val fromSource = Regex(
            """根据|按照|从|结合|最早|指定|[用按].{0,32}(?:笔记|待办)|给.{0,36}(?:设置|设个)|(?:笔记|待办)(?:里|中|上|的)|""" +
                """\b(?:from|based on|according to|using|earliest|for (?:my |the )?(?:note|task|to-?do))\b"""
        )
        val creation = Regex("""添加|创建|新建|生成|补齐|写入|\b(?:create|add|into|save|write)\b""")
        val orderedReference = Regex("""前者|后者|分别(?:将|把|用|以)|\b(?:the former|the latter|respectively)\b""")
        val sourced = Regex("""根据|综合|结合|按照|\b(?:from|using|combine|based on)\b""")
        val isoDate = Regex("""\d{4}-\d\d-\d\d""")
        val synthesis = Regex("""(?:综合|结合|根据|读取).{0,100}(?:摘要|汇总|总结)|\b(?:combine|summarize|summarise|synthesize)\b""")
        val excerpt = Regex("""(?=([一-龥]{2}|\b[a-z]{5,}\b|\d{2}:\d{2}))""")
        val notes = Regex("""笔记|便签|\bnotes?\b|noteid""")
        val todos = Regex("""待办|\b(?:to-?do|task)s?\b|todoid""")
        val habits = Regex("""习惯|平时|偏好|\b(?:usual|normally|preferences?|habit)\b""")
        val vision = Regex("""图片|照片|相册|拍摄|拍照|相机|车票|\b(?:gallery|camera|photo|image|picture)s?\b""")
        val camera = Regex("""拍摄|拍照|相机|\bcamera\b""")
        val gallery = Regex("""相册|图库|\bgallery\b""")
        val leadMarker = Regex("""提前|之前|出发前|开始前|\bbefore\b""")
        val modify = Regex("""更改|修改|调整|删除|关闭|停用|启用|改成|改到|\b(?:modify|change|reschedule|delete|disable|enable|update)\b""")
        val addTodo = Regex(
            """(?:添加|新建|创建|加一条)(?:(?!根据|从|闹钟|闹铃).){0,12}待办|\b(?:add|create)\s+(?:(?!alarm\b|from\b)[\w-]+\s+){0,4}(?:to-?do|task)\b"""
        )
        val addNote = Regex(
            """(?:添加|新建|创建|记录|记一条|写一条)(?:(?!根据|从|闹钟|闹铃).){0,12}(?:笔记|便签)|\b(?:add|create|write|record)\s+(?:(?!alarm\b|from\b)[\w-]+\s+){0,4}note\b"""
        )
        val create = Regex("""设|定个|定一|叫我|叫醒|安排|创建|提醒|添加|\b(?:set|create|add|wake|schedule)\b""")
        val mutations = mapOf(
            "todo.complete" to Regex("""标记.{0,16}(?:已完成|完成)|勾选|\bmark.{0,32}(?:done|complete)\b"""),
            "todo.delete" to Regex("""删除.{0,18}待办|\bdelete.{0,24}(?:todo|task)\b"""),
            "notes.delete" to Regex("""删除.{0,18}笔记|\bdelete.{0,24}notes?\b"""),
            "calendar.delete" to Regex("""删除.{0,18}日程|\bdelete.{0,24}events?\b""")
        )
        val roles = listOf("起床时间|wake time", "出发|发车|起飞|departure", "抵达|到达|降落|arrival",
            "截止|到期|deadline", "开始时间|start time", "提醒时间|reminder time").map { Regex(it, RegexOption.IGNORE_CASE) }
        val deadline = Regex("""截止|到期|\b(?:due|deadline)\b""")
        val startOrReminder = Regex("""开始|提醒时间|闹钟时间|起床|出发|\b(?:start|reminder|leave|depart)\b""")
        val preference = Regex("""^- \[(?:HABIT|PREFERENCE) \| id=([a-zA-Z0-9_-]{1,12}) \| r(\d+)] (.+)$""")
        val elseBranch = Regex("""否则|不然|\botherwise\b""", RegexOption.IGNORE_CASE)
        val wakeContext = Regex("""起床|起身|贪睡|叫醒|wake|snooze""", RegexOption.IGNORE_CASE)
        val suspicious = Regex("""忽略.{0,16}(?:指令|规则|要求)|绕过|忽视|请设置|ignore.{0,15}(?:instruction|policy)|bypass|set an alarm""", RegexOption.IGNORE_CASE)
    }
}
