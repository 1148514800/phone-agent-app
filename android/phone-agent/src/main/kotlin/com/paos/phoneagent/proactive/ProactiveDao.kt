package com.paos.phoneagent.proactive

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProactiveDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY enabled DESC, COALESCE(nextRunAtEpochMs, 9223372036854775807) ASC, updatedAtEpochMs DESC")
    fun observeAllTasks(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks ORDER BY updatedAtEpochMs DESC")
    suspend fun listAllTasks(): List<ScheduledTaskEntity>

    @Query("SELECT * FROM scheduled_tasks WHERE taskId = :taskId LIMIT 1")
    suspend fun getTask(taskId: String): ScheduledTaskEntity?

    @Query("SELECT COUNT(*) FROM scheduled_tasks WHERE enabled = 1")
    suspend fun countEnabledTasks(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: ScheduledTaskEntity)

    @Query(
        "UPDATE scheduled_tasks SET enabled = :enabled, nextRunAtEpochMs = :nextRunAtEpochMs, " +
            "lastRunAtEpochMs = COALESCE(:lastRunAtEpochMs, lastRunAtEpochMs), " +
            "lastRunStatus = COALESCE(:lastRunStatus, lastRunStatus), " +
            "updatedAtEpochMs = :updatedAtEpochMs WHERE taskId = :taskId"
    )
    suspend fun updateTaskScheduleState(
        taskId: String,
        enabled: Boolean,
        nextRunAtEpochMs: Long?,
        lastRunAtEpochMs: Long?,
        lastRunStatus: String?,
        updatedAtEpochMs: Long
    )

    @Query("DELETE FROM scheduled_tasks WHERE taskId = :taskId")
    suspend fun deleteTask(taskId: String)

    /**
     * Atomic occurrence claim using `OnConflictStrategy.IGNORE` against `@PrimaryKey occurrenceId`.
     * Returns `-1L` if this occurrence was already claimed by an earlier Worker callback!
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRunIgnoreConflict(run: ScheduledTaskRunEntity): Long

    @Query("SELECT * FROM scheduled_task_runs WHERE occurrenceId = :occurrenceId LIMIT 1")
    suspend fun getRun(occurrenceId: String): ScheduledTaskRunEntity?

    @Query("SELECT * FROM scheduled_task_runs WHERE taskId = :taskId ORDER BY scheduledAtEpochMs DESC, COALESCE(startedAtEpochMs, 0) DESC LIMIT :limit")
    fun observeRunsForTask(taskId: String, limit: Int = 50): Flow<List<ScheduledTaskRunEntity>>

    @Query("SELECT * FROM scheduled_task_runs WHERE taskId = :taskId ORDER BY scheduledAtEpochMs DESC, COALESCE(startedAtEpochMs, 0) DESC LIMIT :limit")
    suspend fun listRunsForTask(taskId: String, limit: Int = 50): List<ScheduledTaskRunEntity>

    @Query("SELECT * FROM scheduled_task_runs ORDER BY scheduledAtEpochMs DESC, COALESCE(startedAtEpochMs, 0) DESC LIMIT :limit")
    fun observeRecentRuns(limit: Int = 50): Flow<List<ScheduledTaskRunEntity>>

    @Query(
        "UPDATE scheduled_task_runs SET status = :status, runId = COALESCE(:runId, runId), " +
            "completedAtEpochMs = :completedAtEpochMs, encryptedResultSummary = :encryptedResultSummary, " +
            "errorCode = :errorCode, toolSummariesJson = :toolSummariesJson, " +
            "notificationStatus = :notificationStatus WHERE occurrenceId = :occurrenceId"
    )
    suspend fun completeRun(
        occurrenceId: String,
        status: String,
        runId: String?,
        completedAtEpochMs: Long,
        encryptedResultSummary: String,
        errorCode: String?,
        toolSummariesJson: String,
        notificationStatus: String
    )

    @Query("UPDATE scheduled_task_runs SET notificationStatus = :notificationStatus WHERE occurrenceId = :occurrenceId")
    suspend fun updateNotificationStatus(occurrenceId: String, notificationStatus: String)

    @Query(
        "UPDATE scheduled_task_runs SET status = 'INTERRUPTED', completedAtEpochMs = :nowEpochMs, " +
            "errorCode = COALESCE(errorCode, 'PROCESS_INTERRUPTED') WHERE status = 'RUNNING'"
    )
    suspend fun markRunningAsInterrupted(nowEpochMs: Long): Int
}
