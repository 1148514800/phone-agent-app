package com.paos.phoneagent.proactive

import android.content.Context
import androidx.room.withTransaction
import com.paos.agent.core.ToolExecutionRecord
import com.paos.phoneagent.session.storage.ChatContentCipher
import com.paos.protocol.SideEffect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.Instant

@Serializable
private data class ToolSummaryDto(
    val toolCallId: String,
    val appId: String,
    val appName: String,
    val aapToolName: String,
    val sideEffect: String,
    val status: String,
    val durationMs: Long,
    val outcomeUncertain: Boolean = false,
    val cloudEgressBlocked: Boolean = false,
    val deviceName: String = "Android",
    val timestampIso: String = ""
)

/**
 * Persists global proactive scheduling pause toggle independently of chat history.
 */
class ProactiveSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _globalPaused = MutableStateFlow(prefs.getBoolean(KEY_GLOBAL_PAUSED, false))
    val globalPaused: StateFlow<Boolean> = _globalPaused.asStateFlow()

    fun setGlobalPaused(paused: Boolean) {
        prefs.edit().putBoolean(KEY_GLOBAL_PAUSED, paused).commit()
        _globalPaused.value = paused
    }

    companion object {
        private const val PREFS_NAME = "paos_proactive_settings"
        private const val KEY_GLOBAL_PAUSED = "global_paused"
    }
}

/**
 * Encrypted Room-backed repository for scheduled proactive tasks and run history (Phase 3.5 Section 5 & 6).
 *
 * Security invariants:
 * - Task titles, instructions, and run result summaries are encrypted with AndroidKeyStore AES-256-GCM
 *   using distinct per-record AADs (`ptask:<id>:title`, `ptask:<id>:instruction`, `prun:<occId>:summary`).
 * - Atomic occurrence claiming (`INSERT OR IGNORE` on `@PrimaryKey occurrenceId`) guarantees duplicate
 *   WorkManager callbacks NEVER execute or notify twice.
 * - Enforces the default maximum of 10 enabled proactive tasks.
 */
