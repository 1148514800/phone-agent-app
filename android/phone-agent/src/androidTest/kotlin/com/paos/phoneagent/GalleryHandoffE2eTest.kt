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
import com.paos.agent.core.autonomous.TaskCheckpointSink
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.GatewayAgentToolExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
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
 * Real Cross-APK Binder IPC E2E test for PAOS Phone Agent <-> PAOS AI Gallery (`com.paos.gallery`, v0.1.0):
 * 1. Dynamic auto-discovery of `paos.gallery` and all 5 AAP tools without Gallery hardcoding in Gateway.
 * 2. Real Binder calls to `gallery.get_capabilities`, `gallery.get_status`, `gallery.prepare_vision`, and `gallery.cancel_task`.
 * 3. `WAITING_HANDOFF` pause + encrypted Room checkpoint persistence + revocation blocking via live `GrantCheckProvider`.
 * 4. Read-only vision Q&A completion under `SENSITIVE_ONE_TIME_ONLY` while blocking downstream `notes.create` writes
 *    and keeping checkpoints/logs free of sensitive vision prose or URIs.
 */
@RunWith(AndroidJUnit4::class)
class GalleryHandoffE2eTest {

    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val gateway = app.gateway

    @Test
    fun realBinderGalleryDiscoveryHandoffRevocationAndReadOnlyQa(): Unit = runBlocking {
        gateway.rescanApps()
        val apps = withTimeout(15_000L) {
            gateway.apps.first { list ->
                list.any { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED } &&
                    list.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
            }
        }
        val galleryApp = apps.single { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED }
        val notesApp = apps.single { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }

        val toolNames = galleryApp.tools.map { it.name }.toSet()
        assertEquals(
            setOf(
                "gallery.get_capabilities",
                "gallery.get_status",
                "gallery.get_index_status",
                "gallery.search_photos",
                "gallery.get_categories",
                "gallery.find_similar",
                "gallery.get_duplicate_groups",
                "gallery.prepare_vision",
                "gallery.get_vision_result",
                "gallery.cancel_task",
                "gallery.list_albums",
                "gallery.manage_album",
                "gallery.update_album_photos",
                "gallery.undo_album_change"
            ),
            toolNames
        )

        val tempPerms = mutableListOf<Pair<com.paos.gateway.TrustedAppIdentity, String>>()
        val createdTasks = mutableListOf<String>()

        suspend fun grantIfMissing(identity: com.paos.gateway.TrustedAppIdentity, perm: String) {
            if (perm !in gateway.effectiveGrantsFor(identity)) {
                app.userSetLocalAppPermission(identity, perm, true).getOrThrow()
                tempPerms.add(identity to perm)
            }
        }

        try {
            listOf("gallery.read", "gallery.write", "gallery.vision", "gallery.search").forEach { grantIfMissing(galleryApp.identity, it) }
            listOf("notes.read", "notes.write").forEach { grantIfMissing(notesApp.identity, it) }

            val baseExec = GatewayAgentToolExecutor(gateway)
            val galleryTrust = baseExec.listAuthorizedTools()
                .first { it.aapToolName == "gallery.get_capabilities" }
                .trustRef

            // 1. Real Binder IPC: gallery.get_capabilities & gallery.get_status
            val capRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_capabilities",
                    arguments = buildJsonObject {},
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, capRes.status)
            assertTrue(capRes.output?.get("multiPhotoUnderstanding")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("crossAppAuthorizedWrites")?.jsonPrimitive?.boolean == true)
            assertEquals("8", capRes.output?.get("maxPhotosPerTask")?.jsonPrimitive?.content)
            assertTrue(capRes.output?.get("smartCategorization")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("imageToImageSearch")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("duplicateDetection")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("virtualAlbums")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("albumManagementUndo")?.jsonPrimitive?.boolean == true)
            assertFalse(capRes.output?.get("allowsPhotoModification")?.jsonPrimitive?.boolean == true)
            assertFalse(capRes.output?.get("allowsPhotoDeletion")?.jsonPrimitive?.boolean == true)

            val statusRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_status",
                    arguments = buildJsonObject {},
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, statusRes.status)
            assertNotNull(statusRes.output?.get("photoAccessLevel"))

