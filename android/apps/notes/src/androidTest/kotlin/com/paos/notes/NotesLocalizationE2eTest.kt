package com.paos.notes

import android.content.res.Configuration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import com.paos.notes.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Phase 3.2 Localization E2E for PAOS Notes:
 * - Verifies default zh-CN / en / unsupported-locale fallback resource resolution.
 * - Verifies live switching English <-> Simplified Chinese via real UI picker.
 * - Verifies creating & viewing a note in Chinese UI without translating user content.
 * - Verifies restoring Follow System cleanly.
 */
@RunWith(AndroidJUnit4::class)
class NotesLocalizationE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun restoreFollowSystem() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    @Test
    fun notesResolvesSystemLocalesSwitchesZhAndEnAndCreatesChineseNote() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext

        // 1. Verify resource resolution under zh-CN, en-US, and unsupported fr-FR (auto-fallback to English)
        val zhCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val enCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.US) })
        val frCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.FRANCE) })
        assertEquals("PAOS 笔记", zhCtx.getString(R.string.app_name))
        assertEquals("PAOS Notes", enCtx.getString(R.string.app_name))
        assertEquals("PAOS Notes", frCtx.getString(R.string.app_name))

        // 2. Switch Notes UI to Simplified Chinese via top-bar language picker
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_zh_cn").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("PAOS 笔记").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_notes_title").assertTextEquals("PAOS 笔记")

        // 3. Create & query a note in Simplified Chinese UI
        val cnTitle = "中文笔记测试_Phase32"
        val cnBody = "用户输入的中文笔记正文，切换语言时绝不能被修改或翻译。"
        composeRule.onNodeWithTag("fab_new_note").performClick()
        composeRule.onNodeWithText("新建笔记").assertIsDisplayed()
        composeRule.onNodeWithTag("input_note_title").performTextInput(cnTitle)
        composeRule.onNodeWithTag("input_note_content").performTextInput(cnBody)
        composeRule.onNodeWithTag("btn_save_note").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(cnTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(cnTitle).performClick()
        composeRule.onNodeWithText("笔记详情").assertIsDisplayed()
        composeRule.onNodeWithText(cnBody).assertIsDisplayed()
        composeRule.onNodeWithTag("btn_note_detail_back").performClick()

        // 4. Switch Notes UI to English -> UI chrome updates to English while user's Chinese note remains intact!
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_en").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("PAOS Notes").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("txt_notes_title").assertTextEquals("PAOS Notes")
        composeRule.onNodeWithText(cnTitle).assertIsDisplayed()

        // 5. Restore Follow System
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.onNodeWithTag("option_lang_system").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            AppLocaleManager.currentOption() == AppLanguageOption.FOLLOW_SYSTEM
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("txt_notes_title").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
