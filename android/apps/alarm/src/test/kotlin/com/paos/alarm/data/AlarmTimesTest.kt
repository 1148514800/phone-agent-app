package com.paos.alarm.data

import org.junit.Assert.*
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class AlarmTimesTest {
    private val now = fixed("2024-02-28T23:59:51Z")
    private fun fixed(utc: String, zone: String = "UTC") = Clock.fixed(Instant.parse(utc), ZoneId.of(zone))
    private fun at(millis: Long) = Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC)
    private fun plan(spec: AlarmSpec, clock: Clock = now): AlarmRecord {
        val row = AlarmRecord("first", AlarmTimes.normalize(spec, clock), 1, 0, 0, null, "PENDING")
        return AlarmTimes.initial(row, clock)
    }

    private fun fire(row: AlarmRecord) =
        AlarmTimes.receive(row, row.event!!, at(row.nextAt!!), row.snoozeElapsed ?: 10L, 9)!!

    @Test fun leapDayAndMidnight() {
        val row = plan(AlarmSpec(0, 0))
        assertEquals("2024-02-29", row.spec.date)
        assertEquals(9000, row.nextAt!! - now.millis())
    }

    @Test fun yearAndMonthBoundaries() {
        for ((start, target) in listOf("2023-12-31" to "2024-01-01", "2024-04-30" to "2024-05-01")) {
            assertEquals(target, plan(AlarmSpec(6, 30), fixed(start + "T09:00:00Z")).spec.date)
        }
    }

    @Test fun weekdaysAndWeekend() {
        val friday = fixed("2024-03-01T10:00:00Z")
        assertEquals("2024-03-04T06:30:00Z", Instant.ofEpochMilli(plan(AlarmSpec(6,30,days=31),friday).nextAt!!).toString())
        assertEquals("2024-03-02T08:00:00Z", Instant.ofEpochMilli(plan(AlarmSpec(8,0,days=96),friday).nextAt!!).toString())
        assertEquals("2024-03-08T08:00:00Z", Instant.ofEpochMilli(plan(AlarmSpec(8,0,days=16),friday).nextAt!!).toString())
    }

    @Test fun gapMovesForwardByGapAndOverlapUsesFirstOffset() {
        val zone = ZoneId.of("America/New_York")
        fun occurrence(day: String, hour: Int) = Instant.ofEpochMilli(
            AlarmTimes.occurrence(AlarmSpec(hour,30,days=127), LocalDate.parse(day),zone)!!).toString()
        assertEquals("2024-03-10T07:30:00Z", occurrence("2024-03-10", 2))
        assertEquals("2024-11-03T05:30:00Z", occurrence("2024-11-03", 1))
    }

    @Test fun travelPreservesDateAndLocalHourAndReplacesIdentity() {
        val old = plan(AlarmSpec(9,0,date="2024-03-02"))
        val moved = AlarmTimes.recover(old, now.withZone(ZoneId.of("Asia/Shanghai")), 10, 9, false)
        assertEquals("2024-03-02T01:00:00Z", Instant.ofEpochMilli(moved.nextAt!!).toString())
        assertNotEquals(old.identity(), moved.identity())
        assertNull(AlarmTimes.receive(moved,old.event!!,at(old.nextAt!!),10,9))
    }

    @Test fun dismissalCompletesOneShotButNotRepeating() {
        for (days in listOf(0,127)) {
            val ringing = fire(plan(AlarmSpec(6,0,days=days)))
            assertEquals("RINGING",ringing.state)
            val done = AlarmTimes.finish(ringing,"DISMISS",at(ringing.receivedAt!!),10,9)
            assertEquals(days != 0,done.spec.enabled)
            if (days == 0) {
                assertNull(done.nextAt)
                assertEquals("COMPLETED",done.state)
            } else assertEquals(86_400_000L,done.nextAt!! - ringing.receivedAt)
        }
    }

    @Test fun expiredEventIsMissedAndDoesNotDisableRepeats() {
        for (days in listOf(0,1,127)) {
            val row = plan(AlarmSpec(7,0,days=days))
            val missed = AlarmTimes.receive(row,row.event!!,at(row.nextAt!!+120001),10,9)!!
            assertEquals("MISSED",missed.lastOutcome)
            assertNull(missed.active)
            assertEquals(days != 0,missed.spec.enabled)
            assertNotEquals(missed.event,row.event)
        }
    }

    @Test fun repeatedBroadcastAndClockRollbackCannotReplay() {
        val first = plan(AlarmSpec(6,0,days=127))
        val fired = fire(first)
        assertNull(AlarmTimes.receive(fired,first.event!!,at(first.nextAt!!),11,9))
        val ended = AlarmTimes.finish(fired,"DISMISS",at(first.nextAt),12,9)
        val restored = AlarmTimes.recover(ended,now,0,10,false)
        assertEquals(ended.nextAt,restored.nextAt)
        assertNotEquals(first.event,restored.event)
    }

    @Test fun snoozeUsesElapsedTimeUntilReboot() {
        val ringing = fire(plan(AlarmSpec(6,0,snoozeMinutes=10)))
        val later = AlarmTimes.finish(ringing,"SNOOZE",at(ringing.receivedAt!!),100,9)
        assertEquals(600100L,later.snoozeElapsed)
        val adjusted = AlarmTimes.recover(later,now,120100,9,false)
        assertEquals(480000L,adjusted.nextAt!! - now.millis())
        val reboot = AlarmTimes.recover(later,at(ringing.receivedAt + 300000),200,10,false)
        assertEquals(300200L,reboot.snoozeElapsed)
        assertEquals(later.nextAt,reboot.nextAt)
    }

    @Test fun interruptedPlaybackIsMissedNotReplayed() {
        val active = fire(plan(AlarmSpec(8,0)))
        val lost = AlarmTimes.recover(active,at(active.receivedAt!!),30,9,false)
        assertEquals("MISSED",lost.state)
        assertFalse(lost.spec.enabled)
    }

    @Test fun graceDoesNotFireNewAlarmCreatedAfterItsTime() {
        val clock = fixed("2024-02-29T07:00:15Z")
        val tomorrow = plan(AlarmSpec(7,0,days=127),clock)
        val resumed = AlarmTimes.recover(tomorrow,clock,10,1,false)
        assertEquals(tomorrow.nextAt,resumed.nextAt)
        assertEquals(tomorrow.event,resumed.event)
    }

    @Test fun disabledAndDeletedSchedulesAreInert() {
        val old = plan(AlarmSpec(7,0))
        val disabled = AlarmTimes.initial(old.copy(spec=old.spec.copy(enabled=false)),now)
        assertNull(AlarmTimes.receive(disabled,old.event!!,at(old.nextAt!!),10,9))
        assertEquals("NOT_FOUND",assertThrows(AlarmFailure::class.java) { checkRevision(null,1) }.code)
        assertEquals("REVISION_CONFLICT",assertThrows(AlarmFailure::class.java) { checkRevision(old,2) }.code)
    }

    @Test fun eventIdentityCoversIdRevisionAndOccurrence() {
        val old = plan(AlarmSpec(7,0))
        val keys = listOf(old,old.copy(id="second"),old.copy(revision=2),old.copy(event="new"))
        assertEquals(4,keys.map { it.identity() }.toSet().size)
    }

    @Test fun rejectInvalidEdits() {
        for (rule in listOf(AlarmSpec(24,0),AlarmSpec(3,60),AlarmSpec(3,0,days=128),
            AlarmSpec(3,0,snoozeMinutes=3),AlarmSpec(3,0,date="2023-02-29"),
            AlarmSpec(3,0,date="2024-02-28"),AlarmSpec(3,0,ringtone="https://remote"))) {
            assertThrows(AlarmFailure::class.java) { plan(rule) }
        }
    }

    @Test fun directBootContainsNoLabelOrUri() {
        val row = plan(AlarmSpec(6,0,label="Confidential",ringtone="content://private"))
        val copy = BootPlan.of(row)
        assertFalse(copy.toString().contains("Confidential"))
        assertNull(copy.restore().spec.ringtone)
        assertEquals(row,copy.restore(row))
        assertThrows(IllegalArgumentException::class.java) { copy.restore(row.copy(revision=3)) }
    }
}
