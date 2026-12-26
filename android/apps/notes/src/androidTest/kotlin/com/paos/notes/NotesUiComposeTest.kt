package com.paos.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.notes.ui.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Supplementary Acceptance #2:
 * Drives the real PAOS Notes Compose UI (MainActivity): taps +, enters title & content,
 * taps Save, and confirms the persisted note renders in the UI so Phone Agent can read it.
 */
@RunWith(AndroidJUnit4::class)
class NotesUiComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun createNoteThroughRealNotesComposeUi() {
        composeRule.onNodeWithTag("fab_new_note").performClick()
        composeRule.onNodeWithTag("input_note_title").performTextInput("UI_Created_Note_Phase01")
        composeRule.onNodeWithTag("input_note_content").performTextInput("Typed_via_real_Notes_Compose_UI")
        composeRule.onNodeWithTag("btn_save_note").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("UI_Created_Note_Phase01").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("UI_Created_Note_Phase01").assertIsDisplayed()
        composeRule.onNodeWithText("UI_Created_Note_Phase01").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("btn_note_detail_back").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Typed_via_real_Notes_Compose_UI").assertIsDisplayed()
        composeRule.onNodeWithTag("btn_note_detail_back").performClick()
        composeRule.onNodeWithTag("btn_note_detail_back").assertDoesNotExist()
        composeRule.onNodeWithText("UI_Created_Note_Phase01").assertIsDisplayed()
    }
}
