package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.phoneagent.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Executed AFTER `am force-stop com.paos.phoneagent` in `scripts/e2e-verify.sh`
 * to verify encrypted Long-Term Memories in `paos_memory.db` survive cold process restarts
 * and render cleanly in Settings -> Long-Term Memory UI (Phase 3.6 Section 14 Scenario A).
 */
@RunWith(AndroidJUnit4::class)
class Phase36ColdRestartMemoryVerifyTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun persistedEncryptedMemoriesSurviveColdForceStopAndRenderInSettingsUi() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val entries = runBlocking { app.memoryRepository.listActive() }
        assertTrue("Encrypted long-term memories in paos_memory.db must survive cold force-stop!", entries.isNotEmpty())

        composeRule.onNodeWithTag("tab_settings").performClick()
        composeRule.onNodeWithTag("header_settings_privacy").performScrollTo().performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("btn_open_memory_manager").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_open_memory_manager").performScrollTo().performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("screen_memory").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_memory_stats").assertIsDisplayed()
        composeRule.onNodeWithTag("card_memory_${entries.first().memoryId}").assertIsDisplayed()
    }
}
