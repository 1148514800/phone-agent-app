package com.paos.gallery.semantic

import com.paos.gallery.model.ParsedNaturalQuery
import com.paos.gallery.model.ParsedTimeRange
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId

/**
 * Bilingual (Chinese + English) natural-language photo query parser (v0.3.0).
 *
 * 0.2 Audit Fixes:
 * - Fixed month parsing regex (`1[0-2]` BEFORE `0?[1-9]` with `(?!\d)`) so Oct/Nov/Dec (`10/11/12`)
 *   are NEVER misparsed as January (`1`).
 * - Supports exact single dates (`YYYY-MM-DD`, `YYYY年MM月DD日`), explicit date ranges (`2025-01-01 to 2025-03-31`,
 *   `2025年1月到3月`), relative year+month (`去年12月`, `今年3月`), and English month names (`December 2025`).
 * - Flags invalid date ranges (`startDate > endDate`) cleanly via `invalidDateRange = true`.
 * - Detects pure-date queries (`isPureDateQuery = true`, empty `semanticText`) so queries like `"去年"` or
 *   `"2025年12月"` filter directly by local timezone without encoding the date string into SigLIP 2!
 */
object NaturalLanguageQueryParser {

    fun parse(
        rawQuery: String,
        today: LocalDate = LocalDate.now(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        explicitStartDate: String? = null,
        explicitEndDate: String? = null
    ): ParsedNaturalQuery {
        val trimmed = rawQuery.trim()
        var working = trimmed
        var timeRange: ParsedTimeRange? = null
        var invalidDateRange = false

        // 1. Explicit ISO date overrides (e.g. from AAP gallery.search_photos startDate/endDate)
        val hasStartInput = !explicitStartDate.isNullOrBlank()
        val hasEndInput = !explicitEndDate.isNullOrBlank()
        val parsedStart = explicitStartDate?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedEnd = explicitEndDate?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if ((hasStartInput && parsedStart == null) || (hasEndInput && parsedEnd == null)) {
            invalidDateRange = true
        } else if (parsedStart != null || parsedEnd != null) {
            if (parsedStart != null && parsedEnd != null && parsedStart.isAfter(parsedEnd)) {
                invalidDateRange = true
            } else {
                val s = parsedStart ?: LocalDate.of(1970, 1, 1)
                val eExclusive = (parsedEnd ?: today).plusDays(1)
                timeRange = ParsedTimeRange(
                    startEpochMs = s.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                    endEpochMs = eExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                    label = "${parsedStart ?: ".."} ~ ${parsedEnd ?: today}"
                )
            }
        }

        // 2. Relative & absolute date expressions inside natural language query (if no explicit override)
        if (timeRange == null && !invalidDateRange) {
            val extracted = extractTimeRange(working, today, zoneId)
            if (extracted != null) {
                timeRange = extracted.range
                invalidDateRange = extracted.invalid
                working = extracted.remainingText
            }
        }

        val lower = trimmed.lowercase()
        val preferNight = NIGHT_HINT_REGEX.containsMatchIn(lower)
        val preferWallpaper = WALLPAPER_HINT_REGEX.containsMatchIn(lower)
        val preferDocument = DOCUMENT_HINT_REGEX.containsMatchIn(lower)

        // Strip common conversational filler words to sharpen semantic vector encoding
        var semantic = working
            .replace(CN_FILLER_REGEX, " ")
            .replace(EN_FILLER_REGEX, " ")
            .replace(Regex("[，。！？、,!.?~～—\\-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val isPureDateQuery = (timeRange != null || invalidDateRange) && semantic.isEmpty()
        if (semantic.isEmpty() && !isPureDateQuery) {
            semantic = trimmed
        }

        val keywords = if (isPureDateQuery) {
            emptyList()
        } else {
            semantic.lowercase()
                .split(Regex("[\\s,，、/]+"))
                .filter { it.length >= 2 }
                .distinct()
        }

        return ParsedNaturalQuery(
            rawQuery = trimmed,
            semanticText = semantic,
            keywords = keywords,
            timeRange = timeRange,
            preferNight = preferNight,
            preferWallpaper = preferWallpaper,
            preferDocument = preferDocument,
            isPureDateQuery = isPureDateQuery,
            invalidDateRange = invalidDateRange
        )
    }

    private data class TimeExtract(
        val range: ParsedTimeRange?,
        val remainingText: String,
        val invalid: Boolean = false
    )

    private fun extractTimeRange(
        text: String,
        today: LocalDate,
        zoneId: ZoneId
    ): TimeExtract? {
        fun rangeOf(start: LocalDate, endExclusive: LocalDate, label: String): ParsedTimeRange =
            ParsedTimeRange(
                startEpochMs = start.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                endEpochMs = endExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                label = label
            )

        // Explicit ISO date range: YYYY-MM-DD to/~ YYYY-MM-DD
        ISO_DATE_RANGE_REGEX.find(text)?.let { m ->
            val s = runCatching { LocalDate.parse(m.groupValues[1]) }.getOrNull()
            val e = runCatching { LocalDate.parse(m.groupValues[2]) }.getOrNull()
            if (s == null || e == null || s.isAfter(e)) {
                return TimeExtract(null, text.removeRange(m.range), invalid = true)
            }
            return TimeExtract(rangeOf(s, e.plusDays(1), "$s ~ $e"), text.removeRange(m.range))
        }

        // Explicit Chinese month range: 2025年1月到3月 / 2025年10月至12月
        CN_MONTH_RANGE_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val m1 = m.groupValues[2].toIntOrNull()
            val m2 = m.groupValues[3].toIntOrNull()
            if (y == null || m1 == null || m2 == null || y !in 1970..2100 || m1 !in 1..12 || m2 !in 1..12 || m1 > m2) {
                return TimeExtract(null, text.removeRange(m.range), invalid = true)
            }
            val start = LocalDate.of(y, m1, 1)
            val endExcl = LocalDate.of(y, m2, 1).plusMonths(1)
            return TimeExtract(
                rangeOf(start, endExcl, "$y-${"%02d".format(m1)} ~ $y-${"%02d".format(m2)}"),
                text.removeRange(m.range)
            )
        }

        // Explicit exact date: YYYY年MM月DD日 or YYYY-MM-DD / YYYY/MM/DD
        EXACT_DATE_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null && y in 1970..2100) {
                val date = runCatching { LocalDate.of(y, mo, d) }.getOrNull()
                    ?: return TimeExtract(null, text.removeRange(m.range), invalid = true)
                return TimeExtract(rangeOf(date, date.plusDays(1), date.toString()), text.removeRange(m.range))
            }
        }

        // Relative year + month: 去年12月 / 今年10月
        REL_YEAR_MONTH_REGEX.find(text)?.let { m ->
            val isLastYear = m.groupValues[1] == "去年"
            val mo = m.groupValues[2].toIntOrNull()
            if (mo != null && mo in 1..12) {
                val y = if (isLastYear) today.year - 1 else today.year
                val start = LocalDate.of(y, mo, 1)
                return TimeExtract(rangeOf(start, start.plusMonths(1), "$y-${"%02d".format(mo)}"), text.removeRange(m.range))
            }
        }

        // Explicit YYYY年MM月 or YYYY-MM (FIXED: 1[0-2] before 0?[1-9] + negative lookahead!)
        YEAR_MONTH_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            if (y != null && mo != null && y in 1970..2100 && mo in 1..12) {
                val start = LocalDate.of(y, mo, 1)
                return TimeExtract(rangeOf(start, start.plusMonths(1), "$y-${"%02d".format(mo)}"), text.removeRange(m.range))
            }
        }

