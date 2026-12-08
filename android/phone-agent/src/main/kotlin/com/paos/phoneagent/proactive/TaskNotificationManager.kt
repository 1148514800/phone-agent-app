package com.paos.phoneagent.proactive

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.paos.locale.AppLocaleManager
import com.paos.phoneagent.R
import com.paos.phoneagent.ui.MainActivity

/**
 * Privacy-safe Android Notification manager for proactive scheduled tasks (Phase 3.5 Section 10).
 *
 * Privacy & security guarantees:
 * - Default notification displays ONLY the task title and a generic status label — NEVER leaks
 *   private note bodies, todo titles, calendar contents, or AI summary prose on the lock screen!
 * - Explicitly checks Android 13+ `POST_NOTIFICATIONS` permission and reports `PERMISSION_DENIED`
 *   cleanly while keeping full encrypted results inside the app.
 * - Uses deterministic notification IDs derived from `occurrenceId` to prevent duplicate notifications.
 * - Never uses full-screen intents or action buttons that trigger background writes.
 */
class TaskNotificationManager(
    private val context: Context,
    private val permissionOverrideProvider: (() -> Boolean?)? = null
) {
    fun hasNotificationPermission(): Boolean {
        permissionOverrideProvider?.invoke()?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
    }

    fun ensureChannel(localizedContext: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                localizedContext.getString(R.string.proactive_notif_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = localizedContext.getString(R.string.proactive_notif_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun notifyRunOutcome(
        task: ScheduledTask,
        occurrenceId: String,
        status: TaskRunStatus
    ): NotificationDeliveryStatus {
        if (!task.authConfig.notifyOnComplete && status == TaskRunStatus.COMPLETED) {
            return NotificationDeliveryStatus.NOT_NEEDED
        }
        if (status == TaskRunStatus.SKIPPED || status == TaskRunStatus.CANCELLED || status == TaskRunStatus.SCHEDULED) {
            return NotificationDeliveryStatus.NOT_NEEDED
        }
        if (!hasNotificationPermission()) {
            return NotificationDeliveryStatus.PERMISSION_DENIED
        }

        return runCatching {
            val localizedCtx = AppLocaleManager.createLocalizedContext(context)
            ensureChannel(localizedCtx)

            // STRICT PRIVACY: Generic status text only; NEVER embed private note/todo/calendar/AI summary content!
            val bodyText = when (status) {
                TaskRunStatus.COMPLETED -> if (task.taskType == ProactiveTaskType.RULE &&
                    (task.ruleKind == RuleTaskKind.UPCOMING_TODOS || task.ruleKind == RuleTaskKind.OVERDUE_TODOS)
                ) {
                    localizedCtx.getString(R.string.proactive_notif_body_todo_reminder)
                } else {
                    localizedCtx.getString(R.string.proactive_notif_body_completed)
                }
                TaskRunStatus.PARTIAL -> localizedCtx.getString(R.string.proactive_notif_body_partial)
                TaskRunStatus.NEEDS_AUTHORIZATION -> localizedCtx.getString(R.string.proactive_notif_body_needs_auth)
                else -> localizedCtx.getString(R.string.proactive_notif_body_failed)
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_PROACTIVE_RUN
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_TASK_ID, task.taskId)
                putExtra(EXTRA_OCCURRENCE_ID, occurrenceId)
            }
            val notifId = ScheduleCalculator.stableNotificationId(occurrenceId)
            val pendingIntent = PendingIntent.getActivity(
                context,
                notifId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(localizedCtx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(task.title)
                .setContentText(bodyText)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(notifId, notification)
            NotificationDeliveryStatus.SENT
        }.getOrElse {
            NotificationDeliveryStatus.FAILED
        }
    }

    companion object {
        const val CHANNEL_ID = "paos_proactive_tasks"
        const val ACTION_OPEN_PROACTIVE_RUN = "com.paos.phoneagent.action.OPEN_PROACTIVE_RUN"
        const val EXTRA_TASK_ID = "extra_proactive_task_id"
        const val EXTRA_OCCURRENCE_ID = "extra_proactive_occurrence_id"
    }
}
