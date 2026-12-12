package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolCallSpec
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.phoneagent.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 2 Section 4.1 Real Android Process-Restart Test:
 * Phase 1 starts a real slow Binder write (writing IN_FLIGHT to SharedPrefsPendingWriteJournal),
 * then `e2e-verify.sh` terminates `com.paos.phoneagent` via `am force-stop`.
 * Phase 2 restarts `com.paos.phoneagent` and verifies:
 * 1. Persisted unresolved write record survives force-stop and renders `card_restored_write` in Chat UI.
 * 2. New write attempts are BLOCKED (`WRITE_PAUSED_PENDING_RESOLUTION`) with zero DB writes.
 * 3. Only after user explicitly clicks Dismiss (`btn_dismiss_restored_write`) can new writes proceed.
 */
@RunWith(AndroidJUnit4::class)
class Phase2PreHardeningRestartTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun phase1StartSlowWriteAndLeavePersistedUnresolvedJournal() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        app.pendingWriteJournal.clear()

        val apps = app.gateway.rescanApps()
        val slowApp = apps.firstOrNull { it.appId == "paos.test.slow" }
        assertNotNull("Expected paos.test.slow fixture connected", slowApp)
        assertEquals(AppConnectionStatus.CONNECTED, slowApp!!.status)
        app.userSetLocalAppPermission(slowApp.identity, "slow.write", true).getOrThrow()

        val runtime = AgentRuntime(
            toolExecutor = GatewayAgentToolExecutor(app.gateway),
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
            },
            cloudEgressStore = InMemoryCloudEgressStore(),
            pendingWriteJournal = app.pendingWriteJournal
        )

        val slowProvider = object : ModelProvider {
            override val providerName = "RestartTest"
            override val modelId = "m1"
            override val providerFingerprint = "fp-restart-1"
            override val endpointHost = "localhost"
            override suspend fun complete(request: ModelRequest) = ModelResult.Success(
                null,
                listOf(ToolCallSpec("tc-slow-restart", "slow__create", """{"title":"ProcessKillSlowWrite","delayMs":3000}"""))
            )
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
        }

        // Launch slow write on background coroutine; do NOT await completion — wait until journal is persisted & IPC is in flight!
        CoroutineScope(Dispatchers.IO).launch {
            runtime.executeRun("Start slow write", emptyList(), slowProvider)
        }
        val deadline = System.currentTimeMillis() + 5_000L
        while (app.pendingWriteJournal.load() == null && System.currentTimeMillis() < deadline) {
            delay(25L)
        }
        val persisted = app.pendingWriteJournal.load()
        assertNotNull("Journal must be durably persisted BEFORE Binder IPC completes", persisted)
        assertEquals("slow.create", persisted!!.aapToolName)
        assertFalse("Journal must NEVER contain private title", persisted.toString().contains("ProcessKillSlowWrite"))
        // Immediately return so e2e-verify.sh kills com.paos.phoneagent via am force-stop while write is unresolved!
    }

    @Test
    fun phase2AfterForceStopVerifyUnresolvedWriteBlocksNewWritesUntilResolved() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()

        // 1. After am force-stop restart, persisted unresolved write MUST still exist and appear in Chat UI!
        val restored = app.pendingWriteJournal.load()
        assertNotNull("Persisted unresolved write must survive force-stop", restored)
        assertEquals("slow.create", restored!!.aapToolName)

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("card_restored_write").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("card_restored_write").assertIsDisplayed()

        // Wait for PAOS Notes discovery & grant notes.write + notes.read
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            app.gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = app.gateway.apps.value.first { it.appId == "paos.notes" }
        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
        }

        // 2. Starting new chat MUST NOT clear the persisted unresolved write lock!
        app.sessionController.startNewChat()
        assertNotNull("startNewChat must NOT clear persisted unresolved write", app.pendingWriteJournal.load())

        // 3. Attempting a new write MUST be blocked with WRITE_PAUSED_PENDING_RESOLUTION (zero DB inserts!)
        runBlocking {
            val freshRuntime = AgentRuntime(
                toolExecutor = GatewayAgentToolExecutor(app.gateway),
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
                },
                cloudEgressStore = InMemoryCloudEgressStore(),
                pendingWriteJournal = app.pendingWriteJournal
            )
            var turn = 0
            val provider = object : ModelProvider {
                override val providerName = "BlockedAfterRestart"
                override val modelId = "m1"
                override val providerFingerprint = "fp-blocked-restart"
                override val endpointHost = "localhost"
                override suspend fun complete(request: ModelRequest): ModelResult {
                    turn++
                    return if (turn == 1) {
                        ModelResult.Success(null, listOf(ToolCallSpec("tc-blocked-new", "notes__create", """{"title":"MustBeBlockedAfterRestart","content":"Blocked"}""")))
                    } else {
                        ModelResult.Success("Blocked by unresolved write.", emptyList())
                    }
                }
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
            }
            val blockedRes = freshRuntime.executeRun("Create new note", emptyList(), provider)
            assertEquals("WRITE_PAUSED_PENDING_RESOLUTION", blockedRes.toolRecords.single().status)

            val listRes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 50); put("offset", 0) })
            val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            assertTrue(items.none { it.jsonObject["title"]!!.jsonPrimitive.content == "MustBeBlockedAfterRestart" })
        }

        // 4. User explicitly clicks Dismiss in Chat UI -> clears persisted journal -> new write now succeeds!
        composeRule.onNodeWithTag("btn_dismiss_restored_write").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            app.pendingWriteJournal.load() == null
        }
        assertNull(app.pendingWriteJournal.load())

        runBlocking {
            val freshRuntime2 = AgentRuntime(
                toolExecutor = GatewayAgentToolExecutor(app.gateway),
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
                },
                cloudEgressStore = InMemoryCloudEgressStore(),
                pendingWriteJournal = app.pendingWriteJournal
            )
            var turn = 0
            val provider2 = object : ModelProvider {
                override val providerName = "AllowedAfterResolve"
                override val modelId = "m1"
                override val providerFingerprint = "fp-allowed-resolve"
                override val endpointHost = "localhost"
                override suspend fun complete(request: ModelRequest): ModelResult {
                    turn++
                    return if (turn == 1) {
                        ModelResult.Success(null, listOf(ToolCallSpec("tc-allowed-new", "notes__create", """{"title":"AllowedAfterResolveNote","content":"Committed cleanly"}""")))
                    } else {
                        ModelResult.Success("Created after resolution.", emptyList())
                    }
                }
                override suspend fun testConnection() = ConnectionTestReport(true, true, true, "OK")
            }
            val okRes = freshRuntime2.executeRun("Create note now", emptyList(), provider2)
            assertEquals(RunState.COMPLETED, okRes.finalState)
            val listRes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 50); put("offset", 0) })
            val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            assertTrue(items.any { it.jsonObject["title"]!!.jsonPrimitive.content == "AllowedAfterResolveNote" })
            app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
        }
    }
}