        // English Month + Year: e.g. "December 2025", "Oct 2024"
        EN_MONTH_YEAR_REGEX.find(text)?.let { m ->
            val month = parseEnglishMonth(m.groupValues[1])
            val y = m.groupValues[2].toIntOrNull()
            if (month != null && y != null && y in 1970..2100) {
                val start = LocalDate.of(y, month, 1)
                return TimeExtract(
                    rangeOf(start, start.plusMonths(1), "$y-${"%02d".format(month.value)}"),
                    text.removeRange(m.range)
                )
            }
        }

        // Last year / 去年
        LAST_YEAR_REGEX.find(text)?.let { m ->
            val prevYear = today.year - 1
            return TimeExtract(
                rangeOf(LocalDate.of(prevYear, 1, 1), LocalDate.of(today.year, 1, 1), "$prevYear"),
                text.removeRange(m.range)
            )
        }

        // This year / 今年
        THIS_YEAR_REGEX.find(text)?.let { m ->
            return TimeExtract(
                rangeOf(LocalDate.of(today.year, 1, 1), today.plusDays(1), "${today.year}"),
                text.removeRange(m.range)
            )
        }

        // Last / past month / 最近一个月 / 近30天
        RECENT_MONTH_REGEX.find(text)?.let { m ->
            return TimeExtract(
                rangeOf(today.minusDays(30), today.plusDays(1), "Last 30 days"),
                text.removeRange(m.range)
            )
        }

