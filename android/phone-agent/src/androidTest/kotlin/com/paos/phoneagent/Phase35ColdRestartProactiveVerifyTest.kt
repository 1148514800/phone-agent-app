package com.paos.phoneagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
 * to verify encrypted proactive scheduled tasks and run history survive cold process restarts
 * and render cleanly in the new Tasks / 任务 tab (Phase 3.5 Section 11 Scenario E).
 */
@RunWith(AndroidJUnit4::class)
class Phase35ColdRestartProactiveVerifyTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun persistedEncryptedProactiveTasksAndRunsSurviveColdForceStop() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PhoneAgentApplication
        val tasks = runBlocking { app.scheduleRepository.listTasks() }
        assertTrue("Encrypted scheduled tasks must survive cold force-stop restart!", tasks.isNotEmpty())
        val taskWithRuns = tasks.firstOrNull { t ->
            runBlocking { app.scheduleRepository.listRunsForTask(t.taskId) }.isNotEmpty()
        }
        assertTrue("Encrypted task run records must survive cold force-stop restart!", taskWithRuns != null)

        // Open Tasks tab in Compose UI and verify persisted task card & run history dialog render cleanly
        composeRule.onNodeWithTag("tab_tasks").performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("list_proactive_tasks").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("list_proactive_tasks")
            .performScrollToNode(hasTestTag("card_task_${taskWithRuns!!.taskId}"))
        composeRule.onNodeWithTag("card_task_${taskWithRuns.taskId}").assertIsDisplayed()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("btn_task_history_${taskWithRuns.taskId}").performClick()
        composeRule.waitUntil(8_000L) {
            composeRule.onAllNodesWithTag("dialog_task_runs").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("btn_task_runs_close").performClick()
    }
}
