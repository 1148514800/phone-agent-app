package com.paos.phoneagent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Targeted cross-process lifecycle, timeout, security, and recovery E2E tests:
 * - Untrusted decoy service rejection (Criterion G)
 * - Missing/uninstalled Notes APP handling without crash (Criterion I)
 * - Cross-process persistence after am force-stop (Criteria C, D, E)
 * - Live Binder connection process-death recovery (Phase 0.1 #7)
 * - Duplicate appId conflict & permission isolation (Phase 0.1 #5)
 * - Real Binder slow-response timeout + idempotent retry (Phase 0.1 #8 & #9)
 * - Real Binder malformed/wrong-ID/oversized response rejection (Phase 0.1 #6)
 */
@RunWith(AndroidJUnit4::class)
class PhoneAgentLifecycleE2eTest {

    private fun createGateway(): PhoneGateway {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pinnedCert = BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
        return PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(context, pinnedCertSha256 = pinnedCert),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore(),
            identityRegistryStore = InMemoryAppIdentityRegistryStore(),
            gatewayCallerId = "android:pkg=${context.packageName}"
        )
    }

    @Test
    fun untrustedDecoyServiceIsRejectedDuringDiscovery() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue("Untrusted package must never appear in trusted apps", apps.none { it.packageName == "com.paos.untrusted.caller" })
            val rejected = gateway.rejectedEndpoints.value
            assertTrue(
                "Expected com.paos.untrusted.caller in rejectedEndpoints, got $rejected",
                rejected.any { it.packageName == "com.paos.untrusted.caller" }
            )
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun missingNotesAppReturnsAppUnavailableWithoutCrash() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            assertTrue("Expected paos.notes absent when uninstalled", apps.none { it.appId == "paos.notes" })

            val res = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 10) }
            )
            assertTrue(res.envelope.isError)
            assertEquals(AapErrorType.APP_UNAVAILABLE.name, res.envelope.error?.data?.errorType)
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun createPersistentMarkerNoteOverBinder() = runBlocking {
        val markerTitle = InstrumentationRegistry.getArguments().getString("markerTitle")
            ?: "PAOS_Restart_Marker_Note"
        val markerContent = InstrumentationRegistry.getArguments().getString("markerContent")
            ?: "Must_survive_Notes_and_Phone_Agent_process_restarts"

        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val notesApp = apps.first { it.appId == "paos.notes" }
            gateway.permissionStore.grant(notesApp.identity, "notes.write")

            val res = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", markerTitle)
                    put("content", markerContent)
                },
                idempotencyKey = "persist-${UUID.randomUUID().toString().take(12)}"
            )
            assertTrue("Failed to create marker note: ${res.rawResponseJson}", res.envelope.isSuccess)
        } finally {
            gateway.shutdown()
        }
    }

    @Test
    fun verifyExpectedNoteVisibleOverBinderAfterRestart() = runBlocking {
        val expectedTitle = InstrumentationRegistry.getArguments().getString("expectedTitle")
            ?: "PAOS_Restart_Marker_Note"
        val expectedContent = InstrumentationRegistry.getArguments().getString("expectedContent")

        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val notesApp = apps.firstOrNull { it.appId == "paos.notes" }
            assertNotNull("Expected paos.notes discovered", notesApp)
            gateway.permissionStore.grant(notesApp!!.identity, "notes.read")

            val listRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
            )
            assertTrue("notes.list failed: ${listRes.rawResponseJson}", listRes.envelope.isSuccess)
            val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            val match = items.firstOrNull {
                it.jsonObject["title"]!!.jsonPrimitive.content == expectedTitle
            }?.jsonObject
            assertNotNull("Expected note titled '$expectedTitle' in notes.list ($items)", match)

            val noteId = match!!["noteId"]!!.jsonPrimitive.content
            val getRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.get",
                arguments = buildJsonObject { put("noteId", noteId) }
            )
            assertTrue("notes.get failed: ${getRes.rawResponseJson}", getRes.envelope.isSuccess)
            val got = getRes.envelope.result!!["output"]!!.jsonObject
            assertEquals(expectedTitle, got["title"]!!.jsonPrimitive.content)
            if (expectedContent != null) {
                assertEquals(expectedContent, got["content"]!!.jsonPrimitive.content)
            }
        } finally {
            gateway.shutdown()
        }
    }

    /**
     * Phase 0.1 Acceptance #7:
     * Establishes a LIVE Binder connection to com.paos.notes, forcibly kills the Notes process
     * mid-session (`am force-stop com.paos.notes`), and verifies the SAME PhoneGateway recovers
     * automatically via Binder rebind WITHOUT rescanApps().
     */
    @Test
    fun verifyBinderProcessDeathRecoveryOnLiveConnection() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val notesApp = apps.first { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
            gateway.permissionStore.grant(notesApp.identity, "notes.read")

            // 1. Confirm live Binder connection works
            val beforeKill = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 10) }
            )
            assertTrue("Initial call failed: ${beforeKill.rawResponseJson}", beforeKill.envelope.isSuccess)

            // 2. Kill Notes process while BinderAapTransport holds the live IAapService binder
            val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("am force-stop com.paos.notes")
            pfd.close()
            delay(500L)

            // 3. Immediately invoke on the SAME gateway WITHOUT rescanApps() -> must auto-rebind & succeed!
            val afterKill = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 10) }
            )
            assertTrue("Binder failed to recover after Notes process death: ${afterKill.rawResponseJson}", afterKill.envelope.isSuccess)
        } finally {
            gateway.shutdown()
        }
    }

    /**
     * Phase 0.1 Acceptance #5:
     * Requires DuplicateAppIdFixtureService in com.paos.test.fixtures to be enabled while
     * com.paos.notes is already pinned in the real persisted PhoneAgentApplication gateway.
     */
    @Test
    fun verifyDuplicateAppIdCannotOverwritePinnedNotesOrInheritPermissions() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway

        // Ensure real com.paos.notes is pinned first (in case test runs standalone)
        val apps = gateway.rescanApps()
        val realNotes = apps.firstOrNull { it.appId == "paos.notes" && it.packageName == "com.paos.notes" }
        val dupFixture = apps.firstOrNull { it.appId == "paos.notes" && it.packageName == "com.paos.test.fixtures" }

        assertNotNull("Expected real com.paos.notes in scan results", realNotes)
        assertNotNull("Expected DuplicateAppIdFixtureService in scan results (enabled?)", dupFixture)
        assertEquals(AppConnectionStatus.CONNECTED, realNotes!!.status)
        assertEquals(AppConnectionStatus.IDENTITY_CONFLICT, dupFixture!!.status)

        // Grant notes.write to realNotes and verify duplicate fixture holds ZERO permissions
        app.userSetLocalAppPermission(realNotes.identity, "notes.write", true).getOrThrow()
        try {
            assertTrue(
                "Duplicate appId fixture MUST NOT inherit com.paos.notes permissions",
                gateway.permissionStore.grantedFor(dupFixture.identity).isEmpty()
            )

            // Call notes.create -> MUST route to real com.paos.notes, NEVER return "hijacked-id"
            val createRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", "DupConflictCheckNote")
                    put("content", "Must reach legitimate Notes APP")
                },
                idempotencyKey = "dup-check-${UUID.randomUUID().toString().take(10)}"
            )
            assertTrue("Legitimate notes.create failed: ${createRes.rawResponseJson}", createRes.envelope.isSuccess)
            val noteId = createRes.envelope.result!!["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content
            assertNotEquals("Route was hijacked by DuplicateAppIdFixtureService!", "hijacked-id", noteId)
        } finally {
            app.userRevokeAllLocalAppPermissions(realNotes.identity).getOrThrow()
        }
    }

    /**
     * Phase 0.1 Acceptance #8 & #9:
     * Requires SlowBinderFixtureService in com.paos.test.fixtures to be enabled.
     * Proves:
     * 1. Synchronous Binder call sleeping 1200ms returns EXECUTION_TIMEOUT promptly (~300ms).
     * 2. Remote write still completes (timeout != remote cancellation).
     * 3. Retrying with the EXACT SAME idempotencyKey replays original output with ZERO duplicates.
     */
    @Test
    fun verifySlowBinderTimeoutAndIdempotentWriteRetry() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val slowApp = apps.firstOrNull { it.appId == "paos.test.slow" }
            assertNotNull("Expected paos.test.slow fixture discovered (enabled?)", slowApp)
            assertEquals(AppConnectionStatus.CONNECTED, slowApp!!.status)

            gateway.permissionStore.grant(slowApp.identity, "slow.write")
            gateway.permissionStore.grant(slowApp.identity, "slow.read")

            val beforeCountRes = gateway.callTool(
                appId = "paos.test.slow",
                toolName = "slow.count",
                arguments = buildJsonObject {}
            )
            assertTrue(beforeCountRes.envelope.isSuccess)
            val countBefore = beforeCountRes.envelope.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int

            val idemKey = "slow-idem-${UUID.randomUUID().toString().take(10)}"
            val args = buildJsonObject {
                put("title", "SlowWriteTimeoutItem")
                put("delayMs", 1200)
            }

            // 1. First call with 300ms timeout MUST fail promptly with EXECUTION_TIMEOUT
            val startMs = System.currentTimeMillis()
            val timedOut = gateway.callTool(
                appId = "paos.test.slow",
                toolName = "slow.create",
                arguments = args,
                idempotencyKey = idemKey,
                timeoutMs = 300L
            )
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Expected timeout error, got ${timedOut.rawResponseJson}", timedOut.envelope.isError)
            assertEquals(AapErrorType.EXECUTION_TIMEOUT.name, timedOut.envelope.error?.data?.errorType)
            assertTrue("Timeout should return promptly (< 900ms), actual=${elapsedMs}ms", elapsedMs < 900L)

            // 2. Wait for remote 1200ms write to finish committing (timeout does NOT cancel remote work)
            delay(1500L)

            // 3. Retry with EXACT SAME idempotencyKey & args -> MUST replay original output, zero duplicates!
            val retried = gateway.callTool(
                appId = "paos.test.slow",
                toolName = "slow.create",
                arguments = args,
                idempotencyKey = idemKey,
                timeoutMs = 4_000L
            )
            assertTrue("Retry with same idempotencyKey failed: ${retried.rawResponseJson}", retried.envelope.isSuccess)
            assertTrue("Expected replayed=true after timed-out write committed", retried.envelope.result!!["replayed"]!!.jsonPrimitive.boolean)

            val afterCountRes = gateway.callTool(
                appId = "paos.test.slow",
                toolName = "slow.count",
                arguments = buildJsonObject {}
            )
            assertTrue(afterCountRes.envelope.isSuccess)
            val countAfter = afterCountRes.envelope.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int
            assertEquals("Idempotent retry after timeout must create strictly 1 item (no duplicates)", countBefore + 1, countAfter)
        } finally {
            gateway.shutdown()
        }
    }

    /**
     * Phase 0.1 Acceptance #6:
     * Requires MalformedBinderFixtureService in com.paos.test.fixtures to be enabled.
     * Proves wrong response ID, wrong toolName, both result+error, >64 KiB oversized response,
     * and broken JSON over real Binder IPC all return structured EXECUTION_FAILED without crash.
     */
    @Test
    fun verifyMalformedBinderResponsesRejectedWithoutCrash() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val malApp = apps.firstOrNull { it.appId == "paos.test.malformed" }
            assertNotNull("Expected paos.test.malformed fixture discovered (enabled?)", malApp)
            assertEquals(AppConnectionStatus.CONNECTED, malApp!!.status)

            val malformedTools = listOf(
                "malformed.wrong_id",
                "malformed.wrong_tool",
                "malformed.both_result_error",
                "malformed.oversized",
                "malformed.broken_json"
            )
            for (tool in malformedTools) {
                val res = gateway.callTool(
                    appId = "paos.test.malformed",
                    toolName = tool,
                    arguments = buildJsonObject {}
                )
                assertTrue("Expected error for $tool, got ${res.rawResponseJson}", res.envelope.isError)
                assertEquals(
                    "Expected EXECUTION_FAILED for $tool",
                    AapErrorType.EXECUTION_FAILED.name,
                    res.envelope.error?.data?.errorType
                )
            }
        } finally {
            gateway.shutdown()
        }
    }

    /**
     * Phase 1.1 Real Binder Tests #1, #2, #3:
     * Uses REAL PhoneGateway + REAL BinderAapTransport + REAL GatewayAgentToolExecutor + REAL AgentRuntime
     * against SlowBinderFixtureService (paos.test.slow).
     * Proves:
     * 1. Cancelling an AgentRuntime run while a real Binder write is in flight sets RunState.CANCELLED,
     *    hasUncertainWrite=true, unresolvedWrite.state=OUTCOME_UNKNOWN, and stops further model/tool calls.
     * 2. Model requesting the same write again with a new tool_call_id is blocked (WRITE_PAUSED_PENDING_RESOLUTION)
     *    and never creates a duplicate write.
     * 3. Explicit safe retry reuses the exact original idempotencyKey -> REPLAYED with strictly 1 remote write.
     * 4. Real Binder write timeout + model duplicate attempt -> blocked -> safe same-key retry -> strictly 1 remote write.
     */
    @Test
    fun verifyRealBinderWriteCancelAndDuplicatePreventionWithSameKeyRetry() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val slowApp = apps.firstOrNull { it.appId == "paos.test.slow" }
            assertNotNull("Expected paos.test.slow fixture discovered", slowApp)
            assertEquals(AppConnectionStatus.CONNECTED, slowApp!!.status)

            gateway.permissionStore.grant(slowApp.identity, "slow.write")
            gateway.permissionStore.grant(slowApp.identity, "slow.read")

            suspend fun readSlowCount(): Int {
                val res = gateway.callTool("paos.test.slow", "slow.count", buildJsonObject {})
                assertTrue(res.envelope.isSuccess)
                return res.envelope.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int
            }

            val count0 = readSlowCount()
            val restrictedExecutor = com.paos.gateway.GatewayAgentToolExecutor(gateway)
            val approveAll = object : com.paos.agent.core.ApprovalGate {
                override suspend fun requestApproval(request: com.paos.agent.core.ApprovalRequest) = request.approve()
            }
            val journal = com.paos.agent.core.InMemoryPendingWriteJournal()
            val runtime = com.paos.agent.core.AgentRuntime(
                toolExecutor = restrictedExecutor,
                approvalGate = approveAll,
                cloudEgressStore = com.paos.agent.core.InMemoryCloudEgressStore(),
                limits = com.paos.agent.core.AgentRunLimits(toolTimeoutMs = 4_000L),
                pendingWriteJournal = journal
            )

            // === Part A: Real Binder in-flight write cancellation -> OUTCOME_UNKNOWN ===
            var cancelModelTurns = 0
            val cancelProvider = object : com.paos.agent.core.ModelProvider {
                override val providerName = "RealBinderCancelTest"
                override val modelId = "test-model"
                override val providerFingerprint = "fp-binder-cancel-test"
                override val endpointHost = "localhost"
                override suspend fun complete(request: com.paos.agent.core.ModelRequest): com.paos.agent.core.ModelResult {
                    cancelModelTurns++
                    return com.paos.agent.core.ModelResult.Success(
                        assistantText = null,
                        toolCalls = listOf(
                            com.paos.agent.core.ToolCallSpec(
                                id = "tc-binder-cancel-1",
                                name = "slow__create",
                                argumentsJson = """{"title":"CancelInFlightRealBinder","delayMs":1200}"""
                            )
                        )
                    )
                }
                override suspend fun testConnection() = com.paos.agent.core.ConnectionTestReport(true, true, true, "OK")
            }

            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runtime.executeRun("Write slow item", emptyList(), cancelProvider)
            }
            // Wait until runtime enters EXECUTING_TOOL over real Binder IPC
            val waitDeadline = System.currentTimeMillis() + 5_000L
            while (runtime.status.value.state != com.paos.agent.core.RunState.EXECUTING_TOOL && System.currentTimeMillis() < waitDeadline) {
                delay(20L)
            }
            assertEquals(com.paos.agent.core.RunState.EXECUTING_TOOL, runtime.status.value.state)
            delay(150L) // Ensure Binder IPC is actively in flight in SlowBinderFixtureService
            job.cancel()
            job.join()

            assertEquals(com.paos.agent.core.RunState.CANCELLED, runtime.status.value.state)
            assertTrue("Cancelling real Binder write MUST flag hasUncertainWrite=true", runtime.status.value.hasUncertainWrite)
            val unresolvedAfterCancel = runtime.unresolvedWrite.value
            assertNotNull("Unresolved write must be retained after real Binder cancel", unresolvedAfterCancel)
            assertEquals(com.paos.agent.core.WriteOperationState.OUTCOME_UNKNOWN, unresolvedAfterCancel!!.state)
            assertEquals("No additional model turn may start after cancel", 1, cancelModelTurns)
            assertEquals("OUTCOME_UNKNOWN", journal.load()?.state)

            // Wait for remote SlowBinderFixtureService to finish committing the in-flight write
            delay(1500L)
            assertEquals("In-flight write committed once remotely", count0 + 1, readSlowCount())

            // Model attempts duplicate write with a NEW tool_call_id while unresolved -> MUST BE BLOCKED!
            var dupTurn = 0
            val dupProvider = object : com.paos.agent.core.ModelProvider {
                override val providerName = "RealBinderDupTest"
                override val modelId = "test-model"
                override val providerFingerprint = "fp-binder-cancel-test"
                override val endpointHost = "localhost"
                override suspend fun complete(request: com.paos.agent.core.ModelRequest): com.paos.agent.core.ModelResult {
                    dupTurn++
                    return if (dupTurn == 1) {
                        com.paos.agent.core.ModelResult.Success(
                            null,
                            listOf(
                                com.paos.agent.core.ToolCallSpec(
                                    id = "tc-binder-dup-new-id",
                                    name = "slow__create",
                                    argumentsJson = """{"title":"CancelInFlightRealBinder","delayMs":0}"""
                                )
                            )
                        )
                    } else {
                        com.paos.agent.core.ModelResult.Success("Blocked duplicate.", emptyList())
                    }
                }
                override suspend fun testConnection() = com.paos.agent.core.ConnectionTestReport(true, true, true, "OK")
            }
            val dupRes = runtime.executeRun("Retry creating it", emptyList(), dupProvider)
            assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", dupRes.toolRecords.single().status)
            assertEquals("Count MUST remain count0 + 1 (no duplicate write)", count0 + 1, readSlowCount())

            // Explicit safe retry with EXACT original idempotencyKey -> REPLAYED, still count0 + 1!
            val safeRetryRes = runtime.retryTimedOutWriteWithSameKey(unresolvedAfterCancel)
            assertEquals(com.paos.agent.core.ToolExecutionStatus.REPLAYED, safeRetryRes.status)
            assertEquals("Safe retry must produce ZERO duplicates", count0 + 1, readSlowCount())
            assertEquals(null, runtime.unresolvedWrite.value)
            assertEquals(null, journal.load())

            // === Part B: Real Binder write timeout -> model repeats with new tool_call_id -> blocked -> safe retry ===
            val shortTimeoutRuntime = com.paos.agent.core.AgentRuntime(
                toolExecutor = restrictedExecutor,
                approvalGate = approveAll,
                cloudEgressStore = com.paos.agent.core.InMemoryCloudEgressStore(),
                limits = com.paos.agent.core.AgentRunLimits(toolTimeoutMs = 300L),
                pendingWriteJournal = journal
            )
            var timeoutTurn = 0
            val timeoutProvider = object : com.paos.agent.core.ModelProvider {
                override val providerName = "RealBinderTimeoutTest"
                override val modelId = "test-model"
                override val providerFingerprint = "fp-binder-timeout-test"
                override val endpointHost = "localhost"
                override suspend fun complete(request: com.paos.agent.core.ModelRequest): com.paos.agent.core.ModelResult {
                    timeoutTurn++
                    return when (timeoutTurn) {
                        1 -> com.paos.agent.core.ModelResult.Success(
                            null,
                            listOf(
                                com.paos.agent.core.ToolCallSpec(
                                    id = "tc-binder-to-1",
                                    name = "slow__create",
                                    argumentsJson = """{"title":"TimeoutRealBinderItem","delayMs":1200}"""
                                )
                            )
                        )
                        2 -> com.paos.agent.core.ModelResult.Success(
                            null,
                            listOf(
                                com.paos.agent.core.ToolCallSpec(
                                    id = "tc-binder-to-2-repeat",
                                    name = "slow__create",
                                    argumentsJson = """{"title":"TimeoutRealBinderItem","delayMs":0}"""
                                )
                            )
                        )
                        else -> com.paos.agent.core.ModelResult.Success("Timed out; paused duplicate.", emptyList())
                    }
                }
                override suspend fun testConnection() = com.paos.agent.core.ConnectionTestReport(true, true, true, "OK")
            }

            val toRes = shortTimeoutRuntime.executeRun("Save timed-out item", emptyList(), timeoutProvider)
            assertTrue(toRes.hasUncertainWrite)
            assertNotNull(toRes.pendingWriteRetry)
            assertEquals("OUTCOME_UNKNOWN", toRes.toolRecords[0].status)
            assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", toRes.toolRecords[1].status)

            // Wait for remote 1200ms commit, then retry with original key using full-timeout runtime
            delay(1500L)
            val retryAfterTimeout = runtime.retryTimedOutWriteWithSameKey(toRes.pendingWriteRetry!!)
            assertEquals(com.paos.agent.core.ToolExecutionStatus.REPLAYED, retryAfterTimeout.status)
            assertEquals("Exactly 1 write from Part B (total count0 + 2)", count0 + 2, readSlowCount())
        } finally {
            gateway.shutdown()
        }
    }

    /**
     * Phase 2 Section 4.2 Real Binder Test:
     * Remote service commits item + idempotency record to disk, then kills its own process
     * BEFORE returning the Binder reply (triggering real DeadObjectException after dispatch).
     * Proves:
     * 1. Post-dispatch DeadObjectException on a write is marked OUTCOME_UNKNOWN (NOT DENIED_UNAVAILABLE).
     * 2. Model duplicate write attempt is blocked with WRITE_PAUSED_PENDING_RESOLUTION.
     * 3. Explicit same-key safe retry restarts the service, replays original output (REPLAYED),
     *    and produces STRICTLY 1 committed item (ZERO duplicates!).
     */
    @Test
    fun verifyRealBinderCommitThenCrashMarksOutcomeUnknownAndSameKeyRetryReplaysWithoutDuplicate() = runBlocking {
        val gateway = createGateway()
        try {
            val apps = gateway.rescanApps()
            val slowApp = apps.firstOrNull { it.appId == "paos.test.slow" }
            assertNotNull("Expected paos.test.slow fixture discovered", slowApp)
            assertEquals(AppConnectionStatus.CONNECTED, slowApp!!.status)

            gateway.permissionStore.grant(slowApp.identity, "slow.write")
            gateway.permissionStore.grant(slowApp.identity, "slow.read")

            suspend fun readSlowCount(): Int {
                val res = gateway.callTool("paos.test.slow", "slow.count", buildJsonObject {})
                assertTrue("slow.count failed: ${res.rawResponseJson}", res.envelope.isSuccess)
                return res.envelope.result!!["output"]!!.jsonObject["totalCount"]!!.jsonPrimitive.int
            }

            val countBefore = readSlowCount()
            val restrictedExecutor = com.paos.gateway.GatewayAgentToolExecutor(gateway)
            val approveAll = object : com.paos.agent.core.ApprovalGate {
                override suspend fun requestApproval(request: com.paos.agent.core.ApprovalRequest) = request.approve()
            }
            val journal = com.paos.agent.core.InMemoryPendingWriteJournal()
            val runtime = com.paos.agent.core.AgentRuntime(
                toolExecutor = restrictedExecutor,
                approvalGate = approveAll,
                cloudEgressStore = com.paos.agent.core.InMemoryCloudEgressStore(),
                limits = com.paos.agent.core.AgentRunLimits(toolTimeoutMs = 5_000L),
                pendingWriteJournal = journal
            )

            var turn = 0
            val provider = object : com.paos.agent.core.ModelProvider {
                override val providerName = "CommitCrashTest"
                override val modelId = "test-model"
                override val providerFingerprint = "fp-commit-crash-test"
                override val endpointHost = "localhost"
                override suspend fun complete(request: com.paos.agent.core.ModelRequest): com.paos.agent.core.ModelResult {
                    turn++
                    return when (turn) {
                        1 -> com.paos.agent.core.ModelResult.Success(
                            null,
                            listOf(
                                com.paos.agent.core.ToolCallSpec(
                                    id = "tc-crash-1",
                                    name = "slow__create",
                                    argumentsJson = """{"title":"CommitBeforeCrashItem","delayMs":50,"crashAfterCommit":true}"""
                                )
                            )
                        )
                        2 -> com.paos.agent.core.ModelResult.Success(
                            null,
                            listOf(
                                com.paos.agent.core.ToolCallSpec(
                                    id = "tc-crash-2-dup",
                                    name = "slow__create",
                                    argumentsJson = """{"title":"CommitBeforeCrashItem","delayMs":0,"crashAfterCommit":false}"""
                                )
                            )
                        )
                        else -> com.paos.agent.core.ModelResult.Success("Remote crashed after dispatch; write paused.", emptyList())
                    }
                }
                override suspend fun testConnection() = com.paos.agent.core.ConnectionTestReport(true, true, true, "OK")
            }

            val res = runtime.executeRun("Write item that crashes before reply", emptyList(), provider)
            assertTrue("Commit-then-crash MUST flag hasUncertainWrite=true", res.hasUncertainWrite)
            assertNotNull("Must retain PendingWriteRetry with original key", res.pendingWriteRetry)
            assertEquals("Post-dispatch DeadObjectException MUST be OUTCOME_UNKNOWN", "OUTCOME_UNKNOWN", res.toolRecords[0].status)
            assertEquals("Duplicate model write MUST be paused", "WRITE_PAUSED_PENDING_RESOLUTION", res.toolRecords[1].status)

            // Wait briefly for Android to allow clean rebind after remote process death, then rescan & safe-retry!
            delay(600L)
            gateway.rescanApps()
            val retryRes = runtime.retryTimedOutWriteWithSameKey(res.pendingWriteRetry!!)
            assertEquals("Safe retry with original key MUST replay committed write!", com.paos.agent.core.ToolExecutionStatus.REPLAYED, retryRes.status)
            assertEquals("Strictly 1 item committed despite remote crash before reply!", countBefore + 1, readSlowCount())
            assertEquals(null, runtime.unresolvedWrite.value)
            assertEquals(null, journal.load())
        } finally {
            gateway.shutdown()
        }
    }
}
