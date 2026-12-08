package com.paos.phoneagent.proactive

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class SkippedDstOccurrence(
    val localDateTimeIso: String,
    val timeZone: String,
    val reason: String
)

data class NextTriggerResult(
    val nextTriggerAtEpochMs: Long?,
    val skippedDstOccurrences: List<SkippedDstOccurrence> = emptyList()
)

enum class TriggerWindowEvaluation {
    READY_TO_RUN,
    TOO_EARLY,
    MISSED_WINDOW
}

/**
 * Deterministic schedule & DST trigger calculator (Phase 3.5 Section 6).
 *
 * Explicit DST & timezone contract:
 * 1. Requires a valid IANA time zone ID (rejects raw numeric offsets like "+08:00").
 * 2. Never schedules DAILY tasks via fixed 24-hour intervals; always computes wall-clock
 *    target times in the task's pinned IANA timezone so DST transitions stay aligned to local time.
 * 3. Spring-forward DST gap (non-existent local time, e.g. America/New_York 2026-03-08 02:30):
 *    explicitly skipped and reported in [NextTriggerResult.skippedDstOccurrences], advancing to
 *    the next valid scheduled date.
 * 4. Fall-back DST overlap (ambiguous local time occurring twice, e.g. America/New_York 2026-11-01 01:30):
 *    deterministically selects ONLY the earlier UTC offset (`validOffsets.first()`), guaranteeing
 *    at most one execution on overlap days.
 * 5. Missed execution window (`now - scheduledAt > missedWindowMs`): classified as [TriggerWindowEvaluation.MISSED_WINDOW]
 *    and NEVER batch-replayed; next trigger strictly advances to a future slot `> now`.
 */
