package com.paos.todo

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.todo.ui.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies PAOS Todo can run standalone without Phone Agent:
 * create todo via UI, filter Pending/Completed, and mark task completed.
 */
@RunWith(AndroidJUnit4::class)
class TodoUiComposeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun standaloneTodoCreateFilterAndCompleteFlowWorks() {
        composeRule.onNodeWithTag("screen_todo_home").assertIsDisplayed()

        // 1. Create a high-priority todo via FAB + dialog
        composeRule.onNodeWithTag("fab_new_todo").performClick()
        composeRule.onNodeWithTag("input_todo_title").performTextInput("UI_Manual_Todo_Task")
        composeRule.onNodeWithTag("input_todo_description").performTextInput("Created directly in standalone PAOS Todo UI")
        composeRule.onNodeWithTag("chip_priority_high").performClick()
        composeRule.onNodeWithTag("input_todo_due_date").performTextInput("2026-12-01")
        composeRule.onNodeWithTag("btn_save_todo").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("UI_Manual_Todo_Task").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("UI_Manual_Todo_Task").assertIsDisplayed()

        // 2. Filter Pending -> task visible
        composeRule.onNodeWithTag("filter_pending").performClick()
        composeRule.onNodeWithTag("filter_pending").assertIsSelected()
        composeRule.onNodeWithText("UI_Manual_Todo_Task").assertIsDisplayed()

        // 3. Mark completed via checkbox button
        composeRule.onNodeWithTag("btn_complete_UI_Manual_Todo_Task").performClick()

        // 4. Filter Completed -> task visible in Completed tab
        composeRule.onNodeWithTag("filter_completed").performClick()
        composeRule.onNodeWithTag("filter_completed").assertIsSelected()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("UI_Manual_Todo_Task").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("UI_Manual_Todo_Task").assertIsDisplayed()
        composeRule.onNodeWithTag("btn_complete_UI_Manual_Todo_Task").assertIsNotEnabled()

        // Create a second pending task so Agent can query both pending & completed tasks later
        composeRule.onNodeWithTag("filter_all").performClick()
        composeRule.onNodeWithTag("fab_new_todo").performClick()
        composeRule.onNodeWithTag("input_todo_title").performTextInput("UI_Manual_Pending_Task")
        composeRule.onNodeWithTag("input_todo_description").performTextInput("Pending task created via Todo UI")
        composeRule.onNodeWithTag("chip_priority_normal").performClick()
        composeRule.onNodeWithTag("btn_save_todo").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("UI_Manual_Pending_Task").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
