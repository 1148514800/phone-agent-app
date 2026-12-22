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
 * PAOS AI Gallery 0.5 — Section 2 Security Closure & Section 4 Autonomous Virtual Album Agent Tests (Pure JVM).
 */
class Gallery05SecurityClosureAndAlbumAgentTest {

    private val galleryTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.gallery;cert=g050", "paos.gallery", "PAOS AI Gallery")
    private val notesTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.notes;cert=n050", "paos.notes", "PAOS Notes")
    private val calendarTrust = AgentAppTrustRef("local-android", "android-binder", "pkg=com.paos.calendar;cert=c050", "paos.calendar", "PAOS Calendar")
    private val anyObj = buildJsonObject { put("type", "object") }

    private fun openObjSchema(required: List<String> = emptyList()) = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {})
        if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        put("additionalProperties", true)
    }

    private fun tools() = listOf(
        AgentCallableTool(galleryTrust, "gallery.search_photos", "搜索照片", openObjSchema(listOf("query")), anyObj, listOf("gallery.read", "gallery.search"), SideEffect.READ_ONLY, false, DataClassification.SENSITIVE),
        AgentCallableTool(galleryTrust, "gallery.get_categories", "智能分类", openObjSchema(), anyObj, listOf("gallery.read"), SideEffect.READ_ONLY, false, DataClassification.METADATA),
        AgentCallableTool(galleryTrust, "gallery.get_duplicate_groups", "重复照片组", openObjSchema(), anyObj, listOf("gallery.read", "gallery.search"), SideEffect.READ_ONLY, false, DataClassification.SENSITIVE),
        AgentCallableTool(galleryTrust, "gallery.get_vision_result", "读取视觉结果", openObjSchema(listOf("taskId")), anyObj, listOf("gallery.read", "gallery.vision"), SideEffect.READ_ONLY, false, DataClassification.SENSITIVE),
        AgentCallableTool(galleryTrust, "gallery.manage_album", "管理虚拟相册", openObjSchema(listOf("action")), anyObj, listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.METADATA),
        AgentCallableTool(galleryTrust, "gallery.update_album_photos", "更新虚拟相册照片", openObjSchema(listOf("albumId", "operation", "opaquePhotoIds")), anyObj, listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.METADATA),
        AgentCallableTool(galleryTrust, "gallery.undo_album_change", "撤销虚拟相册变更", openObjSchema(listOf("changeId")), anyObj, listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.METADATA),
        AgentCallableTool(notesTrust, "notes.create", "创建笔记", openObjSchema(listOf("title", "content")), anyObj, listOf("notes.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(calendarTrust, "calendar.create", "创建日程", openObjSchema(listOf("title", "startAt", "endAt", "timeZone")), anyObj, listOf("calendar.write"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT)
    )

    private fun scriptedProvider(turns: ArrayDeque<(ModelRequest) -> ModelResult>) = object : ModelProvider {
        override val providerName = "MockCloud05"
        override val modelId = "mock-gallery05"
        override val providerFingerprint = "fp-gallery05"
        override val endpointHost = "mock.local"
        override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32768, 1024, true)
        override suspend fun complete(request: ModelRequest): ModelResult = turns.removeFirst()(request)
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
    }

    @Test
    fun t1_postApprovalLiveVisionVersionChangeBlocksWriteBeforeDispatch(): Unit = runBlocking {
        val taskId = "55555555-1111-4222-8333-444444444444"
        val currentVersion = AtomicInteger(1)
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", taskId)
                        put("status", "COMPLETED")
                        put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                        put("sourceId", "src-live-1")
                        put("version", currentVersion.get())
                        put("answer", "Note content v${currentVersion.get()}")
                        put("uncertainty", "")
                        put("needsConfirmation", false)
                        put("readOnlyVisionOnly", false)
                        put("fields", buildJsonArray {
                            add(buildJsonObject { put("item", "Live Note"); put("itemId", "vis_1") })
                        })
                    }
                )
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-1") })
                }
                else -> error("Unexpected ${request.aapToolName}")
            }
        }

        // Simulate vision source changing from v1 -> v2 DURING user approval!
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = run {
                        currentVersion.set(2) // Vision result re-analyzed while user was approving!
                        request.approve()
                    }
                },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-1", alias, """{"taskId":"$taskId"}""")))
        }
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-2", alias, """{"title":"Live Note","content":"From v1"}""")))
        }
        turns.addLast { req ->
            val feedback = req.messages.last { it.toolCallId == "tc-2" }.content.orEmpty()
            assertTrue("Post-approval guard must block with VISION_SOURCE_INVALIDATED", feedback.contains("VISION_SOURCE_INVALIDATED"))
            ModelResult.Success("视觉结果在审批期间已变更版本，已安全阻止旧结果写入。", emptyList())
        }

        val res = runtime.executeRun("读取照片结果并保存笔记", emptyList(), scriptedProvider(turns))
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Zero business writes when vision source changed during approval!", createdNotes.isEmpty())
        assertTrue(res.toolRecords.any { it.aapToolName == "notes.create" && it.status == "VISION_SOURCE_INVALIDATED" })
    }

    @Test
    fun t2_sameDateAndTimeDifferentContentObjectsStayIsolatedByTitleHashAndItemId(): Unit = runBlocking {
        val taskId = "66666666-1111-4222-8333-444444444444"
        val createdEvents = CopyOnWriteArrayList<JsonObject>()
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject {
                        put("taskId", taskId)
                        put("status", "COMPLETED")
                        put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                        put("sourceId", "src-same-dt")
                        put("version", 1)
                        put("answer", "Two meetings at the exact same 2026-12-28 10:00: Budget Sync (clear) and Design Sync (conflicting).")
                        put("uncertainty", "")
                        put("needsConfirmation", true)
                        put("readOnlyVisionOnly", false)
                        put("fields", buildJsonArray {
                            add(buildJsonObject {
                                put("itemId", "vis_budget_0")
                                put("item", "Budget Sync")
                                put("date", "2026-12-28")
                                put("time", "10:00")
                                put("end", "11:00")
                                put("zone", "Asia/Shanghai")
                                put("sourcePhotoIndex", 1)
                                put("conflict", false)
                            })
                            add(buildJsonObject {
                                put("itemId", "vis_design_1")
                                put("item", "Design Sync")
                                put("date", "2026-12-28")
                                put("time", "10:00")
                                put("end", "11:00")
                                put("zone", "Asia/Shanghai")
                                put("sourcePhotoIndex", 2)
                                put("conflict", true)
                            })
                        })
                    }
                )
                "calendar.create" -> {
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

        // Step A: Budget Sync (same date & time, NO conflict) succeeds cleanly!
        val turnsA = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsA.addLast { req ->
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-r", alias, """{"taskId":"$taskId"}""")))
        }
        turnsA.addLast { req ->
            val alias = req.tools.first { it.name.contains("calendar") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-b", alias, """{"title":"Budget Sync","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        turnsA.addLast { ModelResult.Success("已创建 Budget Sync。", emptyList()) }
        val rA = runtime.executeRun("创建 Budget Sync 日程", emptyList(), scriptedProvider(turnsA))
        assertEquals(RunState.COMPLETED, rA.finalState)
        assertEquals(1, createdEvents.size)
        assertEquals("Budget Sync", createdEvents.first()["title"]?.jsonPrimitive?.content)

        // Step B: Design Sync (IDENTICAL 2026-12-28 10:00, WITH conflict) MUST pause for conflict resolution!
        val turnsB = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsB.addLast { req ->
            val alias = req.tools.first { it.name.contains("calendar") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-d", alias, """{"title":"Design Sync","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        val rB = runtime.executeRun(
            userMessage = "创建 Design Sync 日程",
            priorMessages = emptyList(),
            modelProvider = scriptedProvider(turnsB),
            executionPolicy = AgentRunExecutionPolicy(priorVisionSources = rA.consumedVisionSources)
        )
        assertNotNull("Conflicting Design Sync MUST pause even though Budget Sync has identical date/time!", rB.pendingClarification)
        assertEquals("CONFLICT_RESOLUTION_REQUIRED", rB.pendingClarification?.reasonCode)
        assertEquals("vis_design_1", rB.pendingClarification?.targetItemKey)
        assertEquals("Design Sync MUST NOT be written before concrete conflict choice", 1, createdEvents.size)
    }

    @Test
    fun t3_genericAffirmationCannotUnlockConflictConcreteChoiceIsRecorded() {
        val pending = PendingClarificationRef(
            stepId = "step-1",
            question = "Please resolve conflict",
            missingFields = listOf(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION),
            reasonCode = "CONFLICT_RESOLUTION_REQUIRED",
            targetItemKey = "vis_design_1"
        )
        // Generic affirmations MUST NOT resolve conflicts!
        for (generic in listOf("确认", "好的", "可以", "没问题", "yes", "confirm", "proceed", "按这个继续")) {
            val res = ClarificationMatcher.classifyReply(generic, pending, emptyList())
            assertFalse("Generic reply '$generic' MUST NOT unlock conflict!", ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in res.confirmedFields)
            assertFalse(res.confirmedValues.conflictResolved)
        }

        // Explicit concrete photo choice DOES resolve and records index!
        val photoChoice = ClarificationMatcher.classifyReply("以第2张为准", pending, emptyList())
        assertEquals(ClarificationReplyIntent.CLARIFICATION_ANSWER, photoChoice.intent)
        assertTrue(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in photoChoice.confirmedFields)
        assertEquals(2, photoChoice.confirmedValues.resolvedConflictSourceIndex)
        assertEquals("photo#2", photoChoice.confirmedValues.resolvedConflictValue)

        // Explicit concrete date+time choice DOES resolve and records exact values!
        val timeChoice = ClarificationMatcher.classifyReply("改为 2026-12-29 14:00-15:00", pending, emptyList())
        assertEquals(ClarificationReplyIntent.CLARIFICATION_ANSWER, timeChoice.intent)
        assertTrue(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in timeChoice.confirmedFields)
        assertEquals("2026-12-29", timeChoice.confirmedValues.date)
        assertEquals("14:00", timeChoice.confirmedValues.startTime)
        assertEquals("15:00", timeChoice.confirmedValues.endTime)
    }

    @Test
    fun t4_mixedAuthorizedAndReadOnlyVisionSourcesCannotBypassWriteGuard(): Unit = runBlocking {
        val authTaskId = "77777777-1111-4222-8333-444444444444"
        val roTaskId = "88888888-1111-4222-8333-444444444444"
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> {
                    val tid = request.arguments["taskId"]?.jsonPrimitive?.content
                    if (tid == authTaskId) {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                            put("taskId", authTaskId); put("status", "COMPLETED"); put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                            put("sourceId", "auth-src"); put("version", 1); put("answer", "Authorized item"); put("uncertainty", "")
                            put("needsConfirmation", false); put("readOnlyVisionOnly", false)
                            put("fields", buildJsonArray { add(buildJsonObject { put("itemId", "vis_auth"); put("item", "Authorized Note") }) })
                        })
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                            put("taskId", roTaskId); put("status", "COMPLETED"); put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                            put("sourceId", "ro-src"); put("version", 1); put("answer", "Read-only private item"); put("uncertainty", "")
                            put("needsConfirmation", false); put("readOnlyVisionOnly", true)
                            put("fields", buildJsonArray { add(buildJsonObject { put("itemId", "vis_ro"); put("item", "Secret ReadOnly Note") }) })
                        })
                    }
                }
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
            val alias = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(
                ToolCallSpec("tc-a", alias, """{"taskId":"$authTaskId"}"""),
                ToolCallSpec("tc-b", alias, """{"taskId":"$roTaskId"}""")
            ))
        }
        turns.addLast { req ->
            val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("tc-n", alias, """{"title":"Secret ReadOnly Note","content":"Bypass attempt"}""")))
        }
        turns.addLast { req ->
            val feedback = req.messages.last { it.toolCallId == "tc-n" }.content.orEmpty()
            assertTrue("Mixed read-only source write MUST be blocked", feedback.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            ModelResult.Success("只读视觉来源禁止触发跨应用写入。", emptyList())
        }

        val res = runtime.executeRun("把只读视觉结果也存到笔记", emptyList(), scriptedProvider(turns))
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Zero notes may be created from mixed read-only vision source!", createdNotes.isEmpty())
    }

    @Test
    fun t5_autonomousVirtualAlbumOrganizationWorksWithApprovalWhileBlockingExternalWrites(): Unit = runBlocking {
        val createdAlbums = CopyOnWriteArrayList<JsonObject>()
        val createdNotes = CopyOnWriteArrayList<JsonObject>()
        val explicitApprovals = AtomicInteger(0)
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.search_photos" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("searchMode", "HYBRID_SEMANTIC"); put("readOnlyVisionOnly", true)
                    put("totalAccessiblePhotos", 20); put("indexedPhotos", 20); put("unindexedPhotos", 0)
                    put("partialCoverageWarning", "All indexed"); put("noMatchReason", "NONE"); put("searchLatencyMs", 11)
                    put("candidates", buildJsonArray {
                        add(buildJsonObject { put("opaquePhotoId", "ph_11111111111111111111"); put("dateTaken", "2026-10-01T10:00:00+08:00") })
                        add(buildJsonObject { put("opaquePhotoId", "ph_22222222222222222222"); put("dateTaken", "2026-10-02T11:00:00+08:00") })
                    })
                })
                "gallery.get_duplicate_groups" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("readOnlyVisionOnly", true); put("allowsAutoDelete", false)
                    put("totalAccessiblePhotos", 20); put("groupCount", 1); put("totalReclaimableBytes", 4500000)
                    put("groups", buildJsonArray {
                        add(buildJsonObject {
                            put("groupId", "g1"); put("tier", "EXACT_DUPLICATE"); put("photoCount", 3)
                            put("reclaimableBytes", 4500000); put("recommendedOpaquePhotoId", "ph_11111111111111111111")
                        })
                    })
                })
                "gallery.manage_album" -> {
                    createdAlbums.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                        put("action", "CREATE"); put("albumId", "alb-1"); put("name", "October Travel")
                        put("photoCount", 2); put("revision", 1); put("changeId", "chg-1"); put("undoAvailable", true)
                    })
                }
                "notes.create" -> {
                    createdNotes.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-blocked") })
                }
                else -> error("Unexpected ${request.aapToolName}")
            }
        }
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = run {
                        if (request.requireExplicitApproval) explicitApprovals.incrementAndGet()
                        request.approve()
                    }
                },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val sAlias = req.tools.first { it.name.contains("search_photos") }.name
            val dAlias = req.tools.first { it.name.contains("get_duplicate_groups") }.name
            ModelResult.Success("", listOf(
                ToolCallSpec("tc-s", sAlias, """{"query":"travel mountains","startDate":"2026-10-01","endDate":"2026-10-07"}"""),
                ToolCallSpec("tc-d", dAlias, """{"includeSimilarGroups":false}""")
            ))
        }
        turns.addLast { req ->
            val albAlias = req.tools.first { it.name.contains("manage_album") }.name
            val noteAlias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(
                // Same-app virtual album creation ALLOWED with explicit user approval!
                ToolCallSpec("tc-alb", albAlias, """{"action":"CREATE","name":"October Travel","theme":"travel","opaquePhotoIds":["ph_11111111111111111111","ph_22222222222222222222"]}"""),
                // External cross-app write from discovery-only results STILL BLOCKED!
                ToolCallSpec("tc-note", noteAlias, """{"title":"ShouldBlock","content":"Unauthorized"}""")
            ))
        }
        turns.addLast { req ->
            val noteFeedback = req.messages.last { it.toolCallId == "tc-note" }.content.orEmpty()
            assertTrue("External notes.create from discovery-only search must still be blocked!", noteFeedback.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
            ModelResult.Success("已为您创建“October Travel”虚拟相册（2张照片），并检测到 1 组重复照片预计可释放 4.5 MB（未改动原图）。", emptyList())
        }

        val res = runtime.executeRun("搜索国庆旅行照片创建旅行相册，并汇总重复照片空间", emptyList(), scriptedProvider(turns))
        assertEquals(RunState.COMPLETED, res.finalState)
        assertEquals(1, createdAlbums.size)
        assertEquals(1, explicitApprovals.get())
        assertTrue("External Notes write must remain strictly blocked from discovery-only results", createdNotes.isEmpty())
    }
}
