package com.paos.calendar

import com.paos.calendar.data.CalendarDstException
import com.paos.calendar.data.CalendarTimeUtils
import com.paos.calendar.data.DstErrorKind
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Pure JVM unit tests for PAOS Calendar time, timezone, DST, and half-open interval logic.
 */
class CalendarTimeAndValidationUnitTest {

    @Test
    fun `validates IANA time zones and rejects raw numeric offsets or unknown IDs`() {
        assertEquals(ZoneId.of("Asia/Shanghai"), CalendarTimeUtils.parseIanaTimeZone("Asia/Shanghai"))
        assertEquals(ZoneId.of("America/New_York"), CalendarTimeUtils.parseIanaTimeZone("America/New_York"))
        assertEquals(ZoneId.of("UTC"), CalendarTimeUtils.parseIanaTimeZone("UTC"))

        listOf("", "   ", "+08:00", "-05:00", "Mars/Olympus", "Asia/NotARealCity").forEach { bad ->
            try {
                CalendarTimeUtils.parseIanaTimeZone(bad)
                fail("Expected INVALID_ARGUMENTS for timeZone='$bad'")
            } catch (e: AapException) {
                assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
            }
        }
    }

    @Test
    fun `rejects bare local datetimes without explicit UTC offset`() {
        val zone = ZoneId.of("Asia/Shanghai")
        listOf("2026-12-09T09:00:00", "2026-12-09", "not-a-date", "").forEach { bad ->
            try {
                CalendarTimeUtils.parseEventInstantForZone(bad, zone, "startAt")
                fail("Expected INVALID_ARGUMENTS for '$bad'")
            } catch (e: AapException) {
                assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
            }
        }
    }

    @Test
    fun `accepts valid offset matching zone and UTC Z formatting into declared zone`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val inst1 = CalendarTimeUtils.parseEventInstantForZone("2026-12-09T09:00:00+08:00", shanghai, "startAt")
        assertEquals("2026-12-09T09:00:00+08:00", CalendarTimeUtils.formatIsoWithOffset(inst1, shanghai))

