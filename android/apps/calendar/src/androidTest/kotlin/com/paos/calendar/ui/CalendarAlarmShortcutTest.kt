package com.paos.calendar.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.locale.PaosDesign
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarAlarmShortcutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyAnExplicitHandoffSubmitsTheSelectedOffset() {
        val offsets = mutableListOf<Int?>()
        compose.setContent {
            PaosDesign {
                CalendarAlarmDialog(onCancel = {}) { offsets.add(it) }
            }
        }
        val confirm = compose.onNodeWithTag("event_alarm_continue")
        for (preset in listOf("QUARTER", "HALF", "HOUR", "WAKE")) {
            compose.onNodeWithTag("event_alarm_$preset").performScrollTo().performClick()
            confirm.performClick()
        }
        compose.onNodeWithTag("event_alarm_CUSTOM").performScrollTo().performClick()
        confirm.assertIsNotEnabled()
        val custom = compose.onNodeWithTag("event_alarm_custom_minutes").performScrollTo()
        custom.performTextReplacement("0")
        confirm.assertIsNotEnabled()
        custom.performTextReplacement("10081")
        confirm.assertIsNotEnabled()
        custom.performTextReplacement("75")
        confirm.performClick()
        compose.runOnIdle {
            assertEquals(listOf(15, 30, 60, null, 75), offsets)
        }
    }
}
