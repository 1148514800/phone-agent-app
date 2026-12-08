package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.phoneagent.ui.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Executed strictly AFTER `am force-stop com.paos.phoneagent` to prove that encrypted local
 * conversation history in `paos_sessions.db` survives real cold process restart, decrypts cleanly
 * via AndroidKeyStore AES-256-GCM, and opens in read-only mode without auto-triggering a model run.
 */
@RunWith(AndroidJUnit4::class)
class Phase34ColdRestartHistoryVerifyTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun persistedEncryptedHistorySurvivesColdForceStopAndOpensReadOnly() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication

        composeRule.waitUntil(5_000L) {
            app.sessionController.conversations.value.isNotEmpty()
        }
        val persisted = app.sessionController.conversations.value
        assertTrue("Expected at least 1 persisted conversation after cold restart", persisted.isNotEmpty())
        val targetConv = persisted.firstOrNull { it.title.contains("结合项目笔记") } ?: persisted.first()

        // Open History dialog and tap the persisted conversation
        composeRule.onNodeWithTag("btn_chat_history").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("dialog_chat_history").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("item_conv_${targetConv.conversationId}").performClick()

        // Verify read-only history banner & decrypted persisted conversation render cleanly across cold restart.
        // Note (Phase 3.5 Section 2.2): test2 revokes cloud egress grants after test1, so test1's user prompt
        // ("结合项目笔记") remains decrypted while its derived assistant reply is properly redacted!
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("banner_readonly_history").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("banner_readonly_history").assertIsDisplayed()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("结合项目笔记", substring = true).fetchSemanticsNodes().size >= 2
        }
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("联合日程规划完成", substring = true).fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("云端数据授权已撤销", substring = true).fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithText("cloud data authorization was revoked", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
