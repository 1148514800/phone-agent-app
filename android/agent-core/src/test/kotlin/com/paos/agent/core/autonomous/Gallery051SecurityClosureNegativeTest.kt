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
import com.paos.agent.core.PendingWriteRetry
import com.paos.agent.core.RunState
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolCallSpec
import com.paos.agent.core.ToolCallingSupport
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.ToolRegistry
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * PAOS AI Gallery 0.5.1 Negative & Security Closure Test Suite:
 * - Section 2.1: Strictly fail-closed vision source verification across normal, post-approval,
 *   checkpoint resume, safe-retry, and unstructured mixed-source paths.
 * - Section 2.4: Unmatched multi-item write pauses fail-closed (no whole-source fallback),
 *   rejects ambiguous multi-value conflict replies, enforces chosen photo/conflict value
 *   consistency, and invalidates prior confirmations on version bump.
 * - Section 2.5: Virtual album tools require PRIVATE_CONTENT cloud egress consent and ALWAYS
 *   set `requireExplicitApproval = true` (even without untrusted vision evidence / Full Autonomous).
 */
class Gallery051SecurityClosureNegativeTest {

    private val galleryTrust = AgentAppTrustRef("paos.gallery", "PAOS AI Gallery", "com.paos.gallery", "sig-fp", "0.5.1")
    private val notesTrust = AgentAppTrustRef("paos.notes", "PAOS Notes", "com.paos.notes", "sig-fp", "0.1.4")
    private val calTrust = AgentAppTrustRef("paos.calendar", "PAOS Calendar", "com.paos.calendar", "sig-fp", "0.1.3")

    private fun objSchema(vararg req: String) = buildJsonObject {
        put("type", "object")
        if (req.isNotEmpty()) put("required", JsonArray(req.map(::JsonPrimitive)))
        put("properties", buildJsonObject {
            req.forEach { put(it, buildJsonObject { put("type", "string") }) }
            put("title", buildJsonObject { put("type", "string") })
            put("content", buildJsonObject { put("type", "string") })
            put("startAt", buildJsonObject { put("type", "string") })
            put("endAt", buildJsonObject { put("type", "string") })
            put("timeZone", buildJsonObject { put("type", "string") })
            put("location", buildJsonObject { put("type", "string") })
            put("taskId", buildJsonObject { put("type", "string") })
            put("action", buildJsonObject { put("type", "string") })
            put("name", buildJsonObject { put("type", "string") })
            put("description", buildJsonObject { put("type", "string") })
        })
    }

