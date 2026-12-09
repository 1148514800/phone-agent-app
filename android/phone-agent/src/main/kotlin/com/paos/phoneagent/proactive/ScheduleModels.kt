package com.paos.phoneagent.proactive

import com.paos.agent.core.ToolExecutionRecord
import kotlinx.serialization.Serializable

enum class ProactiveTaskType {
    RULE,
    AI
}

enum class RuleTaskKind {
    UPCOMING_TODOS,
    OVERDUE_TODOS,
    TODAY_SCHEDULE,
    DAILY_TASK_STATS
}

enum class ScheduleType {
    ONCE,
    DAILY,
    WEEKLY
}

enum class TaskRunStatus {
    SCHEDULED,
    RUNNING,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED,
    INTERRUPTED,
    MISSED,
    SKIPPED,
    NEEDS_AUTHORIZATION
}

enum class NotificationDeliveryStatus {
    NOT_NEEDED,
    SENT,
    PERMISSION_DENIED,
    SUPPRESSED_BY_POLICY,
    FAILED
}

@Serializable
data class AuthorizedToolBinding(
    val grantScopeKey: String,
    val appId: String,
    val appName: String,
    val aapToolName: String,
    val toolDefinitionHash: String
) {
    fun bindingKey(): String = "$grantScopeKey|$aapToolName|$toolDefinitionHash"
}

/**
 * Independent proactive-task authorization configuration (Phase 3.5 Section 5 & Section 8).
 *
 * Security invariants:
 * - Foreground chat read grants NEVER implicitly authorize unattended background tasks.
 * - Background tasks ONLY permit local Binder `READ_ONLY` tools bound to full `TrustedAppIdentity`
 *   and live `toolDefinitionHash`.
 * - `SENSITIVE` data classification is NEVER permitted for persistent background cloud egress.
 * - Substantive edits (instruction, tools, data scopes, provider, schedule frequency) invalidate
 *   prior authorization (`authorizedRevision != task.revision`) and require explicit re-confirmation.
 */
@Serializable
data class TaskAuthorizationConfig(
    val allowedTools: List<AuthorizedToolBinding> = emptyList(),
    val allowedDataClassifications: Set<String> = emptySet(), // PUBLIC, METADATA, PRIVATE_CONTENT (never SENSITIVE)
    val allowedCloudScopes: Set<String> = emptySet(), // cloud.egress.summary, cloud.egress.content
    val providerName: String? = null,
    val providerFingerprint: String? = null,
    val maxDurationSec: Int = DEFAULT_MAX_DURATION_SEC,
    val maxModelTurns: Int = DEFAULT_MAX_MODEL_TURNS,
    val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS,
    val notifyOnComplete: Boolean = true,
    /** Default safe notification mode: only task title + generic status (zero private content on lock screen). */
    val notifyPrivacyMode: String = PRIVACY_MODE_TITLE_ONLY,
    val authorizedRevision: Int = 0,
    val authorizedAtEpochMs: Long? = null,
    val isAuthorized: Boolean = false,
    /** Phase 3.6 Section 13: Explicitly selected long-term memory IDs authorized for this background AI task (default empty). */
    val authorizedMemoryIds: List<String> = emptyList()
) {
    fun hasValidAuthorizationForRevision(revision: Int): Boolean =
        isAuthorized && authorizedRevision == revision && authorizedAtEpochMs != null

    companion object {
        const val MAX_ENABLED_TASKS = 10
        const val DEFAULT_MAX_DURATION_SEC = 120
        const val DEFAULT_MAX_MODEL_TURNS = 4
        const val DEFAULT_MAX_TOOL_CALLS = 10
        const val PRIVACY_MODE_TITLE_ONLY = "TITLE_ONLY"
    }
}

data class ScheduledTask(
    val taskId: String,
    val title: String,
    val taskType: ProactiveTaskType,
    val ruleKind: RuleTaskKind? = null,
    val instruction: String,
    val scheduleType: ScheduleType,
    /** Local time in HH:mm (24h, e.g. "08:00"). */
    val localTime: String,
    /** Required for ONCE schedules (YYYY-MM-DD in [timeZone]). */
    val onceDateIso: String? = null,
    /** ISO day-of-week numbers 1..7 (Mon=1 .. Sun=7) for WEEKLY schedules. */
    val daysOfWeek: Set<Int> = emptySet(),
    /** Explicit validated IANA time zone ID captured at creation/edit (e.g. "Asia/Shanghai"). */
    val timeZone: String,
    val enabled: Boolean,
    val revision: Int,
    val nextRunAtEpochMs: Long?,
    val lastRunAtEpochMs: Long?,
    val lastRunStatus: TaskRunStatus?,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val authConfig: TaskAuthorizationConfig
)

