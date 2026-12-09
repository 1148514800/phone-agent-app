package com.paos.phoneagent.proactive

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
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

    /**
     * Phase 3.6 Section 2.1: Use Room `@Upsert` (INSERT or UPDATE in-place) instead of
     * `OnConflictStrategy.REPLACE` so editing a task NEVER triggers `ForeignKey.CASCADE`
     * and preserves all historical `scheduled_task_runs` and `occurrenceId` dedup records!
     */
    @Upsert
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

    /**
     * Phase 3.6 Section 2.2: Conditional schedule state update guarding against stale workers
     * overwriting user edits/pauses or re-enabling a paused task.
     */
    @Query(
        "UPDATE scheduled_tasks SET enabled = :enabled, nextRunAtEpochMs = :nextRunAtEpochMs, " +
            "lastRunAtEpochMs = COALESCE(:lastRunAtEpochMs, lastRunAtEpochMs), " +
            "lastRunStatus = COALESCE(:lastRunStatus, lastRunStatus), " +
            "updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE taskId = :taskId AND revision = :expectedRevision AND enabled = :expectedEnabled"
    )
    suspend fun updateTaskScheduleStateIfMatches(
        taskId: String,
        expectedRevision: Int,
        expectedEnabled: Boolean,
        enabled: Boolean,
        nextRunAtEpochMs: Long?,
        lastRunAtEpochMs: Long?,
        lastRunStatus: String?,
        updatedAtEpochMs: Long
    ): Int

    /**
     * Phase 3.6 Section 2.2: Updates only lastRun metadata for manual runs without touching `enabled` or `nextRunAtEpochMs`.
     */
    @Query(
        "UPDATE scheduled_tasks SET lastRunAtEpochMs = :lastRunAtEpochMs, " +
            "lastRunStatus = :lastRunStatus, updatedAtEpochMs = :updatedAtEpochMs " +
            "WHERE taskId = :taskId AND revision = :expectedRevision"
    )
    suspend fun updateTaskLastRunIfRevisionMatches(
        taskId: String,
        expectedRevision: Int,
        lastRunAtEpochMs: Long,
        lastRunStatus: String,
        updatedAtEpochMs: Long
    ): Int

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
            "notificationStatus = :notificationStatus, memoryProvenanceCsv = :memoryProvenanceCsv " +
            "WHERE occurrenceId = :occurrenceId"
    )
    suspend fun completeRun(
        occurrenceId: String,
        status: String,
        runId: String?,
        completedAtEpochMs: Long,
        encryptedResultSummary: String,
        errorCode: String?,
        toolSummariesJson: String,
        notificationStatus: String,
        memoryProvenanceCsv: String
    )

    @Query("SELECT * FROM scheduled_task_runs WHERE memoryProvenanceCsv != '' AND encryptedResultSummary != ''")
    suspend fun listRunsWithMemoryProvenance(): List<ScheduledTaskRunEntity>

    @Query(
        "UPDATE scheduled_task_runs SET encryptedResultSummary = :encryptedResultSummary, " +
            "errorCode = COALESCE(errorCode, 'MEMORY_REVOKED_REDACTED') WHERE occurrenceId = :occurrenceId"
    )
    suspend fun redactRunSummary(occurrenceId: String, encryptedResultSummary: String)

    @Query("UPDATE scheduled_task_runs SET notificationStatus = :notificationStatus WHERE occurrenceId = :occurrenceId")
    suspend fun updateNotificationStatus(occurrenceId: String, notificationStatus: String)

    /**
     * Phase 3.6 Section 2.3: Only marks pre-startup `RUNNING` rows (`startedAtEpochMs < cutoffEpochMs`)
     * that are NOT the currently active occurrence, so cold-startup recovery never interrupts newly claimed runs.
     */
    @Query(
        "UPDATE scheduled_task_runs SET status = 'INTERRUPTED', completedAtEpochMs = :nowEpochMs, " +
            "errorCode = COALESCE(errorCode, 'PROCESS_INTERRUPTED') " +
            "WHERE status = 'RUNNING' AND COALESCE(startedAtEpochMs, 0) < :cutoffEpochMs " +
            "AND occurrenceId != :excludeOccurrenceId"
    )
    suspend fun markStaleRunningAsInterrupted(
        nowEpochMs: Long,
        cutoffEpochMs: Long,
        excludeOccurrenceId: String
    ): Int
}