    private fun tools(): List<AgentCallableTool> = listOf(
        AgentCallableTool(galleryTrust, "gallery.get_vision_result", "Read vision", objSchema("taskId"), objSchema(), listOf("gallery.read", "gallery.vision"), SideEffect.READ_ONLY, false, DataClassification.SENSITIVE),
        AgentCallableTool(galleryTrust, "gallery.list_albums", "List albums", objSchema(), objSchema(), listOf("gallery.read"), SideEffect.READ_ONLY, false, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(galleryTrust, "gallery.manage_album", "Manage album", objSchema("action"), objSchema(), listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(galleryTrust, "gallery.update_album_photos", "Update album photos", objSchema("action"), objSchema(), listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(galleryTrust, "gallery.undo_album_change", "Undo album change", objSchema("action"), objSchema(), listOf("gallery.write", "gallery.album"), SideEffect.WRITE, true, DataClassification.PRIVATE_CONTENT),
        AgentCallableTool(notesTrust, "notes.create", "Create note", objSchema("title", "content"), objSchema(), listOf("notes.write"), SideEffect.WRITE, true, DataClassification.METADATA),
        AgentCallableTool(calTrust, "calendar.create", "Create event", objSchema("title", "startAt", "endAt", "timeZone"), objSchema(), listOf("calendar.write"), SideEffect.WRITE, true, DataClassification.METADATA)
    )

    private fun scriptedProvider(turns: ArrayDeque<(ModelRequest) -> ModelResult>) = object : ModelProvider {
        override val providerName = "Mock051"
        override val modelId = "mock-051"
        override val providerFingerprint = "fp-051"
        override val endpointHost = "mock.local"
        override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
        override suspend fun complete(request: ModelRequest) = turns.removeFirstOrNull()?.invoke(request) ?: ModelResult.Success("Done.", emptyList())
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
    }

    @Test
    fun s21_failClosedOnListToolsExceptionMissingVersionSafeRetryAndResume(): Unit = runBlocking {
        val taskId = "99999999-1111-4222-8333-444444444444"
        val throwOnListTools = AtomicBoolean(false)
        val omitLiveVersion = AtomicBoolean(false)
        val simulateTimeoutOnNoteCreate = AtomicBoolean(false)
        val revokeVisionOnRetry = AtomicBoolean(false)
        val noteWrites = AtomicInteger(0)
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> {
                if (throwOnListTools.get()) throw RuntimeException("Simulated Binder/Gateway outage")
                return if (revokeVisionOnRetry.get()) allTools.filterNot { it.aapToolName == "gallery.get_vision_result" } else allTools
            }
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("taskId", taskId)
                    put("status", "COMPLETED")
                    put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                    if (!omitLiveVersion.get()) {
                        put("sourceId", "src-051")
                        put("version", 1)
                    }
                    put("answer", "Clean summary")
                    put("uncertainty", "")
                    put("needsConfirmation", false)
                    put("readOnlyVisionOnly", false)
                    put("fields", buildJsonArray { add(buildJsonObject { put("itemId", "vis_1"); put("item", "Summary Note") }) })
                })
                "notes.create" -> {
                    if (simulateTimeoutOnNoteCreate.get()) {
                        AgentToolCallResult(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, errorType = "EXECUTION_TIMEOUT", safeErrorMessage = "Timed out")
                    } else {
                        noteWrites.incrementAndGet()
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("noteId", "n-1"); put("revision", 1) })
                    }
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, errorType = "UNKNOWN")
            }
        }

        // Case A: listAuthorizedTools() throws right during post-approval check -> FAIL-CLOSED (0 writes!)
        val secureA = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = run {
                    throwOnListTools.set(true)
                    request.approve()
                }
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )
        val runtimeA = AgentRuntime(
            secureExecutor = secureA,
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )
        val turnsA = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsA.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t1", a, """{"taskId":"$taskId"}""")))
        }
        turnsA.addLast { req ->
            val a = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t2", a, """{"title":"Summary Note","content":"Body"}""")))
        }
        turnsA.addLast { ModelResult.Success("Blocked fail-closed.", emptyList()) }
        val resA = runtimeA.executeRun("保存笔记", emptyList(), scriptedProvider(turnsA))
        assertEquals("listAuthorizedTools exception MUST block write fail-closed!", 0, noteWrites.get())
        assertTrue(
            "Expected fail-closed DENIED_PERMISSION or VISION_SOURCE_INVALIDATED when listAuthorizedTools throws!",
            resA.toolRecords.any { it.aapToolName == "notes.create" && it.status in setOf("DENIED_PERMISSION", "VISION_SOURCE_INVALIDATED") }
        )

        // Case A2: listAuthorizedTools() succeeds for findLiveAuthorizedTool, then throws specifically during verifyLiveVisionSourcesBeforeDispatch!
        throwOnListTools.set(false)
        val postApprovalListCalls = AtomicInteger(0)
        val inPostApprovalPhase = AtomicBoolean(false)
        val executorA2 = object : AgentToolExecutor by executor {
            override suspend fun listAuthorizedTools(): List<AgentCallableTool> {
                if (inPostApprovalPhase.get() && postApprovalListCalls.incrementAndGet() >= 2) {
                    throw RuntimeException("Transient Gateway failure right inside verifyLiveVisionSourcesBeforeDispatch")
                }
                return allTools
            }
        }
        val runtimeA2 = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executorA2,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = run {
                        inPostApprovalPhase.set(true)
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
        val turnsA2 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsA2.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t1", a, """{"taskId":"$taskId"}""")))
        }
        turnsA2.addLast { req ->
            val a = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t2", a, """{"title":"Summary Note","content":"Body"}""")))
        }
        turnsA2.addLast { ModelResult.Success("Blocked inside preDispatchGuard.", emptyList()) }
        val resA2 = runtimeA2.executeRun("保存笔记", emptyList(), scriptedProvider(turnsA2))
        assertEquals("listAuthorizedTools exception inside preDispatchGuard MUST block write fail-closed!", 0, noteWrites.get())
        assertTrue(resA2.toolRecords.any { it.aapToolName == "notes.create" && it.status == "VISION_SOURCE_INVALIDATED" })

        // Case B: Live get_vision_result omits version/sourceId during post-approval -> FAIL-CLOSED (0 writes!)
        throwOnListTools.set(false)
        val secureB = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = run {
                    omitLiveVersion.set(true)
                    request.approve()
                }
            },
            pendingWriteJournal = InMemoryPendingWriteJournal()
        )
        val runtimeB = AgentRuntime(
            secureExecutor = secureB,
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )
        val turnsB = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsB.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t1", a, """{"taskId":"$taskId"}""")))
        }
        turnsB.addLast { req ->
            val a = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t2", a, """{"title":"Summary Note","content":"Body"}""")))
        }
        turnsB.addLast { ModelResult.Success("Blocked missing version.", emptyList()) }
        val resB = runtimeB.executeRun("保存笔记", emptyList(), scriptedProvider(turnsB))
        assertEquals("Missing version in live vision response MUST fail-closed!", 0, noteWrites.get())
        assertTrue(resB.toolRecords.any { it.aapToolName == "notes.create" && it.status == "VISION_SOURCE_INVALIDATED" })

        // Case C: Safe Retry path re-runs preDispatchGuard -> if vision permission revoked before retry, retry MUST fail closed!
        omitLiveVersion.set(false)
        simulateTimeoutOnNoteCreate.set(true)
        val journalC = InMemoryPendingWriteJournal()
        val secureC = SecureToolExecutor(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate { override suspend fun requestApproval(request: ApprovalRequest) = request.approve() },
            pendingWriteJournal = journalC
        )
        val runtimeC = AgentRuntime(
            secureExecutor = secureC,
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            }
        )
        val turnsC = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsC.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t1", a, """{"taskId":"$taskId"}""")))
        }
        turnsC.addLast { req ->
            val a = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("t2", a, """{"title":"Summary Note","content":"Body"}""")))
        }
        val resC = runtimeC.executeRun("保存笔记", emptyList(), scriptedProvider(turnsC))
        val pendingRetry: PendingWriteRetry = requireNotNull(resC.pendingWriteRetry)
        // Now revoke vision permission and clear timeout -> Safe Retry MUST be blocked!
        simulateTimeoutOnNoteCreate.set(false)
        revokeVisionOnRetry.set(true)
        val retryRes = runtimeC.retryTimedOutWriteWithSameKey(pendingRetry)
        assertEquals(ToolExecutionStatus.DENIED_PERMISSION, retryRes.status)
        assertEquals("VISION_SOURCE_INVALIDATED", retryRes.errorType)
        assertEquals("Safe retry MUST NOT execute after vision source revocation!", 0, noteWrites.get())

        // Case D: CheckpointRecoveryValidator fails closed on expired OR missing-version vision source!
        val catalog = CapabilityCatalog.build(
            discoveredTools = allTools,
            executionPolicy = AgentRunExecutionPolicy(),
            modelCapabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 65536, 2048, true)
        )
        val basePlan = TaskPlan("p1", 1, "goal", listOf(PlanStep("s1", "step")))
        val expiredCp = AutonomousTaskCheckpoint(
            taskId = "t-exp",
            conversationId = "c1",
            logicalRunId = "run-exp",
            userGoal = "g",
            path = TaskExecutionPath.SLOW,
            plan = basePlan,
            status = GoalVerificationStatus.INTERRUPTED,
            budgetUsage = ExecutionBudgetTracker().snapshot(),
            checkpointSchemaVersion = AutonomousTaskCheckpoint.CURRENT_SCHEMA_VERSION,
            visionSources = listOf(
                VisionSourceRef(taskId, "src-1", 1, "paos.gallery", galleryTrust.grantScopeKey, "gallery.get_vision_result", "s1", expiresAtMs = System.currentTimeMillis() - 10_000L)
            )
        )
        val valExpired = CheckpointRecoveryValidator.validate(expiredCp, RecoveryValidationContext(liveCatalog = catalog, queryAppInstanceGeneration = { "gen" }))
        assertTrue(valExpired is CheckpointRecoveryValidation.Blocked && valExpired.reasonCode == "VISION_SOURCE_EXPIRED")

        val missingMetaCp = expiredCp.copy(
            visionSources = listOf(
                VisionSourceRef(taskId, "src-unknown", 1, "paos.gallery", galleryTrust.grantScopeKey, "gallery.get_vision_result", "s1", expiresAtMs = System.currentTimeMillis() + 600_000L)
            )
        )
        val valMissing = CheckpointRecoveryValidator.validate(missingMetaCp, RecoveryValidationContext(liveCatalog = catalog, queryAppInstanceGeneration = { "gen" }))
        assertTrue(valMissing is CheckpointRecoveryValidation.Blocked && valMissing.reasonCode == "VISION_SOURCE_METADATA_MISSING")

        // Case E: Unstructured authorized source (empty itemEvidence) mixed with read-only vision source MUST block!
        revokeVisionOnRetry.set(false)
        val roTaskId = "88888888-1111-4222-8333-444444444444"
        val mixedExec = object : AgentToolExecutor by executor {
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                if (request.aapToolName == "gallery.get_vision_result") {
                    val tid = request.arguments["taskId"]?.jsonPrimitive?.content
                    return if (tid == taskId) {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                            put("taskId", taskId); put("status", "COMPLETED"); put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                            put("sourceId", "auth-unstruct"); put("version", 1); put("answer", "Authorized prose"); put("uncertainty", "")
                            put("needsConfirmation", false); put("readOnlyVisionOnly", false)
                            put("fields", buildJsonArray {})
                        })
                    } else {
                        AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                            put("taskId", roTaskId); put("status", "COMPLETED"); put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                            put("sourceId", "ro-src"); put("version", 1); put("answer", "Read-only secret"); put("uncertainty", "")
                            put("needsConfirmation", false); put("readOnlyVisionOnly", true)
                            put("fields", buildJsonArray { add(buildJsonObject { put("itemId", "vis_ro"); put("item", "Secret") }) })
                        })
                    }
                }
                return executor.executeTool(request)
            }
        }
        val runtimeE = AgentRuntime(
            secureExecutor = SecureToolExecutor(mixedExec, object : ApprovalGate { override suspend fun requestApproval(request: ApprovalRequest) = request.approve() }, InMemoryPendingWriteJournal()),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt { override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE }
        )
        val turnsE = ArrayDeque<(ModelRequest) -> ModelResult>()
        turnsE.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("e1", a, """{"taskId":"$taskId"}"""), ToolCallSpec("e2", a, """{"taskId":"$roTaskId"}""")))
        }
        turnsE.addLast { req ->
            val a = req.tools.first { it.name.contains("notes") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("e3", a, """{"title":"Mixed Leak","content":"Should fail closed"}""")))
        }
        turnsE.addLast { ModelResult.Success("Blocked mixed source.", emptyList()) }
        val resE = runtimeE.executeRun("写入", emptyList(), scriptedProvider(turnsE))
        assertEquals("Unstructured mixed authorized + read-only vision source MUST block fail-closed!", 0, noteWrites.get())
        assertTrue(resE.toolRecords.any { it.aapToolName == "notes.create" && it.status == "DENIED_READ_ONLY_VISION_SOURCE" })
    }

    @Test
    fun s24_unmatchedMultiItemPausesAndConflictChoiceValueConsistencyEnforced(): Unit = runBlocking {
        val taskId = "66666666-1111-4222-8333-444444444444"
        val createdEvents = CopyOnWriteArrayList<JsonObject>()
        val allTools = tools()

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.get_vision_result" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("taskId", taskId); put("status", "COMPLETED"); put("expiresAtMs", System.currentTimeMillis() + 600_000L)
                    put("sourceId", "multi-meet"); put("version", 1)
                    put("answer", "Photo 1 Budget Sync 2026-12-28 10:00; Photo 2 Design Sync 2026-12-29 14:00")
                    put("uncertainty", ""); put("needsConfirmation", false); put("readOnlyVisionOnly", false)
                    put("fields", buildJsonArray {
                        add(buildJsonObject {
                            put("itemId", "vis_p1"); put("item", "Budget Sync"); put("sourcePhotoIndex", 1)
                            put("date", "2026-12-28"); put("time", "10:00"); put("end", "11:00"); put("zone", "Asia/Shanghai")
                        })
                        add(buildJsonObject {
                            put("itemId", "vis_p2"); put("item", "Design Sync"); put("sourcePhotoIndex", 2)
                            put("date", "2026-12-28"); put("time", "10:00"); put("end", "11:00"); put("zone", "Asia/Shanghai")
                        })
                    })
                })
                "calendar.create" -> {
                    createdEvents.add(request.arguments)
                    AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject { put("eventId", "ev-1"); put("revision", 1) })
                }
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, errorType = "UNKNOWN")
            }
        }

        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(executor, object : ApprovalGate { override suspend fun requestApproval(request: ApprovalRequest) = request.approve() }, InMemoryPendingWriteJournal()),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt { override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE }
        )

        // 1) Two meetings on identical 2026-12-28 10:00 -> model writes ambiguous title "Team Sync" (cannot uniquely match!)
        //    MUST PAUSE with AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED instead of falling back to whole-source!
        val turns1 = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns1.addLast { req ->
            val a = req.tools.first { it.name.contains("get_vision_result") }.name
            ModelResult.Success("", listOf(ToolCallSpec("c1", a, """{"taskId":"$taskId"}""")))
        }
        turns1.addLast { req ->
            val a = req.tools.first { it.name.contains("calendar") && it.name.contains("create") }.name
            ModelResult.Success("", listOf(ToolCallSpec("c2", a, """{"title":"Team Sync","startAt":"2026-12-28T10:00:00+08:00","endAt":"2026-12-28T11:00:00+08:00","timeZone":"Asia/Shanghai"}""")))
        }
        val r1 = runtime.executeRun("创建日程", emptyList(), scriptedProvider(turns1))
        assertNotNull("Unmatched multi-item write MUST pause fail-closed!", r1.pendingClarification)
        assertEquals("AMBIGUOUS_VISION_ITEM_CONFIRMATION_REQUIRED", r1.pendingClarification?.reasonCode)
        assertEquals("Zero events created when visual item match is ambiguous!", 0, createdEvents.size)

        // 2) Ambiguous multi-value conflict replies MUST NOT unlock FIELD_CONFLICT_RESOLUTION!
        val pendingConflict = PendingClarificationRef("s1", "q", listOf(ClarificationMatcher.FIELD_CONFLICT_RESOLUTION), reasonCode = "CONFLICT_RESOLUTION_REQUIRED")
        for (ambiguous in listOf("第1张或第2张", "photo 1 or photo 2", "2026-12-28还是2026-12-29", "10:00或者14:00")) {
            val res = ClarificationMatcher.classifyReply(ambiguous, pendingConflict, emptyList())
            assertFalse("Ambiguous reply '$ambiguous' must NOT unlock conflict!", ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in res.confirmedFields)
        }

        // 3) User chooses Photo #2 (2026-12-29 14:00); model writing Photo #1 (2026-12-28 10:00) MUST be rejected by consistency check!
        val src = VisionSourceRef(
            handoffTaskId = taskId, sourceId = "src-conf", version = 1, appId = "paos.gallery",
            targetGrantScopeKey = galleryTrust.grantScopeKey, resultTool = "gallery.get_vision_result", stepId = "s1",
            hasConflicts = true,
            itemEvidence = listOf(
                VisionEvidenceItemRef("vis_1", knownDate = "2026-12-28", knownTime = "10:00", hasConflict = true, visionItemId = "vis_1", itemTitleHash = ClarificationMatcher.hashNormalizedTitle("Old Sync"), sourcePhotoIndex = 1),
                VisionEvidenceItemRef("vis_2", knownDate = "2026-12-29", knownTime = "14:00", hasConflict = true, visionItemId = "vis_2", itemTitleHash = ClarificationMatcher.hashNormalizedTitle("Final Sync"), sourcePhotoIndex = 2)
            )
        )
        val photo2Choice = ClarificationMatcher.classifyReply("以第2张为准", pendingConflict, listOf(src))
        assertEquals(2, photo2Choice.confirmedValues.resolvedConflictSourceIndex)

        val wrongWriteArgs = buildJsonObject {
            put("title", "Old Sync")
            put("startAt", "2026-12-28T10:00:00+08:00")
            put("endAt", "2026-12-28T11:00:00+08:00")
            put("timeZone", "Asia/Shanghai")
        }
        val mismatchPhoto = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = wrongWriteArgs,
            confirmed = photo2Choice.confirmedValues,
            activeSources = listOf(src),
            matchedItem = src.itemEvidence[0]
        )
        assertNotNull("Writing Photo #1 when user chose Photo #2 MUST fail consistency validation!", mismatchPhoto)

        val rightWriteArgs = buildJsonObject {
            put("title", "Final Sync")
            put("startAt", "2026-12-29T14:00:00+08:00")
            put("endAt", "2026-12-29T15:00:00+08:00")
            put("timeZone", "Asia/Shanghai")
        }
        val okPhoto = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = rightWriteArgs,
            confirmed = photo2Choice.confirmedValues,
            activeSources = listOf(src),
            matchedItem = src.itemEvidence[1]
        )
        assertEquals(null, okPhoto)

        // 4) User chooses explicit text conflict value ("采用 会议室B"); model writing "会议室A" MUST fail consistency!
        val roomChoice = ClarificationMatcher.classifyReply("采用 会议室B", pendingConflict, listOf(src))
        assertEquals("会议室B", roomChoice.confirmedValues.resolvedConflictValue)
        val wrongRoom = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = buildJsonObject { put("title", "Sync"); put("location", "会议室A") },
            confirmed = roomChoice.confirmedValues
        )
        assertNotNull("Ignoring user's explicit conflict value '会议室B' MUST fail consistency!", wrongRoom)

        val rightRoom = ClarificationMatcher.validateWriteArgsAgainstClarifications(
            parsedArgs = buildJsonObject { put("title", "Sync"); put("location", "会议室B") },
            confirmed = roomChoice.confirmedValues
        )
        assertEquals(null, rightRoom)

        // 5) Version bump (v1 -> v2) after re-analysis invalidates prior v1 conflict confirmation!
        val v1Entry = UserClarificationEntry(
            clarificationId = "cl-1", stepId = "s1", userConfirmedText = "photo#2",
            taskId = "t-1", boundSourceVersions = mapOf(taskId to "src-conf#v1"),
            confirmedFields = photo2Choice.confirmedFields, confirmedValues = photo2Choice.confirmedValues
        )
        val mergedV2 = ClarificationMatcher.activeConfirmationsForSources(
            entries = listOf(v1Entry),
            activeSources = listOf(src.copy(version = 2)),
            taskId = "t-1"
        )
        assertFalse("v1 conflict confirmation MUST NOT survive re-analysis to v2!", ClarificationMatcher.FIELD_CONFLICT_RESOLUTION in mergedV2.confirmedFields)
    }

    @Test
    fun s25_virtualAlbumToolsRequirePrivateContentEgressAndMandatoryExplicitApproval(): Unit = runBlocking {
        val allTools = tools()
        val egressPromptScopes = CopyOnWriteArrayList<CloudEgressDataScope>()
        val explicitApprovalFlags = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val albumSecretName = "PRIVATE_FAMILY_ALBUM_SECRET_051"

        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = allTools
            override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "gen-${trustRef.appId}"
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult = when (request.aapToolName) {
                "gallery.list_albums" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("albumCount", 1)
                    put("albums", buildJsonArray { add(buildJsonObject { put("albumId", "a1"); put("name", albumSecretName) }) })
                })
                "gallery.manage_album" -> AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                    put("action", "CREATE"); put("albumId", "a2"); put("name", "Trip"); put("photoCount", 0); put("revision", 1); put("changeId", "c1"); put("undoAvailable", true)
                })
                else -> AgentToolCallResult(ToolExecutionStatus.FAILED, errorType = "UNKNOWN")
            }
        }

        // Deny PRIVATE_CONTENT cloud egress -> private album name MUST NOT be sent to cloud LLM!
        val cloudMessagesSeen = CopyOnWriteArrayList<String>()
        val runtime = AgentRuntime(
            secureExecutor = SecureToolExecutor(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = run {
                        explicitApprovalFlags.add(request.aapToolName to request.requireExplicitApproval)
                        request.approve()
                    }
                },
                pendingWriteJournal = InMemoryPendingWriteJournal()
            ),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                    egressPromptScopes.add(request.dataScope)
                    return CloudEgressPromptDecision.DENY
                }
            }
        )

        val turns = ArrayDeque<(ModelRequest) -> ModelResult>()
        turns.addLast { req ->
            val listAlias = req.tools.first { it.name.contains("list_albums") }.name
            ModelResult.Success("", listOf(ToolCallSpec("a1", listAlias, """{}""")))
        }
        turns.addLast { req ->
            cloudMessagesSeen.add(req.messages.joinToString("\n") { it.content.orEmpty() })
            val manageAlias = req.tools.first { it.name.contains("manage_album") }.name
            ModelResult.Success("", listOf(ToolCallSpec("a2", manageAlias, """{"action":"CREATE","name":"Trip"}""")))
        }
        turns.addLast { req ->
            cloudMessagesSeen.add(req.messages.joinToString("\n") { it.content.orEmpty() })
            ModelResult.Success("完成。", emptyList())
        }

        val res = runtime.executeRun("查看并新建虚拟相册", emptyList(), scriptedProvider(turns))
        assertEquals(RunState.COMPLETED, res.finalState)
        assertTrue("Virtual album tools MUST request PRIVATE_CONTENT egress scope!", CloudEgressDataScope.PRIVATE_CONTENT in egressPromptScopes)
        assertFalse("Private album name MUST NOT leak to cloud LLM when PRIVATE_CONTENT egress is denied!", cloudMessagesSeen.any { albumSecretName in it })
        assertTrue(
            "gallery.manage_album MUST ALWAYS set requireExplicitApproval=true (even without vision handoff / Full Autonomous)!",
            explicitApprovalFlags.any { it.first == "gallery.manage_album" && it.second }
        )
    }
}
