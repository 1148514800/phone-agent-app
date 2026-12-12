package com.paos.phoneagent

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.CallHistoryEntry
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import kotlinx.coroutines.runBlocking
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
import java.util.UUID

/**
 * Phase 0.1 UI & Persisted PermissionStore Regression Tests (adapted to Phase 1 Chat/Apps/Settings navigation):
 * - Grants local permissions via Apps tab switches (persisted in SharedPrefsPermissionStore).
 * - Invokes manual notes.create via Settings -> Advanced Tool Console.
 * - Verifies grants & revocations survive `am force-stop` process restarts.
 */
@RunWith(AndroidJUnit4::class)
class PhoneAgentUiAndPersistenceTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun uiGrantCreateNoteAndVerifyPrivacySafeHistory() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway

        // Wait for initial rescan to discover PAOS Notes
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }

        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }
        runBlocking { app.userRevokeAllLocalAppPermissions(notesApp.identity).getOrThrow() }
        gateway.historyStore.clear()
        composeRule.waitForIdle()

        // 1. Grant notes.read and notes.write via Apps & Permissions tab
        composeRule.onNodeWithTag("tab_apps").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("screen_apps").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.notes"))
        composeRule.onNodeWithTag("header_app_paos.notes").performClick()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("switch_perm_paos.notes_notes.write"))
        composeRule.onNodeWithTag("switch_perm_paos.notes_notes.write").performClick()
        composeRule.waitUntil(5_000L) { gateway.permissionStore.isGranted(notesApp.identity, "notes.write") }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("switch_perm_paos.notes_notes.read"))
        composeRule.onNodeWithTag("switch_perm_paos.notes_notes.read").performClick()
        composeRule.waitUntil(5_000L) { gateway.permissionStore.isGranted(notesApp.identity, "notes.read") }

        assertTrue(gateway.permissionStore.isGranted(notesApp.identity, "notes.write"))
        assertTrue(gateway.permissionStore.isGranted(notesApp.identity, "notes.read"))

        // 2. Navigate to Settings -> Advanced Tool Console -> invoke notes.create manually
        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_about").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("btn_open_debug_console").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_open_debug_console").performScrollTo().performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("list_debug_tools").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("list_debug_tools").performScrollToNode(hasTestTag("btn_invoke_notes.create"))
        composeRule.onNodeWithTag("btn_invoke_notes.create").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("input_arg_title").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_arg_title").performTextReplacement("UI_Agent_Created_Note")
        composeRule.onNodeWithTag("input_arg_content").performTextReplacement("Created_via_Phone_Agent_UI")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("btn_execute_tool").performScrollTo().performClick()

        // Phase 3 Section 4.1: Manual Debug writes now route strictly through unified SecureToolExecutor
        // and require explicit user write confirmation via the shared approval modal!
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("btn_approve_action").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_approve_action").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("txt_tool_result_header").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("SUCCESS", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        // 3. Verify privacy-safe persisted history has ZERO argument values
        val entries = gateway.historyStore.history.value
        assertTrue("Expected call history entry recorded", entries.isNotEmpty())
        val latest = entries.first()
        assertEquals("notes.create", latest.toolName)
        assertTrue(latest.success)
        val rawHistoryJson = AapCodec.json.encodeToString(CallHistoryEntry.serializer(), latest)
        assertFalse("Title must not be stored in call history", rawHistoryJson.contains("UI_Agent_Created_Note"))
        assertFalse("Content must not be stored in call history", rawHistoryJson.contains("Created_via_Phone_Agent_UI"))
    }

    @Test
    fun verifyPersistedGrantAfterRestartReadsUiNoteAndRevokesViaUi() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }

        assertTrue("notes.write grant must persist across restart", gateway.permissionStore.isGranted(notesApp.identity, "notes.write"))
        assertTrue("notes.read grant must persist across restart", gateway.permissionStore.isGranted(notesApp.identity, "notes.read"))

        runBlocking {
            val listRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 50); put("offset", 0) }
            )
            assertTrue("Persisted notes.read grant should allow notes.list: ${listRes.rawResponseJson}", listRes.envelope.isSuccess)
            val items = listRes.envelope.result!!["output"]!!.jsonObject["items"]!!.jsonArray

            val notesUiItem = items.firstOrNull {
                it.jsonObject["title"]!!.jsonPrimitive.content == "UI_Created_Note_Phase01"
            }?.jsonObject
            assertNotNull("Expected note created in Notes Compose UI to be visible via notes.list", notesUiItem)

            val noteId = notesUiItem!!["noteId"]!!.jsonPrimitive.content
            val getRes = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.get",
                arguments = buildJsonObject { put("noteId", noteId) }
            )
            assertTrue("notes.get failed: ${getRes.rawResponseJson}", getRes.envelope.isSuccess)
            assertEquals(
                "Typed_via_real_Notes_Compose_UI",
                getRes.envelope.result!!["output"]!!.jsonObject["content"]!!.jsonPrimitive.content
            )
        }

        // Revoke all permissions via Apps tab UI
        composeRule.onNodeWithTag("tab_apps").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("screen_apps").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("header_app_paos.notes"))
        composeRule.onNodeWithTag("header_app_paos.notes").performClick()
        composeRule.onNodeWithTag("screen_apps").performScrollToNode(hasTestTag("btn_revoke_all_paos.notes"))
        composeRule.onNodeWithTag("btn_revoke_all_paos.notes").performClick()
        composeRule.waitUntil(5_000L) { gateway.permissionStore.grantedFor(notesApp.identity).isEmpty() }

        assertFalse(gateway.permissionStore.isGranted(notesApp.identity, "notes.write"))
        assertFalse(gateway.permissionStore.isGranted(notesApp.identity, "notes.read"))
    }

    @Test
    fun verifyPersistedRevocationAfterRestartBlocksCalls() {
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = app.gateway

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            gateway.apps.value.any { it.appId == "paos.notes" && it.status == AppConnectionStatus.CONNECTED }
        }
        val notesApp = gateway.apps.value.first { it.appId == "paos.notes" }

        assertFalse(gateway.permissionStore.isGranted(notesApp.identity, "notes.write"))
        assertFalse(gateway.permissionStore.isGranted(notesApp.identity, "notes.read"))

        runBlocking {
            val readDenied = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.list",
                arguments = buildJsonObject { put("limit", 10) }
            )
            assertTrue(readDenied.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, readDenied.envelope.error?.data?.errorType)

            val writeDenied = gateway.callTool(
                appId = "paos.notes",
                toolName = "notes.create",
                arguments = buildJsonObject { put("title", "Blocked"); put("content", "Blocked") },
                idempotencyKey = "revoked-${UUID.randomUUID().toString().take(8)}"
            )
            assertTrue(writeDenied.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, writeDenied.envelope.error?.data?.errorType)
        }
    }
}
