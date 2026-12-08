package com.paos.phoneagent.proactive

import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionRecord
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.protocol.SideEffect
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class LocalRuleExecutionOutcome(
    val status: TaskRunStatus,
    val summary: String,
    val errorCode: String?,
    val toolRecords: List<ToolExecutionRecord>
)

/**
 * Deterministic on-device rule task executor (Phase 3.5 Section 4.1).
 *
 * Security & Architecture invariants:
 * - ZERO cloud model HTTP calls.
 * - Reads real APP data ONLY through unified [SecureToolExecutor] -> `PhoneGateway` -> Binder IPC
 *   (NEVER directly touches Notes, Todo, or Calendar SQLite databases).
 * - Re-checks [livePolicyRecheck] before every tool invocation.
 * - Never marks a run COMPLETED if no authorized read query succeeded.
 */
class LocalRuleTaskExecutor(
    private val secureToolExecutor: SecureToolExecutor
) {
    suspend fun execute(
        task: ScheduledTask,
        runId: String,
        resolvedTools: List<AgentCallableTool>,
        nowEpochMs: Long,
        isZhLocale: Boolean,
        livePolicyRecheck: () -> String?
    ): LocalRuleExecutionOutcome {
        val kind = task.ruleKind ?: RuleTaskKind.UPCOMING_TODOS
        val zone = runCatching { ZoneId.of(task.timeZone) }.getOrDefault(ZoneId.systemDefault())
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val toolRecords = mutableListOf<ToolExecutionRecord>()

        suspend fun invokeReadTool(
            aapToolName: String,
            args: JsonObject,
            seq: Int
        ): Pair<JsonObject?, String?> {
            livePolicyRecheck()?.let { reason ->
                return null to "POLICY_REVOKED:$reason"
            }
            val tool = resolvedTools.firstOrNull {
                it.aapToolName == aapToolName && it.sideEffect == SideEffect.READ_ONLY && it.trustRef.isLocalBinderTransport
            } ?: return null to "TOOL_NOT_AUTHORIZED:$aapToolName"

            val outcome = secureToolExecutor.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(),
                    runId = runId,
                    trustRef = tool.trustRef,
                    aapToolName = tool.aapToolName,
                    modelAlias = tool.aapToolName,
                    arguments = args,
                    expectedToolDefinition = tool,
                    callSequence = seq,
                    timeoutMs = 15_000L,
                    allowDestructive = false
                )
            )
            val statusLabel = outcome.blockedStatus ?: outcome.toolResult.status.name
            toolRecords.add(
                ToolExecutionRecord(
                    toolCallId = "$runId-rule-$seq",
                    appId = tool.trustRef.appId,
                    appName = tool.trustRef.appName,
                    aapToolName = tool.aapToolName,
                    modelAlias = tool.aapToolName,
                    sideEffect = tool.sideEffect,
                    argumentKeys = args.keys.sorted(),
                    status = statusLabel,
                    durationMs = outcome.executionDurationMs,
                    deviceId = tool.trustRef.deviceId,
                    deviceName = tool.trustRef.deviceName
                )
            )
            return if (outcome.blockedStatus == null && outcome.toolResult.isSuccess && outcome.toolResult.output != null) {
                outcome.toolResult.output to null
            } else {
                null to (outcome.blockedStatus ?: outcome.toolResult.status.name)
            }
        }

        return when (kind) {
            RuleTaskKind.UPCOMING_TODOS -> {
                val (output, err) = invokeReadTool(
                    aapToolName = "todo.list",
                    args = buildJsonObject {
                        put("status", "pending")
                        put("limit", 50)
                    },
                    seq = 1
                )
                if (output == null) {
                    return LocalRuleExecutionOutcome(
                        status = if (err?.startsWith("POLICY_REVOKED") == true) TaskRunStatus.NEEDS_AUTHORIZATION else TaskRunStatus.FAILED,
                        summary = if (isZhLocale) "无法查询待办数据（$err）。" else "Failed to query todos ($err).",
                        errorCode = err,
                        toolRecords = toolRecords
                    )
                }
                val items = extractJsonObjects(output["items"])
                val horizonDate = today.plusDays(2)
                val matched = items.filter { item ->
                    val due = parseDueDate(item)
                    val priority = item.str("priority").lowercase()
                    val isUpcomingOrOverdue = due != null && !due.isAfter(horizonDate)
                    isUpcomingOrOverdue || priority == "high"
                }.sortedWith(compareBy<JsonObject>({ parseDueDate(it) ?: LocalDate.MAX }, { priorityRank(it.str("priority")) }))

                val summary = if (matched.isEmpty()) {
                    if (isZhLocale) {
                        "本地待办检查完成：共有 ${items.size} 条未完成待办，目前无即将到期或高优先级待办。"
                    } else {
                        "Local todo check complete: ${items.size} pending todo(s), none due soon or high priority."
                    }
                } else {
                    val lines = matched.take(10).map { item ->
                        val title = item.str("title")
                        val due = item.str("dueDate").ifBlank { if (isZhLocale) "无截止日" else "No due date" }
                        val pri = item.str("priority").uppercase()
                        "- [$pri] $title ($due)"
                    }
                    if (isZhLocale) {
                        "本地待办检查完成：发现 ${matched.size} 条即将到期/高优先级待办（共 ${items.size} 条未完成）：\n${lines.joinToString("\n")}"
                    } else {
                        "Local todo check complete: ${matched.size} upcoming/high-priority todo(s) out of ${items.size} pending:\n${lines.joinToString("\n")}"
                    }
                }
                LocalRuleExecutionOutcome(TaskRunStatus.COMPLETED, summary, null, toolRecords)
            }

            RuleTaskKind.OVERDUE_TODOS -> {
                val (output, err) = invokeReadTool(
                    aapToolName = "todo.list",
                    args = buildJsonObject {
                        put("status", "pending")
                        put("limit", 50)
                    },
                    seq = 1
                )
                if (output == null) {
                    return LocalRuleExecutionOutcome(
                        status = if (err?.startsWith("POLICY_REVOKED") == true) TaskRunStatus.NEEDS_AUTHORIZATION else TaskRunStatus.FAILED,
                        summary = if (isZhLocale) "无法查询待办数据（$err）。" else "Failed to query todos ($err).",
                        errorCode = err,
                        toolRecords = toolRecords
                    )
                }
                val items = extractJsonObjects(output["items"])
                val overdue = items.filter { item ->
                    val due = parseDueDate(item)
                    due != null && due.isBefore(today)
                }.sortedBy { parseDueDate(it) }

                val summary = if (overdue.isEmpty()) {
                    if (isZhLocale) {
                        "逾期待办检查完成：当前无逾期待办（未完成共 ${items.size} 条）。"
                    } else {
                        "Overdue todo check complete: 0 overdue todos (${items.size} pending total)."
                    }
                } else {
                    val lines = overdue.take(10).map { item ->
                        "- [${item.str("priority").uppercase()}] ${item.str("title")} (${item.str("dueDate")})"
                    }
                    if (isZhLocale) {
                        "逾期待办检查完成：共 ${overdue.size} 条逾期待办：\n${lines.joinToString("\n")}"
                    } else {
                        "Overdue todo check complete: ${overdue.size} overdue todo(s):\n${lines.joinToString("\n")}"
                    }
                }
                LocalRuleExecutionOutcome(TaskRunStatus.COMPLETED, summary, null, toolRecords)
            }

            RuleTaskKind.TODAY_SCHEDULE -> {
                val startIso = today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                val endIso = today.plusDays(1).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                val (output, err) = invokeReadTool(
                    aapToolName = "calendar.list",
                    args = buildJsonObject {
                        put("rangeStart", startIso)
                        put("rangeEnd", endIso)
                        put("limit", 50)
                    },
                    seq = 1
                )
                if (output == null) {
                    return LocalRuleExecutionOutcome(
                        status = if (err?.startsWith("POLICY_REVOKED") == true) TaskRunStatus.NEEDS_AUTHORIZATION else TaskRunStatus.FAILED,
                        summary = if (isZhLocale) "无法查询当日日程（$err）。" else "Failed to query today's calendar ($err).",
                        errorCode = err,
                        toolRecords = toolRecords
                    )
                }
                val events = extractJsonObjects(output["items"])
                val summary = if (events.isEmpty()) {
                    if (isZhLocale) "今日（$today）暂无已安排日程。" else "No calendar events scheduled for today ($today)."
                } else {
                    val lines = events.take(10).map { ev ->
                        "- ${ev.str("startAt")} ~ ${ev.str("endAt")}: ${ev.str("title")}"
                    }
                    if (isZhLocale) {
                        "今日（$today）共有 ${events.size} 条日程：\n${lines.joinToString("\n")}"
                    } else {
                        "Today ($today) has ${events.size} scheduled event(s):\n${lines.joinToString("\n")}"
                    }
                }
                LocalRuleExecutionOutcome(TaskRunStatus.COMPLETED, summary, null, toolRecords)
            }

            RuleTaskKind.DAILY_TASK_STATS -> {
                var successCount = 0
                val parts = mutableListOf<String>()
                var lastErr: String? = null

                val (todoOut, todoErr) = invokeReadTool(
                    aapToolName = "todo.list",
                    args = buildJsonObject {
                        put("status", "all")
                        put("limit", 50)
                    },
                    seq = 1
                )
                if (todoOut != null) {
                    successCount += 1
                    val allTodos = extractJsonObjects(todoOut["items"])
                    val completed = allTodos.count { it.str("status").equals("completed", ignoreCase = true) }
                    val pending = allTodos.count { !it.str("status").equals("completed", ignoreCase = true) }
                    val overdue = allTodos.count { item ->
                        !item.str("status").equals("completed", ignoreCase = true) &&
                            parseDueDate(item)?.isBefore(today) == true
                    }
                    parts.add(
                        if (isZhLocale) {
                            "待办统计：已完成 $completed 条，未完成 $pending 条（其中逾期 $overdue 条）。"
                        } else {
                            "Todo stats: $completed completed, $pending pending ($overdue overdue)."
                        }
                    )
                } else {
                    lastErr = todoErr
                }

                if (resolvedTools.any { it.aapToolName == "calendar.list" }) {
                    val startIso = today.atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    val endIso = today.plusDays(1).atStartOfDay(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    val (calOut, calErr) = invokeReadTool(
                        aapToolName = "calendar.list",
                        args = buildJsonObject {
                            put("rangeStart", startIso)
                            put("rangeEnd", endIso)
                            put("limit", 50)
                        },
                        seq = 2
                    )
                    if (calOut != null) {
                        successCount += 1
                        val events = extractJsonObjects(calOut["items"])
                        parts.add(
                            if (isZhLocale) {
                                "今日日程：共 ${events.size} 条安排。"
                            } else {
                                "Today's calendar: ${events.size} event(s)."
                            }
                        )
                    } else {
                        lastErr = calErr
                    }
                }

                if (successCount == 0) {
                    LocalRuleExecutionOutcome(
                        status = if (lastErr?.startsWith("POLICY_REVOKED") == true) TaskRunStatus.NEEDS_AUTHORIZATION else TaskRunStatus.FAILED,
                        summary = if (isZhLocale) "当日统计查询失败（$lastErr）。" else "Daily stats query failed ($lastErr).",
                        errorCode = lastErr,
                        toolRecords = toolRecords
                    )
                } else {
                    val status = if (lastErr != null) TaskRunStatus.PARTIAL else TaskRunStatus.COMPLETED
                    LocalRuleExecutionOutcome(status, parts.joinToString("\n"), lastErr, toolRecords)
                }
            }
        }
    }

    private fun extractJsonObjects(elem: kotlinx.serialization.json.JsonElement?): List<JsonObject> {
        val arr = elem as? JsonArray ?: return emptyList()
        return arr.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun parseDueDate(item: JsonObject): LocalDate? {
        val raw = item.str("dueDate").trim()
        if (raw.length < 10) return null
        return runCatching { LocalDate.parse(raw.substring(0, 10)) }.getOrNull()
    }

    private fun priorityRank(priority: String): Int = when (priority.lowercase()) {
        "high" -> 0
        "normal", "medium" -> 1
        "low" -> 2
        else -> 3
    }
}