data class ScheduledTaskRun(
    val occurrenceId: String,
    val taskId: String,
    val taskRevision: Int,
    val scheduledAtEpochMs: Long,
    val startedAtEpochMs: Long?,
    val completedAtEpochMs: Long?,
    val status: TaskRunStatus,
    val runId: String?,
    val resultSummary: String,
    val errorCode: String?,
    val toolRecords: List<ToolExecutionRecord>,
    val notificationStatus: NotificationDeliveryStatus,
    val usedMemoryProvenance: Set<String> = emptySet()
)

enum class ProactiveTemplateId {
    DAILY_MORNING_BRIEFING,
    TODO_DUE_REMINDER,
    DAILY_SUMMARY,
    WEEKLY_PLAN
}

data class ProactiveTaskTemplate(
    val id: ProactiveTemplateId,
    val taskType: ProactiveTaskType,
    val ruleKind: RuleTaskKind?,
    val scheduleType: ScheduleType,
    val defaultLocalTime: String,
    val defaultDaysOfWeek: Set<Int>,
    val suggestedAppTools: List<Pair<String, String>>, // (appId, aapToolName)
    val defaultTitleEn: String,
    val defaultTitleZh: String,
    val defaultInstructionEn: String,
    val defaultInstructionZh: String
)

object ProactiveTaskTemplates {
    val all: List<ProactiveTaskTemplate> = listOf(
        ProactiveTaskTemplate(
            id = ProactiveTemplateId.DAILY_MORNING_BRIEFING,
            taskType = ProactiveTaskType.AI,
            ruleKind = null,
            scheduleType = ScheduleType.DAILY,
            defaultLocalTime = "08:00",
            defaultDaysOfWeek = emptySet(),
            suggestedAppTools = listOf(
                "paos.calendar" to "calendar.list",
                "paos.todo" to "todo.list"
            ),
            defaultTitleEn = "Daily Morning Briefing",
            defaultTitleZh = "每日早报",
            defaultInstructionEn = "Review today's calendar events and pending todos, then produce a concise morning briefing with top priorities. Do not modify or create any records.",
            defaultInstructionZh = "查询今天的日程安排和未完成待办，生成简洁的每日早报与优先事项建议，不要修改或写入任何业务数据。"
        ),
        ProactiveTaskTemplate(
            id = ProactiveTemplateId.TODO_DUE_REMINDER,
            taskType = ProactiveTaskType.RULE,
            ruleKind = RuleTaskKind.UPCOMING_TODOS,
            scheduleType = ScheduleType.DAILY,
            defaultLocalTime = "20:00",
            defaultDaysOfWeek = emptySet(),
            suggestedAppTools = listOf(
                "paos.todo" to "todo.list"
            ),
            defaultTitleEn = "Todo Due Reminder",
            defaultTitleZh = "待办到期提醒",
            defaultInstructionEn = "Local deterministic check for upcoming and overdue high-priority todos (no cloud model required).",
            defaultInstructionZh = "本地确定性规则检查即将到期及逾期的高优先级待办（无需云端模型）。"
        ),
        ProactiveTaskTemplate(
            id = ProactiveTemplateId.DAILY_SUMMARY,
            taskType = ProactiveTaskType.AI,
            ruleKind = null,
            scheduleType = ScheduleType.DAILY,
            defaultLocalTime = "21:30",
            defaultDaysOfWeek = emptySet(),
            suggestedAppTools = listOf(
                "paos.calendar" to "calendar.list",
                "paos.todo" to "todo.list",
                "paos.notes" to "notes.list"
            ),
            defaultTitleEn = "Daily Summary",
            defaultTitleZh = "每日总结",
            defaultInstructionEn = "Summarize today's completed and pending todos, calendar schedule, and recent notes into a concise evening wrap-up. Read-only analysis only.",
            defaultInstructionZh = "汇总今日日程、已完成与未完成待办以及近期笔记，生成简洁的每日总结，仅做只读分析。"
        ),
        ProactiveTaskTemplate(
            id = ProactiveTemplateId.WEEKLY_PLAN,
            taskType = ProactiveTaskType.AI,
            ruleKind = null,
            scheduleType = ScheduleType.WEEKLY,
            defaultLocalTime = "20:00",
            defaultDaysOfWeek = setOf(7), // Sunday
            suggestedAppTools = listOf(
                "paos.notes" to "notes.list",
                "paos.todo" to "todo.list",
                "paos.calendar" to "calendar.list"
            ),
            defaultTitleEn = "Weekly Plan",
            defaultTitleZh = "每周计划",
            defaultInstructionEn = "Review authorized notes, pending todos, and next week's calendar events to propose a realistic weekly plan. Provide suggestions only; do not create events, todos, or notes.",
            defaultInstructionZh = "结合已授权的笔记、待办和下周日程，生成下周安排建议；仅输出计划建议，不要自动创建日程、待办或笔记。"
        )
    )
}
