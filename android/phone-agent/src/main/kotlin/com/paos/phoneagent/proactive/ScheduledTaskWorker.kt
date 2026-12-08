package com.paos.phoneagent.proactive

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.paos.phoneagent.PhoneAgentApplication

/**
 * WorkManager entry point for a single scheduled proactive task occurrence (Phase 3.5 Section 6).
 *
 * Security & Reliability invariants:
 * - Receives ONLY non-sensitive IDs (`taskId`, `taskRevision`, `occurrenceId`, `scheduledAtMs`).
 * - Delegates to `PhoneAgentApplication.proactiveTaskEngine` which performs stale-revision checks,
 *   atomic occurrence claiming, live authorization checks, and unified `RunCoordinator` locking.
 * - NEVER returns `Result.retry()` on network or model errors (prevents infinite background retries).
 */
class ScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(TaskScheduler.KEY_TASK_ID) ?: return Result.success()
        val revision = inputData.getInt(TaskScheduler.KEY_TASK_REVISION, -1)
        val occurrenceId = inputData.getString(TaskScheduler.KEY_OCCURRENCE_ID) ?: return Result.success()
        val scheduledAtMs = inputData.getLong(TaskScheduler.KEY_SCHEDULED_AT_MS, -1L)
        if (revision < 0 || scheduledAtMs < 0L) return Result.success()

        val app = applicationContext as? PhoneAgentApplication ?: return Result.success()
        // Ensure apps are discovered in a cold background process before checking live tool bindings
        if (app.gateway.apps.value.isEmpty()) {
            runCatching { app.gateway.rescanApps() }
        }
        app.proactiveTaskEngine.executeScheduledOccurrence(
            taskId = taskId,
            expectedRevision = revision,
            occurrenceId = occurrenceId,
            scheduledAtEpochMs = scheduledAtMs,
            isManualRun = false
        )
        return Result.success()
    }
}

/**
 * Low-frequency periodic recovery worker reconciling missed/stale schedules after device sleep,
 * clock changes, or OS process eviction without batch-replaying missed historical occurrences.
 */
class TaskRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? PhoneAgentApplication ?: return Result.success()
        app.proactiveTaskEngine.reconcileAllSchedules()
        return Result.success()
    }
}
