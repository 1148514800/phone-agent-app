package com.paos.alarm.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.paos.alarm.ring.AlarmAccess
import com.paos.alarm.ring.RingService
import com.paos.alarm.ui.MainActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Clock

internal interface Scheduler {
    val unlocked: Boolean
    val clock: Clock
    val elapsed: Long
    val boot: Int
    fun blocked(): String?
    fun register(row: AlarmRecord)
    fun cancel(row: AlarmRecord)
}

internal fun AlarmRecord.identity() = "paos-alarm://fire/$id/$revision/$event"

internal class AndroidSchedule(private val context: Context) : Scheduler {
    private val manager = context.getSystemService(AlarmManager::class.java)!!
    override val unlocked get() = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
    override val clock get() = Clock.systemDefaultZone()
    override val elapsed get() = SystemClock.elapsedRealtime()
    override val boot get() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    override fun blocked(): String? {
        // Scheduling does not need audio, DND, full-screen or battery service IPC.
        if (!AlarmAccess.exact(context)) return "EXACT_DENIED"
        return try {
            val notifications = context.getSystemService(android.app.NotificationManager::class.java)
            if (notifications?.areNotificationsEnabled() != true) return "NOTIFICATIONS_DISABLED"
            val channel = notifications.getNotificationChannel(com.paos.alarm.ring.RingNotifications.CHANNEL)
            if (channel == null || channel.importance == android.app.NotificationManager.IMPORTANCE_NONE)
                "CHANNEL_BLOCKED" else null
        } catch (_: RuntimeException) {
            "NOTIFICATIONS_DISABLED"
        }
    }

    private fun pending(row: AlarmRecord, flags: Int): PendingIntent? {
        // Android grants the alarm exception at dispatch time. Do not spend that
        // window starting an app process, opening Room and then requesting a service.
        val target = Intent(context, RingService::class.java).setAction(RingService.FIRE)
            .setData(Uri.parse(row.identity()))
        return PendingIntent.getForegroundService(context, 0, target, PendingIntent.FLAG_IMMUTABLE or flags)
    }

    override fun cancel(row: AlarmRecord) {
        if (row.event == null) return
        val target = pending(row, PendingIntent.FLAG_NO_CREATE) ?: return
        manager.cancel(target)
        target.cancel()
    }

    override fun register(row: AlarmRecord) {
        if (!AlarmAccess.exact(context)) throw SecurityException()
        val operation = checkNotNull(pending(row, PendingIntent.FLAG_UPDATE_CURRENT))
        if (row.snoozeElapsed != null) {
            manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, row.snoozeElapsed, operation)
        } else {
            val show = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(checkNotNull(row.nextAt), show), operation)
        }
    }
}

/**
 * Explicit allowlist for Direct Boot. No arbitrary title, URI, receipt or other credential data.
 * Runtime state is written here first and merged by revision on unlock. Completed entries
 * survive only until the credential database has acknowledged them.
 */
@Serializable
internal data class BootPlan(
    val id: String, val revision: Long, val hour: Int, val minute: Int, val date: String?, val days: Int,
    val vibrate: Boolean, val gradual: Boolean, val snooze: Int, val fallback: Boolean, val enabled: Boolean,
    val nextAt: Long?, val state: String, val issue: String?, val outcome: String?,
    val lastDay: Long?, val dueDay: Long?, val event: String?, val elapsed: Long?, val boot: Int?,
    val active: String?, val trigger: Long?, val received: Long?, val started: Long?
) {
    fun restore(private: AlarmRecord? = null): AlarmRecord {
        require(private == null || (id == private.id && revision == private.revision))
        val rule = private?.spec?.copy(enabled = enabled) ?: AlarmSpec(hour, minute,
            date = date, days = days, vibrate = vibrate, gradual = gradual, snoozeMinutes = snooze,
            ringtone = if (fallback) "fallback" else null, enabled = enabled)
        return AlarmRecord(id, rule, revision, private?.createdAt ?: 0L, private?.updatedAt ?: 0L,
            nextAt, state, issue, outcome, lastDay, dueDay, event, elapsed, boot, active,
            trigger, received, started)
    }

    companion object {
        fun of(row: AlarmRecord) = with(row.spec) {
            BootPlan(row.id, row.revision, hour, minute, date, days, vibrate, gradual, snoozeMinutes,
                ringtone == "fallback", enabled, row.nextAt, row.state, row.issue, row.lastOutcome,
                row.lastDay, row.dueDay, row.event, row.snoozeElapsed, row.boot, row.active,
                row.triggerAt, row.receivedAt, row.startedAt)
        }
    }
}

internal class BootStore(context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("alarm_schedule", Context.MODE_PRIVATE)
    private val attempts = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("alarm_snooze_intents", Context.MODE_PRIVATE)
    fun keys(): Set<String> = prefs.all.keys
    fun ticket(id: String): SnoozeTicket? = attempts.getString(id, null)?.let {
        runCatching { Json.decodeFromString<SnoozeTicket>(it) }.getOrNull()
    }
    fun stage(current: AlarmRecord, desired: AlarmRecord) {
        val ticket = SnoozeTicket(BootPlan.of(current), BootPlan.of(desired))
        check(attempts.edit().putString(current.id, Json.encodeToString(ticket)).commit())
    }
    fun clearTicket(id: String) {
        if (attempts.contains(id)) check(attempts.edit().remove(id).commit())
    }
    fun get(id: String): BootPlan? = prefs.getString(id, null)?.let {
        runCatching { Json.decodeFromString<BootPlan>(it) }.getOrNull()
    }
    fun put(row: AlarmRecord) {
        check(prefs.edit().putString(row.id, Json.encodeToString(BootPlan.of(row))).commit())
    }
    fun remove(id: String) {
        check(prefs.edit().remove(id).commit())
    }
}

/** Independent of credential storage. The original regular event stays armed until the
 * snooze has fired. No private fields, media URIs or label are included. */
@Serializable
internal data class SnoozeTicket(val original: BootPlan, val proposed: BootPlan)
