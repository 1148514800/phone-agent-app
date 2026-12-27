package com.paos.alarm.ring

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import androidx.core.app.NotificationCompat
import com.paos.alarm.R
import com.paos.alarm.data.RingEvent
import com.paos.alarm.ui.RingActivity
import java.util.Date

object RingNotifications {
    const val CHANNEL = "alarm_ringing"
    internal const val ID = 1701
    internal const val DISMISS = "DISMISS"
    internal const val SNOOZE = "SNOOZE"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL, context.getString(R.string.ring_channel), NotificationManager.IMPORTANCE_HIGH
            ).apply {
                // Only the bounded ringing session owns audio and vibration, never the channel.
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    // Silent and private during cold validation. No controls or full-screen
    // intent until the engine accepts the exact revision and occurrence token.
    internal fun validating(context: Context): Notification =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(context.getString(R.string.app_name))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setLocalOnly(true)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setGroup("alarm_validation")
            .build()

    internal fun hint(event: RingEvent): Int? = when {
        event.audioState == "FAILED" -> R.string.ring_output_failed
        event.snoozeFailed -> R.string.ring_snooze_failed
        event.audioState == "VIBRATION_ONLY" -> R.string.ring_vibration_only
        event.audioState == "INTERRUPTED" -> R.string.ring_interrupted
        event.audioState == "WAITING_FOCUS" -> R.string.ring_waiting
        event.audioState == "FALLBACK_PLAYING" && event.ringtone != AlarmTones.BEEP -> R.string.ring_fallback
        else -> null
    }

    internal fun build(
        context: Context, event: RingEvent, fullScreen: Boolean, refresh: Boolean = false
    ): Notification {
        val display = PendingIntent.getActivity(
            context, 0, Intent(context, RingActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        // No label, alarm ID or ringtone on the lock screen, wearable or exported notification text.
        val time = DateFormat.getTimeFormat(context).format(Date(event.triggerAt))
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_alarm)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle(context.getString(R.string.ring_title, time))
            .setContentIntent(display)
            .setOnlyAlertOnce(refresh)
            .setContentText(hint(event)?.let { context.getString(it) })
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setLocalOnly(true)
            .setShowWhen(false)
            .setOngoing(true)
            .addAction(0, context.getString(R.string.ring_dismiss), action(context, DISMISS, event.token))
            .addAction(
                0, context.getString(R.string.ring_snooze, event.snoozeMinutes),
                action(context, SNOOZE, event.token)
            )
        if (fullScreen) notification.setFullScreenIntent(display, true)
        return notification.build()
    }

    // Extras do not participate in PendingIntent identity. Never retarget an old action to a new alarm.
    private fun action(context: Context, action: String, token: String): PendingIntent {
        val target = Intent(context, RingService::class.java).setAction(action)
            .setData(Uri.Builder().scheme("paos-alarm").authority("ring").appendPath(token).build())
        return PendingIntent.getService(context, 0, target, PendingIntent.FLAG_IMMUTABLE)
    }
}