        // Previous calendar month / 上个月
        PREV_CALENDAR_MONTH_REGEX.find(text)?.let { m ->
            val firstPrev = today.minusMonths(1).withDayOfMonth(1)
            val firstThis = today.withDayOfMonth(1)
            return TimeExtract(
                rangeOf(firstPrev, firstThis, "${firstPrev.year}-${"%02d".format(firstPrev.monthValue)}"),
                text.removeRange(m.range)
            )
        }

        // Recent week / 最近一周 / 近7天
        RECENT_WEEK_REGEX.find(text)?.let { m ->
            return TimeExtract(
                rangeOf(today.minusDays(7), today.plusDays(1), "Last 7 days"),
                text.removeRange(m.range)
            )
        }

        // Yesterday / 昨天
        YESTERDAY_REGEX.find(text)?.let { m ->
            val y = today.minusDays(1)
            return TimeExtract(rangeOf(y, today, y.toString()), text.removeRange(m.range))
        }

        // Today / 今天
        TODAY_REGEX.find(text)?.let { m ->
            return TimeExtract(rangeOf(today, today.plusDays(1), today.toString()), text.removeRange(m.range))
        }

        // Explicit YYYY年 or standalone 4-digit year (2000..2099)
        EXPLICIT_YEAR_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            if (y != null && y in 1970..2100) {
                return TimeExtract(
                    rangeOf(LocalDate.of(y, 1, 1), LocalDate.of(y + 1, 1, 1), "$y"),
                    text.removeRange(m.range)
                )
            }
        }

        // Earlier / 以前
        EARLIER_REGEX.find(text)?.let { m ->
            return TimeExtract(
                rangeOf(LocalDate.of(1970, 1, 1), today.plusDays(1), "Historical"),
                text.removeRange(m.range)
            )
        }

        return null
    }

    private fun parseEnglishMonth(token: String): Month? = when (token.lowercase().take(3)) {
        "jan" -> Month.JANUARY
        "feb" -> Month.FEBRUARY
        "mar" -> Month.MARCH
        "apr" -> Month.APRIL
        "may" -> Month.MAY
        "jun" -> Month.JUNE
        "jul" -> Month.JULY
        "aug" -> Month.AUGUST
        "sep" -> Month.SEPTEMBER
        "oct" -> Month.OCTOBER
        "nov" -> Month.NOVEMBER
        "dec" -> Month.DECEMBER
        else -> null
    }

    private val ISO_DATE_RANGE_REGEX =
        Regex("""(\d{4}-\d{2}-\d{2})\s*(?:to|~|～|至|到|\-)\s*(\d{4}-\d{2}-\d{2})""", RegexOption.IGNORE_CASE)
    private val CN_MONTH_RANGE_REGEX =
        Regex("""(20\d{2})年(1[0-2]|0?[1-9])月\s*(?:到|至|~|～|\-)\s*(1[0-2]|0?[1-9])月""")
    private val EXACT_DATE_REGEX =
        Regex("""(20\d{2})[年\-/.](1[0-2]|0?[1-9])[月\-/.](3[01]|[12]\d|0?[1-9])(?:日|号|(?!\d))""")
    private val REL_YEAR_MONTH_REGEX =
        Regex("""(去年|今年)(1[0-2]|0?[1-9])月""")
    private val YEAR_MONTH_REGEX =
        Regex("""(20\d{2})[年\-/.](1[0-2]|0?[1-9])(?:月|(?!\d))""")
    private val EN_MONTH_YEAR_REGEX =
        Regex("""\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\s+(20\d{2})\b""", RegexOption.IGNORE_CASE)

    private val LAST_YEAR_REGEX = Regex("""(?:去年|\blast\s+year\b)""", RegexOption.IGNORE_CASE)
    private val THIS_YEAR_REGEX = Regex("""(?:今年|\bthis\s+year\b)""", RegexOption.IGNORE_CASE)
    private val RECENT_MONTH_REGEX = Regex(
        """(?:最近(?:一|1)?个月|近(?:一|1)?个月|最近30天|近30天|\b(?:past|last)\s+(?:one\s+)?month\b|\b(?:past|last)\s+30\s+days\b)""",
        RegexOption.IGNORE_CASE
    )
    private val PREV_CALENDAR_MONTH_REGEX = Regex("""(?:上(?:一)?个月|\bprevious\s+month\b)""", RegexOption.IGNORE_CASE)
    private val RECENT_WEEK_REGEX = Regex(
        """(?:最近(?:一|1)?周|近(?:一|1)?周|最近7天|近7天|\b(?:past|last)\s+(?:one\s+)?week\b|\b(?:past|last)\s+7\s+days\b)""",
        RegexOption.IGNORE_CASE
    )
    private val YESTERDAY_REGEX = Regex("""(?:昨天|\byesterday\b)""", RegexOption.IGNORE_CASE)
    private val TODAY_REGEX = Regex("""(?:今天|\btoday\b)""", RegexOption.IGNORE_CASE)
    private val EXPLICIT_YEAR_REGEX = Regex("""(20\d{2})年|\b(20\d{2})\b""")
    private val EARLIER_REGEX = Regex("""(?:以前|之前|早先|\bearlier\b|\bpreviously\b)""", RegexOption.IGNORE_CASE)

    private val NIGHT_HINT_REGEX = Regex("""(?:夜晚|晚上|夜景|夜间|深夜|\bnight(?:time)?\b|\bevening\b)""", RegexOption.IGNORE_CASE)
    private val WALLPAPER_HINT_REGEX = Regex("""(?:壁纸|桌面背景|锁屏|\bwallpaper\b|\bbackground\b)""", RegexOption.IGNORE_CASE)
    private val DOCUMENT_HINT_REGEX = Regex("""(?:纸质文档|文档|文件|白板|笔记|发票|收据|合同|清单|\bdocument\b|\bpaper\b|\bwhiteboard\b|\breceipt\b|\binvoice\b)""", RegexOption.IGNORE_CASE)

    private val CN_FILLER_REGEX = Regex("""(?:帮我|请帮我|请|找一下|找一些|找到|找|搜索|查一下|查看|拍摄的|拍的|拍下的|的照片|的图片|照片|图片|一些|一张|的)""")
    private val EN_FILLER_REGEX = Regex("""\b(?:please|help\s+me|find|search(?:\s+for)?|show(?:\s+me)?|taken|shot|photos?|pictures?|images?|some|of|the|a|an|in|from|on|during)\b""", RegexOption.IGNORE_CASE)
}
