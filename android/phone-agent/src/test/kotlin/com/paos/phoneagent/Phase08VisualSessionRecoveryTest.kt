package com.paos.phoneagent

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.CloudEgressPromptDecision
import com.paos.agent.core.DefaultModelRoutingPolicy
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.autonomous.GoalVerificationStatus
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.PlanStepStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.Phase382AuthorityAndMigrationSecurityTest.FakeSecretStore
import com.paos.phoneagent.security.ModelConfigStore
import com.paos.phoneagent.session.AgentSessionController
import com.paos.phoneagent.session.SharedUiInteractionCoordinator
import com.paos.phoneagent.ui.ExecutionAuthorityLevel
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.async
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 0.8 Session-level real loopback HTTP tests exercising:
 * 1. Repeated `resumeHandoff(messageId)` clicks NEVER produce duplicate writes.
 * 2. FULL_AUTONOMOUS pauses at `WAITING_HANDOFF` and STILL opens explicit approval UI for writes after vision data.
 * 3. Replying to a `WAITING_CLARIFICATION` checkpoint via `sendMessage(...)` binds directly to the original paused task.
 */
class Phase08VisualSessionRecoveryTest {

    private val cameraTrust = AgentAppTrustRef(
        deviceId = com.paos.gateway.TrustedAppIdentity.LOCAL_DEVICE_ID,
        transportKind = "android-binder",
        principalId = "pkg=com.paos.camera;cert=testcert",
        appId = "paos.camera",
        appName = "PAOS AI Camera"
    )
    private val notesTrust = AgentAppTrustRef(
        deviceId = com.paos.gateway.TrustedAppIdentity.LOCAL_DEVICE_ID,
        transportKind = "android-binder",
        principalId = "pkg=com.paos.notes;cert=testcert",
        appId = "paos.notes",
        appName = "PAOS Notes"
    )
    private val calendarTrust = AgentAppTrustRef(
        deviceId = com.paos.gateway.TrustedAppIdentity.LOCAL_DEVICE_ID,
        transportKind = "android-binder",
        principalId = "pkg=com.paos.calendar;cert=testcert",
        appId = "paos.calendar",
        appName = "PAOS Calendar"
    )
    private val anyObjSchema = buildJsonObject { put("type", "object") }

