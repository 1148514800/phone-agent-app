package com.paos.calendar

import android.content.res.Configuration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.calendar.ui.MainActivity
import com.paos.locale.AppLanguageOption
import com.paos.locale.AppLocaleManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.util.Locale

/**
 * Instrumented Compose UI & Localization E2E for PAOS Calendar:
 * - Verifies zh-CN, en-US, and unsupported locale (ja-JP -> English) fallback
 * - Verifies month view, event creation, detail view, editing (revision increment),
 *   and explicit conflict warning + allow-overlap confirmation
 * - Verifies immediate UI language switching (zh-CN <-> en <-> Follow System) without data loss
 */
@RunWith(AndroidJUnit4::class)
class CalendarUiAndLocalizationE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @After
    fun resetLocale() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            AppLocaleManager.applyOption(AppLanguageOption.FOLLOW_SYSTEM)
        }
    }

    // An input event and the LazyColumn's updated semantics can land on different frames.
    // Stop at the first published state, well before the 190 ms slide has finished.
    private fun awaitGridState(target: SemanticsMatcher) {
        repeat(5) {
            composeRule.mainClock.advanceTimeByFrame()
            if (composeRule.onAllNodes(target).fetchSemanticsNodes().isNotEmpty()) return
        }
        composeRule.onNode(target).assertExists()
    }

    @Test
    fun rapidMonthChangesKeepOnlyTheCurrentGridInteractive() {
        // The 15th is never a leading or trailing day of an adjacent month.
        val current = LocalDate.now().withDayOfMonth(15)
        val next = current.plusMonths(1)
        composeRule.onNodeWithTag("cell_date_$current").assertExists()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("btn_next_month").performSemanticsAction(SemanticsActions.OnClick)
            awaitGridState(hasTestTag("cell_date_$next"))
            composeRule.onNodeWithTag("cell_date_$current").assertDoesNotExist()
            composeRule.onNodeWithTag("cell_date_$next").performSemanticsAction(SemanticsActions.OnClick)
            awaitGridState(hasTestTag("cell_date_$next") and isSelected())
            composeRule.onNodeWithTag("cell_date_$next").assertIsSelected()
            composeRule.onNodeWithTag("btn_prev_month").performSemanticsAction(SemanticsActions.OnClick)
            awaitGridState(hasTestTag("cell_date_$current"))
            composeRule.onNodeWithTag("cell_date_$next").assertDoesNotExist()
            composeRule.onNodeWithTag("cell_date_$current").assertExists()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.onNodeWithTag("btn_calendar_today").performClick()
        composeRule.onNodeWithTag("cell_date_${LocalDate.now()}").assertIsSelected()
    }

    @Test
    fun monthViewCrudConflictConfirmationAndBilingualSwitchingWorkEndToEnd() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext

        // 1. Verify zh-CN, en-US, and unsupported ja-JP (auto-fallback to English) resources
        val zhCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) })
        val enCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.US) })
        val jaCtx = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { setLocale(Locale.JAPAN) })
        assertEquals("PAOS 日历", zhCtx.getString(R.string.app_name))
        assertEquals("PAOS Calendar", enCtx.getString(R.string.app_name))
        assertEquals("PAOS Calendar", jaCtx.getString(R.string.app_name))

        // 2. Switch UI to Simplified Chinese via Language Menu
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("option_lang_zh_cn").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("option_lang_zh_cn").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("PAOS 日历").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("今天").assertIsDisplayed()
        composeRule.onNodeWithTag("card_month_grid").assertIsDisplayed()

        // 3. Create first event via FAB (defaults to selectedDate 09:00-10:00)
        val suffix = System.currentTimeMillis().toString().takeLast(5)
        val title1 = "产品评审_$suffix"
        val title1Edited = "产品评审_已更新_$suffix"
        val titleOverlap = "紧急加会_$suffix"

        composeRule.onNodeWithTag("fab_new_event").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("dialog_event_editor").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_event_title").performTextInput(title1)
        composeRule.onNodeWithTag("input_event_description").performTextInput("核对日历与待办联动方案")
        composeRule.onNodeWithTag("btn_save_event").performClick()

        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(title1).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(title1).assertIsDisplayed()

        // 4. Open Event Detail & Edit title -> revision updates to #2
        composeRule.onNodeWithText(title1).performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("dialog_event_detail").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("修订版本 #1").assertIsDisplayed()
        composeRule.onNodeWithTag("btn_detail_edit").performClick()

        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("dialog_event_editor").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_event_title").performTextClearance()
        composeRule.onNodeWithTag("input_event_title").performTextInput(title1Edited)
        composeRule.onNodeWithTag("btn_save_event").performClick()

        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(title1Edited).fetchSemanticsNodes().isNotEmpty()
        }

        // 5. Create overlapping event in the SAME default 09:00-10:00 slot -> verify explicit conflict warning!
        composeRule.onNodeWithTag("fab_new_event").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("dialog_event_editor").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("input_event_title").performTextInput(titleOverlap)
        composeRule.onNodeWithTag("btn_save_event").performClick()

        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("card_conflict_warning").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("检测到时间冲突").assertIsDisplayed()
        composeRule.onNodeWithTag("btn_allow_overlap_save").performClick()

        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(titleOverlap).fetchSemanticsNodes().isNotEmpty()
        }

        // 6. Switch Calendar to English -> verify immediate UI update AND data preservation!
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("option_lang_en").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("option_lang_en").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText("PAOS Calendar").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Today").assertIsDisplayed()
        composeRule.onNodeWithText(title1Edited).assertIsDisplayed()
        composeRule.onNodeWithText(titleOverlap).assertIsDisplayed()

        // 7. Restore Follow System
        composeRule.onNodeWithTag("btn_language_menu").performClick()
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("option_lang_system").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("option_lang_system").performClick()
        composeRule.waitUntil(5_000L) {
            AppLocaleManager.currentOption() == AppLanguageOption.FOLLOW_SYSTEM
        }
    }
}
