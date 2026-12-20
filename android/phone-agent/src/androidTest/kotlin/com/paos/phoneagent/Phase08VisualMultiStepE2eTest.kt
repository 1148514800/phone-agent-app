package com.paos.phoneagent

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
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
import com.paos.agent.core.autonomous.AutonomousTaskCheckpoint
import com.paos.agent.core.autonomous.AutonomousTaskOrchestrator
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.agent.core.autonomous.TaskCheckpointSink
import com.paos.agent.core.autonomous.TaskExecutionPath
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Phase 0.8 Android Instrumented E2E test exercising:
 * - Real Binder IPC across PAOS AI Camera, Notes, Todo, and Calendar APKs.
 * - Real encrypted Room checkpoint & operation ledger persistence (`SessionRepository`).
 * - Real `WAITING_HANDOFF` pause on `camera.prepare_vision` (ZERO premature downstream writes even in FULL_AUTONOMOUS!).
 * - Real encrypted checkpoint reload + revocation blocking (`HANDOFF_PERMISSION_REVOKED`) + real 3-APP write commit & cleanup!
 */
@RunWith(AndroidJUnit4::class)
class Phase08VisualMultiStepE2eTest {

    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val gateway = app.gateway

    private class QueueCloudProvider(
        private val turns: ArrayDeque<(ModelRequest) -> ModelResult>
    ) : ModelProvider {
        override val providerName = "E2ECloud08"
        override val modelId = "e2e-cloud-08"
        override val providerFingerprint = "fp-e2e-cloud-08"
        override val endpointHost = "e2e.local"
        override val capabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 65536,
            maxOutputTokens = 2048,
            supportsWriteTools = true
        )
        var calls = 0

