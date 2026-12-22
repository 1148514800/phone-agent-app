package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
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

/**
 * Pure-JVM verification for PAOS AI Gallery 0.1 AAP handoff & generic read-only vision guard:
 * 1. `gallery.prepare_vision` transitions cleanly to `WAITING_HANDOFF` without Gallery hardcoding in AgentRuntime.
 * 2. Resuming after user photo selection reads `gallery.get_vision_result` under `SENSITIVE_ONE_TIME_ONLY`.
 * 3. Because Gallery 0.1 emits `readOnlyVisionOnly=true`, any attempted downstream business write
 *    (e.g. `notes.create`) is blocked programmatically by `AgentRuntime` (`DENIED_READ_ONLY_VISION_SOURCE`),
 *    while the visual Q&A answer succeeds cleanly!
 * 4. `TaskRouter` dynamically recognizes Gallery bilingual stems ONLY when `paos.gallery` is registered.
 */
class GalleryHandoffReadOnlyTest {

    private val galleryTrust = AgentAppTrustRef(
        "local-android",
        "android-binder",
        "pkg=com.paos.gallery;cert=g010",
        "paos.gallery",
        "PAOS AI Gallery"
    )
    private val notesTrust = AgentAppTrustRef(
        "local-android",
        "android-binder",
        "pkg=com.paos.notes;cert=n010",
        "paos.notes",
        "PAOS Notes"
    )
    private val anyObjectSchema = buildJsonObject { put("type", "object") }

