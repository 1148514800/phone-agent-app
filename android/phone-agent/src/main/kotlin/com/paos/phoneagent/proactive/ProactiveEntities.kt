package com.paos.phoneagent.proactive

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Encrypted Room entity for user-configured proactive scheduled tasks (Phase 3.5 Section 5).
 * Sensitive user fields (`title`, `instruction`) are ALWAYS encrypted with AndroidKeyStore AES-256-GCM.
 */
@Entity(
    tableName = "scheduled_tasks",
    indices = [Index(value = ["enabled", "nextRunAtEpochMs"])]
)
data class ScheduledTaskEntity(
    @PrimaryKey
    val taskId: String,
    /** AES-256-GCM encrypted task title (AAD = "ptask:<taskId>:title"). */
    val encryptedTitle: String,
    val taskType: String, // RULE / AI
    val ruleKind: String? = null,
    /** AES-256-GCM encrypted task instruction (AAD = "ptask:<taskId>:instruction"). */
    val encryptedInstruction: String,
    val scheduleType: String, // ONCE / DAILY / WEEKLY
    val localTime: String, // HH:mm
    val onceDateIso: String? = null, // YYYY-MM-DD
    val daysOfWeekCsv: String = "", // e.g. "1,3,5"
    val timeZone: String, // IANA zone ID
    val enabled: Boolean,
    val revision: Int,
    val nextRunAtEpochMs: Long?,
    val lastRunAtEpochMs: Long?,
    val lastRunStatus: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    /** JSON serialized TaskAuthorizationConfig (non-secret metadata: app/tool bindings, scopes, fingerprint, budgets). */
    val authConfigJson: String
)

/**
 * Room entity for individual scheduled/manual proactive task executions (Phase 3.5 Section 5 & Section 6).
 * `@PrimaryKey val occurrenceId` provides a database-level UNIQUE constraint so duplicate WorkManager
 * callbacks can NEVER claim or execute the same occurrence twice.
 */
@Entity(
    tableName = "scheduled_task_runs",
    foreignKeys = [
        ForeignKey(
            entity = ScheduledTaskEntity::class,
            parentColumns = ["taskId"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["taskId", "scheduledAtEpochMs"]),
        Index(value = ["status"])
    ]
)
data class ScheduledTaskRunEntity(
    @PrimaryKey
    val occurrenceId: String,
    val taskId: String,
    val taskRevision: Int,
    val scheduledAtEpochMs: Long,
    val startedAtEpochMs: Long? = null,
    val completedAtEpochMs: Long? = null,
    val status: String, // SCHEDULED, RUNNING, COMPLETED, PARTIAL, FAILED, CANCELLED, INTERRUPTED, MISSED, SKIPPED, NEEDS_AUTHORIZATION
    val runId: String? = null,
    /** AES-256-GCM encrypted analysis or rule output summary (AAD = "prun:<occurrenceId>:summary"). */
    val encryptedResultSummary: String = "",
    val errorCode: String? = null,
    /** Privacy-safe JSON list of ToolExecutionSummaryDto (never stores raw private bodies/args). */
    val toolSummariesJson: String = "[]",
    val notificationStatus: String = "NOT_NEEDED",
    /** Phase 3.6 Section 11.4: Comma-separated `memoryId:r<rev>` tokens used during this AI task run. */
    val memoryProvenanceCsv: String = ""
)
