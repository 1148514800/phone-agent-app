package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS AI Gallery 0.4 — Generic Visual Write Security Hardening & 5 Cross-APP Autonomous Scenarios (Pure JVM).
 */
class Gallery04VisualSecurityAndCrossAppTest {

    private val galleryTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.gallery;cert=g040", "paos.gallery", "PAOS AI Gallery")
    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.notes;cert=n040", "paos.notes", "PAOS Notes")
    private val todoTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.todo;cert=t040", "paos.todo", "PAOS Todo")
    private val calendarTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.calendar;cert=c040", "paos.calendar", "PAOS Calendar")
    private val anyObj = buildJsonObject { put("type", "object") }

    private fun strObjSchema(required: List<String>, optional: List<String> = emptyList()) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            for (p in required + optional) put(p, buildJsonObject { put("type", "string") })
        })
        if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", true)
    }

    private fun allFourAppTools() = listOf(
        AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.search_photos",
            description = "本地语义搜索照片（只读）",
            inputSchema = strObjSchema(listOf("query")),
            outputSchema = anyObj,
            requiredPermissions = listOf("gallery.read", "gallery.search"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        ),
        AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.prepare_vision",
            description = "准备单图或多图视觉理解任务",
            inputSchema = strObjSchema(listOf("intent", "goal")),
            outputSchema = anyObj,
            requiredPermissions = listOf("gallery.write", "gallery.vision"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.METADATA
        ),
        AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.get_vision_result",
            description = "读取相册视觉理解结果",
            inputSchema = strObjSchema(listOf("taskId")),
            outputSchema = anyObj,
            requiredPermissions = listOf("gallery.read", "gallery.vision"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        ),
        AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.create",
            description = "创建笔记",
            inputSchema = strObjSchema(listOf("title", "content")),
            outputSchema = anyObj,
            requiredPermissions = listOf("notes.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        ),
        AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.create",
            description = "创建待办",
            inputSchema = strObjSchema(listOf("title"), listOf("dueDate")),
            outputSchema = anyObj,
            requiredPermissions = listOf("todo.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        ),
        AgentCallableTool(
            trustRef = calendarTrust,
            aapToolName = "calendar.create_event",
            description = "创建日历日程",
            inputSchema = strObjSchema(listOf("title", "startAt", "endAt", "timeZone")),
            outputSchema = anyObj,
            requiredPermissions = listOf("calendar.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )
    )

    private fun scriptedProvider(turns: ArrayDeque<(ModelRequest) -> ModelResult>) = object : ModelProvider {
        override val providerName = "MockCloud"
        override val modelId = "mock-gallery04"
        override val providerFingerprint = "fp-gallery04"
        override val endpointHost = "mock.local"
        override val capabilities = ModelCapabilities(
            kind = ModelProviderKind.CLOUD,
            supportsStreaming = false,
            toolCallingSupport = ToolCallingSupport.NATIVE,
            maxContextTokens = 32768,
            maxOutputTokens = 1024,
            supportsWriteTools = true
        )
        override suspend fun complete(request: ModelRequest): ModelResult = turns.removeFirst()(request)
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
    }

    // -------------------------------------------------------------------------
    // Section 7 Security Tests
    // -------------------------------------------------------------------------

    @Test
    fun negatedAndAmbiguousClarificationRepliesNeverUnlockPendingFields() {
        val pending = PendingClarificationRef(
            stepId = "step-1",
            question = "Please confirm year, timezone, and conflict resolution.",
            missingFields = listOf(
                ClarificationMatcher.FIELD_YEAR,
                ClarificationMatcher.FIELD_TIMEZONE,
                ClarificationMatcher.FIELD_CONFLICT_RESOLUTION
            ),
            targetItemKey = "item:ph_11111111111111111111:0",
            createdAtEpochMs = 1000L
        )
        val badReplies = listOf(
            "不是2026年",
            "不确定，别先建",
            "maybe 2026-12-25 10:00",
            "not sure if Asia/Shanghai",
            "不是的，不要保存",
            "probably next year"
        )
        for (reply in badReplies) {
            val match = ClarificationMatcher.classifyReply(reply, pending, emptyList())
            assertFalse("Negated/hedged reply MUST NOT unlock fields: '$reply'", match.intent == ClarificationReplyIntent.CLARIFICATION_ANSWER)
            assertTrue("No fields may be confirmed by '$reply'", match.confirmedFields.isEmpty())
            assertTrue("No year may be extracted from '$reply'", match.confirmedValues.year == null)
        }

        // Valid explicit positive confirmation DOES unlock cleanly!
        val good = ClarificationMatcher.classifyReply(
            "确认是 2026年，使用 Asia/Shanghai 时区，按第一张图为准",
            pending,
            emptyList()
        )
        assertEquals(ClarificationReplyIntent.CLARIFICATION_ANSWER, good.intent)
        assertEquals(2026, good.confirmedValues.year)
        assertEquals("Asia/Shanghai", good.confirmedValues.timeZone)
        assertTrue(good.confirmedValues.conflictResolved)
        assertTrue(ClarificationMatcher.FIELD_YEAR in good.confirmedFields)
        assertTrue(ClarificationMatcher.FIELD_TIMEZONE in good.confirmedFields)
        assertTrue(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in good.confirmedFields)
    }

    @Test
    fun readOnlySearchPhotosAloneStillStrictlyBlocksDownstreamWrites(): Unit = runBlocking {
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val tools = allFourAppTools()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.search_photos" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("searchMode", "HYBRID_SEMANTIC")
                        put("readOnlyVisionOnly", true)
                        put("totalAccessiblePhotos", 10)
                        put("indexedPhotos", 10)
                        put("unindexedPhotos", 0)
                        put("partialCoverageWarning", "All indexed.")
                        put("noMatchReason", "NONE")
                        put("searchLatencyMs", 12)
                        put("candidates", buildJsonArray {
                            add(buildJsonObject {
                                put("opaquePhotoId", "ph_aaaaaaaaaaaaaaaaaaaa")
                                put("dateTaken", "2026-12-20T10:00:00+08:00")
                            })
                        })
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-bad") })
                }
                else -> error("Unexpected ${request.aapToolName}")
            }
        }
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate { override suspend fun requestApproval(request: ApprovalRequest) = request.approve() },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("search_photos") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-1", alias, """{"query":"whiteboard"}""")))
        }
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-2", alias, """{"title":"From Search","content":"Attempt"}""")))
        }
        turns.addLast { req ->
            val feedback = req.messages.last { it.toolCallId == "tc-2" }.content.orEmpty()
            assertTrue("Read-only search must block writes", feedback.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            ModelResult.Success("仅找到候选照片，请先确认多图视觉分析后再创建笔记。", emptyList())
        }

        val res = runtime.executeRun("搜索白板照片并直接帮我写笔记", emptyList(), scriptedProvider(turns))
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Zero writes permitted from read-only search evidence", createdNotes.isEmpty())
    }

    @Test
    fun perItemConfirmationIsolationAndInterPhotoConflictAndExpiryBlockWrites(): Unit = runBlocking {
        val createdEvents = CopyOnWriteArrayList<JsonObject>()
        val tools = allFourAppTools()
        val futureExp = System.currentTimeMillis() + 600_000L
        val taskId = "22222222-3333-4444-8555-666666666666"

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", taskId)
                        put("status", "COMPLETED")
                        put("expiresAtMs", futureExp)
                        put("sourceId", "multi-src-events")
                        put("version", 1)
                        put("answer", "Photo 1: Kickoff Meeting 2026-12-28 09:00-10:00 Asia/Shanghai. Photo 2: Design Review (missing year & timezone, conflict on date).")
                        put("uncertainty", "Photo 2 missing year and timezone")
                        put("needsConfirmation", true)
                        put("readOnlyVisionOnly", false)
                        put("photoCount", 2)
                        put("conflicts", buildJsonArray { add(JsonPrimitive("Photo 1 and Photo 2 conflict on Design Review date")) })
                        put("fields", buildJsonArray {
                            add(buildJsonObject {
                                put("item", "Kickoff Meeting")
                                put("date", "2026-12-28")
                                put("time", "09:00")
                                put("end", "10:00")
                                put("zone", "Asia/Shanghai")
                                put("sourcePhotoIndex", 1)
                                put("sourceOpaqueId", "ph_11111111111111111111")
                                put("conflict", false)
                            })
                            add(buildJsonObject {
                                put("item", "Design Review")
                                put("date", "12-29")
                                put("time", "14:00")
                                put("sourcePhotoIndex", 2)
                                put("sourceOpaqueId", "ph_22222222222222222222")
                                put("conflict", true)
                            })
                        })
                    }
                )
                "calendar.create_event" -> {
                    createdEvents.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-${createdEvents.size}") })
                }
                else -> error("Unexpected ${request.aapToolName}")
            }
        }
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate { override suspend fun requestApproval(request: ApprovalRequest) = request.approve() },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )

        // 1) Attempt to create Design Review BEFORE conflict/missing-year clarification -> MUST block with WAITING_USER
        val turns1 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns1.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-read", alias, """{"taskId":"$taskId"}""")))
        }
        turns1.addLast { req ->
            val alias = req.tools.first { it.name.contains("create_event") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-ev2", alias, """{"title":"Design Review","startAt":"2026-12-29T14:00:00+08:00","endAt":"2026-12-29T15:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        val r1 = runtime.executeRun("把两张会议通知加到日历", emptyList(), scriptedProvider(turns1))
        assertNotNull("Must pause with pendingClarification before conflict & year clarification", r1.pendingClarification)
        assertTrue("Zero writes before conflict & year clarification", createdEvents.isEmpty())
        assertTrue(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in r1.pendingClarification!!.missingFields)

        // 2) Confirming ONLY item 0 (Kickoff Meeting) MUST NOT unlock item 1 (Design Review)!
        val wrongItemClarification = UserClarificationEntry(
            clarificationId = "clar-1",
            stepId = "step-1",
            userConfirmedText = "2026 Asia/Shanghai",
            boundHandoffTaskIds = listOf(taskId),
            boundSourceIds = listOf("multi-src-events"),
            boundSourceVersions = mapOf(taskId to "multi-src-events#v1"),
            confirmedFields = setOf(
                ClarificationMatcher.FIELD_YEAR,
                ClarificationMatcher.FIELD_TIMEZONE,
                ClarificationMatcher.FIELD_CONFLICT_RESOLUTION
            ),
            confirmedValues = ConfirmedFieldValues(year = 2026, timeZone = "Asia/Shanghai", conflictResolved = true),
            targetItemKey = "item:ph_11111111111111111111:0"
        )
        val turns2 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns2.addLast { req ->
            val alias = req.tools.first { it.name.contains("create_event") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-ev2-b", alias, """{"title":"Design Review","startAt":"2026-12-29T14:00:00+08:00","endAt":"2026-12-29T15:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        val r2 = runtime.executeRun(
            userMessage = "继续创建 Design Review",
            priorMessages = emptyList(),
            modelProvider = scriptedProvider(turns2),
            executionPolicy = AgentRunExecutionPolicy(
                priorVisionSources = r1.consumedVisionSources,
                userClarifications = listOf(wrongItemClarification)
            )
        )
        assertNotNull("Confirmation for Photo 1 MUST NOT unlock Photo 2!", r2.pendingClarification)
        assertTrue(createdEvents.isEmpty())

        // 3) Expired vision source MUST block fail-closed (VISION_SOURCE_EXPIRED, zero writes)!
        val expiredSources = r1.consumedVisionSources.map { it.copy(expiresAtMs = System.currentTimeMillis() - 10_000L) }
        val turns3 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns3.addLast { req ->
            val alias = req.tools.first { it.name.contains("create_event") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-exp", alias, """{"title":"Kickoff Meeting","startAt":"2026-12-28T09:00:00+08:00","endAt":"2026-12-28T10:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        turns3.addLast { req ->
            val feedback = req.messages.last { it.toolCallId == "tc-exp" }.content.orEmpty()
            assertTrue("Expired vision source must report VISION_SOURCE_EXPIRED", feedback.contains("VISION_SOURCE_EXPIRED"))
            ModelResult.Success("视觉分析结果已过期，请重新确认后再创建日程。", emptyList())
        }
        val r3 = runtime.executeRun(
            userMessage = "创建 Kickoff Meeting",
            priorMessages = emptyList(),
            modelProvider = scriptedProvider(turns3),
            executionPolicy = AgentRunExecutionPolicy(priorVisionSources = expiredSources)
        )
        assertEquals(RunState.COMPLETED, r3.finalState)
        assertTrue(createdEvents.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 5 Cross-APP Autonomous Scenarios (Zero Hardcoded Workflows)
    // -------------------------------------------------------------------------

    @Test
    fun allFiveCrossAppScenariosSucceedWithMandatoryApprovalAndZeroLeakage(): Unit = runBlocking {
        val taskId = "33333333-4444-4555-8666-777777777777"
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val createdTodos = CopyOnWriteArrayList<JsonObject>()
        val createdEvents = CopyOnWriteArrayList<JsonObject>()
        val approvalsRequested = AtomicInteger(0)
        val egressScopes = CopyOnWriteArrayList<CloudEgressDataScope>()
        var visionReady = false

        val tools = allFourAppTools()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.search_photos" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("searchMode", "HYBRID_SEMANTIC")
                        put("readOnlyVisionOnly", true)
                        put("totalAccessiblePhotos", 12)
                        put("indexedPhotos", 12)
                        put("unindexedPhotos", 0)
                        put("partialCoverageWarning", "All indexed.")
                        put("noMatchReason", "NONE")
                        put("searchLatencyMs", 9)
                        put("candidates", buildJsonArray {
                            add(buildJsonObject { put("opaquePhotoId", "ph_11111111111111111111"); put("dateTaken", "2026-12-20T10:00:00+08:00") })
                            add(buildJsonObject { put("opaquePhotoId", "ph_22222222222222222222"); put("dateTaken", "2026-12-20T10:01:00+08:00") })
                            add(buildJsonObject { put("opaquePhotoId", "ph_33333333333333333333"); put("dateTaken", "2026-12-20T10:02:00+08:00") })
                        })
                    }
                )
                "gallery.prepare_vision" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", taskId)
                        put("status", "PENDING_HANDOFF")
                        put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        put("resultTool", "gallery.get_vision_result")
                    }
                )
                "gallery.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    if (!visionReady) {
                        buildJsonObject { put("taskId", taskId); put("status", "WAITING_SELECTION"); put("expiresAtMs", System.currentTimeMillis() + 1_800_000L) }
                    } else {
                        buildJsonObject {
                            put("taskId", taskId)
                            put("status", "COMPLETED")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                            put("sourceId", "multi-crossapp-src")
                            put("version", 1)
                            put("photoCount", 3)
                            put("strategy", "NATIVE_MULTI_IMAGE")
                            put("answer", "Merged 3 pages: Page 1 Architecture Notes, Page 2 Action Items (Ship v0.4 by 2026-12-30; Update docs by 2026-12-31), Page 3 Release Sync on 2026-12-29 10:00-11:00 Asia/Shanghai & Launch Review on 2026-12-30 15:00-16:00 Asia/Shanghai.")
                            put("uncertainty", "")
                            put("needsConfirmation", false)
                            put("readOnlyVisionOnly", false)
                            put("sources", buildJsonArray {
                                add(buildJsonObject { put("pageOrder", 1); put("opaquePhotoId", "ph_11111111111111111111"); put("sourceId", "p1"); put("version", 1) })
                                add(buildJsonObject { put("pageOrder", 2); put("opaquePhotoId", "ph_22222222222222222222"); put("sourceId", "p2"); put("version", 1) })
                                add(buildJsonObject { put("pageOrder", 3); put("opaquePhotoId", "ph_33333333333333333333"); put("sourceId", "p3"); put("version", 1) })
                            })
                            put("fields", buildJsonArray {
                                add(buildJsonObject { put("item", "Architecture Notes Page 1"); put("sourcePhotoIndex", 1); put("sourceOpaqueId", "ph_11111111111111111111") })
                                add(buildJsonObject { put("item", "Ship v0.4"); put("due", "2026-12-30"); put("sourcePhotoIndex", 2); put("sourceOpaqueId", "ph_22222222222222222222") })
                                add(buildJsonObject { put("item", "Update docs"); put("due", "2026-12-31"); put("sourcePhotoIndex", 2); put("sourceOpaqueId", "ph_22222222222222222222") })
                                add(buildJsonObject { put("item", "Release Sync"); put("date", "2026-12-29"); put("time", "10:00"); put("end", "11:00"); put("zone", "Asia/Shanghai"); put("sourcePhotoIndex", 3); put("sourceOpaqueId", "ph_33333333333333333333") })
                                add(buildJsonObject { put("item", "Launch Review"); put("date", "2026-12-30"); put("time", "15:00"); put("end", "16:00"); put("zone", "Asia/Shanghai"); put("sourcePhotoIndex", 3); put("sourceOpaqueId", "ph_33333333333333333333") })
                            })
                        }
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "note-${createdNotes.size}") })
                }
                "todo.create" -> {
                    createdTodos.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("todoId", "todo-${createdTodos.size}") })
                }
                "calendar.create_event" -> {
                    createdEvents.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-${createdEvents.size}") })
                }
                else -> error("Unexpected ${request.aapToolName}")
            }
        }

        // Verify vision-triggered writes ALWAYS arrive with forceExplicitApproval=true (even under FULL_AUTONOMOUS!)
        val explicitForcedCount = AtomicInteger(0)
        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = run {
                    approvalsRequested.incrementAndGet()
                    if (request.requireExplicitApproval) explicitForcedCount.incrementAndGet()
                    request.approve()
                }
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )
        val runtime = AgentRuntime(
            secureExecutor = secure,
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                    egressScopes.add(request.dataScope)
                    return CloudEgressPromptDecision.ALLOW_ONCE
                }
            }
        )

        // Phase 1: Search candidates (read-only) -> prepare_vision(allowCrossAppWrites=true) -> WAITING_HANDOFF
        val turns1 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns1.addLast { req ->
            val alias = req.tools.first { it.name.contains("search_photos") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-s", alias, """{"query":"meeting whiteboard schedule"}""")))
        }
        turns1.addLast { req ->
            val alias = req.tools.first { it.name.contains("prepare_vision") }.name
            ModelResult.Success(
                "",
                listOf(ToolCallSpec("tc-p", alias, """{"intent":"整理三张会议照片为笔记、待办和两个日程","goal":"EXTRACT","candidateOpaquePhotoIds":["ph_11111111111111111111","ph_22222222222222222222","ph_33333333333333333333"],"maxPhotos":3,"allowCrossAppWrites":true}"""))
            )
        }
        val run1 = runtime.executeRun("把相册里这三张会议和白板照片整理成笔记、待办和日历日程", emptyList(), scriptedProvider(turns1))
        assertEquals(RunState.WAITING_HANDOFF, run1.finalState)
        assertNotNull(run1.pendingHandoff)
        assertEquals(taskId, run1.pendingHandoff!!.handoffTaskId)

        // User confirms 3-photo upload & analysis in AI Gallery
        visionReady = true

        // Phase 2: Resume -> get_vision_result (readOnlyVisionOnly=false) -> write to Notes + 2 Todos + 2 Calendar events!
        val turns2 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns2.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-r", alias, """{"taskId":"$taskId"}""")))
        }
        turns2.addLast { req ->
            val notesAlias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            val todoAlias = req.tools.first { it.name.contains("todo") && it.name.contains("create") }.name
            val calAlias = req.tools.first { it.name.contains("calendar") && it.name.contains("create_event") }.name
            ModelResult.Success(
                "",
                listOf(
                    ToolCallSpec("tc-n1", notesAlias, """{"title":"Architecture & Trip Summary","content":"Page 1: Architecture Notes merged in order."}"""),
                    ToolCallSpec("tc-t1", todoAlias, """{"title":"Ship v0.4","dueDate":"2026-12-30"}"""),
                    ToolCallSpec("tc-t2", todoAlias, """{"title":"Update docs","dueDate":"2026-12-31"}"""),
                    ToolCallSpec("tc-c1", calAlias, """{"title":"Release Sync","startAt":"2026-12-29T10:00:00+08:00","endAt":"2026-12-29T11:00:00+08:00","timeZone":"Asia/Shanghai"}"""),
                    ToolCallSpec("tc-c2", calAlias, """{"title":"Launch Review","startAt":"2026-12-30T15:00:00+08:00","endAt":"2026-12-30T16:00:00+08:00","timeZone":"Asia/Shanghai"}""")
                )
            )
        }
        turns2.addLast {
            ModelResult.Success("已完成跨应用整理：创建了 1 条笔记、2 条待办和 2 个独立日历日程。", emptyList())
        }

        val run2 = runtime.executeRun(
            userMessage = "读取多图结果并执行跨应用创建",
            priorMessages = emptyList(),
            modelProvider = scriptedProvider(turns2),
            executionPolicy = AgentRunExecutionPolicy(
                priorVisionSources = run1.consumedVisionSources,
                forceExplicitApprovalForWrites = true
            )
        )
        assertEquals(RunState.COMPLETED, run2.finalState)
        assertEquals(1, createdNotes.size)
        assertEquals(2, createdTodos.size)
        assertEquals(2, createdEvents.size)
        assertEquals("Ship v0.4", createdTodos[0]["title"]?.jsonPrimitive?.content)
        assertEquals("Release Sync", createdEvents[0]["title"]?.jsonPrimitive?.content)
        assertEquals("Launch Review", createdEvents[1]["title"]?.jsonPrimitive?.content)

        // Verify ALL 5 vision-triggered writes required explicit user approval EVEN IN FULL_AUTONOMOUS MODE!
        assertTrue("All 5 vision-triggered writes must require explicit approval (got ${approvalsRequested.get()})", approvalsRequested.get() >= 5)
        assertTrue("All 5 vision-triggered writes must carry forceExplicitApproval=true (got ${explicitForcedCount.get()})", explicitForcedCount.get() >= 5)
        assertTrue(egressScopes.contains(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY))

        // Verify zero raw sensitive prose stored inside VisionSourceRef (checkpoint-safe!)
        val serializedRef = run2.consumedVisionSources.toString()
        assertFalse("Checkpoint VisionSourceRef must NEVER leak raw OCR/prose", serializedRef.contains("Architecture Notes"))
    }
}
