package com.paos.phoneagent

import androidx.room.Upsert
import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalDecision
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.phoneagent.proactive.AuthorizedToolBinding
import com.paos.phoneagent.proactive.CoordinatedRunKind
import com.paos.phoneagent.proactive.LocalRuleTaskExecutor
import com.paos.phoneagent.proactive.ProactiveDao
import com.paos.phoneagent.proactive.ProactiveTaskType
import com.paos.phoneagent.proactive.RuleTaskKind
import com.paos.phoneagent.proactive.RunAcquireResult
import com.paos.phoneagent.proactive.RunCoordinator
import com.paos.phoneagent.proactive.ScheduleCalculator
import com.paos.phoneagent.proactive.ScheduleType
import com.paos.phoneagent.proactive.ScheduledTask
import com.paos.phoneagent.proactive.ScheduledTaskEntity
import com.paos.phoneagent.proactive.TaskAuthorizationConfig
import com.paos.phoneagent.proactive.TaskRunStatus
import com.paos.phoneagent.proactive.TriggerWindowEvaluation
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * Targeted JVM unit tests verifying Phase 3.6 Section 2 pre-requisite fixes
 * (before Memory Engine development).
 */
class Phase36PreFixesUnitTest {

    @Test
    fun proactiveDaoUpsertUsesRoomUpsertNotInsertReplace() {
        val implClass = Class.forName("com.paos.phoneagent.proactive.ProactiveDao_Impl")
        val hasUpsertionAdapter = implClass.declaredFields.any { field ->
            field.type.simpleName.contains("EntityUpsertionAdapter") ||
                field.type.simpleName.contains("EntityUpsertAdapter")
        }
        assertTrue(
            "ProactiveDao_Impl MUST generate an EntityUpsertionAdapter (@Upsert) rather than @Insert(REPLACE) so editing tasks never CASCADE-deletes run history",
            hasUpsertionAdapter
        )
    }

    @Test
    fun scheduleCalculatorFlagsTooEarlyBeforeScheduledTime() {
        val base = Instant.parse("2026-12-10T08:00:00Z").toEpochMilli()
        val calc = ScheduleCalculator(clock = Clock.fixed(Instant.ofEpochMilli(base - 120_000L), ZoneId.of("UTC")))
        assertEquals(TriggerWindowEvaluation.TOO_EARLY, calc.evaluateWindow(base, base - 120_000L))
        assertEquals(TriggerWindowEvaluation.READY_TO_RUN, calc.evaluateWindow(base, base))
        assertEquals(
            TriggerWindowEvaluation.MISSED_WINDOW,
            calc.evaluateWindow(base, base + ScheduleCalculator.DEFAULT_MISSED_WINDOW_MS + 1000L)
        )
    }

    @Test
    fun localRuleExecutorPaginatesAndReportsPartialWhenTruncated() = runBlocking {
        val todoTrust = AgentAppTrustRef(
            deviceId = "local",
            deviceName = "Android",
            transportKind = "android-binder",
            principalId = "com.paos.todo:cert-todo",
            appId = "paos.todo",
            appName = "PAOS Todo"
        )
        val todoTool = AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.list",
            description = "List todos",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("status", buildJsonObject { put("type", "string") })
                    put("limit", buildJsonObject { put("type", "integer") })
                    put("offset", buildJsonObject { put("type", "integer") })
                })
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )

        val seenOffsets = mutableListOf<Int>()
        val fakeExecutor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> = listOf(todoTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val offset = (request.arguments["offset"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                seenOffsets.add(offset)
                val items = buildJsonArray {
                    repeat(50) { idx ->
                        val n = offset + idx
                        add(buildJsonObject {
                            put("todoId", "t-$n")
                            put("title", "Task $n")
                            put("status", "pending")
                            put("priority", if (n % 25 == 0) "high" else "normal")
                            put("dueDate", "2026-12-11")
                        })
                    }
                }
                return AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject {
                        put("items", items)
                        put("total", 400)
                        put("hasMore", true)
                    }
                )
            }
        }
        val secure = SecureToolExecutor(
            toolExecutor = fakeExecutor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.reject()
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )
        val executor = LocalRuleTaskExecutor(secure)
        val task = ScheduledTask(
            taskId = "t-page",
            title = "Paginated Check",
            taskType = ProactiveTaskType.RULE,
            ruleKind = RuleTaskKind.UPCOMING_TODOS,
            instruction = "Check todos",
            scheduleType = ScheduleType.DAILY,
            localTime = "08:00",
            timeZone = "Asia/Shanghai",
            enabled = true,
            revision = 1,
            nextRunAtEpochMs = null,
            lastRunAtEpochMs = null,
            lastRunStatus = null,
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 1L,
            authConfig = TaskAuthorizationConfig(
                allowedTools = listOf(
                    AuthorizedToolBinding(
                        grantScopeKey = todoTrust.grantScopeKey,
                        appId = todoTrust.appId,
                        appName = todoTrust.appName,
                        aapToolName = todoTool.aapToolName,
                        toolDefinitionHash = todoTool.toolDefinitionHash()
                    )
                ),
                authorizedRevision = 1,
                isAuthorized = true
            )
        )

        val outcome = executor.execute(
            task = task,
            runId = "run-page-1",
            resolvedTools = listOf(todoTool),
            nowEpochMs = Instant.parse("2026-12-10T01:00:00Z").toEpochMilli(),
            isZhLocale = true,
            livePolicyRecheck = { null }
        )

        assertEquals(listOf(0, 50, 100, 150, 200), seenOffsets)
        assertEquals(TaskRunStatus.PARTIAL, outcome.status)
        assertEquals("DATA_TRUNCATED_PARTIAL", outcome.errorCode)
        assertTrue(
            "Truncated rule summary must warn user data is incomplete",
            outcome.summary.contains("并非全部数据") && outcome.summary.contains("250")
        )
    }

    @Test
    fun runCoordinatorBlocksManualRetryWhileBackgroundActiveAndReleasesCleanly() = runBlocking {
        val coordinator = RunCoordinator()
        val bg = coordinator.tryAcquire("bg-1", CoordinatedRunKind.PROACTIVE_AI, "Morning Briefing", taskId = "t1")
        assertTrue(bg is RunAcquireResult.Acquired)
        val blocked = coordinator.tryAcquire("retry-1", CoordinatedRunKind.MANUAL_CHAT, "Safe Retry")
        assertTrue(blocked is RunAcquireResult.Busy)
        (bg as RunAcquireResult.Acquired).lease.release()
        val ok = coordinator.tryAcquire("retry-2", CoordinatedRunKind.MANUAL_CHAT, "Safe Retry")
        assertTrue(ok is RunAcquireResult.Acquired)
        (ok as RunAcquireResult.Acquired).lease.release()
        assertEquals(null, coordinator.activeRun.value)
    }
}
