package com.paos.agent.core

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/** Strict extraction for user-provided or untrusted time facts. Never choose the first of several clocks. */
internal object SourceTimeParser {
    private val digits = "零一二三四五六七八九"
    private const val NUMBER = "[零〇一二两三四五六七八九十0-9]{1,3}"
    private val clock = Regex(
        """(?<![零〇一二两三四五六七八九十0-9:+\-])(上午|下午|早上|晚上|中午|凌晨|明早|明晚)?\s{0,6}(?:([0-9]{1,2})[:：]([0-9]{2})(?::00)?(?:\s{0,6}(am|pm)\b)?|([0-9]{1,2})\s{0,6}(am|pm)\b|($NUMBER)(?:点|时)(半|$NUMBER)?分?)(?![零〇一二两三四五六七八九十0-9:点刻])""",
        RegexOption.IGNORE_CASE
    )
    private val calendarDate = Regex("""(?<!\d)(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})[日号]?(?!\d)""")
    private val zone = Regex(
        """北京时间|东京时间|(?:UTC|GMT)?[+-]\d\d:\d\d|(?<![a-zA-Z])(?:UTC|GMT)(?![a-zA-Z])|[A-Za-z]{1,40}/[A-Za-z_]{1,40}(?:/[A-Za-z_]{1,40})?|(?<=\d)Z\b"""
    )
    private val unclearZone = Regex("""(?:(?:UTC|GMT)[+-](?!\d{2}:\d{2})|当地时间|时区不明|(?:州|市|国|伦敦|纽约|巴黎|洛杉矶|香港|新加坡|悉尼)时间|\b[A-Z]{1,4}[DES]T\b)""")
    private val uncertain = Regex("""(?<![T\d])\d{1,2}[:：]\d\d\s{0,6}[-~–—]\s{0,6}\d|约莫|大概|大约|左右|待定|不确定|可能|改期|取消|约\s*\d|或[者是]|(?:^|\s)(?:around|about|approx|approximately|maybe|tentative|or|cancelled)\b""", RegexOption.IGNORE_CASE)
    private val snoozeLength = Regex("""(?:贪睡(?:时间|时长)?(?:改为|改成|设为|设置为)?|snooze(?: time)?(?: to| for)?)\s*($NUMBER)\s*(?:分钟|min)""", RegexOption.IGNORE_CASE)

    private fun number(input: String): Int? {
        input.toIntOrNull()?.let { return it }
        val value = input.replace('两', '二').replace('〇', '零')
        fun digit(s: String) = s.singleOrNull()?.let { digits.indexOf(it).takeIf { n -> n >= 0 } }
        if ("十" !in value) return digit(value)
        val tens = digit(value.substringBefore('十').ifBlank { "一" }) ?: return null
        val units = digit(value.substringAfter('十').ifBlank { "零" }) ?: return null
        return tens * 10 + units
    }

    private fun parseTime(match: MatchResult): LocalTime? {
        val parts = match.groupValues
        val period = (parts[1] + parts[4] + parts[6]).lowercase()
        val hour = number(parts[2] + parts[5] + parts[7]) ?: return null
        val minute = when (val m = parts[3] + parts[8]) {
            "" -> 0
            "半" -> 30
            else -> number(m) ?: return null
        }
        if (hour !in 0..23 || minute !in 0..59 || (period.isNotEmpty() && hour !in 1..12)) return null
        val adjusted = when (period) {
            "下午", "晚上", "明晚", "pm" -> hour % 12 + 12
            "中午" -> if (hour < 10) hour + 12 else hour
            "凌晨", "上午", "am" -> hour % 12
            "", "早上", "明早" -> hour
            else -> return null
        }
        return LocalTime.of(adjusted, minute)
    }

    fun times(text: String): List<LocalTime> = clock.findAll(text).take(5).mapNotNull(::parseTime).toList()

    fun singleTime(text: String): LocalTime? = if (uncertain.containsMatchIn(text)) null
        else clock.findAll(text).take(2).singleOrNull()?.let(::parseTime)

    fun date(text: String): LocalDate? {
        val (_, y, m, d) = calendarDate.findAll(text).take(2).singleOrNull()?.groupValues ?: return null
        return runCatching { LocalDate.of(y.toInt(), m.toInt(), d.toInt()) }.getOrNull()
    }

    fun hasDate(text: String) = calendarDate.containsMatchIn(text)

    fun zone(text: String, fallback: ZoneId): ZoneId? {
        if (unclearZone.containsMatchIn(text)) return null
        val zones = zone.findAll(text).take(2).map { it.value }.toList()
        if (zones.isEmpty()) return fallback
        return when (val value = zones.singleOrNull() ?: return null) {
            "北京时间" -> ZoneId.of("Asia/Shanghai")
            "东京时间" -> ZoneId.of("Asia/Tokyo")
            "Z" -> ZoneOffset.UTC
            else -> runCatching { ZoneId.of(value) }.getOrNull()
        }
    }

    fun snooze(text: String): Int? = snoozeLength.find(text)?.let { number(it.groupValues[1]) }
}