class ScheduleCalculator(
    private val clock: Clock = Clock.systemDefaultZone(),
    private val missedWindowMs: Long = DEFAULT_MISSED_WINDOW_MS
) {
    fun nowEpochMs(): Long = clock.millis()

    fun validateIanaZone(timeZone: String): ZoneId {
        val trimmed = timeZone.trim()
        require(trimmed.isNotEmpty()) { "timeZone must not be blank" }
        require(trimmed in VALID_IANA_ZONES) { "Invalid or non-IANA timeZone: '$trimmed'" }
        return ZoneId.of(trimmed)
    }

    fun parseLocalTime(localTime: String): LocalTime {
        val trimmed = localTime.trim()
        require(TIME_REGEX.matches(trimmed)) { "localTime must use HH:mm (24h), got '$trimmed'" }
        return LocalTime.parse(trimmed, TIME_FORMATTER)
    }

    fun parseLocalDate(dateIso: String): LocalDate {
        val trimmed = dateIso.trim()
        require(DATE_REGEX.matches(trimmed)) { "onceDateIso must use YYYY-MM-DD, got '$trimmed'" }
        return LocalDate.parse(trimmed, DateTimeFormatter.ISO_LOCAL_DATE)
    }

    /**
     * Evaluates whether a scheduled occurrence timestamp is ready, early, or missed relative to [nowEpochMs].
     */
    fun evaluateWindow(scheduledAtEpochMs: Long, nowEpochMs: Long = clock.millis()): TriggerWindowEvaluation {
        if (nowEpochMs + EARLY_TOLERANCE_MS < scheduledAtEpochMs) {
            return TriggerWindowEvaluation.TOO_EARLY
        }
        return if (nowEpochMs - scheduledAtEpochMs > missedWindowMs) {
            TriggerWindowEvaluation.MISSED_WINDOW
        } else {
            TriggerWindowEvaluation.READY_TO_RUN
        }
    }

    /**
     * Computes the next scheduled trigger strictly AFTER [afterEpochMs] (or >= when [inclusive] is true).
     */
    fun computeNextTrigger(
        scheduleType: ScheduleType,
        localTime: String,
        timeZone: String,
        onceDateIso: String? = null,
        daysOfWeek: Set<Int> = emptySet(),
        afterEpochMs: Long = clock.millis(),
        inclusive: Boolean = false
    ): NextTriggerResult {
        val zone = validateIanaZone(timeZone)
        val targetTime = parseLocalTime(localTime)
        val afterInstant = Instant.ofEpochMilli(afterEpochMs)
        val zonedAfter = afterInstant.atZone(zone)
        val skipped = mutableListOf<SkippedDstOccurrence>()

        return when (scheduleType) {
            ScheduleType.ONCE -> {
                val date = parseLocalDate(
                    requireNotNull(onceDateIso) { "ONCE schedule requires onceDateIso (YYYY-MM-DD)" }
                )
                val resolved = resolveSingleWallClock(date, targetTime, zone)
                if (resolved == null) {
                    skipped.add(
                        SkippedDstOccurrence(
                            localDateTimeIso = LocalDateTime.of(date, targetTime).toString(),
                            timeZone = zone.id,
                            reason = DST_GAP_REASON
                        )
                    )
                    NextTriggerResult(nextTriggerAtEpochMs = null, skippedDstOccurrences = skipped)
                } else {
                    val triggerMs = resolved.toInstant().toEpochMilli()
                    val isEligible = if (inclusive) triggerMs >= afterEpochMs else triggerMs > afterEpochMs
                    NextTriggerResult(
                        nextTriggerAtEpochMs = if (isEligible) triggerMs else null,
                        skippedDstOccurrences = skipped
                    )
                }
            }
            ScheduleType.DAILY -> {
                var candidateDate = zonedAfter.toLocalDate()
                for (dayOffset in 0..MAX_SEARCH_DAYS) {
                    val date = candidateDate.plusDays(dayOffset.toLong())
                    val resolved = resolveSingleWallClock(date, targetTime, zone)
                    if (resolved == null) {
                        val approxInstant = LocalDateTime.of(date, targetTime)
                            .atOffset(zone.rules.getStandardOffset(afterInstant))
                            .toInstant()
                        if (approxInstant.toEpochMilli() > afterEpochMs - 2 * 3600_000L) {
                            skipped.add(
                                SkippedDstOccurrence(
                                    localDateTimeIso = LocalDateTime.of(date, targetTime).toString(),
                                    timeZone = zone.id,
                                    reason = DST_GAP_REASON
                                )
                            )
                        }
                        continue
                    }
                    val triggerMs = resolved.toInstant().toEpochMilli()
                    val isEligible = if (inclusive) triggerMs >= afterEpochMs else triggerMs > afterEpochMs
                    if (isEligible) {
                        return NextTriggerResult(nextTriggerAtEpochMs = triggerMs, skippedDstOccurrences = skipped)
                    }
                }
                NextTriggerResult(nextTriggerAtEpochMs = null, skippedDstOccurrences = skipped)
            }
            ScheduleType.WEEKLY -> {
                require(daysOfWeek.isNotEmpty() && daysOfWeek.all { it in 1..7 }) {
                    "WEEKLY schedule requires at least one valid ISO day of week (1..7)"
                }
                val startDate = zonedAfter.toLocalDate()
                for (dayOffset in 0..MAX_SEARCH_DAYS) {
                    val date = startDate.plusDays(dayOffset.toLong())
                    if (date.dayOfWeek.value !in daysOfWeek) continue
                    val resolved = resolveSingleWallClock(date, targetTime, zone)
                    if (resolved == null) {
                        val approxInstant = LocalDateTime.of(date, targetTime)
                            .atOffset(zone.rules.getStandardOffset(afterInstant))
                            .toInstant()
                        if (approxInstant.toEpochMilli() > afterEpochMs - 2 * 3600_000L) {
                            skipped.add(
                                SkippedDstOccurrence(
                                    localDateTimeIso = LocalDateTime.of(date, targetTime).toString(),
                                    timeZone = zone.id,
                                    reason = DST_GAP_REASON
                                )
                            )
                        }
                        continue
                    }
                    val triggerMs = resolved.toInstant().toEpochMilli()
                    val isEligible = if (inclusive) triggerMs >= afterEpochMs else triggerMs > afterEpochMs
                    if (isEligible) {
                        return NextTriggerResult(nextTriggerAtEpochMs = triggerMs, skippedDstOccurrences = skipped)
                    }
                }
                NextTriggerResult(nextTriggerAtEpochMs = null, skippedDstOccurrences = skipped)
            }
        }
    }

    /**
     * Resolves a local (date, time) in [zone]:
     * - Gap (0 valid offsets) -> returns `null` (explicitly skipped, never silently shifted).
     * - Overlap (2 valid offsets) -> deterministically picks `validOffsets.first()` (earlier offset, executes ONCE).
     * - Normal (1 valid offset) -> exact ZonedDateTime.
     */
    internal fun resolveSingleWallClock(date: LocalDate, time: LocalTime, zone: ZoneId): ZonedDateTime? {
        val ldt = LocalDateTime.of(date, time)
        val validOffsets = zone.rules.getValidOffsets(ldt)
        if (validOffsets.isEmpty()) return null
        return ZonedDateTime.ofStrict(ldt, validOffsets.first(), zone)
    }

    companion object {
        const val DEFAULT_MISSED_WINDOW_MS = 6 * 60 * 60 * 1000L // 6 hours
        const val EARLY_TOLERANCE_MS = 30_000L // 30s clock/WorkManager jitter tolerance
        const val DST_GAP_REASON = "DST_NON_EXISTENT_LOCAL_TIME"
        private const val MAX_SEARCH_DAYS = 400
        private val TIME_REGEX = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
        private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm")
        private val VALID_IANA_ZONES: Set<String> = ZoneId.getAvailableZoneIds()
            .filterNot { it.startsWith("Etc/GMT") && it.length > 7 }
            .toSet()

        fun stableScheduledOccurrenceId(taskId: String, revision: Int, scheduledAtEpochMs: Long): String =
            "occ:$taskId:r$revision:$scheduledAtEpochMs"

        fun manualOccurrenceId(taskId: String, revision: Int, nowEpochMs: Long, nonce: String): String =
            "manual:$taskId:r$revision:$nowEpochMs:$nonce"

        fun stableNotificationId(occurrenceId: String): Int =
            (occurrenceId.hashCode() and 0x7FFFFFFF).coerceAtLeast(10_000)
    }
}
