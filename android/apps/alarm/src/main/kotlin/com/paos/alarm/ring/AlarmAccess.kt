package com.paos.alarm.ring

import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager

/** Show controls over the keyguard without asking Android to unlock or dismiss it. */
@Suppress("DEPRECATION")
fun Activity.prepareAlarmWindow() {
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
    if (Build.VERSION.SDK_INT >= 27) {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
    } else {
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
    }
}

enum class AccessPage { EXACT, NOTIFICATIONS, CHANNEL, FULL_SCREEN, BATTERY, APP, SOUND, DND }

data class AccessState(
    val exact: Boolean,
    val notifications: Boolean,
    val channelEnabled: Boolean,
    val channel: Boolean,
    val fullScreen: Boolean,
    val batteryExempt: Boolean,
    val backgroundRestricted: Boolean,
    val alarmMuted: Boolean,
    val dnd: Boolean
)

object AlarmAccess {
    fun exact(context: Context): Boolean = Build.VERSION.SDK_INT < 31 || runCatching {
        context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }.getOrDefault(false)

    fun fullScreen(context: Context): Boolean = Build.VERSION.SDK_INT < 34 || runCatching {
        context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
    }.getOrDefault(false)

    fun read(context: Context): AccessState {
        val notifications = context.getSystemService(NotificationManager::class.java)
        val audio = context.getSystemService(AudioManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val importance = notifications?.getNotificationChannel(RingNotifications.CHANNEL)?.importance
        return AccessState(
            exact = exact(context),
            notifications = notifications?.areNotificationsEnabled() == true,
            channelEnabled = importance != null && importance != NotificationManager.IMPORTANCE_NONE,
            channel = importance != null && importance >= NotificationManager.IMPORTANCE_HIGH,
            fullScreen = fullScreen(context),
            batteryExempt = power?.isIgnoringBatteryOptimizations(context.packageName) == true,
            backgroundRestricted = Build.VERSION.SDK_INT >= 28 && activity?.isBackgroundRestricted == true,
            alarmMuted = audio?.getStreamVolume(AudioManager.STREAM_ALARM) == 0 ||
                audio?.isStreamMute(AudioManager.STREAM_ALARM) == true,
            dnd = when (notifications?.currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                NotificationManager.INTERRUPTION_FILTER_NONE -> true
                else -> false
            }
        )
    }

    /** Settings screens only. Never request a battery exemption or change a global audio setting. */
    fun open(context: Context, page: AccessPage): Boolean {
        val pkg = Uri.fromParts("package", context.packageName, null)
        val app = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        val preferred = when (page) {
            AccessPage.EXACT -> if (Build.VERSION.SDK_INT >= 31) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg)
            } else app
            AccessPage.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            AccessPage.CHANNEL -> Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, RingNotifications.CHANNEL)
            AccessPage.FULL_SCREEN -> if (Build.VERSION.SDK_INT >= 34) {
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg)
            } else app
            AccessPage.BATTERY -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            AccessPage.SOUND -> Intent(Settings.ACTION_SOUND_SETTINGS)
            AccessPage.DND -> Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS)
            AccessPage.APP -> app
        }
        fun tryOpen(target: Intent): Boolean = runCatching {
            if (context !is Activity) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(target)
        }.isSuccess
        return tryOpen(preferred) || (preferred !== app && tryOpen(app))
    }
}
