package com.paos.alarm.data

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
data class AlarmSpec(
    val hour: Int,
    val minute: Int,
    val label: String = "",
    val date: String? = null,
    val days: Int = 0, // ISO weekday mask, Monday first
    val ringtone: String? = null,
    val vibrate: Boolean = true,
    val gradual: Boolean = false,
    val snoozeMinutes: Int = 5,
    val enabled: Boolean = true
)

@Serializable
@Entity(tableName = "alarms")
data class AlarmRecord(
    @PrimaryKey val id: String,
    @Embedded val spec: AlarmSpec,
    val revision: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val nextAt: Long?,
    val state: String,
    val issue: String? = null,
    val lastOutcome: String? = null,
    val lastDay: Long? = null,
    val dueDay: Long? = null,
    val event: String? = null,
    val snoozeElapsed: Long? = null,
    val boot: Int? = null,
    val active: String? = null,
    val triggerAt: Long? = null,
    val receivedAt: Long? = null,
    val startedAt: Long? = null
) {
    @Ignore @kotlinx.serialization.Transient var replayed: Boolean = false
}

data class RingEvent(
    val token: String,
    val alarmId: String,
    val triggerAt: Long,
    val receivedAt: Long,
    val ringtone: String?,
    val vibrate: Boolean,
    val gradual: Boolean,
    val snoozeMinutes: Int,
    val label: String? = null,
    val snoozeFailed: Boolean = false,
    val audioState: String = "PREPARING",
    val audioIssue: String? = null
)

data class WriteRequest(val key: String, val hash: String)
class AlarmFailure(val code: String) : IllegalArgumentException(code)

internal fun checkRevision(old: AlarmRecord?, revision: Long): AlarmRecord {
    if (old == null) throw AlarmFailure("NOT_FOUND")
    if (old.revision != revision) throw AlarmFailure("REVISION_CONFLICT")
    if (old.active != null) throw AlarmFailure("RINGING")
    return old
}

// A notification warning does not invalidate an acknowledged AlarmManager registration.
// Receipt snapshots preserve the presence of nextAt, without carrying the private timestamp.
internal val AlarmRecord.registered: Boolean
    get() = nextAt != null && state in setOf("SCHEDULED", "SNOOZED", "RINGING") &&
        (issue == null || issue == "NOTIFICATIONS_DISABLED" || issue == "CHANNEL_BLOCKED")
