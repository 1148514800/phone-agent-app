package com.paos.todo

import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.todo.data.TodoValues
import com.paos.todo.ui.MainActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Phase 3.2 Localization E2E for PAOS Todo:
 * - Verifies default zh-CN / en / unsupported-locale fallback resource resolution.
 * - Verifies switching zh-CN <-> en via real UI picker.
 * - Verifies creating & completing a todo in Chinese UI while DB keeps canonical English enums (high/pending/completed).
 * - Verifies restoring Follow System cleanly.
 */
@RunWith(AndroidJUnit4::class)
class TodoLocalizationE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun restoreFollowSystem() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun todoResolvesSystemLocalesSwitchesZhAndEnAndCreatesCompletesTodoPreservingDbEnums() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val app = ctx.applicationContext as TodoApplication

        // 1. Verify resource resolution under zh-CN, en-US, and unsupported de-DE (auto-fallback to English)
        val zhCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val enCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.US) })
        val deCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.GERMANY) })
        assertEquals("PAOS 待办", zhCtx.getString(R.string.app_name))
        assertEquals("PAOS Todo", enCtx.getString(R.string.app_name))
        assertEquals("PAOS Todo", deCtx.getString(R.string.app_name))

        // 2. Switch Todo UI to Simplified Chinese
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_zh_cn").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("PAOS 待办").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_todo_title").assertTextEquals("PAOS 待办")

        // 3. Create a high-priority todo in Simplified Chinese UI
        val cnTodoTitle = "中文待办测试_Phase32"
        composeRule.onNodeWithTag("fab_new_todo").performClick()
        composeRule.onNodeWithText("新建待办").assertIsDisplayed()
        composeRule.onNodeWithTag("input_todo_title").performTextInput(cnTodoTitle)
        composeRule.onNodeWithTag("chip_priority_high").performClick()
        composeRule.onNodeWithTag("btn_save_todo").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(cnTodoTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText("高")[0].assertIsDisplayed()

        // Verify Room DB keeps canonical English enums (priority='high', status='pending')!
        val createdEntity = runBlocking {
            app.repository.observeAllTodos().first().firstOrNull { it.title == cnTodoTitle }
        }
        assertNotNull(createdEntity)
        assertEquals(TodoValues.PRIORITY_HIGH, createdEntity!!.priority)
        assertEquals(TodoValues.STATUS_PENDING, createdEntity.status)

        // 4. Mark completed in Chinese UI -> verify DB stores status='completed' & Completed filter shows it
        composeRule.onNodeWithTag("btn_complete_$cnTodoTitle").performClick()
        composeRule.onNodeWithTag("filter_completed").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(cnTodoTitle).fetchSemanticsNodes().isNotEmpty()
        }
        val completedEntity = runBlocking {
            app.repository.observeAllTodos().first().firstOrNull { it.todoId == createdEntity.todoId }
        }
        assertEquals(TodoValues.STATUS_COMPLETED, completedEntity?.status)

        // 5. Switch Todo UI to English -> chrome updates while Chinese task title stays untouched
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_en").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("PAOS Todo").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_todo_title").assertTextEquals("PAOS Todo")
        composeRule.onNodeWithText(cnTodoTitle).assertIsDisplayed()

        // 6. Restore Follow System
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_system").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            AppLocaleManager.currentOption() == AppLanguageOption.FOLLOW_SYSTEM
        }
    }
}
