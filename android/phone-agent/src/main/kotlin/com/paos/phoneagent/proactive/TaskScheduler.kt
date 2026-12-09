package com.paos.phoneagent.proactive

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * AndroidX WorkManager scheduler for proactive tasks (Phase 3.5 Section 6 & Phase 3.6 Section 2.3).
 *
 * Architecture & Privacy guarantees:
 * - Enqueues ONE unique `OneTimeWorkRequest` per task calculated from the next wall-clock target time
 *   in the task's pinned IANA timezone (never a fixed 24-hour loop).
 * - Tracks scheduled instances by stable `occurrenceId` tag (`paos_occ_<occurrenceId>`): when reconciling,
 *   existing valid `ENQUEUED` or `RUNNING` workers for the SAME occurrence are preserved rather than
 *   unconditionally cancelled via `ExistingWorkPolicy.REPLACE`.
 * - WorkManager `Data` carries ONLY non-sensitive identifiers (`taskId`, `taskRevision`, `occurrenceId`,
 *   `scheduledAtEpochMs`) — NEVER prompts, titles, API keys, or private results!
 * - Registers a low-frequency 6-hour periodic recovery check (`TaskRecoveryWorker`).
 * - Requests ZERO exact alarm permissions, ZERO battery optimization exemptions, and ZERO permanent services.
 */
class TaskScheduler(
    private val context: Context
) {
    private fun workManager(): WorkManager = WorkManager.getInstance(context.applicationContext)

    fun scheduleNextOccurrence(
        task: ScheduledTask,
        nowEpochMs: Long = System.currentTimeMillis(),
        forceReplace: Boolean = false
    ): String? {
        val nextAt = task.nextRunAtEpochMs
        if (!task.enabled || !task.authConfig.hasValidAuthorizationForRevision(task.revision) || nextAt == null) {
            cancelTask(task.taskId)
            return null
        }
        val occurrenceId = ScheduleCalculator.stableScheduledOccurrenceId(
            taskId = task.taskId,
            revision = task.revision,
            scheduledAtEpochMs = nextAt
        )
        val occTag = occurrenceWorkTag(occurrenceId)
        val uniqueName = uniqueWorkName(task.taskId)

        // Phase 3.6 Section 2.3: Never cancel an already ENQUEUED or RUNNING valid worker for the same occurrence!
        val existingInfos = runCatching { workManager().getWorkInfosForUniqueWork(uniqueName).get() }.getOrNull().orEmpty()
        val hasRunningSameOccurrence = existingInfos.any { info ->
            info.state == WorkInfo.State.RUNNING && occTag in info.tags
        }
        if (hasRunningSameOccurrence) {
            return occurrenceId
        }
        if (!forceReplace) {
            val hasEnqueuedSameOccurrence = existingInfos.any { info ->
                (info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.BLOCKED) && occTag in info.tags
            }
            if (hasEnqueuedSameOccurrence) {
                return occurrenceId
            }
        }

        val delayMs = (nextAt - nowEpochMs).coerceAtLeast(0L)
        val input = Data.Builder()
            .putString(KEY_TASK_ID, task.taskId)
            .putInt(KEY_TASK_REVISION, task.revision)
            .putString(KEY_OCCURRENCE_ID, occurrenceId)
            .putLong(KEY_SCHEDULED_AT_MS, nextAt)
            .build()

        val request = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(input)
            .addTag(TAG_ALL_PROACTIVE)
            .addTag(taskWorkTag(task.taskId))
            .addTag(occTag)
            .build()

        workManager().enqueueUniqueWork(
            uniqueName,
            ExistingWorkPolicy.REPLACE,
            request
        )
        return occurrenceId
    }

    fun ensureRecoveryCheckScheduled() {
        val periodic = PeriodicWorkRequestBuilder<TaskRecoveryWorker>(6, TimeUnit.HOURS)
            .addTag(TAG_RECOVERY)
            .build()
        workManager().enqueueUniquePeriodicWork(
            UNIQUE_RECOVERY_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodic
        )
    }

    fun cancelTask(taskId: String) {
        workManager().cancelUniqueWork(uniqueWorkName(taskId))
    }

    fun cancelAllScheduledTasks() {
        workManager().cancelAllWorkByTag(TAG_ALL_PROACTIVE)
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_TASK_REVISION = "task_revision"
        const val KEY_OCCURRENCE_ID = "occurrence_id"
        const val KEY_SCHEDULED_AT_MS = "scheduled_at_ms"
        const val TAG_ALL_PROACTIVE = "paos_proactive_scheduled"
        const val TAG_RECOVERY = "paos_proactive_recovery"
        const val UNIQUE_RECOVERY_WORK_NAME = "paos_proactive_recovery_periodic"

        fun uniqueWorkName(taskId: String): String = "paos_proactive_task_$taskId"
        fun taskWorkTag(taskId: String): String = "paos_task_tag_$taskId"
        fun occurrenceWorkTag(occurrenceId: String): String = "paos_occ_$occurrenceId"
    }
}
