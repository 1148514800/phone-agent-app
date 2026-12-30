package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.agent.core.CloudEgressDataScope
import com.paos.gateway.AppConnectionStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 2 Multi-APP Discovery, Permission Isolation, Real Binder Todo Tools,
 * and Real Mock HTTP Cross-APP Collaboration E2E Tests:
 * - Simultaneous discovery of paos.notes + paos.todo and Apps UI rendering.
 * - Strict cross-APP permission & cloud egress isolation.
 * - Real Binder execution of all 4 Todo tools (todo.create, todo.list, todo.get, todo.complete).
 * - Mock HTTP + real AgentRuntime + real Gateway + real Binder + real Room DBs:
 *   Scenario A (Notes -> Todo: 2 consecutive approved writes),
 *   Scenario B (Todo -> Notes),
 *   Scenario C (Multi-APP combined query),
 *   Scenario D (Partial failure: approve 1st, reject 2nd; revoke Todo write),
 *   Per-APP Cloud Egress isolation verified against captured raw HTTP request bodies.
 */
@RunWith(AndroidJUnit4::class)
class Phase2MultiAppE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun verifySimultaneousDiscoveryPermissionIsolationAndAllTodoBinderTools() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        app.pendingWriteJournal.clear()

        // 1. Wait until BOTH paos.notes AND paos.todo are discovered and CONNECTED over real Binder IPC
        // Startup inventories packages only. Prepare just these two endpoints for the Binder assertions.
        runBlocking { gateway.ensureApps(setOf("paos.notes","paos.todo"), 12_000) }
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            val apps = gateway.apps.value
            apps.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED } &&
                apps.any { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        val todoApp = gateway.apps.value.first { it.appId == "paos.todo" }

        assertEquals(setOf("notes.create", "notes.list", "notes.get", "notes.delete"), notesApp.tools.map { it.name }.toSet())
        assertEquals(setOf("todo.create", "todo.list", "todo.get", "todo.complete", "todo.delete"), todoApp.tools.map { it.name }.toSet())

        // 2. Verify Phone Agent Apps tab displays BOTH apps and their available tools
        composeRule.onNodeWithTag("tab_apps").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("screen_apps").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.notes"))
        composeRule.onNodeWithTag("header_app_paos.notes").performClick()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("txt_tools_paos.notes"))
        composeRule.onNodeWithTag("txt_tools_paos.notes").assertIsDisplayed()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.todo"))
        composeRule.onNodeWithTag("header_app_paos.todo").performClick()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("txt_tools_paos.todo"))
        composeRule.onNodeWithTag("txt_tools_paos.todo").assertIsDisplayed()

        // 3. Verify strict permission isolation between Notes and Todo
        runBlocking {
            app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
            app.userRevokeAllLocalAppPermissions(todoApp.identity).getOrThrow()

            // Grant Notes ONLY -> Todo MUST be denied!
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            val deniedTodo = gateway.callTool("paos.todo", "todo.list", buildJsonObject {})
            assertTrue(deniedTodo.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, deniedTodo.envelope.error?.data?.errorType)

            // Revoke Notes, grant Todo ONLY -> Notes MUST be denied!
            app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.write", true).getOrThrow()
            val deniedNotes = gateway.callTool("paos.notes", "notes.list", buildJsonObject {})
            assertTrue(deniedNotes.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, deniedNotes.envelope.error?.data?.errorType)

            // 4. Verify all 4 Todo tools over REAL Binder IPC (including reading manual UI todos!)
            val listManual = gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("status", "all") })
            assertTrue("todo.list failed: ${listManual.rawResponseJson}", listManual.envelope.isSuccess)
            val manualItems = listManual.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
            assertTrue(
                "Agent must see manual task created in standalone Todo Compose UI",
                manualItems.any { it.jsonObject["title"]!!.jsonPrimitive.content == "UI_Manual_Pending_Task" }
            )

            // todo.create + idempotent replay
            val idemCreate = "binder-todo-${UUID.randomUUID().toString().take(10)}"
            val createArgs = buildJsonObject {
                put("title", "Binder_Direct_Todo")
                put("description", "Created via real Binder")
                put("priority", "high")
                put("dueDate", "2026-12-01")
            }
            val c1 = gateway.callTool("paos.todo", "todo.create", createArgs, idempotencyKey = idemCreate)
            assertTrue(c1.envelope.isSuccess)
            val todoId = c1.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content
            val cReplay = gateway.callTool("paos.todo", "todo.create", createArgs, idempotencyKey = idemCreate)
            assertTrue(cReplay.envelope.result!!["replayed"]!!.jsonPrimitive.boolean)
            assertEquals(todoId, cReplay.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content)

            // todo.get
            val got = gateway.callTool("paos.todo", "todo.get", buildJsonObject { put("todoId", todoId) })
            assertTrue(got.envelope.isSuccess)
            assertEquals("Created via real Binder", got.envelope.result!!["output"]!!.jsonObject["description"]!!.jsonPrimitive.content)

            // todo.complete + alreadyCompleted=true
            val comp1 = gateway.callTool("paos.todo", "todo.complete", buildJsonObject { put("todoId", todoId) }, idempotencyKey = "comp-1-${UUID.randomUUID().toString().take(8)}")
            assertTrue(comp1.envelope.isSuccess)
            assertFalse(comp1.envelope.result!!["output"]!!.jsonObject["alreadyCompleted"]!!.jsonPrimitive.boolean)

            val comp2 = gateway.callTool("paos.todo", "todo.complete", buildJsonObject { put("todoId", todoId) }, idempotencyKey = "comp-2-${UUID.randomUUID().toString().take(8)}")
            assertTrue(comp2.envelope.isSuccess)
            assertTrue(comp2.envelope.result!!["output"]!!.jsonObject["alreadyCompleted"]!!.jsonPrimitive.boolean)

            app.userRevokeAllLocalAppPermissions(todoApp.identity).getOrThrow()
        }
    }

    @Test
    fun verifyMockHttpCrossAppCollaborationAndPerAppPrivacyIsolation() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val session = app.sessionController
        app.pendingWriteJournal.clear()

        // Startup inventories packages only. Prepare just these two endpoints for the Binder assertions.
        runBlocking { gateway.ensureApps(setOf("paos.notes","paos.todo"), 12_000) }
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            val apps = gateway.apps.value
            apps.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED } &&
                apps.any { it.appId == "paos.todo" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        val todoApp = gateway.apps.value.first { it.appId == "paos.todo" }

        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.read", true).getOrThrow()
            app.userSetLocalAppPermission(todoApp.identity, "todo.write", true).getOrThrow()
            app.userRevokeAllCloudEgress().getOrThrow()
        }
        session.startNewChat()

        // Seed a project note in Notes APP + a private Todo in Todo APP over real Binder
        val todoSecretMarker = "TODO_PRIVATE_SECRET_PHASE2_8841"
        var projectNoteId = ""
        var secretTodoId = ""
        runBlocking {
            val nRes = gateway.callTool(
                "paos.notes",
                "notes.create",
                buildJsonObject {
                    put("title", "Project Dev Plan")
                    put("content", "Tasks to do: 1) Finalize Todo Binder tests (high). 2) Write App Dev Guide (normal).")
                },
                idempotencyKey = "seed-p2-note-${UUID.randomUUID().toString().take(8)}"
            )
            assertTrue(nRes.envelope.isSuccess)
            projectNoteId = nRes.envelope.result!!["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content

            val tRes = gateway.callTool(
                "paos.todo",
                "todo.create",
                buildJsonObject {
                    put("title", "Confidential_Todo_Item")
                    put("description", todoSecretMarker)
                    put("priority", "high")
                    put("dueDate", "2026-12-01")
                },
                idempotencyKey = "seed-p2-todo-${UUID.randomUUID().toString().take(8)}"
            )
            assertTrue(tRes.envelope.isSuccess)
            secretTodoId = tRes.envelope.result!!["output"]!!.jsonObject["todoId"]!!.jsonPrimitive.content
        }

        // Scenarios:
        // 1 = Notes -> Todo (notes.list -> notes.get -> 2 approved todo.create)
        // 2 = Todo -> Notes (todo.list -> todo.get -> approved notes.create)
        // 3 = Multi-APP combined query (notes.list + todo.list)
        // 4 = Partial failure (approve 1st todo.create, reject 2nd todo.create)
        // 5 = Per-APP Cloud Egress isolation (Notes cloud egress ON, Todo cloud egress OFF -> Todo secret NEVER in HTTP body)
        val scenario = AtomicInteger(0)
        val turn = AtomicInteger(0)

        LoopbackMockHttpServer { _ ->
            val t = turn.incrementAndGet()
            when (scenario.get()) {
                1 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-a1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":20}"}}]}}]}"""
                    2 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-a2","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"$projectNoteId\"}"}}]}}]}"""
                    3 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-a3","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase2_Todo_From_Notes_1\",\"description\":\"From dev note\",\"priority\":\"high\",\"dueDate\":\"2026-12-01\"}"}},{"id":"tc-a4","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase2_Todo_From_Notes_2\",\"description\":\"Write App Dev Guide\",\"priority\":\"normal\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario A complete: created 2 todos from your project note."}}]}"""
                }
                2 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-b1","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"all\"}"}}]}}]}"""
                    2 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-b2","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"Phase2_Daily_Summary_From_Todo\",\"content\":\"Summarized active todos from PAOS Todo.\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario B complete: saved Todo summary note."}}]}"""
                }
                3 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-c1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":10}"}},{"id":"tc-c2","type":"function","function":{"name":"todo__list","arguments":"{\"status\":\"pending\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario C complete: reviewed both Notes and pending Todos."}}]}"""
                }
                4 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-d1","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase2_Partial_Approved\",\"priority\":\"high\"}"}},{"id":"tc-d2","type":"function","function":{"name":"todo__create","arguments":"{\"title\":\"Phase2_Partial_Rejected\",\"priority\":\"low\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario D partial result: 1st todo created, 2nd todo rejected by user."}}]}"""
                }
                5 -> when (t) {
                    1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-e1","type":"function","function":{"name":"todo__get","arguments":"{\"todoId\":\"$secretTodoId\"}"}}]}}]}"""
                    else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Scenario E: Todo cloud upload denied."}}]}"""
                }
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done"}}]}"""
            }
        }.use { server ->
            val cfg = ModelProviderConfig(
                providerName = "Phase2MockLLM",
                baseUrl = server.baseUrl,
                modelId = "mock-multiapp-gpt",
                timeoutMs = 15_000L,
                maxOutputTokens = 256,
                allowInsecureHttpForTests = true
            )
            assertTrue(app.modelConfigStore.saveConfig(cfg, "sk-phase2-mock-key").isSuccess)
            val fp = cfg.computeFingerprint()

            // Grant Cloud Egress for BOTH Notes & Todo for Scenarios A–D
            runBlocking {
                app.userSetCloudEgress(notesApp.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
                app.userSetCloudEgress(notesApp.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
                app.userSetCloudEgress(todoApp.identity.grantScopeKey, fp, CloudEgressDataScope.APP_SUMMARY, true).getOrThrow()
                app.userSetCloudEgress(todoApp.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT, true).getOrThrow()
            }

            // Production projects verified receipts instead of displaying the provider's untrusted prose.
            fun verifyCreates(name: String, count: Int, partial: Boolean = false) {
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    val reply = session.messages.value.lastOrNull()
                    reply != null && !reply.isUser && !reply.isStreaming && reply.toolRecords.isNotEmpty()
                }
                val reply = session.messages.value.last()
                val run = checkNotNull(session.lastAutonomousResult.value)
                val receipts = reply.toolRecords.filter { it.aapToolName == name && it.status == "SUCCESS" }
                val expected = if (partial) "PARTIALLY_COMPLETED" else "COMPLETED"
                assertEquals("feedback=" + reply.text.take(180),expected,run.verification.status.name)
                assertEquals(if (partial) "FAILED" else "COMPLETED",run.runResult.finalState.name)
                assertEquals(count,receipts.size)
                assertEquals(count,receipts.mapNotNull { it.businessObjectId }.toSet().size)
                assertFalse(reply.hasUncertainWrite)
                assertFalse(reply.isError)
                assertTrue(reply.text,reply.text.contains(if (name=="notes.create") "Note created" else "To-do created") ||
                    reply.text.contains(if (name=="notes.create") "笔记已创建" else "待办已创建"))
                if (count>1) assertTrue(reply.text.contains("×$count"))
                if (partial) {
                    assertTrue(reply.text,reply.text.contains("部分完成") || reply.text.contains("Partially completed"))
                    assertTrue(reply.toolRecords.any { it.status=="USER_REJECTED" })
                }
                composeRule.onAllNodesWithText(reply.text,substring=true).fetchSemanticsNodes().also {
                    assertTrue("Receipt must be visible in chat",it.isNotEmpty())
                }
            }

            // === Scenario A: Notes -> Todo (2 consecutive approved todo.create writes) ===
            scenario.set(1)
            turn.set(0)
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Read my dev note and create todos")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 1st todo.create
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // Approve 2nd todo.create
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            verifyCreates("todo.create",2)

            // Confirm BOTH todos exist in real Todo Room DB over Binder!
            runBlocking {
                val tList = gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("limit", 50) })
                val titles = tList.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
                assertTrue("Expected Phase2_Todo_From_Notes_1 in real Todo DB", "Phase2_Todo_From_Notes_1" in titles)
                assertTrue("Expected Phase2_Todo_From_Notes_2 in real Todo DB", "Phase2_Todo_From_Notes_2" in titles)
            }

            // === Scenario B: Todo -> Notes ===
            scenario.set(2)
            turn.set(0)
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Summarize today's todos into a note")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            verifyCreates("notes.create",1)

            runBlocking {
                val nList = gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 50) })
                val titles = nList.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
                assertTrue("Expected Phase2_Daily_Summary_From_Todo in real Notes DB", "Phase2_Daily_Summary_From_Todo" in titles)
            }

            // === Scenario C: Multi-APP Combined Query ===
            scenario.set(3)
            turn.set(0)
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Check my notes and pending todos")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                session.messages.value.any { !it.isUser && it.text.contains("Scenario C complete") }
            }

            // === Scenario D: Partial Failure (approve 1st todo, reject 2nd todo) ===
            scenario.set(4)
            turn.set(0)
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Create two partial todos")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            // Approve 1st
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // Reject 2nd
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_deny_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_deny_action").performClick()

            verifyCreates("todo.create",1,true)

            runBlocking {
                val tList = gateway.callTool("paos.todo", "todo.list", buildJsonObject { put("limit", 50) })
                val titles = tList.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                    .map { it.jsonObject["title"]!!.jsonPrimitive.content }
                assertTrue("Approved 1st todo MUST persist", "Phase2_Partial_Approved" in titles)
                assertFalse("Rejected 2nd todo MUST NOT persist", "Phase2_Partial_Rejected" in titles)
            }

            // === Scenario E: Per-APP Cloud Egress Isolation (Notes egress ON, Todo egress REVOKED!) ===
            runBlocking { app.userRevokeCloudEgressForApp(todoApp.identity.grantScopeKey).getOrThrow() }
            session.startNewChat()
            scenario.set(5)
            turn.set(0)
            val beforeIsolationReqs = server.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Read confidential todo")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_egress_deny").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                session.messages.value.any { !it.isUser && it.text.contains("Scenario E") }
            }

            // CRITICAL PRIVACY ASSERTION: Notes cloud egress is STILL ON, yet Todo's private data MUST NOT enter HTTP body!
            val isolationReqs = server.capturedRequests.drop(beforeIsolationReqs)
            assertEquals(2, isolationReqs.size)
            isolationReqs.forEach { captured ->
                assertFalse(
                    "Todo private content leaked into HTTP body despite Todo cloud egress being revoked!",
                    captured.body.contains(todoSecretMarker)
                )
            }
            assertTrue(isolationReqs[1].body.contains("CLOUD_EGRESS_DENIED"))
            assertTrue(
                "Notes cloud egress MUST remain independently enabled after revoking Todo egress",
                app.cloudEgressStore.isAllowed(notesApp.identity.grantScopeKey, fp, CloudEgressDataScope.PRIVATE_CONTENT)
            )

            app.modelConfigStore.clearAll()
            runBlocking {
                app.userRevokeAllCloudEgress().getOrThrow()
                app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
                app.userRevokeAllLocalAppPermissions(todoApp.identity).getOrThrow()
            }
        }
    }

    @Test
    fun verifyNotesRemainsOperationalWhenTodoIsUninstalled() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val apps = app.gateway.rescanApps()
        val notesApp = apps.firstOrNull { it.appId == "paos.notes" }
        assertNotNull("Notes must remain discovered when Todo is uninstalled", notesApp)
        assertEquals(AppConnectionStatus.CONNECTED, notesApp!!.status)
        assertTrue("Todo should not be present after uninstall", apps.none { it.appId == "paos.todo" })

        app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
        val notesRes = app.gateway.callTool("paos.notes", "notes.list", buildJsonObject { put("limit", 10) })
        assertTrue("Notes call must succeed when Todo is absent", notesRes.envelope.isSuccess)

        val missingTodoRes = app.gateway.callTool("paos.todo", "todo.list", buildJsonObject {})
        assertTrue(missingTodoRes.envelope.isError)
        assertEquals(AapErrorType.APP_UNAVAILABLE.name, missingTodoRes.envelope.error?.data?.errorType)

        app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
    }
}
