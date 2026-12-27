package com.paos.alarm.data

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.UUID

/** Dates are local civil dates. atZone shifts through a gap and uses the first offset in a fold. */
object AlarmTimes {
    const val LATE_MS = 120_000L

    fun occurrence(spec: AlarmSpec, day: LocalDate, zone: ZoneId): Long? {
        val matches = if (spec.days == 0) spec.date == null || day.toString() == spec.date
            else spec.days and (1 shl (day.dayOfWeek.value - 1)) != 0
        return if (!matches) null else day.atTime(spec.hour, spec.minute).atZone(zone).toInstant().toEpochMilli()
    }

    fun normalize(spec: AlarmSpec, clock: Clock): AlarmSpec {
        if (spec.hour !in 0..23 || spec.minute !in 0..59 || spec.days !in 0..127 ||
            spec.snoozeMinutes !in listOf(5, 10, 15) || spec.label.length > 120 ||
            (spec.ringtone != null && spec.ringtone != "fallback" &&
                (!spec.ringtone.startsWith("content://") || spec.ringtone.length > 2048)) ||
            (spec.days != 0 && spec.date != null)
        ) throw AlarmFailure("INVALID_ARGUMENT")
        if (spec.days != 0) return spec
        val day = try {
            spec.date?.let { LocalDate.parse(it) } ?: LocalDate.now(clock).let {
                if (occurrence(spec, it, clock.zone)!! > clock.millis()) it else it.plusDays(1)
            }
        } catch (_: DateTimeParseException) {
            throw AlarmFailure("INVALID_ARGUMENT")
        }
        if (day.year !in 1..9999 || (spec.date != null && day.toString() != spec.date)) {
            throw AlarmFailure("INVALID_ARGUMENT")
        }
        if (spec.enabled && occurrence(spec, day, clock.zone)!! <= clock.millis()) throw AlarmFailure("PAST_TIME")
        return spec.copy(date = day.toString())
    }

    // Searching from the watermark, even after a clock rollback, prevents replaying a local day.
    private fun ordinary(row: AlarmRecord, clock: Clock, earliest: Long): AlarmRecord {
        val spec = row.spec
        val from = Instant.ofEpochMilli(earliest).atZone(clock.zone).toLocalDate().toEpochDay()
        val start = maxOf(from, (row.lastDay ?: (from - 1)) + 1)
        for (offset in 0..7) {
            val day = if (spec.days == 0) LocalDate.parse(spec.date) else LocalDate.ofEpochDay(start + offset)
            val due = occurrence(spec, day, clock.zone)
            if (due != null && due >= earliest && day.toEpochDay() >= start) {
                return row.plan(due, day.toEpochDay())
            }
            if (spec.days == 0) break
        }
        return row.terminal("MISSED")
    }

    private fun AlarmRecord.plan(at: Long, day: Long?, elapsed: Long? = null, bootId: Int? = null) =
        copy(nextAt = at, dueDay = day, snoozeElapsed = elapsed, boot = bootId,
            event = if (at == nextAt && day == dueDay && elapsed == snoozeElapsed && event != null) event
                else UUID.randomUUID().toString(),
            issue = null, state = if (active == null) "PENDING" else "RINGING")

    private fun AlarmRecord.terminal(result: String) = copy(
        spec = spec.copy(enabled = false), state = result, event = null, nextAt = null,
        snoozeElapsed = null, boot = null, dueDay = null, active = null, issue = null,
        lastOutcome = if (result == "DISABLED") lastOutcome else result
    )

    fun initial(row: AlarmRecord, clock: Clock): AlarmRecord =
        if (!row.spec.enabled) row.terminal("DISABLED") else ordinary(row, clock, clock.millis() + 1)

