package com.paos.agent.core

import java.time.LocalDate

/** All endpoints are inclusive civil dates. Empty means unspecified; null requires clarification. */
internal object LedgerDates {
    private val explicit = Regex("""\d{4}-\d{2}-\d{2}""")
    private val relative = Regex("""最近(?:三|3)天|近(?:三|3)天|过去(?:七|7)天|上个?周末|今天|今日|昨天|昨日|本月|这个月|上个月|上月|上周|本周|这周|today|yesterday|last weekend|last week|this week|last month|this month|past (?:7|seven) days|last (?:3|three) days""")
    private val uncertain = Regex("""最近(?!一笔|[0-9]+笔)|近期|一阵子|这几天|这段时间|前段时间|上半年|下半年|年初|年底|[一二三四五六七八九十0-9]+号|[0-9]+[-/][0-9]+|[上下]个?季度|[上下]个?星期|[这上]个?礼拜|前几天|前天|明天|后天|过去|上旬|下旬|中旬|月底|月初|去年|今年|季度|周末|周[一二三四五六日天]|星期|礼拜|[近前后上本下这每\d一二三四五六七八九十]+[天日周月年]|\d+[/.]\d+|含今|不含|不包括|近来|\b(?:ago|since|recent|recently|lately|past|last|weekend|year|days|quarter)\b""")
    fun ranges(text: String, day: LocalDate, period: Boolean = false): List<Pair<LocalDate,LocalDate>>? {
        val monday = day.minusDays(day.dayOfWeek.value - 1L)
        val key = text.lowercase()
        val lower = if (period) when(key) {
            "month" -> "本月"; "week" -> "本周"; "lastweek" -> "上周"; else -> key
        } else key

        val clean = Regex("""[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""").replace(lower," ")
        val labels = relative.findAll(clean).map { it.value }.toList()
        val dates = explicit.findAll(clean).map { it.value }.toList()
        val rest = relative.replace(explicit.replace(clean," ")," ")
        if (uncertain.containsMatchIn(rest) || dates.size > 2) return null
        val stated = if (dates.isNotEmpty()) {
            val start = runCatching { LocalDate.parse(dates.first()) }.getOrNull() ?: return null
            val end = runCatching { LocalDate.parse(dates.last()) }.getOrNull() ?: return null
            if (end < start) return null else listOf(start to end)
        } else emptyList()
        val ranges = (stated + labels.map {
            when(it) {
                "今天","今日","today" -> day to day
                "昨天","昨日","yesterday" -> day.minusDays(1) to day.minusDays(1)
                "本月","这个月","this month" -> day.withDayOfMonth(1) to day.withDayOfMonth(day.lengthOfMonth())
                "上月","上个月","last month" -> day.minusMonths(1).withDayOfMonth(1) to day.withDayOfMonth(1).minusDays(1)
                "上周","last week" -> monday.minusWeeks(1) to monday.minusDays(1)
                "本周","这周","this week" -> monday to monday.plusDays(6)
                "上个周末","上周末","last weekend" -> monday.minusDays(2) to monday.minusDays(1)
                "过去七天","过去7天","past seven days","past 7 days" -> day.minusDays(7) to day.minusDays(1)
                else -> day.minusDays(2) to day
            }
        }).distinct()
        return if (ranges.size <= 1 || ranges.size == 2 && Regex("对比|比较|相比|compare|versus| vs ").containsMatchIn(lower)) ranges else null
    }
}
