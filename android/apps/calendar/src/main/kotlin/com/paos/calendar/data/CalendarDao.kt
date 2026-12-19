package com.paos.calendar.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class EventSpan(val startEpochMs: Long, val endEpochMs: Long)

@Dao
interface CalendarEventDao {
    @Query("SELECT COUNT(*) FROM calendar_events")
    fun observeCount(): Flow<Int>

    @Query(
        "SELECT startEpochMs, endEpochMs FROM calendar_events " +
            "WHERE startEpochMs >= :earliest AND startEpochMs < :end AND endEpochMs > :start"
    )
    fun observeSpans(earliest: Long, start: Long, end: Long): Flow<List<EventSpan>>

    @Query(
        "SELECT * FROM calendar_events WHERE startEpochMs >= :earliest AND startEpochMs < :end AND endEpochMs > :start " +
            "ORDER BY startEpochMs, endEpochMs, eventId"
    )
    fun observeDay(earliest: Long, start: Long, end: Long): Flow<List<CalendarEventEntity>>

    @Query("SELECT * FROM calendar_events WHERE eventId = :id")
    fun observeEvent(id: String): Flow<CalendarEventEntity?>

    @Query("SELECT * FROM calendar_events ORDER BY startEpochMs ASC, endEpochMs ASC, eventId ASC")
    fun observeAll(): Flow<List<CalendarEventEntity>>

    @Query("SELECT * FROM calendar_events WHERE eventId = :eventId LIMIT 1")
    suspend fun getById(eventId: String): CalendarEventEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: CalendarEventEntity)

    @Query(
        """
        UPDATE calendar_events
        SET title = :title,
            description = :description,
            startEpochMs = :startEpochMs,
            endEpochMs = :endEpochMs,
            startAtIso = :startAtIso,
            endAtIso = :endAtIso,
            timeZone = :timeZone,
            updatedAtEpochMs = :updatedAtEpochMs,
            updatedAtIso = :updatedAtIso,
            revision = :newRevision
        WHERE eventId = :eventId AND revision = :expectedRevision
        """
    )
    suspend fun updateWithExpectedRevision(
        eventId: String,
        expectedRevision: Long,
        newRevision: Long,
        title: String,
        description: String,
        startEpochMs: Long,
        endEpochMs: Long,
        startAtIso: String,
        endAtIso: String,
        timeZone: String,
        updatedAtEpochMs: Long,
        updatedAtIso: String
    ): Int

    /**
     * Half-open interval `[startEpochMs, endEpochMs)` overlap check:
     * overlaps `[queryStart, queryEnd)` iff `startEpochMs < queryEnd AND endEpochMs > queryStart`.
     * Adjacent events (`endEpochMs == queryStart` or `startEpochMs == queryEnd`) are NOT returned.
     */
    @Query(
        """
        SELECT * FROM calendar_events
        WHERE startEpochMs < :endEpochMs
          AND endEpochMs > :startEpochMs
          AND (:excludeEventId IS NULL OR eventId != :excludeEventId)
        ORDER BY startEpochMs ASC, endEpochMs ASC, eventId ASC
        """
    )
    suspend fun findOverlapping(
        startEpochMs: Long,
        endEpochMs: Long,
        excludeEventId: String? = null
    ): List<CalendarEventEntity>

    @Query(
        """
        SELECT COUNT(*) FROM calendar_events
        WHERE startEpochMs < :rangeEndEpochMs AND endEpochMs > :rangeStartEpochMs
        """
    )
    suspend fun countInRange(rangeStartEpochMs: Long, rangeEndEpochMs: Long): Int

    @Query(
        """
        SELECT * FROM calendar_events
        WHERE startEpochMs < :rangeEndEpochMs AND endEpochMs > :rangeStartEpochMs
        ORDER BY startEpochMs ASC, endEpochMs ASC, eventId ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun listInRangePage(
        rangeStartEpochMs: Long,
        rangeEndEpochMs: Long,
        limit: Int,
        offset: Int
    ): List<CalendarEventEntity>

    @Query("DELETE FROM calendar_events WHERE eventId = :eventId")
    suspend fun deleteById(eventId: String): Int
}

@Dao
interface CalendarIdempotencyDao {
    @Query(
        """
        SELECT * FROM calendar_idempotency_records
        WHERE callerId = :callerId AND toolName = :toolName AND idempotencyKey = :idempotencyKey
        LIMIT 1
        """
    )
    suspend fun find(
        callerId: String,
        toolName: String,
        idempotencyKey: String
    ): CalendarIdempotencyRecordEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: CalendarIdempotencyRecordEntity)
}