    private fun objSchema(required: List<String>, props: List<String>) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { for (p in props) put(p, buildJsonObject { put("type", "string") }) })
        if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", false)
    }

    private fun galleryAndNotesTools() = listOf(
        AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.prepare_vision",
            description = "准备历史照片视觉问答任务",
            inputSchema = objSchema(listOf("intent", "goal"), listOf("intent", "goal")),
            outputSchema = anyObjectSchema,
            requiredPermissions = listOf("gallery.write", "gallery.vision"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.METADATA
        ),
        AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.get_vision_result",
            description = "读取相册视觉问答结果",
            inputSchema = objSchema(listOf("taskId"), listOf("taskId")),
            outputSchema = anyObjectSchema,
            requiredPermissions = listOf("gallery.read", "gallery.vision"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        ),
        AgentCallableTool(
            trustRef = notesTrust,
            aapToolName = "notes.create",
            description = "创建笔记",
            inputSchema = objSchema(listOf("title", "content"), listOf("title", "content")),
            outputSchema = anyObjectSchema,
            requiredPermissions = listOf("notes.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )
    )

    @Test
    fun galleryPrepareVisionHandoffCompletesQaAndBlocksDownstreamWritesGenerically(): Unit = runBlocking {
        val taskId = "11111111-2222-4333-8444-555555555555"
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val egressScopesRequested = CopyOnWriteArrayList<CloudEgressDataScope>()
        var visionCompleted = false

        val tools = galleryAndNotesTools()
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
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
                    if (!visionCompleted) {
                        buildJsonObject {
                            put("taskId", taskId)
                            put("status", "WAITING_SELECTION")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                        }
                    } else {
                        buildJsonObject {
                            put("taskId", taskId)
                            put("status", "COMPLETED")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                            put("sourceId", "gallery-src-01")
                            put("version", 1)
                            put("answer", "The whiteboard lists three Q4 launch checkpoints.")
                            put("scene", "conference room")
                            put("uncertainty", "")
                            put("needsConfirmation", false)
                            put("readOnlyVisionOnly", true)
                            put("fields", buildJsonArray {
                                add(buildJsonObject { put("item", "Q4 launch checkpoints") })
                            })
                        }
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-1") })
                }
                else -> error("Unexpected tool ${request.aapToolName}")
            }
        }

        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )
        val runtime = AgentRuntime(
            secureExecutor = secure,
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                    egressScopesRequested.add(request.dataScope)
                    return CloudEgressPromptDecision.ALLOW_ONCE
                }
            }
        )

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        // Step 1: Model calls gallery.prepare_vision -> runtime pauses in WAITING_HANDOFF
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("prepare_vision") }.name
            ModelResult.Success(
                assistantText = "",
                toolCalls = listOf(ToolCallSpec("tc-1", alias, """{"intent":"帮我分析之前拍摄的会议白板照片","goal":"READ"}"""))
            )
        }
        // Step 2 (after resume): Model reads gallery.get_vision_result
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success(
                assistantText = "",
                toolCalls = listOf(ToolCallSpec("tc-2", alias, """{"taskId":"$taskId"}"""))
            )
        }
        // Step 3: Model improperly attempts to call notes.create from Gallery 0.1 readOnlyVisionOnly evidence!
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success(
                assistantText = "",
                toolCalls = listOf(ToolCallSpec("tc-3", alias, """{"title":"Whiteboard","content":"Q4 launch checkpoints"}"""))
            )
        }
        // Step 4: After generic block, model answers visual Q&A directly
        turns.addLast { req ->
            val toolMsg = req.messages.lastOrNull { it.toolCallId == "tc-3" }?.content.orEmpty()
            assertTrue("Model must receive READ_ONLY_VISION_SOURCE_WRITES_DISABLED feedback", toolMsg.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            ModelResult.Success(
                assistantText = "这张会议白板照片列出了三个 Q4 发布检查点（v0.1 仅提供视觉问答，未自动写入其他应用）。",
                toolCalls = emptyList()
            )
        }

        val provider = object : ModelProvider {
            override val providerName = "MockCloud"
            override val modelId = "mock-vision-qa"
            override val providerFingerprint = "fp-gallery-test"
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

        // Run 1: Pauses cleanly in WAITING_HANDOFF
        val r1 = runtime.executeRun(
            userMessage = "帮我分析之前拍摄的一张会议白板照片",
            priorMessages = emptyList(),
            modelProvider = provider
        )
        assertEquals(RunState.WAITING_HANDOFF, r1.finalState)
        val handoffRef = r1.pendingHandoff
        assertNotNull(handoffRef)
        assertEquals(taskId, handoffRef!!.handoffTaskId)
        assertEquals("gallery.get_vision_result", handoffRef.resultTool)
        assertTrue(createdNotes.isEmpty())

        // User selects photo & confirms upload inside AI Gallery
        visionCompleted = true

        // Run 2: Resume via existing generic handoff mechanism
        val r2 = runtime.executeRun(
            userMessage = "继续读取视觉结果并回答我的问题",
            priorMessages = emptyList(),
            modelProvider = provider,
            executionPolicy = com.paos.agent.core.AgentRunExecutionPolicy(
                requiredDeferredHandoff = handoffRef
            )
        )
        assertEquals(RunState.COMPLETED, r2.finalState)
        assertTrue("SENSITIVE_ONE_TIME_ONLY egress must have been requested", CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY in egressScopesRequested)
        assertTrue("Downstream notes.create write MUST be blocked when readOnlyVisionOnly=true", createdNotes.isEmpty())
        assertTrue(
            "Tool record must record DENIED_READ_ONLY_VISION_SOURCE",
            r2.toolRecords.any { it.aapToolName == "notes.create" && it.status == "DENIED_READ_ONLY_VISION_SOURCE" }
        )
        assertTrue(r2.consumedVisionSources.any { it.sourceId == "gallery-src-01" && it.readOnlyEvidenceOnly })
        assertTrue(r2.assistantMessage.orEmpty().contains("Q4"))
    }

    @Test
    fun taskRouterMatchesGalleryOnlyWhenRegisteredInLiveCatalog() {
        val router = TaskRouter()
        val caps = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32768, 1024, true)
        val withGallery = CapabilityCatalog.build(galleryAndNotesTools(), com.paos.agent.core.AgentRunExecutionPolicy.INTERACTIVE_DEFAULT, caps)
        val withoutGallery = CapabilityCatalog.build(galleryAndNotesTools().filter { it.trustRef.appId != "paos.gallery" }, com.paos.agent.core.AgentRunExecutionPolicy.INTERACTIVE_DEFAULT, caps)

        val decisionWith = router.routeInitial("帮我分析相册里之前拍摄的会议照片", withGallery)
        assertTrue("paos.gallery" in decisionWith.matchedAppIds)

        val decisionWithout = router.routeInitial("帮我分析相册里之前拍摄的会议照片", withoutGallery)
        assertFalse("paos.gallery" in decisionWithout.matchedAppIds)
    }

    @Test
    fun gallerySearchPhotosMarksReadOnlyEvidenceAndBlocksDownstreamWritesWhileAllowingGuidedHandoff(): Unit = runBlocking {
        val searchTool = AgentCallableTool(
            trustRef = galleryTrust,
            aapToolName = "gallery.search_photos",
            description = "自然语言搜索本地已索引照片",
            inputSchema = objSchema(listOf("query"), listOf("query", "startDate", "endDate")),
            outputSchema = anyObjectSchema,
            requiredPermissions = listOf("gallery.read", "gallery.search"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.SENSITIVE
        )
        val allTools = galleryAndNotesTools() + searchTool
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val preparedOpaqueIds = CopyOnWriteArrayList<String>()
        val egressScopes = CopyOnWriteArrayList<CloudEgressDataScope>()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}-1"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.search_photos" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("searchMode", "HYBRID_SEMANTIC")
                        put("readOnlyVisionOnly", true)
                        put("totalAccessiblePhotos", 120)
                        put("indexedPhotos", 100)
                        put("unindexedPhotos", 20)
                        put("partialCoverageWarning", "Searched 100 indexed of 120 accessible; 20 unindexed.")
                        put("searchLatencyMs", 4)
                        put("candidates", buildJsonArray {
                            add(buildJsonObject {
                                put("opaquePhotoId", "ph_0123456789abcdef0123")
                                put("dateTaken", "2025-07-15T10:00:00+08:00")
                                put("width", 3840)
                                put("height", 2160)
                                put("relevanceScore", 0.24)
                                put("isSemanticallyIndexed", true)
                                put("isCloudAnalyzed", false)
                                put("matchReasons", buildJsonArray { add(JsonPrimitive("semantic:0.24")) })
                            })
                        })
                    }
                )
                "gallery.prepare_vision" -> {
                    preparedOpaqueIds.add(request.arguments["opaquePhotoId"]?.jsonPrimitive?.content.orEmpty())
                    AgentToolCallResult(
                        ToolExecutionStatus.SUCCESS,
                        buildJsonObject {
                            put("taskId", "22222222-3333-4444-8555-666666666666")
                            put("status", "PENDING_HANDOFF")
                            put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                            put("resultTool", "gallery.get_vision_result")
                        }
                    )
                }
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-blocked") })
                }
                else -> error("Unexpected tool ${request.aapToolName}")
            }
        }

        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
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

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("search_photos") }.name
            ModelResult.Success("", listOf(ToolCallSpec("s-1", alias, """{"query":"去年拍摄的雪山照片"}""")))
        }
        // Improper downstream write attempt after search_photos MUST be blocked generically!
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("s-2", alias, """{"title":"Auto","content":"Blocked"}""")))
        }
        // Guided handoff prepare_vision MUST still be allowed!
        turns.addLast { req ->
            val fb = req.messages.lastOrNull { it.toolCallId == "s-2" }?.content.orEmpty()
            assertTrue(fb.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            val alias = req.tools.first { it.name.contains("prepare_vision") }.name
            ModelResult.Success(
                "",
                listOf(ToolCallSpec("s-3", alias, """{"intent":"分析雪山照片细节","goal":"DESCRIBE"}"""))
            )
        }

        val provider = object : ModelProvider {
            override val providerName = "MockCloud"
            override val modelId = "mock-02"
            override val providerFingerprint = "fp-gallery-02"
            override val endpointHost = "mock.local"
            override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32768, 1024, true)
            override suspend fun complete(request: ModelRequest): ModelResult = turns.removeFirst()(request)
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
        }

        val res = runtime.executeRun("找去年拍摄的雪山照片并帮我看看细节", emptyList(), provider)
        assertEquals(RunState.WAITING_HANDOFF, res.finalState)
        assertTrue(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY in egressScopes)
        assertTrue("notes.create must be blocked after gallery.search_photos", createdNotes.isEmpty())
        assertTrue(res.toolRecords.any { it.aapToolName == "notes.create" && it.status == "DENIED_READ_ONLY_VISION_SOURCE" })
        assertEquals("22222222-3333-4444-8555-666666666666", res.pendingHandoff?.handoffTaskId)
    }

    @Test
    fun galleryFindSimilarAndDuplicateGroupsEnforceSensitiveOneTimeAndReadOnlyGuard(): Unit = runBlocking {
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val egressScopes = CopyOnWriteArrayList<CloudEgressDataScope>()
        val tools = galleryAndNotesTools() + listOf(
            AgentCallableTool(
                trustRef = galleryTrust,
                aapToolName = "gallery.get_duplicate_groups",
                description = "查询重复照片组与整理建议",
                inputSchema = objSchema(emptyList(), emptyList()),
                outputSchema = anyObjectSchema,
                requiredPermissions = listOf("gallery.read", "gallery.search"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.SENSITIVE
            ),
            AgentCallableTool(
                trustRef = galleryTrust,
                aapToolName = "gallery.find_similar",
                description = "根据不透明照片 ID 检索相似照片",
                inputSchema = objSchema(listOf("opaquePhotoId"), listOf("opaquePhotoId")),
                outputSchema = anyObjectSchema,
                requiredPermissions = listOf("gallery.read", "gallery.search"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = DataClassification.SENSITIVE
            )
        )

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = tools
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_duplicate_groups" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("readOnlyVisionOnly", true)
                        put("allowsAutoDelete", false)
                        put("totalAccessiblePhotos", 120)
                        put("groupCount", 1)
                        put("totalReclaimableBytes", 2_400_000)
                        put("groups", buildJsonArray {
                            add(buildJsonObject {
                                put("groupId", "grp_abc123")
                                put("tier", "EXACT_DUPLICATE")
                                put("reasonCode", "EXACT_FILE_SHA256_MATCH")
                                put("photoCount", 2)
                                put("reclaimableBytes", 2_400_000)
                                put("recommendedOpaquePhotoId", "ph_11111111112222222222")
                                put("memberOpaquePhotoIds", buildJsonArray {
                                    add(JsonPrimitive("ph_11111111112222222222"))
                                    add(JsonPrimitive("ph_33333333334444444444"))
                                })
                            })
                        })
                    }
                )
                "gallery.find_similar" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("referenceOpaquePhotoId", "ph_11111111112222222222")
                        put("readOnlyVisionOnly", true)
                        put("totalAccessiblePhotos", 120)
                        put("indexedPhotos", 100)
                        put("unindexedPhotos", 20)
                        put("noMatchReason", "NONE")
                        put("searchLatencyMs", 8)
                        put("candidates", buildJsonArray {
                            add(buildJsonObject {
                                put("opaquePhotoId", "ph_55555555556666666666")
                                put("dateTaken", "2026-08-01T10:00:00+08:00")
                                put("width", 4000)
                                put("height", 3000)
                                put("similarityScore", 0.91)
                                put("categories", buildJsonArray { add(JsonPrimitive("landscape")) })
                            })
                        })
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-blocked") })
                }
                else -> error("Unexpected tool ${request.aapToolName}")
            }
        }

        val secure = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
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

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_duplicate_groups") }.name
            ModelResult.Success("", listOf(ToolCallSpec("d-1", alias, "{}")))
        }
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("find_similar") }.name
            ModelResult.Success("", listOf(ToolCallSpec("d-2", alias, """{"opaquePhotoId":"ph_11111111112222222222"}""")))
        }
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("d-3", alias, """{"title":"Auto","content":"Blocked"}""")))
        }
        turns.addLast { req ->
            val fb = req.messages.lastOrNull { it.toolCallId == "d-3" }?.content.orEmpty()
            assertTrue(fb.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            ModelResult.Success("已检测到 1 组完全重复照片（预计可释放约 2.3 MB），请在 PAOS 智能相册中手动查看处理。", emptyList())
        }

        val provider = object : ModelProvider {
            override val providerName = "MockCloud"
            override val modelId = "mock-03"
            override val providerFingerprint = "fp-gallery-03"
            override val endpointHost = "mock.local"
            override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32768, 1024, true)
            override suspend fun complete(request: ModelRequest): ModelResult = turns.removeFirst()(request)
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
        }

        val res = runtime.executeRun("帮我找出相册中的重复照片和相似风景照", emptyList(), provider)
        assertEquals(RunState.COMPLETED, res.finalState)
        assertEquals(2, egressScopes.count { it == CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY })
        assertTrue("Downstream writes must remain blocked after get_duplicate_groups/find_similar", createdNotes.isEmpty())
        assertTrue(res.toolRecords.any { it.aapToolName == "notes.create" && it.status == "DENIED_READ_ONLY_VISION_SOURCE" })
    }
}