    private fun objSchema(required: List<String>, props: List<String>) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            for (p in props) put(p, buildJsonObject { put("type", "string") })
        })
        if (required.isNotEmpty()) {
            put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        }
        put("additionalProperties", false)
    }

    private fun stopJson(content: String): String =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":${JsonPrimitive(content)}},"finish_reason":"stop"}]}"""

    private fun toolCallJson(callId: String, fnName: String, argsJson: String): String =
        """{"choices":[{"index":0,"message":{"role":"assistant","content":null,"tool_calls":[{"type":"function","id":"$callId","function":{"name":"$fnName","arguments":${JsonPrimitive(argsJson)}}}]},"finish_reason":"tool_calls"}]}"""

    @Test
    fun `T01 repeated resumeHandoff clicks and FULL_AUTONOMOUS enforce zero duplicate writes and explicit approval`() = runBlocking {
        val visionTaskId = "11111111-1111-4111-8111-111111111111"
        val createdNotes = CopyOnWriteArrayList<String>()
        var visionCompleted = false

        val tools = listOf(
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.prepare_vision",
                description = "视觉阅读 / Prepare vision",
                inputSchema = objSchema(listOf("intent", "goal"), listOf("intent", "goal")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.write", "camera.vision"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            ),
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.get_vision_result",
                description = "读取视觉结果 / Get vision result",
                inputSchema = objSchema(listOf("taskId"), listOf("taskId")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.read", "camera.vision"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.SENSITIVE
            ),
            AgentCallableTool(
                trustRef = notesTrust,
                aapToolName = "notes.create",
                description = "创建笔记 / Create note",
                inputSchema = objSchema(listOf("title", "content"), listOf("title", "content")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("notes.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "camera.prepare_vision" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", visionTaskId)
                        put("status", "PENDING_HANDOFF")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("resultTool", "camera.get_vision_result")
                    }
                )
                "camera.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    if (visionCompleted) {
                        buildJsonObject {
                            put("taskId", visionTaskId)
                            put("status", "COMPLETED")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                            put("sourceId", "src-session-1")
                            put("version", 1)
                            put("answer", "白板摘要：下周发布 0.8")
                            put("uncertainty", "")
                            put("needsConfirmation", false)
                            put("fields", buildJsonArray {})
                        }
                    } else {
                        buildJsonObject {
                            put("taskId", visionTaskId)
                            put("status", "PENDING_HANDOFF")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        }
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                    AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("noteId", "note-${createdNotes.size}")
                            put("title", request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                            put("revision", 1)
                        }
                    )
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, null, safeErrorMessage = "Unknown")
            }
        }

        val planJsonT1 = """{"goal":"读取白板并保存笔记","steps":[{"stepId":"s1","stepGoal":"读取白板","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},{"stepId":"s2","stepGoal":"保存笔记","dependencies":["s1"],"suggestedTools":["notes.create"]}]}"""
        LoopbackModelServer(
            listOf(
                stopJson(planJsonT1),
                toolCallJson("c1", "camera__prepare_vision", """{"intent":"读取白板并保存笔记","goal":"READ"}"""),
                toolCallJson("c2", "camera__get_vision_result", """{"taskId":"$visionTaskId"}"""),
                stopJson("已读取白板内容。"),
                toolCallJson("c3", "notes__create", """{"title":"白板摘要","content":"下周发布 0.8"}"""),
                stopJson("已保存白板摘要笔记。"),
                stopJson("""{"goalSatisfied":true,"reason":"Verified"}""")
            )
        ).use { server ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val modelStore = ModelConfigStore(null, FakeSecretStore(), policy, prefsOverride = FakeSharedPreferences())
            val cfg = ModelProviderConfig(
                providerName = "Loopback08",
                baseUrl = server.baseUrl,
                modelId = "test-08",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            modelStore.saveConfig(cfg, "sk-test-08").getOrThrow()
            val fp = cfg.computeFingerprint()
            val egressStore = InMemoryCloudEgressStore().apply {
                grant(cameraTrust.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)
                grant(notesTrust.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val coord = SharedUiInteractionCoordinator(authorityLevelProvider = { ExecutionAuthorityLevel.FULL_AUTONOMOUS })
            val ledger = InMemoryAutonomousOperationLedger()
            val controller = AgentSessionController(
                secureToolExecutor = SecureToolExecutor(executor, coord, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
                interactionCoordinator = coord,
                modelConfigStore = modelStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.FULL_AUTONOMOUS }
            )

            // 1. Send visual prompt under FULL_AUTONOMOUS -> camera.prepare_vision requires approval (camera is not notes/todo/calendar whitelist)
            val approvePrep = async {
                val p = coord.pendingApproval.awaitPrompt(5_000L)
                assertEquals("camera.prepare_vision", p.request.aapToolName)
                controller.resolveApproval(true)
            }
            controller.sendMessage("读取白板并保存笔记")
            approvePrep.await()
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }

            // MUST pause in WAITING_HANDOFF with zero notes created!
            assertEquals(RunState.WAITING_HANDOFF, controller.runStatus.value.state)
            assertEquals(0, createdNotes.size)
            assertNotNull(controller.recoverableCheckpoint.value?.pendingHandoff)
            val handoffMsgId = controller.messages.value.last { !it.isUser }.id

            // 2. User completes capture in Camera, returns, and clicks "Read result and continue"
            visionCompleted = true
            val handlePrompts = async {
                // Sensitive vision output MUST trigger explicit one-time egress prompt even in FULL_AUTONOMOUS!
                val egress = controller.pendingEgress.awaitPrompt(5_000L)
                assertEquals(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY, egress.request.dataScope)
                controller.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ONCE, egress)

                // Subsequent notes.create MUST trigger explicit approval prompt even in FULL_AUTONOMOUS (requireExplicitApproval=true)!
                val writePrompt = coord.pendingApproval.awaitPrompt(5_000L)
                assertEquals("notes.create", writePrompt.request.aapToolName)
                assertTrue(writePrompt.request.requireExplicitApproval)
                controller.resolveApproval(true)
            }
            controller.resumeHandoff(handoffMsgId)
            handlePrompts.await()
            controller.awaitTurnIdle(expectedMinMessages = 2)

            assertEquals(1, createdNotes.size)
            assertEquals(GoalVerificationStatus.COMPLETED, controller.lastAutonomousResult.value?.verification?.status)
            val callsAfterFirstResume = server.capturedBodies.size

            // 3. Repeatedly clicking resumeHandoff(handoffMsgId) MUST be a no-op with ZERO duplicate writes!
            controller.resumeHandoff(handoffMsgId)
            controller.resumeHandoff(handoffMsgId)
            withTimeout(3_000L) { controller.awaitActiveRunForTests() }

            assertEquals(1, createdNotes.size)
            assertEquals(callsAfterFirstResume, server.capturedBodies.size)
        }
    }

    @Test
    fun `T02 sendMessage while paused for clarification binds directly to original paused task without reshoot`() = runBlocking {
        val visionTaskId = "22222222-2222-4222-8222-222222222222"
        val createdEvents = CopyOnWriteArrayList<String>()
        var prepareCalls = 0

        val tools = listOf(
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.prepare_vision",
                description = "视觉阅读 / Prepare vision",
                inputSchema = objSchema(listOf("intent", "goal"), listOf("intent", "goal")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.write", "camera.vision"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            ),
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.get_vision_result",
                description = "读取视觉结果 / Get vision result",
                inputSchema = objSchema(listOf("taskId"), listOf("taskId")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.read", "camera.vision"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.SENSITIVE
            ),
            AgentCallableTool(
                trustRef = calendarTrust,
                aapToolName = "calendar.create",
                description = "创建日程 / Create calendar event",
                inputSchema = objSchema(listOf("title", "startAt", "endAt", "timeZone"), listOf("title", "startAt", "endAt", "timeZone")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("calendar.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "camera.prepare_vision" -> {
                    prepareCalls++
                    AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("taskId", visionTaskId)
                            put("status", "PENDING_HANDOFF")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                            put("resultTool", "camera.get_vision_result")
                        }
                    )
                }
                "camera.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", visionTaskId)
                        put("status", "COMPLETED")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("sourceId", "src-clar-1")
                        put("version", 1)
                        put("answer", "项目评审会 12月28日 10:00")
                        put("uncertainty", "缺少年份和时区")
                        put("needsConfirmation", true)
                        put("fields", buildJsonArray {
                            add(buildJsonObject { put("item", "项目评审会"); put("date", "12-28"); put("time", "10:00") })
                        })
                    }
                )
                "calendar.create" -> {
                    createdEvents.add(request.arguments["startAt"]?.jsonPrimitive?.content.orEmpty())
                    AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("eventId", "ev-${createdEvents.size}")
                            put("title", request.arguments["title"]?.jsonPrimitive?.content.orEmpty())
                            put("revision", 1)
                        }
                    )
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, null, safeErrorMessage = "Unknown")
            }
        }

        val planJsonT2 = """{"goal":"读取会议通知并添加日程","steps":[{"stepId":"s1","stepGoal":"读取会议通知并创建日程","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result","calendar.create"]}]}"""
        LoopbackModelServer(
            listOf(
                stopJson(planJsonT2),
                toolCallJson("k1", "camera__prepare_vision", """{"intent":"读取会议通知并添加日程","goal":"EXTRACT"}"""),
                toolCallJson("k2", "camera__get_vision_result", """{"taskId":"$visionTaskId"}"""),
                toolCallJson("k3", "calendar__create", """{"title":"项目评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""),
                toolCallJson("k4", "calendar__create", """{"title":"项目评审会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""),
                stopJson("已按确认时间创建会议日程。"),
                stopJson("""{"goalSatisfied":true,"reason":"Verified"}""")
            )
        ).use { server ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val modelStore = ModelConfigStore(null, FakeSecretStore(), policy, prefsOverride = FakeSharedPreferences())
            val cfg = ModelProviderConfig(
                providerName = "LoopbackClar",
                baseUrl = server.baseUrl,
                modelId = "test-clar",
                allowInsecureHttpForTests = true,
                streamingEnabled = false
            )
            modelStore.saveConfig(cfg, "sk-test-clar").getOrThrow()
            val fp = cfg.computeFingerprint()
            val egressStore = InMemoryCloudEgressStore().apply {
                grant(cameraTrust.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)
                grant(calendarTrust.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val coord = SharedUiInteractionCoordinator(authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD })
            val ledger = InMemoryAutonomousOperationLedger()
            val controller = AgentSessionController(
                secureToolExecutor = SecureToolExecutor(executor, coord, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
                interactionCoordinator = coord,
                modelConfigStore = modelStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            // 1. Prepare vision -> pauses WAITING_HANDOFF
            val approve1 = async {
                coord.pendingApproval.awaitPrompt(5_000L)
                controller.resolveApproval(true)
            }
            controller.sendMessage("用相机读取会议通知并添加日程")
            approve1.await()
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }
            assertEquals(RunState.WAITING_HANDOFF, controller.runStatus.value.state)
            val taskId = controller.recoverableCheckpoint.value!!.taskId

            // 2. Resume handoff -> reads uncertain vision -> pauses WAITING_CLARIFICATION with ZERO calendar writes!
            val allowVision = async {
                val eg = controller.pendingEgress.awaitPrompt(5_000L)
                controller.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ONCE, eg)
            }
            controller.resumeRecoverableCheckpoint()
            allowVision.await()
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }

            assertEquals(0, createdEvents.size)
            val clarCp = controller.recoverableCheckpoint.value
            assertNotNull(clarCp?.pendingClarification)
            assertEquals(taskId, clarCp?.taskId)
            assertEquals(PlanStepStatus.WAITING_CLARIFICATION, clarCp?.plan?.steps?.first()?.status)

            // 3. User replies in normal chat input -> automatically binds to paused task without re-shooting!
            val approveCal = async {
                val p = coord.pendingApproval.awaitPrompt(5_000L)
                assertEquals("calendar.create", p.request.aapToolName)
                assertTrue(p.request.requireExplicitApproval)
                controller.resolveApproval(true)
            }
            controller.sendMessage("2026年12月28日 10:00-11:00，Asia/Shanghai")
            approveCal.await()
            controller.awaitTurnIdle(expectedMinMessages = 3)

            assertEquals(1, prepareCalls) // NEVER re-shot!
            assertEquals(1, createdEvents.size)
            assertEquals(taskId, controller.lastAutonomousResult.value?.taskId)
            assertEquals(GoalVerificationStatus.COMPLETED, controller.lastAutonomousResult.value?.verification?.status)
            assertFalse(controller.recoverableCheckpoint.value?.isResumable == true)
        }
    }

    @Test
    fun `T03 unrelated chat does not unlock paused clarification, partial reply re-asks, and cancel aborts cleanly`() = runBlocking {
        val visionTaskId = "33333333-3333-4333-8333-333333333333"
        val createdEvents = CopyOnWriteArrayList<String>()

        val tools = listOf(
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.prepare_vision",
                description = "视觉阅读 / Prepare vision",
                inputSchema = objSchema(listOf("intent", "goal"), listOf("intent", "goal")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.write", "camera.vision"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.METADATA
            ),
            AgentCallableTool(
                trustRef = cameraTrust,
                aapToolName = "camera.get_vision_result",
                description = "读取视觉结果 / Get vision result",
                inputSchema = objSchema(listOf("taskId"), listOf("taskId")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("camera.read", "camera.vision"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.SENSITIVE
            ),
            AgentCallableTool(
                trustRef = calendarTrust,
                aapToolName = "calendar.create",
                description = "创建日程 / Create calendar event",
                inputSchema = objSchema(listOf("title", "startAt", "endAt", "timeZone"), listOf("title", "startAt", "endAt", "timeZone")),
                outputSchema = anyObjSchema,
                requiredPermissions = listOf("calendar.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
        )

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "camera.prepare_vision" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", visionTaskId)
                        put("status", "PENDING_HANDOFF")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("resultTool", "camera.get_vision_result")
                    }
                )
                "camera.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", visionTaskId)
                        put("status", "COMPLETED")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("sourceId", "src-t3-1")
                        put("version", 1)
                        put("answer", "周会 12月28日 10:00")
                        put("uncertainty", "缺少年份和时区")
                        put("needsConfirmation", true)
                        put("fields", buildJsonArray {
                            add(buildJsonObject { put("item", "周会"); put("date", "12-28"); put("time", "10:00") })
                        })
                    }
                )
                "calendar.create" -> {
                    createdEvents.add(request.arguments["startAt"]?.jsonPrimitive?.content.orEmpty())
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-1"); put("revision", 1) })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, null, safeErrorMessage = "Unknown")
            }
        }

        val planJson = """{"goal":"读取通知并创建日程","steps":[{"stepId":"s-v","stepGoal":"读取通知","dependencies":[],"suggestedTools":["camera.prepare_vision","camera.get_vision_result"]},{"stepId":"s-c","stepGoal":"创建日程","dependencies":["s-v"],"suggestedTools":["calendar.create"]}]}"""
        LoopbackModelServer(
            listOf(
                stopJson(planJson),
                toolCallJson("a1", "camera__prepare_vision", """{"intent":"读取通知","goal":"EXTRACT"}"""),
                toolCallJson("a2", "camera__get_vision_result", """{"taskId":"$visionTaskId"}"""),
                stopJson("已读取通知。"),
                toolCallJson("a3", "calendar__create", """{"title":"周会","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""),
                // Normal unrelated chat turn response!
                stopJson("今天晴朗，适合出门。")
            )
        ).use { server ->
            val policy = DefaultModelRoutingPolicy(initialRoutingMode = ModelRoutingMode.CLOUD)
            val modelStore = ModelConfigStore(null, FakeSecretStore(), policy, prefsOverride = FakeSharedPreferences())
            val cfg = ModelProviderConfig("Loopback081", server.baseUrl, "test-081", allowInsecureHttpForTests = true, streamingEnabled = false)
            modelStore.saveConfig(cfg, "sk-test-081").getOrThrow()
            val fp = cfg.computeFingerprint()
            val egressStore = InMemoryCloudEgressStore().apply {
                grant(cameraTrust.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY)
                grant(calendarTrust.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val coord = SharedUiInteractionCoordinator(authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD })
            val controller = AgentSessionController(
                secureToolExecutor = SecureToolExecutor(executor, coord, InMemoryPendingWriteJournal(), autonomousOperationLedger = InMemoryAutonomousOperationLedger()),
                interactionCoordinator = coord,
                modelConfigStore = modelStore,
                cloudEgressStore = egressStore,
                modelRoutingPolicy = policy,
                authorityLevelProvider = { ExecutionAuthorityLevel.STANDARD }
            )

            // 1. Prepare -> WAITING_HANDOFF
            val approve1 = async {
                coord.pendingApproval.awaitPrompt(5_000L)
                controller.resolveApproval(true)
            }
            controller.sendMessage("识别会议通知并创建日程")
            approve1.await()
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }

            // 2. Resume -> reads uncertain vision in s-v -> s-c blocked WITHOUT re-reading vision -> WAITING_CLARIFICATION!
            val allowVision = async {
                val eg = controller.pendingEgress.awaitPrompt(5_000L)
                controller.resolveCloudEgress(CloudEgressPromptDecision.ALLOW_ONCE, eg)
            }
            controller.resumeRecoverableCheckpoint()
            allowVision.await()
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }
            assertEquals(0, createdEvents.size)
            val pausedTaskId = controller.recoverableCheckpoint.value!!.taskId
            assertEquals(listOf("year", "timeZone"), controller.recoverableCheckpoint.value!!.pendingClarification!!.missingFields)

            // 3. Unrelated chat ("今天天气怎么样") -> handled as normal chat, paused checkpoint remains untouched!
            controller.sendMessage("今天天气怎么样")
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }
            assertEquals(0, createdEvents.size)
            assertEquals(pausedTaskId, controller.recoverableCheckpoint.value?.taskId)
            assertEquals(0, controller.recoverableCheckpoint.value?.userClarifications?.size)

            // 4. Partial reply ("是2026年") -> binds year=2026, STILL paused asking for timeZone with ZERO writes!
            controller.sendMessage("是2026年")
            withTimeout(8_000L) { controller.awaitActiveRunForTests() }
            assertEquals(0, createdEvents.size)
            assertEquals(listOf("timeZone"), controller.recoverableCheckpoint.value?.pendingClarification?.missingFields)
            assertEquals(2026, controller.recoverableCheckpoint.value?.userClarifications?.single()?.confirmedValues?.year)

            // 5. Explicit cancel ("算了，取消吧") -> dismisses paused task cleanly with ZERO writes!
            controller.sendMessage("算了，取消吧")
            withTimeout(3_000L) { controller.awaitActiveRunForTests() }
            assertEquals(0, createdEvents.size)
            assertEquals(null, controller.recoverableCheckpoint.value)
        }
    }
}
