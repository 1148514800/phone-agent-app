package com.paos.calendar.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "calendar_events",
    indices = [
        Index(value = ["startEpochMs", "endEpochMs", "eventId"]),
        Index(value = ["endEpochMs"])
    ]
)
data class CalendarEventEntity(
    @PrimaryKey
    val eventId: String,
    val title: String,
    val description: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val startAtIso: String,
    val endAtIso: String,
    val timeZone: String,
    val createdAtEpochMs: Long,
    val createdAtIso: String,
    val updatedAtEpochMs: Long,
    val updatedAtIso: String,
    val revision: Long
)

@Entity(
    tableName = "calendar_idempotency_records",
    primaryKeys = ["callerId", "toolName", "idempotencyKey"]
)
data class CalendarIdempotencyRecordEntity(
    val callerId: String,
    val toolName: String,
    val idempotencyKey: String,
    val requestHash: String,
    val responseJson: String,
    val createdAtEpochMs: Long
)
