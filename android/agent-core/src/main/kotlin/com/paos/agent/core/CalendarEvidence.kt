package com.paos.agent.core

import kotlinx.serialization.json.*
import java.time.*
import java.time.temporal.ChronoUnit

/** Counts only. Receipt verification still decides whether a saved alarm was registered. */
internal data class CalendarProgress(val matched: Int?, val committed: Int) {
    val missing: Int? get() = matched?.minus(committed)
    val complete: Boolean get() = committed > 0 && missing == 0
}

/** Local, execution-scoped projections. No event body or raw user data enters
 * the operation ledger. Re-read precisely these pages after user approval. */
internal class CalendarEvidence(private val clock: Clock) {
    private data class Event(
        val id: String, val revision: Long, val title: String, val type: String?,
        val start: Instant, val end: Instant, val zone: ZoneId, val allDay: Boolean
    )

    private data class Read(
        val name: String, val args: JsonObject, val events: List<Event>
    )

    private val pages = mutableListOf<Read>()
    private val coverage = ReadCoverage("eventId", 400)
    private var detail: Read? = null
    private var selectedReads = emptyList<Read>()
    private data class Batch(val lead: Long?, val events: Map<String, Event>)
    private data class Choice(val id: String, val target: LocalDateTime, val group: Batch?)
    private var selected: Choice? = null
    // Freeze the complete matching set once an operation has committed. A later
    // query must not drop the unseen remainder or replace an event's revision.
    private var group: Batch? = null
    private val savedAlarmIds = mutableSetOf<String>()
    private val used = mutableMapOf<String, LocalDateTime>()

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.instant(key: String): Instant? =
        runCatching { OffsetDateTime.parse(text(key)).toInstant() }.getOrNull()

