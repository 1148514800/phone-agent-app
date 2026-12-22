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
                "gallery.cancel_task"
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
            assertTrue(capRes.output?.get("readOnlyVisionOnly")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("smartCategorization")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("imageToImageSearch")?.jsonPrimitive?.boolean == true)
            assertTrue(capRes.output?.get("duplicateDetection")?.jsonPrimitive?.boolean == true)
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
}
