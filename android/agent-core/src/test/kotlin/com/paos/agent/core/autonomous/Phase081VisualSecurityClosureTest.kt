package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPrompt
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.CloudEgressPromptRequest
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.AapCodec
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS AI Camera 0.8.1 Security & Reliability Closure Tests:
 * - T01: Cross-step uncertainty persists WITHOUT model re-reading vision, across steps & process restart,
 *        while not over-restricting plain Notes or complete date-only Todos.
 * - T02: Partial clarification only unlocks confirmed subset; unrelated replies rejected; final write args
 *        must match user-confirmed year/date/time/timezone.
 * - T03: End-to-end sensitive data scrubbing across step summaries, clarification questions, replanning prompts,
 *        checkpoints, artifacts, and fresh one-time egress re-authorization after pause/restart.
 * - T04: Programmatic vision version isolation on sourceId/version drift: invalidates old ephemeral context,
 *        supersedes old clarifications, blocks duplicate create & unauthorized overwrite of historical records.
 * - T05: ClarificationMatcher classification & parameter consistency unit matrix.
 */
class Phase081VisualSecurityClosureTest {

    private val cameraTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.camera;cert=c081", "paos.camera", "PAOS AI Camera")
    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.notes;cert=n081", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.todo;cert=t081", "paos.todo", "PAOS Todo")
    private val calendarTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.calendar;cert=cal081", "paos.calendar", "PAOS Calendar")
    private val anyObjectSchema = buildJsonObject { put("type", "object") }

    private fun objSchema(required: List<String>, props: List<String>) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { for (p in props) put(p, buildJsonObject { put("type", "string") }) })
        if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", false)
    }

    private fun tools() = listOf(
        AgentCallableTool(cameraTrust, "camera.prepare_vision", "视觉阅读", objSchema(listOf("intent", "goal"), listOf("intent", "goal")), anyObjectSchema, listOf("camera.write", "camera.vision"), SideEffect.WRITE, true, DataClassification.METADATA),
        AgentCallableTool(cameraTrust, "camera.get_vision_result", "读取视觉结果", objSchema(listOf("taskId"), listOf("taskId")), anyObjectSchema, listOf("camera.read", "camera.vision"), SideEffect.READ_ONLY, false, DataClassification.SENSITIVE),
        AgentCallableTool(notesTrust, "notes.create", "创建笔记", objSchema(listOf("title", "content"), listOf("title", "content")), anyObjectSchema, listOf("notes.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(notesTrust, "notes.update", "更新笔记", objSchema(listOf("noteId", "title", "content"), listOf("noteId", "title", "content")), anyObjectSchema, listOf("notes.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(todoTrust, "todo.create", "创建待办", objSchema(listOf("title"), listOf("title", "dueDate", "description")), anyObjectSchema, listOf("todo.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(calendarTrust, "calendar.create", "创建日程", objSchema(listOf("title", "startAt", "endAt", "timeZone"), listOf("title", "startAt", "endAt", "timeZone")), anyObjectSchema, listOf("calendar.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT)
    )

    private class Harness {
        val visionTasks = linkedMapOf<String, JsonObject>()
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val updatedNotes = CopyOnWriteArrayList<JsonObject>()
        val createdTodos = CopyOnWriteArrayList<JsonObject>()
        val createdEvents = CopyOnWriteArrayList<JsonObject>()
        var failTodoOnce = false
        var failTodoErrorText = "Temporary error"
        private val seq = AtomicInteger(0)

        fun putVision(
            taskId: String,
            sourceId: String,
            version: Int,
            answer: String,
            uncertainty: String = "",
            needsConfirmation: Boolean = false,
            fields: List<Map<String, String>> = emptyList()
        ) {
            visionTasks[taskId] = buildJsonObject {
                put("taskId", taskId)
                put("status", "COMPLETED")
                put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                put("sourceId", sourceId)
                put("version", version)
                put("answer", answer)
                put("uncertainty", uncertainty)
                put("needsConfirmation", needsConfirmation)
                put("fields", buildJsonArray {
                    fields.forEach { row -> add(buildJsonObject { row.forEach { (k, v) -> put(k, v) } }) }
                })
            }
        }

        fun executor(allTools: List<AgentCallableTool>): AgentToolExecutor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "camera.prepare_vision" -> {
                    val tid = "00000000-0000-4081-8000-00000000000${seq.incrementAndGet()}"
                    val out = buildJsonObject {
                        put("taskId", tid)
                        put("status", "PENDING_HANDOFF")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("resultTool", "camera.get_vision_result")
                    }
                    visionTasks[tid] = out
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, out)
                }
                "camera.get_vision_result" -> {
                    val tid = request.arguments["taskId"]?.jsonPrimitive?.content.orEmpty()
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, visionTasks.getValue(tid))
                }
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                        put("noteId", "note-${createdNotes.size}")
                        put("title", request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                        put("revision", 1)
                    })
                }
                "notes.update" -> {
                    updatedNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                        put("noteId", request.arguments["noteId"]?.jsonPrimitive?.content.orEmpty())
                        put("revision", 2)
                    })
                }
                "todo.create" -> {
                    if (failTodoOnce) {
                        failTodoOnce = false
                        AgentToolCallResult(ToolExecutionStatus.BUSINESS_REJECTED, null, safeErrorMessage = failTodoErrorText)
                    } else {
                        createdTodos.add(request.arguments)
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                            put("todoId", "todo-${createdTodos.size}")
                            put("title", request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                            put("revision", 1)
                        })
                    }
                }
                "calendar.create" -> {
                    createdEvents.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                        put("eventId", "event-${createdEvents.size}")
                        put("title", request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                        put("revision", 1)
                    })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, null, safeErrorMessage = "Unknown")
            }
        }
    }

    private class QueueCloudModel(
        private val responses: ArrayDeque<(ModelRequest) -> ModelResult>,
        override val providerFingerprint: String = "fp-081"
    ) : ModelProvider {
        override val providerName = "Cloud081"
        override val modelId = "cloud-081"
        override val endpointHost = "mock.example.com"
        override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
        val requests = CopyOnWriteArrayList<ModelRequest>()
        override suspend fun complete(request: ModelRequest): ModelResult {
            requests.add(request)
            return if (responses.isNotEmpty()) responses.removeFirst()(request) else ModelResult.Success("Done", emptyList())
        }
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
    }

    private fun makeEnv(harness: Harness, egressPromptCount: AtomicInteger = AtomicInteger(0)): Pair<AutonomousTaskOrchestrator, InMemoryAutonomousOperationLedger> {
        val egressStore = InMemoryCloudEgressStore().apply {
            grant(cameraTrust.grantScopeKey, "fp-081", CloudEgressDataScope.APP_SUMMARY)
            grant(notesTrust.grantScopeKey, "fp-081", CloudEgressDataScope.PRIVATE_CONTENT)
            grant(todoTrust.grantScopeKey, "fp-081", CloudEgressDataScope.PRIVATE_CONTENT)
            grant(calendarTrust.grantScopeKey, "fp-081", CloudEgressDataScope.PRIVATE_CONTENT)
        }
        val egressPrompt = object : CloudEgressPrompt {
            override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                if (request.dataScope == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY) egressPromptCount.incrementAndGet()
                return CloudEgressPromptDecision.ALLOW_ONCE
            }
        }
        val gate = object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
        }
        val ledger = InMemoryAutonomousOperationLedger()
        val rt = AgentRuntime(
            secureExecutor = SecureToolExecutor(harness.executor(tools()), gate, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
            cloudEgressStore = egressStore,
            cloudEgressPrompt = egressPrompt
        )
        return AutonomousTaskOrchestrator(rt, operationLedger = ledger) to ledger
    }

    @Test
    fun T01_crossStepUncertaintyPersistsWithoutRereadAndDoesNotOverRestrictNotesOrDateOnlyTodo() = runBlocking {
        val harness = Harness()
        val (orch, _) = makeEnv(harness)
        val planJson = """
            {
              "goal": "读取通知，创建笔记、待办和会议日程",
              "steps": [
                {"stepId":"s-vis","stepGoal":"读取通知","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                {"stepId":"s-note","stepGoal":"创建笔记","dependencies":["s-vis"],"suggestedTools":["notes.create"]},
                {"stepId":"s-todo","stepGoal":"创建待办","dependencies":["s-vis"],"suggestedTools":["todo.create"]},
                {"stepId":"s-cal","stepGoal":"创建会议日程","dependencies":["s-vis"],"suggestedTools":["calendar.create"]}
              ]
            }
        """.trimIndent()

        val r1 = orch.execute(
            userGoal = "读取通知，创建笔记、待办和会议日程",
            priorMessages = emptyList(),
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(planJson, emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("c1", "camera__prepare_vision", """{"intent":"读取通知","goal":"EXTRACT"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        val tid = r1.checkpoint!!.pendingHandoff!!.handoffTaskId
        harness.putVision(
            taskId = tid, sourceId = "src-cross-1", version = 1,
            answer = "会议纪要：发布计划；待办：提交文档 2026-12-25；下次评审会：12月28日 10:00",
            uncertainty = "缺少年份和时区",
            needsConfirmation = true,
            fields = listOf(
                mapOf("item" to "提交文档", "due" to "2026-12-25"),
                mapOf("item" to "下次评审会", "date" to "12-28", "time" to "10:00")
            )
        )

        // Notice s-cal DOES NOT re-read camera.get_vision_result! It directly calls calendar.create!
        val r2 = orch.resumeFromCheckpoint(
            checkpoint = r1.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("v1", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
                { ModelResult.Success("已读取通知", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("n1", "notes__create", """{"title":"会议纪要","content":"发布计划"}"""))) },
                { ModelResult.Success("笔记已完成", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("t1", "todo__create", """{"title":"提交文档","dueDate":"2026-12-25"}"""))) },
                { ModelResult.Success("待办已完成", emptyList()) },
                // Directly attempts calendar.create WITHOUT re-reading vision!
                { ModelResult.Success(null, listOf(ToolCallSpec("cal-bypass", "calendar__create", """{"title":"下次评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""))) }
            ))),
            enableSemanticVerification = false
        )

        // Notes and Date-only Todo succeeded, while Calendar was STILL blocked across steps without vision re-read!
        assertEquals(1, harness.createdNotes.size)
        assertEquals(1, harness.createdTodos.size)
        assertEquals(0, harness.createdEvents.size)
        assertEquals(GoalVerificationStatus.WAITING_USER, r2.verification.status)
        val clar = r2.checkpoint!!.pendingClarification
        assertNotNull(clar)
        assertTrue("year" in clar!!.missingFields)
        assertTrue("timeZone" in clar.missingFields)
        assertEquals("src-cross-1#v1", clar.boundSourceVersions[tid])

        // Simulate process restart via full checkpoint JSON round-trip and try resuming with NO clarification!
        val restartedJson = AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), r2.checkpoint!!)
        val restartedCp = AapCodec.json.decodeFromString(AutonomousTaskCheckpoint.serializer(), restartedJson)
        val zeroCallModel = QueueCloudModel(ArrayDeque())
        val rBypass = orch.resumeFromCheckpoint(
            checkpoint = restartedCp,
            modelProvider = zeroCallModel,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.WAITING_USER, rBypass.verification.status)
        assertEquals(0, harness.createdEvents.size)
        assertEquals(0, zeroCallModel.requests.size)
    }

    @Test
    fun T02_partialClarificationUnrelatedRepliesAndWriteArgConsistencyEnforced() = runBlocking {
        val harness = Harness()
        val (orch, _) = makeEnv(harness)
        val planJson = """
            {
              "goal": "读取会议通知并创建日程",
              "steps": [
                {"stepId":"s-vis","stepGoal":"读取会议通知","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                {"stepId":"s-cal","stepGoal":"创建会议日程","dependencies":["s-vis"],"suggestedTools":["calendar.create"]}
              ]
            }
        """.trimIndent()
        val r1 = orch.execute(
            userGoal = "识别会议通知并创建日程",
            priorMessages = emptyList(),
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(planJson, emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("p1", "camera__prepare_vision", """{"intent":"读取会议通知","goal":"EXTRACT"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        val tid = r1.checkpoint!!.pendingHandoff!!.handoffTaskId
        harness.putVision(
            taskId = tid, sourceId = "src-part-1", version = 1,
            answer = "评审会 12月28日 10:00",
            uncertainty = "缺少年份和时区",
            needsConfirmation = true,
            fields = listOf(mapOf("item" to "评审会", "date" to "12-28", "time" to "10:00"))
        )
        val rPaused = orch.resumeFromCheckpoint(
            checkpoint = r1.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("g1", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
                { ModelResult.Success("ok", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("c0", "calendar__create", """{"title":"评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.WAITING_USER, rPaused.verification.status)
        assertEquals(0, harness.createdEvents.size)

        // 1. Unrelated chat ("今天天气怎么样") MUST NOT unlock anything!
        val mUnrelated = QueueCloudModel(ArrayDeque())
        val rUnrelated = orch.resumeFromCheckpoint(
            checkpoint = rPaused.checkpoint!!,
            modelProvider = mUnrelated,
            userClarificationText = "今天天气怎么样",
            enableSemanticVerification = false
        )
        assertEquals("CLARIFICATION_UNRELATED_REPLY_REJECTED", rUnrelated.routingReasonCode)
        assertEquals(0, mUnrelated.requests.size)
        assertEquals(0, harness.createdEvents.size)

        // 2. Partial clarification ("是2026年") records year=2026 ONLY and still asks for timeZone with ZERO writes!
        val mPartial = QueueCloudModel(ArrayDeque())
        val rPartial = orch.resumeFromCheckpoint(
            checkpoint = rPaused.checkpoint!!,
            modelProvider = mPartial,
            userClarificationText = "是2026年",
            enableSemanticVerification = false
        )
        assertEquals("CLARIFICATION_PARTIAL_STILL_MISSING", rPartial.routingReasonCode)
        assertEquals(GoalVerificationStatus.WAITING_USER, rPartial.verification.status)
        assertEquals(0, mPartial.requests.size)
        assertEquals(0, harness.createdEvents.size)
        assertEquals(listOf("timeZone"), rPartial.checkpoint!!.pendingClarification!!.missingFields)
        assertEquals(2026, rPartial.checkpoint!!.userClarifications.single().confirmedValues.year)

        // 3. Remaining clarification ("北京时间") completes confirmation -> model first submits MISMATCHED year/tz
        //    (rejected before SecureToolExecutor!) then self-corrects to match user-confirmed values!
        val rDone = orch.resumeFromCheckpoint(
            checkpoint = rPartial.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                // Wrong year 2025 & wrong timezone UTC -> MUST be rejected with CLARIFICATION_MISMATCH!
                { ModelResult.Success(null, listOf(ToolCallSpec("bad-cal", "calendar__create", """{"title":"评审会","startAt":"2025-12-28T10:00:00Z","endAt":"2025-12-28T11:00:00Z","timeZone":"UTC"}"""))) },
                // Sees CLARIFICATION_MISMATCH error and corrects to exact user-confirmed 2026 + Asia/Shanghai!
                { req ->
                    assertTrue("Expected CLARIFICATION_MISMATCH feedback", req.messages.any { it.content?.contains("CLARIFICATION_MISMATCH") == true })
                    ModelResult.Success(null, listOf(ToolCallSpec("good-cal", "calendar__create", """{"title":"评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
                },
                { ModelResult.Success("日程创建成功。", emptyList()) }
            ))),
            userClarificationText = "北京时间",
            enableSemanticVerification = false
        )

        assertEquals(GoalVerificationStatus.COMPLETED, rDone.verification.status)
        assertEquals(1, harness.createdEvents.size)
        assertEquals("2026-12-28T10:00:00+08:00", harness.createdEvents.single()["startAt"]?.jsonPrimitive?.content)
        assertEquals("Asia/Shanghai", harness.createdEvents.single()["timeZone"]?.jsonPrimitive?.content)
    }

    @Test
    fun T03_sensitiveDataEndToEndScrubbedAcrossDerivedSummariesClarificationsReplansAndCheckpoints() = runBlocking {
        val harness = Harness().apply {
            failTodoOnce = true
            failTodoErrorText = "Failed while handling SECRET_ERR_LEAK_777"
        }
        val sensitivePrompts = AtomicInteger(0)
        val (orch, _) = makeEnv(harness, sensitivePrompts)
        val savedCheckpoints = CopyOnWriteArrayList<AutonomousTaskCheckpoint>()
        val cpSink = TaskCheckpointSink { cp, _, _, _ -> savedCheckpoints.add(cp); true }

        val planJson = """
            {
              "goal": "读取机密白板并创建笔记和待办",
              "steps": [
                {"stepId":"s-vis","stepGoal":"读取白板","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                {"stepId":"s-note","stepGoal":"保存笔记","dependencies":["s-vis"],"suggestedTools":["notes.create"]},
                {"stepId":"s-todo","stepGoal":"创建待办","dependencies":["s-vis"],"suggestedTools":["todo.create"]}
              ]
            }
        """.trimIndent()
        val replanJson = """
            {
              "goal": "读取机密白板并创建笔记和待办",
              "steps": [
                {"stepId":"s-vis","stepGoal":"读取白板","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                {"stepId":"s-note","stepGoal":"保存笔记","dependencies":["s-vis"],"suggestedTools":["notes.create"]},
                {"stepId":"s-todo-retry","stepGoal":"重试创建待办","dependencies":["s-vis"],"suggestedTools":["todo.create"]}
              ]
            }
        """.trimIndent()

        val r1 = orch.execute(
            userGoal = "识别机密白板并创建笔记和待办",
            priorMessages = emptyList(),
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(planJson, emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("p1", "camera__prepare_vision", """{"intent":"读取白板","goal":"READ"}"""))) }
            ))),
            checkpointSink = cpSink,
            enableSemanticVerification = false
        )
        val tid = r1.checkpoint!!.pendingHandoff!!.handoffTaskId
        val secretBoard = "SECRET_BOARD_ALPHA_999"
        val secretUncertainty = "SECRET_UNCERTAINTY_888: 右下角文字模糊"
        harness.putVision(
            taskId = tid, sourceId = "src-sec-1", version = 1,
            answer = secretBoard,
            uncertainty = secretUncertainty,
            needsConfirmation = true
        )

        // Resume -> reads vision -> pauses for clarification on notes.create (due to general uncertainty!)
        val rClar = orch.resumeFromCheckpoint(
            checkpoint = r1.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("g1", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
                { ModelResult.Success("白板写着 $secretBoard", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("n0", "notes__create", """{"title":"白板","content":"$secretBoard"}"""))) }
            ))),
            checkpointSink = cpSink,
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.WAITING_USER, rClar.verification.status)
        assertFalse("Clarification question leaked raw uncertainty!", rClar.checkpoint!!.pendingClarification!!.question.contains("SECRET_UNCERTAINTY_888"))
        assertFalse("Clarification question leaked raw vision answer!", rClar.checkpoint!!.pendingClarification!!.question.contains(secretBoard))

        // Confirm details -> s-note succeeds (with model echoing secretBoard in assistant reply!), s-todo fails and triggers replan!
        // Also verify re-reading vision after pause triggers a FRESH one-time egress prompt (count increments from 1 -> 2)!
        val replanModel = QueueCloudModel(ArrayDeque(listOf(
            // s-note re-reads vision (fresh ALLOW_ONCE!) + writes note + echoes secret in summary
            { ModelResult.Success(null, listOf(ToolCallSpec("g2", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
            { ModelResult.Success(null, listOf(ToolCallSpec("n1", "notes__create", """{"title":"白板笔记","content":"$secretBoard"}"""))) },
            { ModelResult.Success("已保存包含 $secretBoard 的笔记。", emptyList()) },
            // s-todo fails once -> triggers replan
            { ModelResult.Success(null, listOf(ToolCallSpec("t1", "todo__create", """{"title":"跟进白板"}"""))) },
            { ModelResult.Success("创建失败：$secretBoard", emptyList()) },
            // PlanningEngine.replan call: verify ZERO sensitive strings leaked into replan prompt!
            { req ->
                val joined = req.messages.joinToString("\n") { it.content.orEmpty() }
                assertFalse("Replan prompt leaked sensitive board text!", joined.contains(secretBoard))
                assertFalse("Replan prompt leaked failure text!", joined.contains("SECRET_ERR_LEAK_777"))
                ModelResult.Success(replanJson, emptyList())
            },
            // s-todo-retry succeeds
            { ModelResult.Success(null, listOf(ToolCallSpec("t2", "todo__create", """{"title":"跟进白板"}"""))) },
            { ModelResult.Success("待办已创建。", emptyList()) }
        )))
        val rFinal = orch.resumeFromCheckpoint(
            checkpoint = rClar.checkpoint!!,
            modelProvider = replanModel,
            checkpointSink = cpSink,
            userClarificationText = "确认内容无误，继续创建",
            enableSemanticVerification = false
        )

        assertEquals(GoalVerificationStatus.COMPLETED, rFinal.verification.status)
        assertEquals(1, harness.createdNotes.size)
        assertEquals(1, harness.createdTodos.size)
        // Fresh one-time egress prompt was required on resume (1 in rClar + 1 in rFinal = 2)!
        assertEquals(2, sensitivePrompts.get())

        // Audit EVERY persisted checkpoint (step summaries, artifacts, pendingClarification, plan) for ZERO sensitive leakage!
        for (cp in savedCheckpoints) {
            val serialized = AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), cp)
            assertFalse("Persisted checkpoint leaked $secretBoard", serialized.contains(secretBoard))
            assertFalse("Persisted checkpoint leaked SECRET_UNCERTAINTY_888", serialized.contains("SECRET_UNCERTAINTY_888"))
            assertFalse("Persisted checkpoint leaked SECRET_ERR_LEAK_777", serialized.contains("SECRET_ERR_LEAK_777"))
        }
    }

    @Test
    fun T04_visionReanalysisVersionDriftInvalidatesOldContextAndClarificationsAndBlocksDuplicateOrOverwrite() = runBlocking {
        val harness = Harness()
        val (orch, _) = makeEnv(harness)
        val planJson = """
            {
              "goal": "识别白板创建笔记并安排会议",
              "steps": [
                {"stepId":"s-vis","stepGoal":"读取白板","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                {"stepId":"s-note","stepGoal":"创建笔记","dependencies":["s-vis"],"suggestedTools":["notes.create"]},
                {"stepId":"s-cal","stepGoal":"创建会议日程","dependencies":["s-vis"],"suggestedTools":["calendar.create"]}
              ]
            }
        """.trimIndent()

        val r1 = orch.execute(
            userGoal = "识别白板创建笔记并安排会议",
            priorMessages = emptyList(),
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(planJson, emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("p1", "camera__prepare_vision", """{"intent":"读取白板","goal":"EXTRACT"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        val tid = r1.checkpoint!!.pendingHandoff!!.handoffTaskId
        harness.putVision(
            taskId = tid, sourceId = "src-v1", version = 1,
            answer = "OLD_V1_VISION_TEXT: 12月28日 10:00",
            uncertainty = "缺少年份和时区",
            needsConfirmation = true,
            fields = listOf(mapOf("item" to "评审会", "date" to "12-28", "time" to "10:00"))
        )

        // Resume -> s-vis reads v1, s-note commits note-1, s-cal pauses for v1 clarification!
        val rPausedV1 = orch.resumeFromCheckpoint(
            checkpoint = r1.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("g1", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
                { ModelResult.Success("ok", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("n1", "notes__create", """{"title":"白板V1","content":"旧内容"}"""))) },
                { ModelResult.Success("ok", emptyList()) },
                { ModelResult.Success(null, listOf(ToolCallSpec("c1", "calendar__create", """{"title":"评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        assertEquals(1, harness.createdNotes.size)
        assertEquals(0, harness.createdEvents.size)
        assertEquals(GoalVerificationStatus.WAITING_USER, rPausedV1.verification.status)

        // Now Camera re-analyzes the task producing NEW sourceId="src-v2", version=2!
        harness.putVision(
            taskId = tid, sourceId = "src-v2", version = 2,
            answer = "NEW_V2_VISION_TEXT: 12月30日 14:00",
            uncertainty = "缺少年份和时区",
            needsConfirmation = true,
            fields = listOf(mapOf("item" to "评审会V2", "date" to "12-30", "time" to "14:00"))
        )

        // Case A: User answers v1 clarification, model re-reads vision -> gets v2!
        // Because version changed from src-v1#v1 -> src-v2#v2:
        // 1. Old v1 clarification MUST be invalidated -> calendar.create MUST pause to re-verify v2!
        val rDriftCal = orch.resumeFromCheckpoint(
            checkpoint = rPausedV1.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("g2", "camera__get_vision_result", """{"taskId":"$tid"}"""))) },
                { ModelResult.Success(null, listOf(ToolCallSpec("c2", "calendar__create", """{"title":"评审会V2","startAt":"2026-12-30T14:00:00+08:00","endAt":"2026-12-30T15:00:00+08:00","timeZone":"Asia/Shanghai"}"""))) }
            ))),
            userClarificationText = "2026年，Asia/Shanghai",
            enableSemanticVerification = false
        )
        assertEquals(0, harness.createdEvents.size)
        assertEquals(GoalVerificationStatus.WAITING_USER, rDriftCal.verification.status)
        assertEquals("src-v2#v2", rDriftCal.checkpoint!!.pendingClarification!!.boundSourceVersions[tid])
        assertTrue(tid in rDriftCal.checkpoint!!.versionDriftedHandoffTasks)

        // Case B: If a rogue model tries to DUPLICATE notes.create with NEW v2 text -> programmatically blocked!
        val cpV2ForDup = rDriftCal.checkpoint!!.copy(
            pendingClarification = null,
            plan = rDriftCal.checkpoint!!.plan!!.copy(
                steps = rDriftCal.checkpoint!!.plan!!.steps.map {
                    if (it.stepId == "s-cal") it.copy(status = PlanStepStatus.PENDING) else it
                }
            )
        )
        val rDupBlocked = orch.resumeFromCheckpoint(
            checkpoint = cpV2ForDup,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("dup-n", "notes__create", """{"title":"白板V2新标题","content":"新内容"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        assertEquals(1, harness.createdNotes.size)
        assertEquals("VERSION_DRIFT_DUPLICATE_CONFIRMATION_REQUIRED", rDupBlocked.checkpoint!!.pendingClarification!!.reasonCode)

        // Case C: If a rogue model tries to OVERWRITE historical note-1 via notes.update -> programmatically blocked!
        val rOverwriteBlocked = orch.resumeFromCheckpoint(
            checkpoint = cpV2ForDup,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { ModelResult.Success(null, listOf(ToolCallSpec("upd-n", "notes__update", """{"noteId":"note-1","title":"覆盖标题","content":"覆盖内容"}"""))) }
            ))),
            enableSemanticVerification = false
        )
        assertEquals(0, harness.updatedNotes.size)
        assertEquals("VERSION_DRIFT_OVERWRITE_CONFIRMATION_REQUIRED", rOverwriteBlocked.checkpoint!!.pendingClarification!!.reasonCode)

        // Case D: After user re-confirms for v2 ("2026年，Asia/Shanghai"), calendar.create succeeds cleanly
        //         while preserving historical note-1 untouched!
        val rV2Ok = orch.resumeFromCheckpoint(
            checkpoint = rDriftCal.checkpoint!!,
            modelProvider = QueueCloudModel(ArrayDeque(listOf(
                { req ->
                    val sys = req.messages.first().content.orEmpty()
                    assertFalse("Old V1 ephemeral text must NOT exist!", sys.contains("OLD_V1_VISION_TEXT"))
                    ModelResult.Success(null, listOf(ToolCallSpec("c-v2-ok", "calendar__create", """{"title":"评审会V2","startAt":"2026-12-30T14:00:00+08:00","endAt":"2026-12-30T15:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
                },
                { ModelResult.Success("日程已按新版本确认信息创建。", emptyList()) }
            ))),
            userClarificationText = "2026年，Asia/Shanghai",
            enableSemanticVerification = false
        )
        assertEquals(GoalVerificationStatus.COMPLETED, rV2Ok.verification.status)
        assertEquals(1, harness.createdNotes.size)
        assertEquals(0, harness.updatedNotes.size)
        assertEquals(1, harness.createdEvents.size)
        assertEquals("2026-12-30T14:00:00+08:00", harness.createdEvents.single()["startAt"]?.jsonPrimitive?.content)
    }

    @Test
    fun T05_clarificationMatcherDistinguishesCancelNewTaskGeneralChatAndPartialAnswers() {
        val pending = PendingClarificationRef(
            stepId = "s-cal",
            question = "missing",
            missingFields = listOf(ClarificationMatcher.FIELD_YEAR, ClarificationMatcher.FIELD_TIMEZONE),
            relatedHandoffTaskIds = listOf("t-1"),
            taskId = "task-1",
            boundSourceVersions = mapOf("t-1" to "src-1#v1")
        )
        val sources = listOf(
            VisionSourceRef("t-1", "src-1", 1, "paos.camera", "scope", "camera.get_vision_result", "s-vis", needsConfirmation = true, partialMonthDay = "12-28")
        )

        assertEquals(ClarificationReplyIntent.CANCEL_TASK, ClarificationMatcher.classifyReply("算了，取消吧", pending, sources).intent)
        assertEquals(ClarificationReplyIntent.CANCEL_TASK, ClarificationMatcher.classifyReply("never mind", pending, sources).intent)
        assertEquals(ClarificationReplyIntent.NEW_TASK, ClarificationMatcher.classifyReply("帮我查看今天的待办", pending, sources).intent)
        assertEquals(ClarificationReplyIntent.GENERAL_CHAT, ClarificationMatcher.classifyReply("你好，今天天气怎么样？", pending, sources).intent)

        val partial = ClarificationMatcher.classifyReply("是2026年", pending, sources)
        assertEquals(ClarificationReplyIntent.CLARIFICATION_ANSWER, partial.intent)
        assertEquals(2026, partial.confirmedValues.year)
        assertEquals("2026-12-28", partial.confirmedValues.date)
        assertEquals(listOf(ClarificationMatcher.FIELD_TIMEZONE), partial.remainingMissingFields)

        val mismatch = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = buildJsonObject {
                put("startAt", "2025-12-28T10:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            confirmed = ConfirmedFieldValues(year = 2026, timeZone = "Asia/Shanghai")
        )
        assertNotNull(mismatch)

        val matchOk = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = buildJsonObject {
                put("startAt", "2026-12-28T10:00:00+08:00")
                put("timeZone", "Asia/Shanghai")
            },
            confirmed = ConfirmedFieldValues(year = 2026, timeZone = "Asia/Shanghai")
        )
        assertNull(matchOk)
    }
}