        val inst2 = CalendarTimeUtils.parseEventInstantForZone("2026-12-09T01:00:00Z", shanghai, "startAt")
        assertEquals(inst1, inst2)
        assertEquals("2026-12-09T09:00:00+08:00", CalendarTimeUtils.formatIsoWithOffset(inst2, shanghai))
    }

    @Test
    fun `rejects mismatched non-UTC offset for declared time zone`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        try {
            CalendarTimeUtils.parseEventInstantForZone("2026-12-09T09:00:00+09:00", shanghai, "startAt")
            fail("Expected INVALID_ARGUMENTS for wrong offset +09:00 in Asia/Shanghai")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
        }
    }

    @Test
    fun `explicitly rejects DST spring-forward gap in both protocol and local UI resolver`() {
        // America/New_York springs forward on 2026-03-08 at 02:00 -> 03:00 (02:30 does not exist!)
        val ny = ZoneId.of("America/New_York")

        // Protocol path rejects gap time
        try {
            CalendarTimeUtils.parseEventInstantForZone("2026-03-08T02:30:00-05:00", ny, "startAt")
            fail("Expected DST gap rejection in protocol parser")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
            assertTrue(e.message!!.contains("DST", ignoreCase = true))
        }

        // Local UI picker path rejects gap time without silently shifting to 03:30
        try {
            CalendarTimeUtils.resolveLocalDateTimeStrict(LocalDateTime.of(2026, 3, 8, 2, 30), ny)
            fail("Expected CalendarDstException(GAP)")
        } catch (e: CalendarDstException) {
            assertEquals(DstErrorKind.GAP, e.kind)
        }
    }

    @Test
    fun `explicitly rejects ambiguous DST fall-back overlap in local UI resolver while allowing disambiguated protocol offsets`() {
        // America/New_York falls back on 2026-11-01 at 02:00 -> 01:00 (01:30 occurs twice!)
        val ny = ZoneId.of("America/New_York")

        // Local UI picker without explicit offset MUST reject ambiguity rather than silently guessing
        try {
            CalendarTimeUtils.resolveLocalDateTimeStrict(LocalDateTime.of(2026, 11, 1, 1, 30), ny)
            fail("Expected CalendarDstException(OVERLAP)")
        } catch (e: CalendarDstException) {
            assertEquals(DstErrorKind.OVERLAP, e.kind)
        }

        // Protocol timestamps with explicit -04:00 (EDT) and -05:00 (EST) are unambiguous and distinct instants
        val first0130 = CalendarTimeUtils.parseEventInstantForZone("2026-11-01T01:30:00-04:00", ny, "startAt")
        val second0130 = CalendarTimeUtils.parseEventInstantForZone("2026-11-01T01:30:00-05:00", ny, "endAt")
        assertEquals(3600L, second0130.epochSecond - first0130.epochSecond)
    }

    @Test
    fun `half-open intervals treat adjacent events as non-conflicting and overlapping events as conflicting`() {
        val t09 = Instant.parse("2026-12-09T01:00:00Z").toEpochMilli()
        val t10 = Instant.parse("2026-12-09T02:00:00Z").toEpochMilli()
        val t11 = Instant.parse("2026-12-09T03:00:00Z").toEpochMilli()
        val t0930 = Instant.parse("2026-12-09T01:30:00Z").toEpochMilli()
        val t1030 = Instant.parse("2026-12-09T02:30:00Z").toEpochMilli()

        // Adjacent [09:00, 10:00) and [10:00, 11:00) -> NO conflict
        assertFalse(CalendarTimeUtils.intervalsOverlap(t09, t10, t10, t11))
        assertFalse(CalendarTimeUtils.intervalsOverlap(t10, t11, t09, t10))

        // Partial overlap [09:00, 10:00) and [09:30, 10:30) -> conflict
        assertTrue(CalendarTimeUtils.intervalsOverlap(t09, t10, t0930, t1030))
        // Contained overlap [09:00, 11:00) and [09:30, 10:30) -> conflict
        assertTrue(CalendarTimeUtils.intervalsOverlap(t09, t11, t0930, t1030))
    }

    @Test
    fun `handles cross-midnight cross-month cross-year and exact-midnight-end half-open date spans`() {
        val shanghai = ZoneId.of("Asia/Shanghai")

        // Cross-midnight: Dec 9 23:00 -> Dec 10 01:00 touches BOTH Dec 9 and Dec 10
        val cmStart = CalendarTimeUtils.parseEventInstantForZone("2026-12-09T23:00:00+08:00", shanghai, "startAt").toEpochMilli()
        val cmEnd = CalendarTimeUtils.parseEventInstantForZone("2026-12-10T01:00:00+08:00", shanghai, "endAt").toEpochMilli()
        assertEquals(
            listOf(LocalDate.of(2026, 12, 9), LocalDate.of(2026, 12, 10)),
            CalendarTimeUtils.spannedLocalDates(cmStart, cmEnd, shanghai)
        )
        assertTrue(CalendarTimeUtils.isCrossDay(cmStart, cmEnd, shanghai))

        // Exact midnight end: Dec 9 22:00 -> Dec 10 00:00 half-open touches ONLY Dec 9!
        val exactMidnightEnd = CalendarTimeUtils.parseEventInstantForZone("2026-12-10T00:00:00+08:00", shanghai, "endAt").toEpochMilli()
        assertEquals(
            listOf(LocalDate.of(2026, 12, 9)),
            CalendarTimeUtils.spannedLocalDates(cmStart, exactMidnightEnd, shanghai)
        )
        assertFalse(CalendarTimeUtils.isCrossDay(cmStart, exactMidnightEnd, shanghai))

        // Cross-month & cross-year: 2026-12-31 22:30 -> 2027-01-01 01:30
        val nyStart = CalendarTimeUtils.parseEventInstantForZone("2026-12-31T22:30:00+08:00", shanghai, "startAt").toEpochMilli()
        val nyEnd = CalendarTimeUtils.parseEventInstantForZone("2027-01-01T01:30:00+08:00", shanghai, "endAt").toEpochMilli()
        assertEquals(
            listOf(LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 1)),
            CalendarTimeUtils.spannedLocalDates(nyStart, nyEnd, shanghai)
        )
        assertTrue(CalendarTimeUtils.isCrossDay(nyStart, nyEnd, shanghai))
    }

    @Test
    fun `enforces start less than end and bounded event duration and query range`() {
        val base = Instant.parse("2026-12-09T01:00:00Z")

        // start == end rejected
        try {
            CalendarTimeUtils.validateEventInterval(base, base)
            fail("Expected start == end rejection")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
        }

        // Phase 3.4 Section 8.2: Sub-second-only interval rejected so second-precision truncation never produces start == end
        try {
            CalendarTimeUtils.validateEventInterval(
                Instant.parse("2026-12-09T01:00:00.100Z"),
                Instant.parse("2026-12-09T01:00:00.900Z")
            )
            fail("Expected sub-second-only interval rejection")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
        }

        // event duration > 31 days rejected
        try {
            CalendarTimeUtils.validateEventInterval(base, base.plusSeconds(32L * 86_400L))
            fail("Expected duration bound rejection")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
        }

        // query range == 93 days accepted, 94 days rejected
        CalendarTimeUtils.validateQueryRange(base, base.plusSeconds(93L * 86_400L))
        try {
            CalendarTimeUtils.validateQueryRange(base, base.plusSeconds(94L * 86_400L))
            fail("Expected query range bound rejection")
        } catch (e: AapException) {
            assertEquals(AapErrorType.INVALID_ARGUMENTS, e.errorType)
        }
    }
}
