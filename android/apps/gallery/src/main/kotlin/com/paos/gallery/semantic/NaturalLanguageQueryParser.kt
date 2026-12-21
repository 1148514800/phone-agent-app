package com.paos.gallery.semantic

import com.paos.gallery.model.ParsedNaturalQuery
import com.paos.gallery.model.ParsedTimeRange
import java.time.LocalDate
import java.time.ZoneId

/**
 * Bilingual (Chinese + English) natural-language photo query parser.
 *
 * Extracts:
 * - Relative & explicit local-timezone date ranges (`去年` / `last year`, `最近一个月` / `past month`,
 *   `最近一周` / `last week`, `昨天`, `今天`, `YYYY年`, `YYYY年MM月`, explicit ISO overrides).
 * - Metadata hints (`夜晚`/`night`, `适合做壁纸`/`wallpaper`, `纸质文档`/`document`).
 * - Cleaned core semantic query text + exact keywords for hybrid vector + OCR/tag search.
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

        // 1. Explicit ISO date overrides (e.g. from AAP gallery.search_photos startDate/endDate)
        val parsedStart = explicitStartDate?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedEnd = explicitEndDate?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if (parsedStart != null || parsedEnd != null) {
            val s = parsedStart ?: LocalDate.of(1970, 1, 1)
            val eExclusive = (parsedEnd ?: today).plusDays(1)
            timeRange = ParsedTimeRange(
                startEpochMs = s.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                endEpochMs = eExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                label = "${parsedStart ?: ".."} ~ ${parsedEnd ?: today}"
            )
        }

        // 2. Relative & absolute date expressions inside natural language query (if no explicit override)
        if (timeRange == null) {
            val extracted = extractRelativeTimeRange(working, today, zoneId)
            if (extracted != null) {
                timeRange = extracted.first
                working = extracted.second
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
            .replace(Regex("[，。！？、,!.?]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (semantic.isEmpty()) {
            semantic = trimmed
        }

        val keywords = semantic.lowercase()
            .split(Regex("[\\s,，、/]+"))
            .filter { it.length >= 2 }
            .distinct()

        return ParsedNaturalQuery(
            rawQuery = trimmed,
            semanticText = semantic,
            keywords = keywords,
            timeRange = timeRange,
            preferNight = preferNight,
            preferWallpaper = preferWallpaper,
            preferDocument = preferDocument
        )
    }

    private fun extractRelativeTimeRange(
        text: String,
        today: LocalDate,
        zoneId: ZoneId
    ): Pair<ParsedTimeRange, String>? {
        fun rangeOf(start: LocalDate, endExclusive: LocalDate, label: String): ParsedTimeRange =
            ParsedTimeRange(
                startEpochMs = start.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                endEpochMs = endExclusive.atStartOfDay(zoneId).toInstant().toEpochMilli(),
                label = label
            )

        // Last year / 去年
        LAST_YEAR_REGEX.find(text)?.let { m ->
            val prevYear = today.year - 1
            return rangeOf(
                LocalDate.of(prevYear, 1, 1),
                LocalDate.of(today.year, 1, 1),
                "$prevYear"
            ) to text.removeRange(m.range)
        }

        // This year / 今年
        THIS_YEAR_REGEX.find(text)?.let { m ->
            return rangeOf(
                LocalDate.of(today.year, 1, 1),
                today.plusDays(1),
                "${today.year}"
            ) to text.removeRange(m.range)
        }

        // Last / past month / 最近一个月 / 近一个月 / 近30天
        RECENT_MONTH_REGEX.find(text)?.let { m ->
            return rangeOf(
                today.minusDays(30),
                today.plusDays(1),
                "Last 30 days"
            ) to text.removeRange(m.range)
        }

        // Previous calendar month / 上个月
        PREV_CALENDAR_MONTH_REGEX.find(text)?.let { m ->
            val firstPrev = today.minusMonths(1).withDayOfMonth(1)
            val firstThis = today.withDayOfMonth(1)
            return rangeOf(firstPrev, firstThis, "${firstPrev.year}-${"%02d".format(firstPrev.monthValue)}") to text.removeRange(m.range)
        }

        // Recent week / 最近一周 / 近7天
        RECENT_WEEK_REGEX.find(text)?.let { m ->
            return rangeOf(
                today.minusDays(7),
                today.plusDays(1),
                "Last 7 days"
            ) to text.removeRange(m.range)
        }

        // Yesterday / 昨天
        YESTERDAY_REGEX.find(text)?.let { m ->
            val y = today.minusDays(1)
            return rangeOf(y, today, y.toString()) to text.removeRange(m.range)
        }

        // Today / 今天
        TODAY_REGEX.find(text)?.let { m ->
            return rangeOf(today, today.plusDays(1), today.toString()) to text.removeRange(m.range)
        }

        // Explicit YYYY年MM月 or YYYY-MM
        YEAR_MONTH_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            if (y != null && mo != null && y in 2000..2100 && mo in 1..12) {
                val start = LocalDate.of(y, mo, 1)
                return rangeOf(start, start.plusMonths(1), "$y-${"%02d".format(mo)}") to text.removeRange(m.range)
            }
        }

        // Explicit YYYY年
        EXPLICIT_YEAR_REGEX.find(text)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            if (y != null && y in 2000..2100) {
                return rangeOf(LocalDate.of(y, 1, 1), LocalDate.of(y + 1, 1, 1), "$y") to text.removeRange(m.range)
            }
        }

        // Earlier / 以前 (before last 7 days — broad historical filter only when explicitly requested? Keep open-ended before today+1 so older docs match cleanly)
        EARLIER_REGEX.find(text)?.let { m ->
            return rangeOf(
                LocalDate.of(1970, 1, 1),
                today.plusDays(1),
                "Historical"
            ) to text.removeRange(m.range)
        }

        return null
    }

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
    private val YEAR_MONTH_REGEX = Regex("""(20\d{2})[年\-/.](0?[1-9]|1[0-2])月?""")
    private val EXPLICIT_YEAR_REGEX = Regex("""(20\d{2})年""")
    private val EARLIER_REGEX = Regex("""(?:以前|之前|早先|\bearlier\b|\bpreviously\b)""", RegexOption.IGNORE_CASE)

    private val NIGHT_HINT_REGEX = Regex("""(?:夜晚|晚上|夜景|夜间|深夜|\bnight(?:time)?\b|\bevening\b)""", RegexOption.IGNORE_CASE)
    private val WALLPAPER_HINT_REGEX = Regex("""(?:壁纸|桌面背景|锁屏|\bwallpaper\b|\bbackground\b)""", RegexOption.IGNORE_CASE)
    private val DOCUMENT_HINT_REGEX = Regex("""(?:纸质文档|文档|文件|白板|笔记|发票|收据|合同|清单|\bdocument\b|\bpaper\b|\bwhiteboard\b|\breceipt\b|\binvoice\b)""", RegexOption.IGNORE_CASE)

    private val CN_FILLER_REGEX = Regex("""(?:帮我|请帮我|请|找一下|找一些|找到|找|搜索|查一下|查看|拍摄的|拍的|拍下的|的照片|的图片|照片|图片|一些|一张|的)""")
    private val EN_FILLER_REGEX = Regex("""\b(?:please|help\s+me|find|search(?:\s+for)?|show(?:\s+me)?|taken|shot|photos?|pictures?|images?|some|of|the|a|an|in|from)\b""", RegexOption.IGNORE_CASE)
}