    private fun event(item: JsonObject): Event? {
        val id = item.text("eventId")?.takeIf { it.isNotBlank() } ?: return null
        val revision = (item["revision"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.longOrNull?.takeIf { it > 0 } ?: return null
        val title = item.text("title")?.takeIf { it.isNotBlank() } ?: return null
        val zone = runCatching { ZoneId.of(item.text("timeZone")) }.getOrNull() ?: return null
        fun at(key: String): ZonedDateTime? {
            val raw = runCatching { OffsetDateTime.parse(item.text(key)) }.getOrNull() ?: return null
            val zoned = raw.atZoneSameInstant(zone)
            if (raw.offset != ZoneOffset.UTC && raw.offset != zoned.offset) return null
            return zoned
        }
        val start = at("startAt") ?: return null
        val end = at("endAt") ?: return null
        if (!start.isBefore(end)) return null
        // v0.1.4 represents even all-day entries with explicit boundaries. Do not
        // turn a whole local day (possibly 23/25 hours) into a midnight appointment.
        val allDay = item["allDay"] == JsonPrimitive(true) || item["isAllDay"] == JsonPrimitive(true) ||
            "全天" in title || "all day" in title.lowercase() ||
            (start.toLocalDate() < end.toLocalDate() && start == start.toLocalDate().atStartOfDay(zone) &&
                end == end.toLocalDate().atStartOfDay(zone))
        return Event(id, revision, title, item.text("type")?.lowercase(), start.toInstant(), end.toInstant(), zone, allDay)
    }

    private fun project(name: String, args: JsonObject, result: JsonObject): Read? {
        if (name == "calendar.get") {
            val event = event(result)?.takeIf { it.id == args.text("eventId") } ?: return null
            return Read(name, args, listOf(event))
        }
        if (name != "calendar.list") return null
        val begin = args.instant("rangeStart") ?: return null
        val until = args.instant("rangeEnd") ?: return null
        val rows = result["items"] as? JsonArray ?: return null
        val events = rows.map { row ->
            val entry = event(row as? JsonObject ?: return null) ?: return null
            if (entry.start >= until || entry.end <= begin) return null
            entry
        }
        return Read(name, args, events)
    }

    fun clear() {
        pages.clear()
        coverage.reset()
        detail = null
        resetChoice()
    }

    fun resetChoice() {
        selectedReads = emptyList()
        selected = null
    }

    fun record(name: String, args: JsonObject, result: JsonObject) {
        if (name !in listOf("calendar.get", "calendar.list")) {
            if (name.startsWith("calendar.")) clear()
            return
        }
        val read = project(name, args, result) ?: return clear()
        if (name == "calendar.get") {
            val latest = read.events.single()
            if (pages.any { page -> page.events.any { it.id == latest.id && it != latest } }) {
                // Do not use a stale list to establish earliest/conditional membership.
                clear()
            }
            detail = read
            return
        }
        if (args["offset"] == null || args["offset"] == JsonPrimitive(0)) clear()
        if (pages.size >= 8 || !coverage.add(args, result)) return clear()
        pages += read
    }

    private fun eligible(request: CalendarRequest): List<Event>? {
        val id = request.eventId
        val candidates = if (id != null) {
            val event = detail?.events?.singleOrNull()?.takeIf { it.id == id } ?: return null
            listOf(event)
        } else {
            if (!coverage.complete) return null
            val args = pages.firstOrNull()?.args ?: return null
            if (!request.covers(args.instant("rangeStart") ?: return null, args.instant("rangeEnd") ?: return null)) return null
            pages.flatMap { it.events }
        }
        val matches = candidates.filter { request.matches(it.id, it.title, it.type, it.start) }
        // An all-day match has no reliable lead. Absence cannot be inferred from it either.
        return matches.takeUnless { events -> events.any { it.allDay } }
    }

    fun condition(subject: String, titleCue: String?): Boolean? {
        if (pages.any { page -> page.args.keys.any { it !in conditionKeys } }) return null
        val request = CalendarRequest.parse(subject, clock) ?: return null
        val events = eligible(request) ?: return null
        return events.any { titleCue == null || titleCue in it.title.lowercase() }
    }

    private val conditionKeys = setOf("offset", "limit", "rangeStart", "rangeEnd")
    fun conditionReads() = pages.map { it.name to it.args }

    fun noMatch(goal: String): Boolean {
        val request = CalendarRequest.parse(goal, clock) ?: return false
        return request.conditional && request.eventId == null && eligible(request)?.isEmpty() == true
    }

    fun progress(goal: String): CalendarProgress {
        val request = CalendarRequest.parse(goal, clock)?.takeIf { it.each }
        val current = request?.let { query ->
            eligible(query)?.let { Batch(query.lead, it.associateBy { event -> event.id }) }
        }
        val matched = current?.takeIf { group == null || it == group }?.events?.size
        return CalendarProgress(matched, savedAlarmIds.size)
    }

    private val elseBranch = Regex("""否则|不然|\botherwise\b""", RegexOption.IGNORE_CASE)

    fun hasMatchingEvent(goal: String): Boolean {
        val request = CalendarRequest.parse(goal, clock) ?: return false
        return eligible(request)?.isNotEmpty() == true
    }

    fun check(goal: String, target: LocalDateTime?, confirmed: Boolean, habit: Boolean, alarmId: String?): String? {
        val request = CalendarRequest.parse(goal, clock)
            ?: return "Clarify the calendar date, selector, zone and alarm lead."
        val matches = eligible(request)
            ?: return "Read calendar.get for the selected ID or every calendar.list page for the requested local day. Clarify all-day events."
        if (matches.isEmpty()) {
            if (elseBranch.containsMatchIn(goal)) {
                selectedReads = if (request.eventId != null) listOfNotNull(detail) else pages.toList()
                return null
            }
            return "No matching calendar event. Do not create an alarm."
        }
        val expected = if (request.each) Batch(request.lead, matches.associateBy { it.id }) else null
        if (group != null && group != expected)
            return "Matching events changed after a write. Check the existing alarms before proceeding."
        if (alarmId != null && alarmId in savedAlarmIds)
            return "Do not move an alarm already associated with another event."
        val lead = request.lead
        if (target == null || clock.zone.rules.getValidOffsets(target).size != 1 ||
            !target.atZone(clock.zone).toInstant().isAfter(clock.instant())
        ) return "Use a future, unambiguous device-local date and time. Never roll a past alarm forward."
        val earliest = matches.minOf { it.start }
        val candidates = when {
            request.earliest -> matches.filter { it.start == earliest }
            request.each || request.conditional -> matches
            matches.size == 1 -> matches
            else -> return "More than one calendar event matches. Ask which event to use."
        }
        val event = if (lead != null) {
            val due = target.atZone(clock.zone).toInstant()
            candidates.singleOrNull {
                it.start.minus(lead, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES) == due
            } ?: return "Match exactly one event instant minus the requested lead. Never roll forward."
        } else {
            if (request.requestedTime == null && !confirmed && !habit)
                return "Ask for a wake time or lead before the event."
            if (request.each) return "Ask how early to ring for each event."
            val choice = candidates.minBy { it.start }
            val sourceLocal = target.atZone(clock.zone).withZoneSameInstant(request.zone)
            if (sourceLocal.toLocalDate() != choice.start.atZone(request.zone).toLocalDate() ||
                request.requestedTime != null && sourceLocal.toLocalTime() != request.requestedTime ||
                !request.conditional && sourceLocal.toInstant() >= choice.start
            ) return "The proposed wake time conflicts with the requested date, time or calendar event."
            choice
        }
        if (event.id in used || target in used.values) return "This occurrence already has an alarm in this task."
        selected = Choice(event.id, target, expected)
        selectedReads = if (request.eventId != null) listOfNotNull(detail) else pages.toList()
        return null
    }

    fun committed(target: LocalDateTime, receipt: JsonObject) {
        val choice = selected
        resetChoice()
        if (choice == null || choice.target != target) return
        used[choice.id] = target
        if (choice.group == null) return
        group = choice.group
        val id = receipt.text("alarmId") ?: return
        if (id.isNotBlank() && receipt.text("id") == id && receipt["saved"] == JsonPrimitive(true) &&
            receipt["matchesRequest"] == JsonPrimitive(true)
        ) savedAlarmIds += id
    }

    fun reads() = selectedReads.map { it.name to it.args }
}