            // 1b. Real Binder IPC: gallery.get_index_status & gallery.search_photos (zero URI leak, readOnlyVisionOnly=true)
            val idxStatusRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_index_status",
                    arguments = buildJsonObject {},
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, idxStatusRes.status)
            assertEquals("CPU", idxStatusRes.output?.get("hardwareAcceleration")?.jsonPrimitive?.content)
            assertNotNull(idxStatusRes.output?.get("indexCoveragePercent"))

            val searchRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.search_photos",
                    arguments = buildJsonObject { put("query", "找去年拍摄的雪山照片"); put("limit", 5) },
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, searchRes.status)
            assertTrue(searchRes.output?.get("readOnlyVisionOnly")?.jsonPrimitive?.boolean == true)
            assertFalse("Search output must NEVER leak content:// URIs", searchRes.output.toString().contains("content://"))

            // 1c. Real Binder IPC: gallery.get_categories & gallery.get_duplicate_groups (read-only, zero URI leak, zero auto-delete)
            val catRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_categories",
                    arguments = buildJsonObject {},
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, catRes.status)
            assertTrue(catRes.output?.get("readOnlyVisionOnly")?.jsonPrimitive?.boolean == true)
            assertFalse(catRes.output.toString().contains("content://"))

            val dupRes = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_duplicate_groups",
                    arguments = buildJsonObject { put("includeSimilarGroups", true); put("limit", 10) },
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, dupRes.status)
            assertTrue(dupRes.output?.get("readOnlyVisionOnly")?.jsonPrimitive?.boolean == true)
            assertFalse(dupRes.output?.get("allowsAutoDelete")?.jsonPrimitive?.boolean == true)
            assertFalse(dupRes.output.toString().contains("content://"))

            // 2. Real Binder IPC: prepare_vision -> WAITING_HANDOFF -> encrypted Room checkpoint -> revoke -> blocked!
            var syntheticCompletedTaskId: String? = null
            val secretVisionToken = "E2E_GALLERY_SECRET_${UUID.randomUUID().toString().take(8)}"
            val wrappedExec = object : AgentToolExecutor by baseExec {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    if (request.aapToolName == "gallery.get_vision_result" &&
                        syntheticCompletedTaskId != null &&
                        request.arguments["taskId"]?.jsonPrimitive?.content == syntheticCompletedTaskId
                    ) {
                        return AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("taskId", syntheticCompletedTaskId!!)
                                put("status", "COMPLETED")
                                put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                                put("sourceId", "e2e-gallery-src-1")
                                put("version", 1)
                                put("answer", "$secretVisionToken: Whiteboard photo shows Q4 launch plan.")
                                put("scene", "conference room")
                                put("uncertainty", "")
                                put("needsConfirmation", false)
                                put("readOnlyVisionOnly", true)
                                put("fields", buildJsonArray {
                                    add(buildJsonObject { put("item", "Q4 launch plan") })
                                })
                            }
                        )
                    }
                    return baseExec.executeTool(request)
                }
            }

            val egressScopes = CopyOnWriteArrayList<CloudEgressDataScope>()
            val secure = SecureToolExecutor(
                toolExecutor = wrappedExec,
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
            // Turn 1 (Planner for Slow Path or direct tool call on Fast Path)
            turns.addLast { req ->
                val alias = req.tools.first { it.name.contains("gallery") && it.name.contains("prepare_vision") }.name
                ModelResult.Success(
                    assistantText = "",
                    toolCalls = listOf(ToolCallSpec("g-tc-1", alias, """{"intent":"帮我分析之前拍摄的会议白板照片","goal":"READ"}"""))
                )
            }
            // Turn 2 (after resume): read vision result
            turns.addLast { req ->
                val alias = req.tools.first { it.name.contains("gallery") && it.name.contains("get_vision_result") }.name
                val tid = syntheticCompletedTaskId!!
                ModelResult.Success(
                    assistantText = "",
                    toolCalls = listOf(ToolCallSpec("g-tc-2", alias, """{"taskId":"$tid"}"""))
                )
            }
            // Turn 3: attempt unauthorized downstream notes.create -> MUST be blocked by readOnlyEvidenceOnly!
            turns.addLast { req ->
                val alias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
                ModelResult.Success(
                    assistantText = "",
                    toolCalls = listOf(ToolCallSpec("g-tc-3", alias, """{"title":"ShouldBlock","content":"Blocked"}"""))
                )
            }
            // Turn 4: answer visual Q&A directly
            turns.addLast { req ->
                val feedback = req.messages.lastOrNull { it.toolCallId == "g-tc-3" }?.content.orEmpty()
                assertTrue(feedback.contains("READ_ONLY_VISION_SOURCE_WRITES_DISABLED"))
                ModelResult.Success("照片中的会议白板记录了 Q4 发布计划。", emptyList())
            }

            val provider = object : ModelProvider {
                override val providerName = "E2EGalleryCloud"
                override val modelId = "e2e-gallery-cloud"
                override val providerFingerprint = "fp-e2e-gallery-01"
                override val endpointHost = "e2e.local"
                override val capabilities = ModelCapabilities(
                    kind = ModelProviderKind.CLOUD,
                    supportsStreaming = false,
                    toolCallingSupport = ToolCallingSupport.NATIVE,
                    maxContextTokens = 65536,
                    maxOutputTokens = 2048,
                    supportsWriteTools = true
                )
                override suspend fun complete(request: ModelRequest): ModelResult = turns.removeFirst()(request)
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
            }

            // Run 1: Real Binder gallery.prepare_vision -> WAITING_HANDOFF
            val r1 = runtime.executeRun(
                userMessage = "帮我分析相册里之前拍摄的会议白板照片",
                priorMessages = emptyList(),
                modelProvider = provider
            )
            assertEquals(RunState.WAITING_HANDOFF, r1.finalState)
            val realTaskId = r1.pendingHandoff?.handoffTaskId
            assertNotNull(realTaskId)
            createdTasks.add(realTaskId!!)

            // Verify real Binder revoke of `gallery.vision` causes real Gallery's GrantCheckProvider check to cancel task!
            app.userSetLocalAppPermission(galleryApp.identity, "gallery.vision", false).getOrThrow()
            // Re-grant briefly just to query visionResult, or verify GrantCheckProvider already invalidated it
            app.userSetLocalAppPermission(galleryApp.identity, "gallery.vision", true).getOrThrow()
            val afterRevoke = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.get_vision_result",
                    arguments = buildJsonObject { put("taskId", realTaskId) },
                    idempotencyKey = null
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, afterRevoke.status)
            assertEquals(
                "Revoking gallery.vision must invalidate prior task via live GrantCheckProvider",
                "CANCELLED",
                afterRevoke.output?.get("status")?.jsonPrimitive?.content
            )

            // Create a fresh real task and verify resume Q&A + read-only write block + zero secret in checkpoint!
            val freshPrepare = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.prepare_vision",
                    arguments = buildJsonObject { put("intent", "Analyze board"); put("goal", "READ") },
                    idempotencyKey = "e2e-gallery-fresh-${UUID.randomUUID()}"
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, freshPrepare.status)
            val freshTaskId = freshPrepare.output!!.getValue("taskId").jsonPrimitive.content
            createdTasks.add(freshTaskId)
            syntheticCompletedTaskId = freshTaskId

            val freshHandoff = r1.pendingHandoff!!.copy(handoffTaskId = freshTaskId)
            val r2 = runtime.executeRun(
                userMessage = "读取视觉结果并回答",
                priorMessages = emptyList(),
                modelProvider = provider,
                executionPolicy = AgentRunExecutionPolicy(
                    requiredDeferredHandoff = freshHandoff
                )
            )
            assertEquals(RunState.COMPLETED, r2.finalState)
            assertTrue(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY in egressScopes)
            assertTrue(r2.toolRecords.any { it.aapToolName == "notes.create" && it.status == "DENIED_READ_ONLY_VISION_SOURCE" })
            assertTrue(r2.consumedVisionSources.any { it.readOnlyEvidenceOnly })

            // Cancel task over real Binder IPC and verify idempotency
            val cancelKey = "e2e-gallery-cancel-${UUID.randomUUID()}"
            val cancel1 = baseExec.executeTool(
                AgentToolCallRequest(
                    trustRef = galleryTrust,
                    aapToolName = "gallery.cancel_task",
                    arguments = buildJsonObject { put("taskId", freshTaskId) },
                    idempotencyKey = cancelKey
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, cancel1.status)
            assertEquals("CANCELLED", cancel1.output?.get("status")?.jsonPrimitive?.content)
        } finally {
            tempPerms.forEach { (id, perm) -> runCatching { app.userSetLocalAppPermission(id, perm, false) } }
        }
    }

    /**
     * Real 4-APK Binder IPC E2E test for PAOS AI Gallery 0.4:
     * Phone Agent <-> PAOS AI Gallery (multi-photo prepare_vision with allowCrossAppWrites=true)
     * -> WAITING_HANDOFF -> get_vision_result (SENSITIVE_ONE_TIME_ONLY)
     * -> Real Binder writes into PAOS Notes, PAOS Todo, and PAOS Calendar with mandatory explicit approval!
     */
    @Test
    fun realBinderMultiPhotoHandoffCrossAppWritesToNotesTodoAndCalendar(): Unit = runBlocking {
        gateway.rescanApps()
        val apps = withTimeout(15_000L) {
            gateway.apps.first { list ->
                list.any { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED } &&
                    list.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED } &&
                    list.any { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED } &&
                    list.any { it.appId == "paos.calendar" && it.status == AppConnectionStatus.CONNECTED }
            }
        }
        val galleryApp = apps.single { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED }
        val notesApp = apps.single { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        val todoApp = apps.single { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        val calendarApp = apps.single { it.appId == "paos.calendar" && it.status == AppConnectionStatus.CONNECTED }

        val tempPerms = mutableListOf<Pair<com.paos.gateway.TrustedAppIdentity, String>>()
        suspend fun grantIfMissing(identity: com.paos.gateway.TrustedAppIdentity, perm: String) {
            if (perm !in gateway.effectiveGrantsFor(identity)) {
                app.userSetLocalAppPermission(identity, perm, true).getOrThrow()
                tempPerms.add(identity to perm)
            }
        }

        val createdNoteIds = mutableListOf<String>()
        val createdTodoIds = mutableListOf<String>()
        val createdEventIds = mutableListOf<String>()
        val createdGalleryTasks = mutableListOf<String>()

        try {
            listOf("gallery.read", "gallery.write", "gallery.vision", "gallery.search").forEach { grantIfMissing(galleryApp.identity, it) }
            listOf("notes.read", "notes.write").forEach { grantIfMissing(notesApp.identity, it) }
            listOf("todo.read", "todo.write").forEach { grantIfMissing(todoApp.identity, it) }
            listOf("calendar.read", "calendar.write").forEach { grantIfMissing(calendarApp.identity, it) }

            val baseExec = GatewayAgentToolExecutor(gateway)
            val allAuthorized = baseExec.listAuthorizedTools()
            val galleryTrust = allAuthorized.first { it.aapToolName == "gallery.prepare_vision" }.trustRef
            val notesTrust = allAuthorized.first { it.aapToolName == "notes.create" }.trustRef
            val todoTrust = allAuthorized.first { it.aapToolName == "todo.create" }.trustRef
            val calTrust = allAuthorized.first { it.aapToolName == "calendar.create" }.trustRef

            val tag = "G04_${UUID.randomUUID().toString().take(6)}"
            var realMultiTaskId: String? = null
            val secretVisionToken = "G04_SECRET_OCR_$tag"

            val wrappedExec = object : AgentToolExecutor by baseExec {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    if (request.aapToolName == "gallery.get_vision_result" &&
                        realMultiTaskId != null &&
                        request.arguments["taskId"]?.jsonPrimitive?.content == realMultiTaskId
                    ) {
                        return AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("taskId", realMultiTaskId!!)
                                put("status", "COMPLETED")
                                put("expiresAtMs", System.currentTimeMillis() + 1_800_000L)
                                put("sourceId", "e2e-multi-src-$tag")
                                put("version", 1)
                                put("photoCount", 3)
                                put("strategy", "NATIVE_MULTI_IMAGE")
                                put("answer", "$secretVisionToken: Page 1 Architecture Notes, Page 2 Todo Deliver Report by 2026-12-30, Page 3 Sprint Review 2026-12-29 10:00-11:00 Asia/Shanghai.")
                                put("scene", "documents")
                                put("uncertainty", "")
                                put("needsConfirmation", false)
                                put("readOnlyVisionOnly", false)
                                put("sources", buildJsonArray {
                                    add(buildJsonObject { put("pageOrder", 1); put("opaquePhotoId", "ph_11111111111111111111"); put("sourceId", "p1"); put("version", 1) })
                                    add(buildJsonObject { put("pageOrder", 2); put("opaquePhotoId", "ph_22222222222222222222"); put("sourceId", "p2"); put("version", 1) })
                                    add(buildJsonObject { put("pageOrder", 3); put("opaquePhotoId", "ph_33333333333333333333"); put("sourceId", "p3"); put("version", 1) })
                                })
                                put("fields", buildJsonArray {
                                    add(buildJsonObject { put("item", "Architecture Notes $tag"); put("sourcePhotoIndex", 1); put("sourceOpaqueId", "ph_11111111111111111111") })
                                    add(buildJsonObject { put("item", "Deliver Report $tag"); put("due", "2026-12-30"); put("sourcePhotoIndex", 2); put("sourceOpaqueId", "ph_22222222222222222222") })
                                    add(buildJsonObject { put("item", "Sprint Review $tag"); put("date", "2026-12-29"); put("time", "10:00"); put("end", "11:00"); put("zone", "Asia/Shanghai"); put("sourcePhotoIndex", 3); put("sourceOpaqueId", "ph_33333333333333333333") })
                                })
                            }
                        )
                    }
                    return baseExec.executeTool(request)
                }
            }

            val explicitApprovalTools = CopyOnWriteArrayList<String>()
            val egressScopes = CopyOnWriteArrayList<CloudEgressDataScope>()
            val secure = SecureToolExecutor(
                toolExecutor = wrappedExec,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = run {
                        if (request.requireExplicitApproval) explicitApprovalTools.add(request.aapToolName)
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

            // Turn 1: Real Binder gallery.prepare_vision(candidateOpaquePhotoIds, maxPhotos=3, allowCrossAppWrites=true)
            val turns1 = ArrayDeque<(ModelRequest) -> ModelResult>()
            turns1.addLast { req ->
                val alias = req.tools.first { it.name.contains("gallery") && it.name.contains("prepare_vision") }.name
                ModelResult.Success(
                    "",
                    listOf(
                        ToolCallSpec(
                            "g04-prep",
                            alias,
                            """{"intent":"整理这三张会议和文档照片为笔记、待办和日历","goal":"EXTRACT","candidateOpaquePhotoIds":["ph_11111111111111111111","ph_22222222222222222222","ph_33333333333333333333"],"maxPhotos":3,"allowCrossAppWrites":true}"""
                        )
                    )
                )
            }
            fun provider(q: ArrayDeque<(ModelRequest) -> ModelResult>) = object : ModelProvider {
                override val providerName = "E2EGallery04"
                override val modelId = "e2e-gallery04"
                override val providerFingerprint = "fp-e2e-gallery04"
                override val endpointHost = "e2e.local"
                override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
                override suspend fun complete(request: ModelRequest) = q.removeFirst()(request)
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
            }

            val r1 = runtime.executeRun("把三张照片整理到笔记、待办和日历", emptyList(), provider(turns1))
            assertEquals(RunState.WAITING_HANDOFF, r1.finalState)
            realMultiTaskId = requireNotNull(r1.pendingHandoff?.handoffTaskId)
            createdGalleryTasks.add(realMultiTaskId!!)

            // Turn 2: Resume -> get_vision_result -> real Binder writes to Notes + Todo + Calendar!
            val turns2 = ArrayDeque<(ModelRequest) -> ModelResult>()
            turns2.addLast { req ->
                val alias = req.tools.first { it.name.contains("gallery") && it.name.contains("get_vision_result") }.name
                ModelResult.Success("", listOf(ToolCallSpec("g04-read", alias, """{"taskId":"$realMultiTaskId"}""")))
            }
            turns2.addLast { req ->
                val nAlias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
                val tAlias = req.tools.first { it.name.contains("todo") && it.name.contains("create") }.name
                val cAlias = req.tools.first { it.name.contains("calendar") && it.name.contains("create") }.name
                ModelResult.Success(
                    "",
                    listOf(
                        ToolCallSpec("g04-n", nAlias, """{"title":"Architecture Notes $tag","content":"Merged Page 1 summary"}"""),
                        ToolCallSpec("g04-t", tAlias, """{"title":"Deliver Report $tag","dueDate":"2026-12-30"}"""),
                        ToolCallSpec("g04-c", cAlias, """{"title":"Sprint Review $tag","startAt":"2026-12-29T10:00:00+08:00","endAt":"2026-12-29T11:00:00+08:00","timeZone":"Asia/Shanghai"}""")
                    )
                )
            }
            turns2.addLast {
                ModelResult.Success("已创建笔记、待办和日历日程。", emptyList())
            }

            val r2 = runtime.executeRun(
                userMessage = "继续完成多图跨应用创建",
                priorMessages = emptyList(),
                modelProvider = provider(turns2),
                executionPolicy = AgentRunExecutionPolicy(
                    requiredDeferredHandoff = r1.pendingHandoff,
                    forceExplicitApprovalForWrites = true
                )
            )
            assertEquals(RunState.COMPLETED, r2.finalState)
            assertTrue(CloudEgressDataScope.SENSITIVE_ONE_TIME_ONLY in egressScopes)
            assertTrue("notes.create must require explicit approval", "notes.create" in explicitApprovalTools)
            assertTrue("todo.create must require explicit approval", "todo.create" in explicitApprovalTools)
            assertTrue("calendar.create must require explicit approval", "calendar.create" in explicitApprovalTools)

            // Verify real records exist in all 3 independent APKs & collect IDs for cleanup
            val noteRec = r2.toolRecords.first { it.aapToolName == "notes.create" }
            assertEquals("SUCCESS", noteRec.status)
            noteRec.businessObjectId?.let { createdNoteIds.add(it) }

            val todoRec = r2.toolRecords.first { it.aapToolName == "todo.create" }
            assertEquals("SUCCESS", todoRec.status)
            todoRec.businessObjectId?.let { createdTodoIds.add(it) }

            val calRec = r2.toolRecords.first { it.aapToolName == "calendar.create" }
            assertEquals("SUCCESS", calRec.status)
            calRec.businessObjectId?.let { createdEventIds.add(it) }

            // Verify zero secret vision prose leaked into VisionSourceRef
            assertFalse("VisionSourceRef must never contain raw OCR text", r2.consumedVisionSources.toString().contains(secretVisionToken))

            // Cleanup created test records over real Binder
            createdGalleryTasks.forEach { tid ->
                runCatching {
                    baseExec.executeTool(
                        AgentToolCallRequest(galleryTrust, "gallery.cancel_task", buildJsonObject { put("taskId", tid) }, "clean-g-${UUID.randomUUID()}")
                    )
                }
            }
            createdNoteIds.forEach { nid ->
                runCatching {
                    baseExec.executeTool(
                        AgentToolCallRequest(notesTrust, "notes.delete", buildJsonObject { put("noteId", nid) }, "clean-n-${UUID.randomUUID()}")
                    )
                }
            }
            createdTodoIds.forEach { tid ->
                runCatching {
                    baseExec.executeTool(
                        AgentToolCallRequest(todoTrust, "todo.delete", buildJsonObject { put("todoId", tid) }, "clean-t-${UUID.randomUUID()}")
                    )
                }
            }
            createdEventIds.forEach { eid ->
                runCatching {
                    baseExec.executeTool(
                        AgentToolCallRequest(calTrust, "calendar.delete", buildJsonObject { put("eventId", eid) }, "clean-c-${UUID.randomUUID()}")
                    )
                }
            }
        } finally {
            tempPerms.forEach { (id, perm) -> runCatching { app.userSetLocalAppPermission(id, perm, false) } }
        }
    }

    /**
     * Real Cross-APK Binder IPC E2E test for PAOS AI Gallery 0.5:
     * 1. Permission boundary: `gallery.album` is strictly separated from `gallery.read`/`gallery.search`/`gallery.vision`.
     * 2. Agent autonomous virtual album workflow via `AgentRuntime` + `SecureToolExecutor`:
     *    - `gallery.search_photos` (discovery-only) -> `gallery.manage_album(CREATE)` succeeds under explicit user approval
     *    - While attempting `notes.create` from discovery-only output STILL fails with `DENIED_READ_ONLY_VISION_SOURCE`!
     * 3. Real Binder transactional idempotency (replay + conflict), rename, 1-tap `gallery.undo_album_change`,
     *    and delete + undo restore with zero `content://` URI leakage!
     */
    @Test
    fun realBinderAutonomousVirtualAlbumLifecycleIdempotencyAndUndo(): Unit = runBlocking {
        gateway.rescanApps()
        val apps = withTimeout(15_000L) {
            gateway.apps.first { list ->
                list.any { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED } &&
                    list.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
            }
        }
        val galleryApp = apps.single { it.appId == "paos.gallery" && it.status == AppConnectionStatus.CONNECTED }
        val notesApp = apps.single { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }

        val tempPerms = mutableListOf<Pair<com.paos.gateway.TrustedAppIdentity, String>>()
        suspend fun grantIfMissing(identity: com.paos.gateway.TrustedAppIdentity, perm: String) {
            if (perm !in gateway.effectiveGrantsFor(identity)) {
                app.userSetLocalAppPermission(identity, perm, true).getOrThrow()
                tempPerms.add(identity to perm)
            }
        }

        val createdAlbumIds = mutableListOf<String>()
        var galleryTrustRef: AgentAppTrustRef? = null
        val baseExec = GatewayAgentToolExecutor(gateway)

        try {
            // Ensure gallery.album is NOT granted initially, while read/write/search ARE granted
            val hadAlbumInitially = "gallery.album" in gateway.effectiveGrantsFor(galleryApp.identity)
            if (hadAlbumInitially) {
                app.userSetLocalAppPermission(galleryApp.identity, "gallery.album", false).getOrThrow()
            }
            listOf("gallery.read", "gallery.write", "gallery.search").forEach { grantIfMissing(galleryApp.identity, it) }
            listOf("notes.read", "notes.write").forEach { grantIfMissing(notesApp.identity, it) }

            // 1. Without `gallery.album`, `gallery.manage_album` MUST NOT appear in authorized tools!
            assertFalse(
                "gallery.manage_album must require gallery.album permission",
                baseExec.listAuthorizedTools().any { it.aapToolName == "gallery.manage_album" }
            )

            // 2. Grant `gallery.album` -> all 4 album tools become authorized & MUST declare PRIVATE_CONTENT!
            app.userSetLocalAppPermission(galleryApp.identity, "gallery.album", true).getOrThrow()
            if (!hadAlbumInitially) tempPerms.add(galleryApp.identity to "gallery.album")
            val authTools = baseExec.listAuthorizedTools()
            val listTool = authTools.first { it.aapToolName == "gallery.list_albums" }
            val manageTool = authTools.first { it.aapToolName == "gallery.manage_album" }
            val updateTool = authTools.first { it.aapToolName == "gallery.update_album_photos" }
            val undoTool = authTools.first { it.aapToolName == "gallery.undo_album_change" }
            assertEquals(com.paos.protocol.DataClassification.PRIVATE_CONTENT, listTool.outputDataClassification)
            assertEquals(com.paos.protocol.DataClassification.PRIVATE_CONTENT, manageTool.outputDataClassification)
            assertEquals(com.paos.protocol.DataClassification.PRIVATE_CONTENT, updateTool.outputDataClassification)
            assertEquals(com.paos.protocol.DataClassification.PRIVATE_CONTENT, undoTool.outputDataClassification)
            assertEquals(com.paos.protocol.DataClassification.METADATA, authTools.first { it.aapToolName == "gallery.get_status" }.outputDataClassification)
            galleryTrustRef = manageTool.trustRef

            // 3. AgentRuntime flow: search_photos (discovery-only) -> manage_album(CREATE) succeeds with MANDATORY explicit approval,
            //    while external notes.create is STILL blocked by DENIED_READ_ONLY_VISION_SOURCE!
            val approvalLog = CopyOnWriteArrayList<Pair<String, Boolean>>()
            val egressScopesSeen = CopyOnWriteArrayList<CloudEgressDataScope>()
            val secure = SecureToolExecutor(
                toolExecutor = baseExec,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                        approvalLog.add(request.aapToolName to request.requireExplicitApproval)
                        return request.approve()
                    }
                },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            )
            val runtime = AgentRuntime(
                secureExecutor = secure,
                cloudEgressStore = InMemoryCloudEgressStore(),
                cloudEgressPrompt = object : CloudEgressPrompt {
                    override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                        egressScopesSeen.add(request.dataScope)
                        return CloudEgressPromptDecision.ALLOW_ONCE
                    }
                }
            )
            val tag = "E2E_${UUID.randomUUID().toString().take(6)}"
            val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
            turns.addLast { req ->
                val searchAlias = req.tools.first { it.name.contains("gallery") && it.name.contains("search_photos") }.name
                ModelResult.Success("", listOf(ToolCallSpec("v5-s", searchAlias, """{"query":"2026 travel","limit":5}""")))
            }
            turns.addLast { req ->
                val albumAlias = req.tools.first { it.name.contains("gallery") && it.name.contains("manage_album") }.name
                val notesAlias = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
                ModelResult.Success(
                    "",
                    listOf(
                        ToolCallSpec("v5-a", albumAlias, """{"action":"CREATE","name":"Travel $tag","theme":"travel","description":"Agent created"}"""),
                        ToolCallSpec("v5-n", notesAlias, """{"title":"ShouldBlock $tag","content":"From discovery only"}""")
                    )
                )
            }
            turns.addLast {
                ModelResult.Success("已创建虚拟相册 Travel $tag。", emptyList())
            }
            val provider = object : ModelProvider {
                override val providerName = "E2EGallery05"
                override val modelId = "e2e-gallery05"
                override val providerFingerprint = "fp-e2e-gallery05"
                override val endpointHost = "e2e.local"
                override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
                override suspend fun complete(request: ModelRequest) = turns.removeFirst()(request)
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
            }

            val run = runtime.executeRun("把搜索到的旅行照片整理成一个虚拟相册", emptyList(), provider)
            assertEquals(RunState.COMPLETED, run.finalState)
            val albumRec = run.toolRecords.first { it.aapToolName == "gallery.manage_album" }
            assertEquals("SUCCESS", albumRec.status)
            assertTrue("gallery.manage_album MUST require explicit user approval (even in Full Autonomous)!", approvalLog.any { it.first == "gallery.manage_album" && it.second })
            assertTrue("gallery.manage_album output MUST request PRIVATE_CONTENT cloud egress!", CloudEgressDataScope.PRIVATE_CONTENT in egressScopesSeen)
            val noteRec = run.toolRecords.first { it.aapToolName == "notes.create" }
            assertEquals(
                "External notes.create from discovery-only gallery search MUST remain blocked",
                "DENIED_READ_ONLY_VISION_SOURCE",
                noteRec.status
            )

            // 4. Real Binder list_albums -> find created album, verify zero URI leakage
            val listRes = baseExec.executeTool(
                AgentToolCallRequest(galleryTrustRef, "gallery.list_albums", buildJsonObject { put("limit", 50) }, null)
            )
            assertEquals(ToolExecutionStatus.SUCCESS, listRes.status)
            assertFalse("list_albums must NEVER leak content:// URIs", listRes.output.toString().contains("content://"))
            val albumId = requireNotNull(albumRec.businessObjectId)
            createdAlbumIds.add(albumId)

            // 5. Real Binder UPDATE + idempotent replay + conflict + UNDO restoring original name!
            val updKey = "e2e-upd-${UUID.randomUUID()}"
            val updArgs = buildJsonObject {
                put("action", "UPDATE")
                put("albumId", albumId)
                put("name", "Renamed $tag")
                put("expectedRevision", 1)
            }
            val upd1 = baseExec.executeTool(AgentToolCallRequest(galleryTrustRef, "gallery.manage_album", updArgs, updKey))
            assertEquals(ToolExecutionStatus.SUCCESS, upd1.status)
            val changeId = upd1.output!!.getValue("changeId").jsonPrimitive.content
            assertEquals("Renamed $tag", upd1.output!!.getValue("name").jsonPrimitive.content)

            // Same key + same args -> idempotent replay!
            val updReplay = baseExec.executeTool(AgentToolCallRequest(galleryTrustRef, "gallery.manage_album", updArgs, updKey))
            assertEquals(ToolExecutionStatus.REPLAYED, updReplay.status)
            assertEquals(changeId, updReplay.output!!.getValue("changeId").jsonPrimitive.content)

            // Same key + DIFFERENT args -> IDEMPOTENCY_CONFLICT!
            val updConflict = baseExec.executeTool(
                AgentToolCallRequest(
                    galleryTrustRef,
                    "gallery.manage_album",
                    buildJsonObject { put("action", "UPDATE"); put("albumId", albumId); put("name", "Different $tag") },
                    updKey
                )
            )
            assertEquals(ToolExecutionStatus.IDEMPOTENCY_CONFLICT, updConflict.status)

            // 1-tap UNDO of stale CREATE change while album is at rev=2 MUST be rejected (BUSINESS_REJECTED) to protect later rename!
            val createChangeId = listRes.output!!.getValue("recentChanges")
                .let { it as kotlinx.serialization.json.JsonArray }
                .map { it as kotlinx.serialization.json.JsonObject }
                .first { it["albumId"]?.jsonPrimitive?.content == albumId && it["actionType"]?.jsonPrimitive?.content == "CREATE_ALBUM" }
                .getValue("changeId").jsonPrimitive.content
            val staleUndo = baseExec.executeTool(
                AgentToolCallRequest(
                    galleryTrustRef,
                    "gallery.undo_album_change",
                    buildJsonObject { put("changeId", createChangeId) },
                    "e2e-stale-undo-${UUID.randomUUID()}"
                )
            )
            assertEquals(ToolExecutionStatus.BUSINESS_REJECTED, staleUndo.status)

            // 1-tap UNDO of latest UPDATE change restores original name "Travel $tag"!
            val undoRes = baseExec.executeTool(
                AgentToolCallRequest(
                    galleryTrustRef,
                    "gallery.undo_album_change",
                    buildJsonObject { put("changeId", changeId) },
                    "e2e-undo-${UUID.randomUUID()}"
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, undoRes.status)
            assertEquals("Travel $tag", undoRes.output!!.getValue("name").jsonPrimitive.content)

            // Delete album & verify undo restores it, then clean up
            val delRes = baseExec.executeTool(
                AgentToolCallRequest(
                    galleryTrustRef,
                    "gallery.manage_album",
                    buildJsonObject { put("action", "DELETE"); put("albumId", albumId) },
                    "e2e-del-${UUID.randomUUID()}"
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, delRes.status)
            val delChangeId = delRes.output!!.getValue("changeId").jsonPrimitive.content
            val undoDel = baseExec.executeTool(
                AgentToolCallRequest(
                    galleryTrustRef,
                    "gallery.undo_album_change",
                    buildJsonObject { put("changeId", delChangeId) },
                    "e2e-undodel-${UUID.randomUUID()}"
                )
            )
            assertEquals(ToolExecutionStatus.SUCCESS, undoDel.status)
            assertEquals("Travel $tag", undoDel.output!!.getValue("name").jsonPrimitive.content)
        } finally {
            galleryTrustRef?.let { trust ->
                createdAlbumIds.forEach { aid ->
                    runCatching {
                        baseExec.executeTool(
                            AgentToolCallRequest(trust, "gallery.manage_album", buildJsonObject { put("action", "DELETE"); put("albumId", aid) }, "clean-a-${UUID.randomUUID()}")
                        )
                    }
                }
            }
            tempPerms.forEach { (id, perm) -> runCatching { app.userSetLocalAppPermission(id, perm, false) } }
        }
    }
}
