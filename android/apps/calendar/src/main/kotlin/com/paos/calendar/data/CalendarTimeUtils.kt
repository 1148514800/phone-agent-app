package com.paos.calendar.data

import com.paos.protocol.AapErrorType
import com.paos.protocol.AapException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

enum class DstErrorKind {
    GAP,
    OVERLAP
}

class CalendarDstException(
    val kind: DstErrorKind,
    message: String
) : IllegalArgumentException(message)

/**
 * Pure time, timezone, DST, and half-open interval `[start, end)` utilities shared by
 * both PAOS Calendar UI and AAP v0.1 calendar tools.
 */
object CalendarTimeUtils {
    const val MAX_EVENT_DURATION_DAYS = 31L
    const val MAX_QUERY_RANGE_DAYS = 93L

    private val AVAILABLE_IANA_ZONES: Set<String> = ZoneId.getAvailableZoneIds()

    /**
     * Validates an IANA time zone identifier (e.g. `Asia/Shanghai`, `America/New_York`, `UTC`).
     * Rejects blank strings, unknown zones, and raw numeric offsets such as `+08:00`.
     */
    fun parseIanaTimeZone(raw: String, fieldName: String = "timeZone"): ZoneId {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed !in AVAILABLE_IANA_ZONES) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Field '$fieldName' must be a valid IANA time zone identifier (got '$raw')"
            )
        }
        return ZoneId.of(trimmed)
    }

    /**
     * Parses an ISO-8601 timestamp with an explicit UTC offset (e.g. `2026-12-09T09:00:00+08:00` or `...Z`).
     * Used for range queries where no event-specific time zone is required.
     */
    fun parseOffsetDateTimeStrict(raw: String, fieldName: String): OffsetDateTime {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw AapException(AapErrorType.INVALID_ARGUMENTS, "Field '$fieldName' must not be blank")
        }
        return try {
            OffsetDateTime.parse(trimmed)
        } catch (_: DateTimeParseException) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Field '$fieldName' must be ISO-8601 with an explicit UTC offset (e.g. 2026-12-09T09:00:00+08:00)"
            )
        }
    }

    /**
     * Parses an event timestamp against its declared IANA [zoneId]:
     * - Requires an explicit UTC offset (no bare local datetimes).
     * - Explicitly rejects DST spring-forward gap local times.
     * - Verifies that non-UTC offsets match the IANA zone's actual offset at that instant.
     * - Accepts UTC `Z` timestamps as unambiguous instants and formats them into [zoneId].
     */
    fun parseEventInstantForZone(raw: String, zoneId: ZoneId, fieldName: String): Instant {
        val odt = parseOffsetDateTimeStrict(raw, fieldName)
        if (odt.offset != ZoneOffset.UTC) {
            val localDateTime = odt.toLocalDateTime()
            val transition = zoneId.rules.getTransition(localDateTime)
            if (transition != null && transition.isGap) {
                throw AapException(
                    AapErrorType.INVALID_ARGUMENTS,
                    "Field '$fieldName' ($raw) falls in a DST spring-forward gap in time zone '${zoneId.id}'"
                )
            }
            val expectedOffset = zoneId.rules.getOffset(odt.toInstant())
            if (odt.offset != expectedOffset) {
                throw AapException(
                    AapErrorType.INVALID_ARGUMENTS,
                    "Field '$fieldName' offset ${odt.offset} does not match time zone '${zoneId.id}' (expected $expectedOffset)"
                )
            }
        }
        return odt.toInstant()
    }

    /**
     * Resolves a user-picked wall-clock [LocalDateTime] in [zoneId] strictly without guessing:
     * - Rejects DST spring-forward gaps ([DstErrorKind.GAP]).
     * - Rejects DST fall-back ambiguous overlaps ([DstErrorKind.OVERLAP]).
     */
    fun resolveLocalDateTimeStrict(
        localDateTime: LocalDateTime,
        zoneId: ZoneId,
        fieldName: String = "time"
    ): ZonedDateTime {
        val transition = zoneId.rules.getTransition(localDateTime)
        if (transition != null) {
            if (transition.isGap) {
                throw CalendarDstException(
                    DstErrorKind.GAP,
                    "Local $fieldName $localDateTime does not exist in '${zoneId.id}' due to DST spring-forward gap"
                )
            }
            if (transition.isOverlap) {
                throw CalendarDstException(
                    DstErrorKind.OVERLAP,
                    "Local $fieldName $localDateTime is ambiguous in '${zoneId.id}' due to DST fall-back overlap"
                )
            }
        }
        return localDateTime.atZone(zoneId)
    }

    /**
     * Explicit supported calendar precision: 1-second resolution (`ChronoUnit.SECONDS`).
     * Normalizes instants to second precision so ISO-8601 strings and epoch storage never diverge.
     */
    fun normalizeToSecondPrecision(instant: Instant): Instant =
        instant.truncatedTo(ChronoUnit.SECONDS)

    /**
     * Formats an [Instant] as ISO-8601 with explicit UTC offset in [zoneId] at second precision.
     */
    fun formatIsoWithOffset(instant: Instant, zoneId: ZoneId): String =
        normalizeToSecondPrecision(instant).atZone(zoneId).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /**
     * Validates event bounds:
     * - Strictly `start < end` AND `normalizeToSecondPrecision(start) < normalizeToSecondPrecision(end)`
     *   so precision normalization can NEVER collapse a valid event into `start == end`.
     * - Duration within [MAX_EVENT_DURATION_DAYS].
     */
    fun validateEventInterval(start: Instant, end: Instant) {
        if (!start.isBefore(end)) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Event startAt must be strictly earlier than endAt"
            )
        }
        val normStart = normalizeToSecondPrecision(start)
        val normEnd = normalizeToSecondPrecision(end)
        if (!normStart.isBefore(normEnd)) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Event duration must be at least 1 second (calendar precision is 1 second; sub-second truncation cannot produce start == end)"
            )
        }
        val maxDuration = Duration.ofDays(MAX_EVENT_DURATION_DAYS)
        if (Duration.between(start, end) > maxDuration) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Event duration exceeds maximum of $MAX_EVENT_DURATION_DAYS days"
            )
        }
    }

    /**
     * Validates list query bounds: strictly `rangeStart < rangeEnd` and span within [MAX_QUERY_RANGE_DAYS].
     */
    fun validateQueryRange(rangeStart: Instant, rangeEnd: Instant) {
        if (!rangeStart.isBefore(rangeEnd)) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Query rangeStart must be strictly earlier than rangeEnd"
            )
        }
        val maxRange = Duration.ofDays(MAX_QUERY_RANGE_DAYS)
        if (Duration.between(rangeStart, rangeEnd) > maxRange) {
            throw AapException(
                AapErrorType.INVALID_ARGUMENTS,
                "Query range exceeds maximum of $MAX_QUERY_RANGE_DAYS days"
            )
        }
    }

    /**
     * Half-open interval overlap check for `[startA, endA)` and `[startB, endB)`.
     * Adjacent intervals (`endA == startB` or `endB == startA`) do NOT overlap.
     */
    fun intervalsOverlap(startA: Long, endA: Long, startB: Long, endB: Long): Boolean =
        startA < endB && startB < endA

    /**
     * Returns all local dates in [displayZone] touched by the half-open interval `[startEpochMs, endEpochMs)`.
     * An event ending at exact midnight `00:00:00` of day D+1 does NOT spill onto day D+1.
     */
    fun spannedLocalDates(
        startEpochMs: Long,
        endEpochMs: Long,
        displayZone: ZoneId
    ): List<LocalDate> {
        if (endEpochMs <= startEpochMs) return emptyList()
        val startDate = Instant.ofEpochMilli(startEpochMs).atZone(displayZone).toLocalDate()
        val endDateInclusive = Instant.ofEpochMilli(endEpochMs - 1L).atZone(displayZone).toLocalDate()
        val dates = mutableListOf<LocalDate>()
        var cursor = startDate
        while (!cursor.isAfter(endDateInclusive)) {
            dates += cursor
            cursor = cursor.plusDays(1)
        }
        return dates
    }

    /**
     * Checks whether a half-open event `[startEpochMs, endEpochMs)` spans more than one local calendar day
     * in [displayZone].
     */
    fun isCrossDay(startEpochMs: Long, endEpochMs: Long, displayZone: ZoneId): Boolean =
        endEpochMs > startEpochMs &&
            Instant.ofEpochMilli(startEpochMs).atZone(displayZone).toLocalDate() <
            Instant.ofEpochMilli(endEpochMs - 1L).atZone(displayZone).toLocalDate()
}