    /** Restore an existing intent. A snooze survives wall-clock edits on the same boot. */
    fun recover(row: AlarmRecord, clock: Clock, elapsed: Long, boot: Int, live: Boolean): AlarmRecord {
        if (!row.spec.enabled) return row
        if (row.active != null && !live) return finish(row, "TIMEOUT", clock, elapsed, boot)
        if (row.active != null && row.spec.days == 0) return row
        val now = clock.millis()
        val boundary = now - LATE_MS
        if (row.snoozeElapsed != null && row.nextAt != null) {
            val due = if (row.boot == boot && boot >= 0) now + row.snoozeElapsed - elapsed else row.nextAt
            if (due >= boundary) return row.plan(due, null, elapsed + (due - now), boot)
            return missed(row, clock)
        }
        val day = row.dueDay
        val localDue = day?.let { occurrence(row.spec, LocalDate.ofEpochDay(it), clock.zone) }
        if (localDue != null && localDue < boundary) return missed(row, clock)
        // The grace window belongs only to a previously armed occurrence. Creating a daily
        // alarm just after today's time must never turn tomorrow's plan into an immediate ring.
        val earliest = if (localDue != null && localDue <= now) localDue else now + 1
        return ordinary(row, clock, earliest)
    }

    private fun missed(row: AlarmRecord, clock: Clock): AlarmRecord {
        val lost = row.copy(lastOutcome = "MISSED", lastDay = row.dueDay ?: row.lastDay)
        return if (row.spec.days == 0) lost.terminal("MISSED")
            else ordinary(lost, clock, clock.millis() - LATE_MS)
    }

    /** Returns null for an obsolete or already consumed PendingIntent. */
    fun receive(row: AlarmRecord, token: String, clock: Clock, elapsed: Long, boot: Int): AlarmRecord? {
        if (row.event != token || !row.spec.enabled || row.nextAt == null ||
            row.state !in listOf("PENDING", "SCHEDULED", "SNOOZED", "RINGING")) return null
        val now = clock.millis()
        val due = when {
            row.snoozeElapsed != null && row.boot == boot && boot >= 0 -> now + row.snoozeElapsed - elapsed
            row.dueDay != null -> occurrence(row.spec, LocalDate.ofEpochDay(row.dueDay), clock.zone) ?: return null
            else -> row.nextAt
        }
        // A zone change may have raced the broadcast. Never ring at the old local time.
        if (now < due) return recover(row, clock, elapsed, boot, true)
        if (now - due > LATE_MS) return missed(row, clock)
        if (row.active != null) return null
        val current = row.copy(
            event = null, nextAt = null, state = "RINGING", active = token, triggerAt = due, receivedAt = now,
            startedAt = null, issue = null, lastDay = row.dueDay ?: row.lastDay, dueDay = null,
            snoozeElapsed = null, boot = null, lastOutcome = null
        )
        return if (row.spec.days == 0) current else ordinary(current, clock, now + 1)
    }

    fun finish(row: AlarmRecord, action: String, clock: Clock, elapsed: Long, boot: Int): AlarmRecord {
        require(row.active != null && action in listOf("DISMISS", "SNOOZE", "TIMEOUT", "FAILED"))
        val result = when (action) {
            "DISMISS" -> "COMPLETED"
            "SNOOZE" -> "SNOOZED"
            else -> "MISSED"
        }
        val ended = row.copy(active = null, lastOutcome = result)
        if (action == "SNOOZE") {
            val duration = row.spec.snoozeMinutes * 60_000L
            val due = clock.millis() + duration
            // Do not let a repeatedly snoozed instance displace the next regular occurrence.
            if (row.nextAt == null || row.nextAt > due) return ended.plan(due, null, elapsed + duration, boot)
        }
        val final = if (row.spec.days == 0) ended.terminal(result)
            else ordinary(ended, clock, clock.millis() + 1)
        return when {
            action == "FAILED" -> final.copy(lastOutcome = "PLAYBACK_FAILED",
                issue = if (final.spec.enabled) null else "PLAYBACK_FAILED")
            row.lastOutcome == "VIBRATION_ONLY" -> final.copy(lastOutcome = "VIBRATION_ONLY")
            else -> final
        }
    }
}