        override suspend fun complete(request: ModelRequest): ModelResult {
            calls++
            val fn = if (turns.isNotEmpty()) turns.removeFirst() else { _ -> ModelResult.Success("Done", emptyList()) }
            return fn(request)
        }

        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
    }

    @Test
    fun realBinderHandoffCheckpointPersistenceRevocationAndMultiAppWrites(): Unit = runBlocking {
        gateway.rescanApps()
        val apps = withTimeout(15_000L) {
            gateway.apps.first { list ->
                setOf("paos.camera", "paos.notes", "paos.todo", "paos.calendar").all { id ->
                    list.any { it.appId == id && it.status == AppConnectionStatus.CONNECTED }
                }
            }
        }
        val camApp = apps.single { it.appId == "paos.camera" }
        val notesApp = apps.single { it.appId == "paos.notes" }
        val todoApp = apps.single { it.appId == "paos.todo" }
        val calApp = apps.single { it.appId == "paos.calendar" }

        val tempPerms = mutableListOf<Pair<com.paos.gateway.TrustedAppIdentity, String>>()
        val createdCameraTasks = mutableListOf<String>()
        val createdNoteIds = mutableListOf<String>()
        val createdTodoIds = mutableListOf<String>()
        val createdEventIds = mutableListOf<String>()
        val createdCheckpoints = mutableListOf<String>()

        suspend fun grantIfMissing(identity: com.paos.gateway.TrustedAppIdentity, perm: String) {
            if (perm !in gateway.effectiveGrantsFor(identity)) {
                app.userSetLocalAppPermission(identity, perm, true).getOrThrow()
                tempPerms.add(identity to perm)
            }
        }

        try {
            listOf("camera.read", "camera.write", "camera.vision").forEach { grantIfMissing(camApp.identity, it) }
            listOf("notes.read", "notes.write", "notes.delete").forEach { grantIfMissing(notesApp.identity, it) }
            listOf("todo.read", "todo.write", "todo.delete").forEach { grantIfMissing(todoApp.identity, it) }
            listOf("calendar.read", "calendar.write", "calendar.delete").forEach { grantIfMissing(calApp.identity, it) }

            val baseExec = GatewayAgentToolExecutor(gateway)
            var syntheticVisionCompletedId: String? = null
            val secretVisionToken = "E2E_SECRET_VISION_08_${UUID.randomUUID().toString().take(8)}"

            // Wraps real Binder IPC; only intercepts get_vision_result AFTER real prepare_vision handoff
            // so we can verify real Notes/Todo/Calendar Binder writes without requiring a live camera frame.
            val exec = object : AgentToolExecutor by baseExec {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    if (request.aapToolName == "camera.get_vision_result" &&
                        syntheticVisionCompletedId != null &&
                        request.arguments["taskId"]?.jsonPrimitive?.content == syntheticVisionCompletedId
                    ) {
                        return AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("taskId", syntheticVisionCompletedId!!)
                                put("status", "COMPLETED")
                                put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                                put("sourceId", "e2e-src-1")
                                put("version", 1)
                                put("answer", "$secretVisionToken: Meeting summary & action item")
                                put("uncertainty", "")
                                put("needsConfirmation", false)
                                put("fields", buildJsonArray {
                                    add(buildJsonObject { put("item", "E2E Action"); put("due", "2026-12-26") })
                                    add(buildJsonObject {
                                        put("item", "E2E Sync"); put("date", "2026-12-29")
                                        put("time", "15:00"); put("end", "16:00"); put("zone", "Asia/Shanghai")
                                    })
                                })
                            }
                        )
                    }
                    val res = baseExec.executeTool(request)
                    val out = res.output
                    if (res.isSuccess && out != null) {
                        when (request.aapToolName) {
                            "camera.prepare_vision" -> out["taskId"]?.jsonPrimitive?.content?.let { createdCameraTasks.add(it) }
                            "notes.create" -> out["noteId"]?.jsonPrimitive?.content?.let { createdNoteIds.add(it) }
                            "todo.create" -> out["todoId"]?.jsonPrimitive?.content?.let { createdTodoIds.add(it) }
                            "calendar.create" -> out["eventId"]?.jsonPrimitive?.content?.let { createdEventIds.add(it) }
                        }
                    }
                    return res
                }
            }

            val approvalLog = CopyOnWriteArrayList<ApprovalRequest>()
            val gate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                    approvalLog.add(request)
                    return request.approve()
                }
            }
            val egressStore = InMemoryCloudEgressStore().apply {
                grant(camApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.APP_SUMMARY)
                grant(notesApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.PRIVATE_CONTENT)
                grant(todoApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.PRIVATE_CONTENT)
                grant(calApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val egressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
            val repo = app.sessionRepository
            val ledger = repo.createOperationLedger()
            val runtime = AgentRuntime(
                secureExecutor = SecureToolExecutor(exec, gate, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
                cloudEgressStore = egressStore,
                cloudEgressPrompt = egressPrompt
            )
            val orchestrator = AutonomousTaskOrchestrator(runtime = runtime, operationLedger = ledger)
            val convId = "e2e-08-${UUID.randomUUID().toString().take(8)}"
            val cpSink = TaskCheckpointSink { cp, egressKeys, usedOnce, memTokens ->
                createdCheckpoints.add(cp.taskId)
                repo.saveAutonomousCheckpoint(cp, egressKeys, usedOnce, memTokens)
            }

            val planJson = """
                {
                  "goal": "阅读会议记录，生成笔记，将行动事项添加到待办，并创建下次会议日程",
                  "steps": [
                    {"stepId":"s-cam","stepGoal":"用相机读取会议记录","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                    {"stepId":"s-note","stepGoal":"创建会议笔记","dependencies":["s-cam"],"suggestedTools":["notes.create"]},
                    {"stepId":"s-todo","stepGoal":"创建行动待办","dependencies":["s-cam"],"suggestedTools":["todo.create"]},
                    {"stepId":"s-cal","stepGoal":"创建下次会议日程","dependencies":["s-cam"],"suggestedTools":["calendar.create"]}
                  ]
                }
            """.trimIndent()

            // 1. Execute -> real Binder camera.prepare_vision -> PAUSES in WAITING_HANDOFF!
            val r1 = orchestrator.execute(
                userGoal = "阅读会议记录，生成笔记，将行动事项添加到待办，并创建下次会议日程",
                priorMessages = emptyList(),
                modelProvider = QueueCloudProvider(ArrayDeque(listOf(
                    { ModelResult.Success(planJson, emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("e1", "camera__prepare_vision", """{"intent":"E2E meeting minutes","goal":"EXTRACT"}"""))) }
                ))),
                conversationId = convId,
                checkpointSink = cpSink,
                enableSemanticVerification = false
            )
            assertEquals(TaskExecutionPath.SLOW, r1.executionPath)
            assertEquals(RunState.WAITING_HANDOFF, r1.finalState)
            assertEquals(GoalVerificationStatus.WAITING_HANDOFF, r1.verification.status)
            assertEquals(0, createdNoteIds.size)
            assertEquals(0, createdTodoIds.size)
            assertEquals(0, createdEventIds.size)

            // Reload encrypted checkpoint directly from Room!
            val loadedCp = repo.loadCheckpoint(r1.taskId)
            assertNotNull(loadedCp)
            assertTrue(loadedCp!!.isResumable)
            val camTaskId = loadedCp.pendingHandoff!!.handoffTaskId
            assertTrue(camTaskId in createdCameraTasks)

            // 2. Verify revoking camera.vision while paused blocks resume with ZERO cloud calls!
            app.userSetLocalAppPermission(camApp.identity, "camera.vision", false).getOrThrow()
            val zeroCloud = QueueCloudProvider(ArrayDeque())
            val blocked = orchestrator.resumeFromCheckpoint(
                checkpoint = loadedCp,
                modelProvider = zeroCloud,
                enableSemanticVerification = false
            )
            assertEquals("HANDOFF_PERMISSION_REVOKED", blocked.verification.unverifiedReasonCode)
            assertEquals(0, zeroCloud.calls)

            // Restore camera.vision and complete capture!
            app.userSetLocalAppPermission(camApp.identity, "camera.vision", true).getOrThrow()
            syntheticVisionCompletedId = camTaskId

            // 3. Resume SAME encrypted Room checkpoint -> executes REAL Binder writes across Notes, Todo, Calendar!
            val noteTitle = "E2E-08-Note-${UUID.randomUUID().toString().take(6)}"
            val todoTitle = "E2E-08-Todo-${UUID.randomUUID().toString().take(6)}"
            val calTitle = "E2E-08-Cal-${UUID.randomUUID().toString().take(6)}"
            val r2 = orchestrator.resumeFromCheckpoint(
                checkpoint = loadedCp,
                modelProvider = QueueCloudProvider(ArrayDeque(listOf(
                    { ModelResult.Success(null, listOf(ToolCallSpec("e2", "camera__get_vision_result", """{"taskId":"$camTaskId"}"""))) },
                    { ModelResult.Success("视觉内容已读取。", emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("e3", "notes__create", """{"title":"$noteTitle","content":"E2E summary"}"""))) },
                    { ModelResult.Success("笔记已创建。", emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("e4", "todo__create", """{"title":"$todoTitle","dueDate":"2026-12-26"}"""))) },
                    { ModelResult.Success("待办已创建。", emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("e5", "calendar__create", """{"title":"$calTitle","startAt":"2026-12-29T15:00:00+08:00","endAt":"2026-12-29T16:00:00+08:00","timeZone":"Asia/Shanghai","allowOverlap":true}"""))) },
                    { ModelResult.Success("全部三项业务均已真实写入。", emptyList()) }
                ))),
                checkpointSink = cpSink,
                enableSemanticVerification = false
            )

            assertEquals(r1.taskId, r2.taskId)
            assertEquals(GoalVerificationStatus.COMPLETED, r2.verification.status)
            assertEquals(1, createdNoteIds.size)
            assertEquals(1, createdTodoIds.size)
            assertEquals(1, createdEventIds.size)
            // Every business write after vision required explicit approval!
            val writeApprovals = approvalLog.filter { it.aapToolName in setOf("notes.create", "todo.create", "calendar.create") }
            assertEquals(3, writeApprovals.size)
            assertTrue(writeApprovals.all { it.requireExplicitApproval })

            // Verify persisted checkpoint in Room does NOT contain raw sensitive vision token!
            val finalCp = repo.loadCheckpoint(r1.taskId)!!
            val cpJson = com.paos.protocol.AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), finalCp)
            assertFalse("Sensitive vision text leaked into Room checkpoint!", cpJson.contains(secretVisionToken))
            assertFalse(finalCp.isResumable)
        } finally {
            createdCameraTasks.forEach { tid ->
                runCatching { gateway.callTool("paos.camera", "camera.cancel_task", buildJsonObject { put("taskId", tid) }, UUID.randomUUID().toString()) }
            }
            createdNoteIds.forEach { nid ->
                runCatching { gateway.callTool("paos.notes", "notes.delete", buildJsonObject { put("noteId", nid) }, UUID.randomUUID().toString()) }
            }
            createdTodoIds.forEach { tid ->
                runCatching { gateway.callTool("paos.todo", "todo.delete", buildJsonObject { put("todoId", tid) }, UUID.randomUUID().toString()) }
            }
            createdEventIds.forEach { eid ->
                runCatching { gateway.callTool("paos.calendar", "calendar.delete", buildJsonObject { put("eventId", eid) }, UUID.randomUUID().toString()) }
            }
            createdCheckpoints.forEach { cpId ->
                runCatching { app.sessionRepository.deleteCheckpoint(cpId) }
            }
            tempPerms.forEach { (id, perm) ->
                runCatching { app.userSetLocalAppPermission(id, perm, false) }
            }
        }
    }

    @Test
    fun phase081CrossStepUncertaintyPartialClarificationAndRoomPrivacyClosure(): Unit = runBlocking {
        gateway.rescanApps()
        val apps = withTimeout(15_000L) {
            gateway.apps.first { list ->
                setOf("paos.camera", "paos.calendar").all { id ->
                    list.any { it.appId == id && it.status == AppConnectionStatus.CONNECTED }
                }
            }
        }
        val camApp = apps.single { it.appId == "paos.camera" }
        val calApp = apps.single { it.appId == "paos.calendar" }
        val tempPerms = mutableListOf<Pair<com.paos.gateway.TrustedAppIdentity, String>>()
        val createdCameraTasks = mutableListOf<String>()
        val createdEventIds = mutableListOf<String>()
        val createdCheckpoints = mutableListOf<String>()

        suspend fun grantIfMissing(identity: com.paos.gateway.TrustedAppIdentity, perm: String) {
            if (perm !in gateway.effectiveGrantsFor(identity)) {
                app.userSetLocalAppPermission(identity, perm, true).getOrThrow()
                tempPerms.add(identity to perm)
            }
        }

        try {
            listOf("camera.read", "camera.write", "camera.vision").forEach { grantIfMissing(camApp.identity, it) }
            listOf("calendar.read", "calendar.write", "calendar.delete").forEach { grantIfMissing(calApp.identity, it) }

            val baseExec = GatewayAgentToolExecutor(gateway)
            var visionId: String? = null
            val secretToken = "E2E_081_SECRET_${UUID.randomUUID().toString().take(8)}"

            val exec = object : AgentToolExecutor by baseExec {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    if (request.aapToolName == "camera.get_vision_result" &&
                        visionId != null &&
                        request.arguments["taskId"]?.jsonPrimitive?.content == visionId
                    ) {
                        return AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("taskId", visionId!!)
                                put("status", "COMPLETED")
                                put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                                put("sourceId", "e2e-081-src-1")
                                put("version", 1)
                                put("answer", "$secretToken: 评审会 12月28日 10:00")
                                put("uncertainty", "缺少年份和时区")
                                put("needsConfirmation", true)
                                put("fields", buildJsonArray {
                                    add(buildJsonObject { put("item", "评审会"); put("date", "12-28"); put("time", "10:00") })
                                })
                            }
                        )
                    }
                    val res = baseExec.executeTool(request)
                    val out = res.output
                    if (res.isSuccess && out != null) {
                        when (request.aapToolName) {
                            "camera.prepare_vision" -> out["taskId"]?.jsonPrimitive?.content?.let { createdCameraTasks.add(it) }
                            "calendar.create" -> out["eventId"]?.jsonPrimitive?.content?.let { createdEventIds.add(it) }
                        }
                    }
                    return res
                }
            }

            val gate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
            }
            val egressStore = InMemoryCloudEgressStore().apply {
                grant(camApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.APP_SUMMARY)
                grant(calApp.identity.grantScopeKey, "fp-e2e-cloud-08", CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val egressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
            val repo = app.sessionRepository
            val ledger = repo.createOperationLedger()
            val runtime = AgentRuntime(
                secureExecutor = SecureToolExecutor(exec, gate, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
                cloudEgressStore = egressStore,
                cloudEgressPrompt = egressPrompt
            )
            val orchestrator = AutonomousTaskOrchestrator(runtime = runtime, operationLedger = ledger)
            val convId = "e2e-081-${UUID.randomUUID().toString().take(8)}"
            val cpSink = TaskCheckpointSink { cp, egressKeys, usedOnce, memTokens ->
                createdCheckpoints.add(cp.taskId)
                repo.saveAutonomousCheckpoint(cp, egressKeys, usedOnce, memTokens)
            }
            val planJson = """
                {
                  "goal": "识别会议通知并创建日程",
                  "steps": [
                    {"stepId":"s-v","stepGoal":"读取会议通知","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},
                    {"stepId":"s-c","stepGoal":"创建会议日程","dependencies":["s-v"],"suggestedTools":["calendar.create"]}
                  ]
                }
            """.trimIndent()

            // 1. Prepare vision -> real Binder camera.prepare_vision -> WAITING_HANDOFF
            val r1 = orchestrator.execute(
                userGoal = "识别会议通知并创建日程",
                priorMessages = emptyList(),
                modelProvider = QueueCloudProvider(ArrayDeque(listOf(
                    { ModelResult.Success(planJson, emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("p1", "camera__prepare_vision", """{"intent":"读取会议通知","goal":"EXTRACT"}"""))) }
                ))),
                conversationId = convId,
                checkpointSink = cpSink,
                enableSemanticVerification = false
            )
            val cp1 = repo.loadCheckpoint(r1.taskId)!!
            visionId = cp1.pendingHandoff!!.handoffTaskId

            // 2. Resume -> s-v reads uncertain vision -> s-c attempts calendar.create WITHOUT re-reading vision -> BLOCKED!
            val r2 = orchestrator.resumeFromCheckpoint(
                checkpoint = cp1,
                modelProvider = QueueCloudProvider(ArrayDeque(listOf(
                    { ModelResult.Success(null, listOf(ToolCallSpec("g1", "camera__get_vision_result", """{"taskId":"$visionId"}"""))) },
                    { ModelResult.Success("包含 $secretToken 的通知已读取", emptyList()) },
                    { ModelResult.Success(null, listOf(ToolCallSpec("c0", "calendar__create", """{"title":"E2E-081","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai","allowOverlap":true}"""))) }
                ))),
                checkpointSink = cpSink,
                enableSemanticVerification = false
            )
            assertEquals(GoalVerificationStatus.WAITING_USER, r2.verification.status)
            assertEquals(0, createdEventIds.size)

            // 3. Reload encrypted Room checkpoint -> partial clarification ("2026年") MUST remain paused for timeZone!
            val cp2 = repo.loadCheckpoint(r1.taskId)!!
            val cp2Json = com.paos.protocol.AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), cp2)
            assertFalse("Room checkpoint leaked $secretToken", cp2Json.contains(secretToken))
            val rPartial = orchestrator.resumeFromCheckpoint(
                checkpoint = cp2,
                modelProvider = QueueCloudProvider(ArrayDeque()),
                checkpointSink = cpSink,
                userClarificationText = "是2026年",
                enableSemanticVerification = false
            )
            assertEquals(GoalVerificationStatus.WAITING_USER, rPartial.verification.status)
            assertEquals(0, createdEventIds.size)
            assertEquals(listOf("timeZone"), repo.loadCheckpoint(r1.taskId)!!.pendingClarification!!.missingFields)

            // 4. Reload encrypted Room checkpoint -> confirm timezone ("Asia/Shanghai") -> real Calendar Binder write!
            val cp3 = repo.loadCheckpoint(r1.taskId)!!
            val calTitle = "E2E-081-Cal-${UUID.randomUUID().toString().take(6)}"
            val rFinal = orchestrator.resumeFromCheckpoint(
                checkpoint = cp3,
                modelProvider = QueueCloudProvider(ArrayDeque(listOf(
                    { ModelResult.Success(null, listOf(ToolCallSpec("c1", "calendar__create", """{"title":"$calTitle","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai","allowOverlap":true}"""))) },
                    { ModelResult.Success("日程创建完成（$secretToken）", emptyList()) }
                ))),
                checkpointSink = cpSink,
                userClarificationText = "Asia/Shanghai",
                enableSemanticVerification = false
            )
            assertEquals(GoalVerificationStatus.COMPLETED, rFinal.verification.status)
            assertEquals(1, createdEventIds.size)

            val finalCp = repo.loadCheckpoint(r1.taskId)!!
            val finalJson = com.paos.protocol.AapCodec.json.encodeToString(AutonomousTaskCheckpoint.serializer(), finalCp)
            assertFalse("Final Room checkpoint leaked $secretToken", finalJson.contains(secretToken))
        } finally {
            createdCameraTasks.forEach { tid ->
                runCatching { gateway.callTool("paos.camera", "camera.cancel_task", buildJsonObject { put("taskId", tid) }, UUID.randomUUID().toString()) }
            }
            createdEventIds.forEach { eid ->
                runCatching { gateway.callTool("paos.calendar", "calendar.delete", buildJsonObject { put("eventId", eid) }, UUID.randomUUID().toString()) }
            }
            createdCheckpoints.forEach { cpId ->
                runCatching { app.sessionRepository.deleteCheckpoint(cpId) }
            }
            tempPerms.forEach { (id, perm) ->
                runCatching { app.userSetLocalAppPermission(id, perm, false) }
            }
        }
    }
}
