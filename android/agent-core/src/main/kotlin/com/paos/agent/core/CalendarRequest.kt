package com.paos.agent.core

import java.time.*

/** The selection is derived from user text only. Tool arguments and calendar content
 * never supply a missing query date, a title filter, or an alarm lead. */
internal data class CalendarRequest(
    val eventId: String?,
    val day: LocalDate?,
    val zone: ZoneId,
    private val hours: IntRange,
    private val eventTime: LocalTime?,
    private val kind: String?,
    private val meetingSubtype: String?,
    private val title: String?,
    private val exactTitle: Boolean,
    val earliest: Boolean,
    val each: Boolean,
    val conditional: Boolean,
    val lead: Long?,
    val requestedTime: LocalTime?
) {
    fun covers(from: Instant, until: Instant): Boolean {
        val date = day ?: return false
        val start = date.atStartOfDay(zone)
        val end = date.plusDays(1).atStartOfDay(zone)
        if (from < start.toInstant() || until > end.toInstant() || from >= until) return false
        val first = eventTime ?: LocalTime.of(hours.first, 0)
        val last = eventTime?.plusMinutes(1) ?: LocalTime.of((hours.last + 1) % 24, 0)
        val lower = date.atTime(first).atZone(zone).withEarlierOffsetAtOverlap()
        val upper = if (last == LocalTime.MIDNIGHT) end else date.atTime(last).atZone(zone).withLaterOffsetAtOverlap()
        return from <= lower.toInstant() && until >= upper.toInstant()
    }

    fun matches(id: String, label: String, type: String?, start: Instant): Boolean {
        if (eventId != null && eventId != id) return false
        val local = start.atZone(zone)
        if (day != null && day != local.toLocalDate() || local.hour !in hours) return false
        if (eventTime != null && eventTime != local.toLocalTime().withSecond(0).withNano(0)) return false
        val normalized = label.trim().lowercase()
        if (title != null && (if (exactTitle) normalized != title else title !in normalized)) return false
        if (meetingSubtype != null && meetingSubtype !in subtypes(normalized)) return false
        // Calendar v0.1.4 has no category column. Require a positive title cue
        // for typed requests rather than accepting every overlapping event.
        return when (kind) {
            "meeting" -> if (type == null) meetings.containsMatchIn(normalized) else type == kind
            "flight" -> if (type == null) flights.containsMatchIn(normalized) else type == kind
            else -> true
        }
    }

    companion object {
        private val id = Regex("""(?:event\s*id|calendar event(?=\s+[a-f0-9]{8}-)|日程编号|日程id)\s*[:=：]?\s*([a-z0-9][a-z0-9_-]{0,63})(?![a-z0-9_-])""")
        private val zones = Regex("""[a-z_]+(?:/[a-z0-9_+\-]+){1,2}|(?:utc|gmt)(?:[+-]\d{1,2}(?::\d{2})?)?|北京时间|纽约时间|东京时间|伦敦时间|洛杉矶时间""")
        private val dates = Regex("""\d{4}-\d\d-\d\d|\d{4}年\d{1,2}月\d{1,2}日|后天|明天|明早|明晚|今天|今早|今晚|day after tomorrow|tomorrow|today""")
        private const val ZH_SUBTYPES = "早会|例会|周会|晨会|评审会|讨论会"
        private const val EN_SUBTYPES = "stand-?ups?|conferences?"
        private const val ZH_MEETINGS = "会议|开会|$ZH_SUBTYPES"
        private const val EN_EVENTS = "meetings?|$EN_SUBTYPES|flights?|events?"
        private val meetings = Regex("""$ZH_MEETINGS|\b(?:meetings?|$EN_SUBTYPES)\b""")
        private val subtype = Regex("""$ZH_SUBTYPES|\b(?:$EN_SUBTYPES)\b""")
        private val flights = Regex("""航班|飞机|\bflights?\b""")
        private val calendar = Regex("""日程|日历|eventid|\b(?:calendar|event)s?\b""")
        fun mentionsCalendar(text: String) = calendar.containsMatchIn(text) ||
            meetings.containsMatchIn(text) || flights.containsMatchIn(text)

        private fun subtypes(text: String) = subtype.findAll(text)
            .map { it.value.replace("-", "").removeSuffix("s") }.distinct()
        private val first = Regex("""第一个|第一场|首个|首场|最早|\b(?:first|earliest)\b""")
        private val multiple = Regex("""各自|各场|每个|每场|分别|逐个|所有|\b(?:each|every|all(?![ -]day))\b""")
        private val condition = Regex("""如果|若|只要|\bif\b""")
        private val unsupported = Regex("""没有|无会议|不包含|除外|排除|除了|不限于|第[二三四五六七八九十\d]|最后一|地点|主持人|参会人|组织者|时区不明|\b(?:unless|without|except|excluding|second|last|organizer|attendee|location|no meetings?|not)\b""")
        private val quote = Regex("[“「《\"]([^”」》\"]{1,200})[”」》\"]")
        private val typeWord = Regex("""$ZH_MEETINGS|航班|日程|飞机""")
        private val modifiers = Regex("""第一[个场]|首[个场]|最早|所有|每[场个]|各[场个]|上午|中午|下午|早上|凌晨|晚上|日程中|日历中|的|有|各|从|在|第1[个场]""")
        private val enQualifier = Regex("""\b(?:the|my|a|an|first|earliest|every|each|any|before|for|have|is|are|tomorrow|today)\s+([\w\- ]{1,100}?)\s+(?:$EN_EVENTS)\b""")
        private val enSubject = Regex("""\b(?:$EN_EVENTS)\s+(?:about|with|called|named|titled)\s+([\w -]{1,100}?)(?=\s+(?:tomorrow|today|at|on|in|before|and)\b|[.,!?]|$)""")
        private val enModifier = Regex("""\b(?:the|my|a|an|first|earliest|morning|afternoon|evening|all|every|each|any|tomorrow|today|calendar|is|are)\b""")
        private val leadWord = Regex("""提前|开始前|出发前|\bbefore\b""")
        private val clockWord = Regex("""\d[:：]\d|[零一二三四五六七八九十两\d]点|\d\s*[ap]m\b""")

        private fun zone(text: String, fallback: ZoneId): ZoneId? {
            val named = zones.findAll(text).map { it.value }.distinct().take(2).toList()
            if (named.isEmpty()) {
                if (Regex("""(?:时间|时区)(?:的)?明天|时区|\b(?:est|edt|cst|pst|pdt|cet)\b""").containsMatchIn(text)) return null
                return fallback
            }
            val value = named.singleOrNull() ?: return null
            return when (value) {
                "北京时间" -> ZoneId.of("Asia/Shanghai")
                "纽约时间" -> ZoneId.of("America/New_York")
                "伦敦时间" -> ZoneId.of("Europe/London")
                "东京时间" -> ZoneId.of("Asia/Tokyo")
                "洛杉矶时间" -> ZoneId.of("America/Los_Angeles")
                else -> if (value.startsWith("utc") || value.startsWith("gmt")) {
                    runCatching { ZoneId.of(value.uppercase()) }.getOrNull()
                } else ZoneId.getAvailableZoneIds().firstOrNull { it.equals(value, ignoreCase = true) }?.let { ZoneId.of(it) }
            }
        }

        private fun date(value: String, today: LocalDate) = when (value) {
            "今天", "今早", "今晚", "today" -> today
            "明天", "明早", "明晚", "tomorrow" -> today.plusDays(1)
            "后天", "day after tomorrow" -> today.plusDays(2)
            else -> runCatching {
                if ('年' !in value) LocalDate.parse(value) else {
                    val parts = value.removeSuffix("日").split("年", "月").map(String::toInt)
                    LocalDate.of(parts[0], parts[1], parts[2])
                }
            }.getOrNull()
        }

        private fun qualifier(source: String): String? {
            val zh = typeWord.findAll(source).lastOrNull()
            if (zh != null) {
                val prefix = source.take(zh.range.first)
                val suffix = dates.findAll(prefix).lastOrNull()?.let { prefix.drop(it.range.last + 1) }
                    ?: return null
                // The clock constraint is checked separately from the title.
                return modifiers.replace(zones.replace(suffix, ""), "")
                    .replace(Regex("""(?:\d{1,2}:\d\d|[零一二三四五六七八九十两\d]+点(?:半|[零一二三四五六七八九十两\d]+分?)?)"""), "")
                    .trim().ifBlank { null }
            }
            enSubject.find(source)?.let { return it.groupValues[1].trim() }
            val selector = if (" before " in source) "before " + source.substringAfterLast(" before ") else source
            val subject = enQualifier.find(selector)?.groupValues?.get(1) ?: return null
            return enModifier.replace(subject, "").trim().ifBlank { null }
        }

        fun requestsEach(text: String) = multiple.containsMatchIn(quote.replace(text, ""))

        fun parse(goal: String, clock: Clock): CalendarRequest? {
            val text = goal.lowercase()
            val quoted = quote.findAll(text).take(2).toList()
            if (quoted.size > 1) return null
            val literal = quoted.firstOrNull()?.groupValues?.get(1)
            val plain = quote.replace(text, "")
            val marker = condition.find(plain)
            val conditional = marker != null
            val clauses = plain.drop(marker?.let { it.range.last + 1 } ?: 0)
                .split(Regex("""[，,。]|就设|则设|设置|\b(?:then|set|wake)\b"""), limit = 2)
            val source = if (conditional) clauses.first() else plain
            if (unsupported.containsMatchIn(source)) return null
            val selected = id.findAll(source).map { it.groupValues[1] }.distinct().take(2).toList()
            if (selected.size > 1 || "eventid" in source && selected.isEmpty()) return null
            if (selected.isNotEmpty() && (first.containsMatchIn(source) || multiple.containsMatchIn(source))) return null
            if (first.containsMatchIn(source) && multiple.containsMatchIn(source)) return null
            val zone = zone(plain, clock.zone) ?: return null
            val dateTokens = dates.findAll(source).map { it.value }.distinct().take(2).toList()
            val day = if (dateTokens.isEmpty()) null else
                date(dateTokens.singleOrNull() ?: return null, LocalDate.now(clock.withZone(zone))) ?: return null
            if (day == null && selected.isEmpty()) return null
            val kind = when {
                meetings.containsMatchIn(source) -> "meeting"
                flights.containsMatchIn(source) -> "flight"
                else -> null
            }
            // Keep explicit subtypes separate from free-text qualifiers and quoted titles.
            val requestedTypes = subtypes(source).take(2).toList()
            if (requestedTypes.size > 1 || kind == "meeting" && flights.containsMatchIn(source)) return null
            val hours = when {
                Regex("""上午|早上|明早|今早|\bmorning\b""").containsMatchIn(source) -> 0..11
                Regex("""下午|\bafternoon\b""").containsMatchIn(source) -> 12..17
                Regex("""晚上|明晚|今晚|\bevening\b""").containsMatchIn(source) -> 18..23
                "凌晨" in source -> 0..5
                "中午" in source -> 11..13
                else -> 0..23
            }
            val lead = AlarmEvidence.leadMinutes(plain)
            if (lead == null && leadWord.containsMatchIn(plain) && "confirm the wake-up time" !in plain) return null
            val action = if (marker == null) plain else clauses.getOrNull(1) ?: plain.take(marker.range.first)
            val subject = zones.replace(source, " ")
            val target = zones.replace(action, " ")
            val eventTime = if (lead != null || conditional) SourceTimeParser.singleTime(subject) else null
            val requestedTime = if (lead == null) SourceTimeParser.singleTime(target) else null
            if ((lead != null || conditional) && eventTime == null && clockWord.containsMatchIn(subject)) return null
            if (lead == null && requestedTime == null && clockWord.containsMatchIn(target)) return null
            if (lead == null && !conditional && requestedTime != null &&
                typeWord.find(subject)?.let { clockWord.containsMatchIn(subject.take(it.range.first)) } == true
            ) return null
            val title = literal ?: if (selected.isEmpty()) qualifier(source) else null
            return CalendarRequest(selected.singleOrNull(), day, zone, hours, eventTime, kind, requestedTypes.singleOrNull(), title,
                "标题为" in plain || "标题是" in plain || "titled" in plain,
                first.containsMatchIn(source), multiple.containsMatchIn(source),
                conditional, lead, requestedTime)
        }
    }
}