class ScheduleRepository(
    private val database: ProactiveDatabase,
    private val cipher: ChatContentCipher
) {
    private val dao = database.proactiveDao()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun observeTasks(): Flow<List<ScheduledTask>> =
        dao.observeAllTasks().map { rows -> rows.map { it.toDomain() } }

    suspend fun listTasks(): List<ScheduledTask> =
        dao.listAllTasks().map { it.toDomain() }

    suspend fun getTask(taskId: String): ScheduledTask? =
        dao.getTask(taskId)?.toDomain()

    suspend fun countEnabledTasks(): Int = dao.countEnabledTasks()

    fun observeRunsForTask(taskId: String, limit: Int = 50): Flow<List<ScheduledTaskRun>> =
        dao.observeRunsForTask(taskId, limit).map { rows -> rows.map { it.toDomain() } }

    suspend fun listRunsForTask(taskId: String, limit: Int = 50): List<ScheduledTaskRun> =
        dao.listRunsForTask(taskId, limit).map { it.toDomain() }

    fun observeRecentRuns(limit: Int = 50): Flow<List<ScheduledTaskRun>> =
        dao.observeRecentRuns(limit).map { rows -> rows.map { it.toDomain() } }

    suspend fun getRun(occurrenceId: String): ScheduledTaskRun? =
        dao.getRun(occurrenceId)?.toDomain()

    /**
     * Marks only pre-startup `RUNNING` task rows (`startedAtEpochMs < cutoffEpochMs`) as INTERRUPTED
     * so a crash mid-execution never silently re-runs uncertain cloud model calls, while never
     * interrupting newly claimed active runs (Phase 3.6 Section 2.3).
     */
    suspend fun markInterruptedRunsOnStartup(
        nowEpochMs: Long = System.currentTimeMillis(),
        cutoffEpochMs: Long = nowEpochMs,
        excludeOccurrenceId: String? = null
    ): Int = dao.markStaleRunningAsInterrupted(
        nowEpochMs = nowEpochMs,
        cutoffEpochMs = cutoffEpochMs,
        excludeOccurrenceId = excludeOccurrenceId.orEmpty()
    )

    /**
     * Saves or updates a scheduled task transactionally, enforcing the enabled task cap (default 10).
     */
    suspend fun saveTask(task: ScheduledTask): ScheduledTask = database.withTransaction {
        val existing = dao.getTask(task.taskId)
        val wasEnabled = existing?.enabled == true
        if (task.enabled && !wasEnabled) {
            val enabledCount = dao.countEnabledTasks()
            check(enabledCount < TaskAuthorizationConfig.MAX_ENABLED_TASKS) {
                "MAX_ENABLED_TASKS_REACHED: At most ${TaskAuthorizationConfig.MAX_ENABLED_TASKS} active tasks are allowed."
            }
        }
        dao.upsertTask(task.toEntity())
        task
    }

    suspend fun updateTaskScheduleState(
        taskId: String,
        enabled: Boolean,
        nextRunAtEpochMs: Long?,
        lastRunAtEpochMs: Long? = null,
        lastRunStatus: TaskRunStatus? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ) {
        database.withTransaction {
            val existing = dao.getTask(taskId) ?: return@withTransaction
            if (enabled && !existing.enabled) {
                val enabledCount = dao.countEnabledTasks()
                check(enabledCount < TaskAuthorizationConfig.MAX_ENABLED_TASKS) {
                    "MAX_ENABLED_TASKS_REACHED: At most ${TaskAuthorizationConfig.MAX_ENABLED_TASKS} active tasks are allowed."
                }
            }
            dao.updateTaskScheduleState(
                taskId = taskId,
                enabled = enabled,
                nextRunAtEpochMs = nextRunAtEpochMs,
                lastRunAtEpochMs = lastRunAtEpochMs,
                lastRunStatus = lastRunStatus?.name,
                updatedAtEpochMs = nowEpochMs
            )
        }
    }

    /**
     * Phase 3.6 Section 2.2: Conditional state transition so stale workers can NEVER overwrite
     * a user's concurrent edit/pause or re-enable a paused task. Returns true only if the row
     * still matched `[expectedRevision]` and `[expectedEnabled]`.
     */
    suspend fun updateTaskScheduleStateConditional(
        taskId: String,
        expectedRevision: Int,
        expectedEnabled: Boolean,
        enabled: Boolean,
        nextRunAtEpochMs: Long?,
        lastRunAtEpochMs: Long? = null,
        lastRunStatus: TaskRunStatus? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean = database.withTransaction {
        val existing = dao.getTask(taskId) ?: return@withTransaction false
        if (existing.revision != expectedRevision || existing.enabled != expectedEnabled) {
            return@withTransaction false
        }
        if (enabled && !existing.enabled) {
            val enabledCount = dao.countEnabledTasks()
            if (enabledCount >= TaskAuthorizationConfig.MAX_ENABLED_TASKS) {
                return@withTransaction false
            }
        }
        dao.updateTaskScheduleStateIfMatches(
            taskId = taskId,
            expectedRevision = expectedRevision,
            expectedEnabled = expectedEnabled,
            enabled = enabled,
            nextRunAtEpochMs = nextRunAtEpochMs,
            lastRunAtEpochMs = lastRunAtEpochMs,
            lastRunStatus = lastRunStatus?.name,
            updatedAtEpochMs = nowEpochMs
        ) > 0
    }

    suspend fun updateTaskLastRunConditional(
        taskId: String,
        expectedRevision: Int,
        lastRunAtEpochMs: Long,
        lastRunStatus: TaskRunStatus,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean = dao.updateTaskLastRunIfRevisionMatches(
        taskId = taskId,
        expectedRevision = expectedRevision,
        lastRunAtEpochMs = lastRunAtEpochMs,
        lastRunStatus = lastRunStatus.name,
        updatedAtEpochMs = nowEpochMs
    ) > 0

    suspend fun deleteTask(taskId: String) {
        dao.deleteTask(taskId)
    }

    /**
     * Atomically claims an occurrence ID inside a Room transaction (Phase 3.6 Section 2.2).
     * Validates live `revision`, `enabled`, `nextRunAtEpochMs`, and optional [claimValidator]
     * inside the SAME transaction as `INSERT OR IGNORE` on `@PrimaryKey occurrenceId`.
     * Returns `true` ONLY for the single valid winner; duplicate or stale Worker callbacks receive `false`.
     */
    suspend fun tryClaimRunAtomically(
        occurrenceId: String,
        taskId: String,
        taskRevision: Int,
        scheduledAtEpochMs: Long,
        initialStatus: TaskRunStatus = TaskRunStatus.RUNNING,
        startedAtEpochMs: Long? = System.currentTimeMillis(),
        errorCode: String? = null,
        summaryText: String = "",
        completedAtEpochMs: Long? = null,
        requireEnabled: Boolean = false,
        expectedNextRunAtEpochMs: Long? = null,
        claimValidator: ((ScheduledTask) -> Boolean)? = null
    ): Boolean = database.withTransaction {
        val liveEntity = dao.getTask(taskId) ?: return@withTransaction false
        if (liveEntity.revision != taskRevision) return@withTransaction false
        if (requireEnabled && !liveEntity.enabled) return@withTransaction false
        if (expectedNextRunAtEpochMs != null && liveEntity.nextRunAtEpochMs != expectedNextRunAtEpochMs) {
            return@withTransaction false
        }
        if (claimValidator != null && !claimValidator(liveEntity.toDomain())) {
            return@withTransaction false
        }
        val encSummary = if (summaryText.isEmpty()) "" else cipher.encrypt(summaryText, runSummaryAad(occurrenceId))
        val rowId = dao.insertRunIgnoreConflict(
            ScheduledTaskRunEntity(
                occurrenceId = occurrenceId,
                taskId = taskId,
                taskRevision = taskRevision,
                scheduledAtEpochMs = scheduledAtEpochMs,
                startedAtEpochMs = startedAtEpochMs,
                completedAtEpochMs = completedAtEpochMs,
                status = initialStatus.name,
                encryptedResultSummary = encSummary,
                errorCode = errorCode,
                toolSummariesJson = "[]",
                notificationStatus = NotificationDeliveryStatus.NOT_NEEDED.name
            )
        )
        rowId != -1L
    }

    suspend fun completeRun(
        occurrenceId: String,
        status: TaskRunStatus,
        runId: String?,
        resultSummary: String,
        errorCode: String?,
        toolRecords: List<ToolExecutionRecord>,
        notificationStatus: NotificationDeliveryStatus,
        completedAtEpochMs: Long = System.currentTimeMillis(),
        memoryProvenanceTokens: Set<String> = emptySet()
    ) {
        val encSummary = if (resultSummary.isEmpty()) "" else cipher.encrypt(resultSummary, runSummaryAad(occurrenceId))
        val dtos = toolRecords.map { r ->
            ToolSummaryDto(
                toolCallId = r.toolCallId,
                appId = r.appId,
                appName = r.appName,
                aapToolName = r.aapToolName,
                sideEffect = r.sideEffect.name,
                status = r.status,
                durationMs = r.durationMs,
                outcomeUncertain = r.outcomeUncertain,
                cloudEgressBlocked = r.cloudEgressBlocked,
                deviceName = r.deviceName,
                timestampIso = r.timestampIso
            )
        }
        val toolsJson = json.encodeToString(ListSerializer(ToolSummaryDto.serializer()), dtos)
        val memCsv = memoryProvenanceTokens.map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(",")
        dao.completeRun(
            occurrenceId = occurrenceId,
            status = status.name,
            runId = runId,
            completedAtEpochMs = completedAtEpochMs,
            encryptedResultSummary = encSummary,
            errorCode = errorCode,
            toolSummariesJson = toolsJson,
            notificationStatus = notificationStatus.name,
            memoryProvenanceCsv = memCsv
        )
    }

    /**
     * Phase 3.6 Section 11.4: Redacts encrypted proactive task summaries derived from a revoked,
     * disabled, updated, or deleted long-term memory.
     */
    suspend fun redactRunsForRevokedMemory(memoryId: String, revokedRevision: Int? = null): Int =
        database.withTransaction {
            val rows = dao.listRunsWithMemoryProvenance()
            val prefix = "$memoryId:"
            val exact = revokedRevision?.let { "$memoryId:r$it" }
            var redacted = 0
            for (row in rows) {
                val tokens = row.memoryProvenanceCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val matches = if (exact != null) {
                    tokens.any { it == exact || it == memoryId }
                } else {
                    tokens.any { it == memoryId || it.startsWith(prefix) }
                }
                if (matches) {
                    dao.redactRunSummary(row.occurrenceId, "")
                    redacted += 1
                }
            }
            redacted
        }

    suspend fun updateNotificationStatus(occurrenceId: String, status: NotificationDeliveryStatus) {
        dao.updateNotificationStatus(occurrenceId, status.name)
    }

    private fun ScheduledTask.toEntity(): ScheduledTaskEntity = ScheduledTaskEntity(
        taskId = taskId,
        encryptedTitle = cipher.encrypt(title.trim(), taskTitleAad(taskId)),
        taskType = taskType.name,
        ruleKind = ruleKind?.name,
        encryptedInstruction = cipher.encrypt(instruction.trim(), taskInstructionAad(taskId)),
        scheduleType = scheduleType.name,
        localTime = localTime,
        onceDateIso = onceDateIso,
        daysOfWeekCsv = daysOfWeek.sorted().joinToString(","),
        timeZone = timeZone,
        enabled = enabled,
        revision = revision,
        nextRunAtEpochMs = nextRunAtEpochMs,
        lastRunAtEpochMs = lastRunAtEpochMs,
        lastRunStatus = lastRunStatus?.name,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        authConfigJson = json.encodeToString(TaskAuthorizationConfig.serializer(), authConfig)
    )

    private fun ScheduledTaskEntity.toDomain(): ScheduledTask {
        val parsedAuth = runCatching {
            json.decodeFromString(TaskAuthorizationConfig.serializer(), authConfigJson)
        }.getOrDefault(TaskAuthorizationConfig())
        val days = daysOfWeekCsv
            .split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..7 }
            .toSet()
        return ScheduledTask(
            taskId = taskId,
            title = cipher.decrypt(encryptedTitle, taskTitleAad(taskId)).orEmpty().ifBlank { "Task" },
            taskType = runCatching { ProactiveTaskType.valueOf(taskType) }.getOrDefault(ProactiveTaskType.RULE),
            ruleKind = ruleKind?.let { runCatching { RuleTaskKind.valueOf(it) }.getOrNull() },
            instruction = cipher.decrypt(encryptedInstruction, taskInstructionAad(taskId)).orEmpty(),
            scheduleType = runCatching { ScheduleType.valueOf(scheduleType) }.getOrDefault(ScheduleType.DAILY),
            localTime = localTime,
            onceDateIso = onceDateIso,
            daysOfWeek = days,
            timeZone = timeZone,
            enabled = enabled,
            revision = revision,
            nextRunAtEpochMs = nextRunAtEpochMs,
            lastRunAtEpochMs = lastRunAtEpochMs,
            lastRunStatus = lastRunStatus?.let { runCatching { TaskRunStatus.valueOf(it) }.getOrNull() },
            createdAtEpochMs = createdAtEpochMs,
            updatedAtEpochMs = updatedAtEpochMs,
            authConfig = parsedAuth
        )
    }

    private fun ScheduledTaskRunEntity.toDomain(): ScheduledTaskRun {
        val decryptedSummary = if (encryptedResultSummary.isBlank()) {
            ""
        } else {
            cipher.decrypt(encryptedResultSummary, runSummaryAad(occurrenceId)).orEmpty()
        }
        val records = runCatching {
            json.decodeFromString(ListSerializer(ToolSummaryDto.serializer()), toolSummariesJson)
        }.getOrDefault(emptyList()).map { dto ->
            ToolExecutionRecord(
                toolCallId = dto.toolCallId,
                appId = dto.appId,
                appName = dto.appName,
                aapToolName = dto.aapToolName,
                modelAlias = dto.aapToolName,
                sideEffect = runCatching { SideEffect.valueOf(dto.sideEffect) }.getOrDefault(SideEffect.READ_ONLY),
                argumentKeys = emptyList(),
                status = dto.status,
                outcomeUncertain = dto.outcomeUncertain,
                cloudEgressBlocked = dto.cloudEgressBlocked,
                durationMs = dto.durationMs,
                timestampIso = dto.timestampIso.ifBlank { Instant.ofEpochMilli(completedAtEpochMs ?: scheduledAtEpochMs).toString() },
                deviceName = dto.deviceName
            )
        }
        return ScheduledTaskRun(
            occurrenceId = occurrenceId,
            taskId = taskId,
            taskRevision = taskRevision,
            scheduledAtEpochMs = scheduledAtEpochMs,
            startedAtEpochMs = startedAtEpochMs,
            completedAtEpochMs = completedAtEpochMs,
            status = runCatching { TaskRunStatus.valueOf(status) }.getOrDefault(TaskRunStatus.FAILED),
            runId = runId,
            resultSummary = decryptedSummary,
            errorCode = errorCode,
            toolRecords = records,
            notificationStatus = runCatching { NotificationDeliveryStatus.valueOf(notificationStatus) }
                .getOrDefault(NotificationDeliveryStatus.NOT_NEEDED),
            usedMemoryProvenance = memoryProvenanceCsv
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
        )
    }

    private fun taskTitleAad(taskId: String): String = "ptask:$taskId:title"
    private fun taskInstructionAad(taskId: String): String = "ptask:$taskId:instruction"
    private fun runSummaryAad(occurrenceId: String): String = "prun:$occurrenceId:summary"

    companion object {
        /**
         * Determines whether editing [previous] to [updated] changes any security-relevant scope
         * that MUST invalidate prior task authorization (Phase 3.5 Section 8).
         */
        fun requiresReauthorization(previous: ScheduledTask, updated: ScheduledTask): Boolean {
            if (previous.taskType != updated.taskType) return true
            if (previous.ruleKind != updated.ruleKind) return true
            if (previous.instruction.trim() != updated.instruction.trim()) return true
            if (previous.scheduleType != updated.scheduleType) return true
            if (previous.localTime != updated.localTime) return true
            if (previous.onceDateIso != updated.onceDateIso) return true
            if (previous.daysOfWeek != updated.daysOfWeek) return true
            if (previous.timeZone != updated.timeZone) return true
            val pAuth = previous.authConfig
            val uAuth = updated.authConfig
            if (pAuth.allowedTools.map { it.bindingKey() }.toSet() != uAuth.allowedTools.map { it.bindingKey() }.toSet()) return true
            if (pAuth.allowedDataClassifications != uAuth.allowedDataClassifications) return true
            if (pAuth.allowedCloudScopes != uAuth.allowedCloudScopes) return true
            if (pAuth.providerFingerprint != uAuth.providerFingerprint) return true
            if (pAuth.notifyPrivacyMode != uAuth.notifyPrivacyMode) return true
            if (pAuth.authorizedMemoryIds.toSet() != uAuth.authorizedMemoryIds.toSet()) return true
            return false
        }
    }
}
