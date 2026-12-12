package com.paos.phoneagent

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gateway.AppConnectionStatus
import com.paos.model.openai.ModelProviderConfig
import com.paos.phoneagent.ui.MainActivity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1 Android Integration & Compose UI E2E Tests:
 * 1. Phone Agent boots directly to Chat Home screen (not debug console).
 * 2. Model API configuration saves via Settings UI with Android Keystore encryption,
 *    persists across `am force-stop`, never stores plaintext API key, and requires key
 *    re-entry on Base URL change.
 * 3. Local Loopback Mock HTTP Server drives REAL OpenAiCompatibleModelProvider -> REAL AgentRuntime
 *    -> REAL GatewayAgentToolExecutor -> REAL Binder IPC -> REAL Notes APP Room DB:
 *    - User approves write in Chat UI -> real note persisted in Notes APP.
 *    - User denies write in Chat UI -> zero new note persisted in Notes APP.
 *    - Local notes.read granted + Cloud Egress OFF -> user denies egress -> private body NEVER enters HTTP body.
 *    - Permission revocation removes tools from AgentToolExecutor.
 */
@RunWith(AndroidJUnit4::class)
class Phase1AgentE2eUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchesDirectlyToChatAndSavesEncryptedModelConfigViaSettingsUi() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        app.modelConfigStore.clearAll()

        // 1. Default home screen MUST be Chat
        composeRule.onNodeWithTag("screen_chat").assertIsDisplayed()

        // 2. Open Settings tab and configure HTTPS model + API Key via UI
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_models").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("input_base_url").fetchSemanticsNodes().isNotEmpty()
        }

        val testSecretKey = "sk-paos-keystore-verify-secret-42"
        composeRule.onNodeWithTag("input_provider_name").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("input_provider_name").performTextInput("TestOpenAI")
        composeRule.onNodeWithTag("input_base_url").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("input_base_url").performTextInput("https://api.example.test/v1")
        composeRule.onNodeWithTag("input_api_key").performScrollTo().performTextInput(testSecretKey)
        composeRule.onNodeWithTag("input_model_id").performScrollTo().performTextClearance()
        composeRule.onNodeWithTag("input_model_id").performTextInput("gpt-4o-mini-test")
        composeRule.onNodeWithTag("btn_save_model_config").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("txt_save_feedback")
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Verify Keystore-backed encryption: raw SharedPreferences MUST NOT contain plaintext API key
        val rawSecretPrefs = app.getSharedPreferences("paos_secure_model_secrets_v1", Context.MODE_PRIVATE)
        val rawAll = rawSecretPrefs.all.toString()
        assertFalse("Plaintext API key must NEVER be stored in SharedPreferences", rawAll.contains(testSecretKey))
        assertEquals(testSecretKey, app.secretStore.getApiKeyForBaseUrl("https://api.example.test/v1"))

        // Changing Base URL without re-entering key MUST be rejected (prevents sending old key to new host)
        val changeAttempt = app.modelConfigStore.saveConfig(
            ModelProviderConfig("OtherProvider", "https://evil.example.test/v1", "gpt-4o"),
            newApiKey = null
        )
        assertTrue("Changing base URL without re-confirming key must fail", changeAttempt.isFailure)

        // Verify case-preserving URL path binding: /v1/CasePath != /v1/casepath
        app.secretStore.saveApiKey("sk-case-secret", "https://API.EXAMPLE.TEST:443/v1/CasePath/")
        assertEquals("sk-case-secret", app.secretStore.getApiKeyForBaseUrl("https://api.example.test/v1/CasePath"))
        assertEquals(null, app.secretStore.getApiKeyForBaseUrl("https://api.example.test/v1/casepath"))

        // Restore valid HTTPS config for restart persistence check
        val restored = app.modelConfigStore.saveConfig(
            ModelProviderConfig("TestOpenAI", "https://api.example.test/v1", "gpt-4o-mini-test"),
            newApiKey = testSecretKey
        )
        assertTrue(restored.isSuccess)
    }

    @Test
    fun verifyModelConfigPersistedAcrossRestart() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val state = app.modelConfigStore.state.value
        assertTrue("Expected model config + Keystore key to survive force-stop restart", state.isReady)
        assertEquals("TestOpenAI", state.config?.providerName)
        assertEquals("https://api.example.test/v1", state.config?.baseUrl)
        assertEquals("gpt-4o-mini-test", state.config?.modelId)
        assertEquals("sk-paos-keystore-verify-secret-42", app.secretStore.getApiKeyForBaseUrl("https://api.example.test/v1"))
    }

    @Test
    fun mockHttpDrivesRealBinderNotesApproveRejectCloudEgressAndRevocation() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val session = app.sessionController

        // Wait for PAOS Notes discovery
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }

        // Grant local notes.write + notes.read, keep Cloud Egress strictly OFF!
        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userRevokeAllCloudEgress().getOrThrow()
        }
        session.startNewChat()

        val scenario = AtomicInteger(0) // 1=approve-create, 2=reject-create, 3=egress-deny-get, 4=revoked-chat
        val turnInScenario = AtomicInteger(0)
        var targetReadNoteId = ""

        LoopbackMockHttpServer { req ->
            val t = turnInScenario.incrementAndGet()
            when (scenario.get()) {
                1 -> if (t == 1) {
                    200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p1-create","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"Phase1_Chat_Approved_Note\",\"content\":\"Created_by_Agent_via_real_Binder_after_UI_approval\"}"}}]}}]}"""
                } else {
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done! Created Phase1_Chat_Approved_Note."}}]}"""
                }
                2 -> if (t == 1) {
                    200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p1-reject","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"Phase1_Chat_Rejected_Note\",\"content\":\"Should_never_be_inserted\"}"}}]}}]}"""
                } else {
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Okay, I did not create that note."}}]}"""
                }
                3 -> if (t == 1) {
                    200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-p1-get","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"$targetReadNoteId\"}"}}]}}]}"""
                } else {
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Cloud upload was denied, so I cannot summarize your private note."}}]}"""
                }
                else -> {
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"No tools available."}}]}"""
                }
            }
        }.use { server ->
            val saveRes = app.modelConfigStore.saveConfig(
                ModelProviderConfig(
                    providerName = "LocalMockLLM",
                    baseUrl = server.baseUrl,
                    modelId = "mock-tool-gpt",
                    timeoutMs = 15_000L,
                    maxOutputTokens = 256,
                    allowInsecureHttpForTests = true
                ),
                newApiKey = "sk-mock-local-e2e-key"
            )
            assertTrue("Failed to save mock config: ${saveRes.exceptionOrNull()}", saveRes.isSuccess)

            // === Scenario 1: Chat triggers notes.create -> User APPROVES write -> Egress prompt for write metadata output -> DENY egress ===
            // Verifies BOTH: (a) note commits locally into Notes Room DB, AND (b) write approval != cloud egress authorization!
            scenario.set(1)
            turnInScenario.set(0)
            val beforeCreateReqCount = server.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Create a note for Phase 1")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_approve_action").performClick()

            // Unified privacy policy checks write return payload too! Deny cloud egress for write output:
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_egress_deny").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Done! Created Phase1_Chat_Approved_Note.", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // Confirm real note exists in Notes Room DB over Binder and capture its noteId
            runBlocking {
                val listRes = gateway.callTool(
                    appId = "paos.notes",
                    toolName = "notes.list",
                    arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
                )
                assertTrue(listRes.envelope.isSuccess)
                val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                val created = items.firstOrNull {
                    it.jsonObject["title"]!!.jsonPrimitive.content == "Phase1_Chat_Approved_Note"
                }?.jsonObject
                assertNotNull("Approved note must exist in real Notes Room DB", created)
                targetReadNoteId = created!!["noteId"]!!.jsonPrimitive.content
            }

            // Verify write's returned noteId was NOT leaked to cloud HTTP request after denying egress!
            val createPhaseRequests = server.capturedRequests.drop(beforeCreateReqCount)
            assertEquals(2, createPhaseRequests.size)
            assertFalse(
                "Write output noteId must NOT leak into HTTP body when cloud egress was denied!",
                createPhaseRequests[1].body.contains(targetReadNoteId)
            )
            assertTrue(createPhaseRequests[1].body.contains("CLOUD_EGRESS_DENIED"))

            // === Scenario 2: Chat triggers notes.create -> User DENIES -> Zero row in Notes Room DB ===
            scenario.set(2)
            turnInScenario.set(0)
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Create a rejected note")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_deny_action").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_deny_action").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Okay, I did not create that note.", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            runBlocking {
                val listRes = gateway.callTool(
                    appId = "paos.notes",
                    toolName = "notes.list",
                    arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
                )
                val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray
                assertTrue(
                    "Rejected note must NOT exist in Notes Room DB",
                    items.none { it.jsonObject["title"]!!.jsonPrimitive.content == "Phase1_Chat_Rejected_Note" }
                )
            }

            // === Scenario 3: Local notes.read granted + Cloud Egress OFF -> User DENIES egress -> Private content NEVER sent over HTTP ===
            scenario.set(3)
            turnInScenario.set(0)
            val beforeEgressReqCount = server.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Read and summarize my note")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithTag("btn_egress_deny").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("btn_egress_deny").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Cloud upload was denied", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            val egressPhaseRequests = server.capturedRequests.drop(beforeEgressReqCount)
            assertEquals(2, egressPhaseRequests.size)
            egressPhaseRequests.forEach { captured ->
                assertFalse(
                    "Private note content must NEVER enter HTTP body when cloud egress is denied!",
                    captured.body.contains("Created_by_Agent_via_real_Binder_after_UI_approval")
                )
            }
            assertTrue(egressPhaseRequests[1].body.contains("CLOUD_EGRESS_DENIED"))

            // === Scenario 4: Revoke local permissions -> Next model turn receives ZERO tools ===
            runBlocking { app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow() }
            scenario.set(4)
            turnInScenario.set(0)
            val beforeRevokedCount = server.capturedRequests.size
            composeRule.onNodeWithTag("input_chat_message").performTextInput("Hello again")
            composeRule.onNodeWithTag("btn_send_chat").performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("No tools available.", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val revokedReqJson = Json.parseToJsonElement(server.capturedRequests.drop(beforeRevokedCount).single().body).jsonObject
            assertFalse("After revoking all app permissions, model request must have no tools", revokedReqJson.containsKey("tools"))

            // Clean up mock config
            app.modelConfigStore.clearAll()
        }
    }

    /**
     * Phase 1.1 Tests #6, #7, #11 over REAL Android SessionController + ModelConfigStore +
     * SharedPrefsCloudEgressStore + Binder Notes + TWO LoopbackMockHttpServers:
     * - Model A reads private note from Notes APP & summarizes it.
     * - Switching to Model B isolates old session -> Model B's HTTP request body contains ZERO private summary.
     * - Revoking cloud egress for Model A scrubs context -> subsequent HTTP request to Model A contains ZERO revoked summary.
     * - Starting New Chat while an old task is in flight -> old task's late response NEVER pollutes the new session.
     */
    @Test
    fun verifyModelSwitchRevocationAndNewChatSessionIsolationOverRealHttpAndBinder() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway
        val session = app.sessionController

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        runBlocking {
            app.userSetLocalAppPermission(notesApp.identity, "notes.read", true).getOrThrow()
            app.userSetLocalAppPermission(notesApp.identity, "notes.write", true).getOrThrow()
            app.userRevokeAllCloudEgress().getOrThrow()
        }
        session.startNewChat()

        // Create a real note in Notes APP over Binder with a unique private marker
        val uniquePrivateMarker = "PRIVATE_PHASE1_1_ISOLATION_TOKEN_6021"
        val targetNoteId = runBlocking {
            val createRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject {
                    put("title", "IsolationNote")
                    put("content", uniquePrivateMarker)
                },
                idempotencyKey = "iso-note-${System.currentTimeMillis()}"
            )
            assertTrue(createRes.envelope.isSuccess)
            createRes.envelope.result!!["output"]!!.jsonObject["noteId"]!!.jsonPrimitive.content
        }

        val modeA = AtomicInteger(1) // 1=read+summarize, 2=post-revoke followup, 3=slow-late-response
        val turnA = AtomicInteger(0)

        LoopbackMockHttpServer { _ ->
            when (modeA.get()) {
                1 -> if (turnA.incrementAndGet() == 1) {
                    200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-iso-get","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"$targetNoteId\"}"}}]}}]}"""
                } else {
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Model A summary: $uniquePrivateMarker"}}]}"""
                }
                2 -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Model A post-revoke reply"}}]}"""
                else -> {
                    Thread.sleep(700L)
                    200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"STALE_LATE_RESPONSE_MUST_NOT_APPEAR"}}]}"""
                }
            }
        }.use { serverA ->
            LoopbackMockHttpServer { _ ->
                200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Hello from Model B"}}]}"""
            }.use { serverB ->
                val cfgA = ModelProviderConfig("ModelA", serverA.baseUrl, "model-a", allowInsecureHttpForTests = true)
                val cfgB = ModelProviderConfig("ModelB", serverB.baseUrl, "model-b", allowInsecureHttpForTests = true)

                assertTrue(app.modelConfigStore.saveConfig(cfgA, "sk-key-a").isSuccess)
                runBlocking {
                    app.userSetCloudEgress(
                        notesApp.identity.grantScopeKey,
                        cfgA.computeFingerprint(),
                        com.paos.agent.core.CloudEgressDataScope.PRIVATE_CONTENT,
                        granted = true
                    ).getOrThrow()
                }

                // 1. Model A reads & summarizes private note
                session.sendMessage("Read my IsolationNote")
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    session.messages.value.any { !it.isUser && it.text.contains("Model A summary:") }
                }

                // 2. Switch to Model B -> session MUST isolate -> Model B HTTP body MUST contain ZERO private marker!
                assertTrue(app.modelConfigStore.saveConfig(cfgB, "sk-key-b").isSuccess)
                val beforeB = serverB.capturedRequests.size
                session.sendMessage("What was in my previous note?")
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    session.messages.value.any { !it.isUser && it.text.contains("Hello from Model B") }
                }
                val reqB = serverB.capturedRequests.drop(beforeB).single()
                assertFalse(
                    "Model B HTTP request leaked Model A's private summary!",
                    reqB.body.contains(uniquePrivateMarker)
                )

                // 3. Switch back to Model A, read note again, then REVOKE cloud egress -> next HTTP body MUST contain ZERO private marker!
                assertTrue(app.modelConfigStore.saveConfig(cfgA, "sk-key-a").isSuccess)
                modeA.set(1)
                turnA.set(0)
                session.sendMessage("Read IsolationNote again")
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    session.messages.value.any { !it.isUser && it.text.contains("Model A summary:") }
                }

                // Revoke PRIVATE_CONTENT for Model A
                runBlocking {
                    app.userSetCloudEgress(
                        notesApp.identity.grantScopeKey,
                        cfgA.computeFingerprint(),
                        com.paos.agent.core.CloudEgressDataScope.PRIVATE_CONTENT,
                        granted = false
                    ).getOrThrow()
                }
                modeA.set(2)
                val beforeRevokedA = serverA.capturedRequests.size
                session.sendMessage("Repeat what you just read")
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    session.messages.value.any { !it.isUser && it.text.contains("Model A post-revoke reply") }
                }
                val reqAfterRevoke = serverA.capturedRequests.drop(beforeRevokedA).single()
                assertFalse(
                    "Post-revocation HTTP request leaked revoked private summary!",
                    reqAfterRevoke.body.contains(uniquePrivateMarker)
                )

                // 4. Start slow request on Model A, immediately tap New Chat -> late response MUST NOT pollute new session!
                modeA.set(3)
                session.sendMessage("Slow query before new chat")
                Thread.sleep(150L)
                session.startNewChat()
                Thread.sleep(1_000L)
                assertTrue(
                    "Stale response from cancelled old chat polluted new chat session: ${session.messages.value}",
                    session.messages.value.none { it.text.contains("STALE_LATE_RESPONSE_MUST_NOT_APPEAR") }
                )

                app.modelConfigStore.clearAll()
                runBlocking {
                    app.userRevokeAllCloudEgress().getOrThrow()
                    app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow()
                }
            }
        }
    }
}
