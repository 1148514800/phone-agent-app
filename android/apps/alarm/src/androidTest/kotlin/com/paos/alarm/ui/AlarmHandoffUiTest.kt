package com.paos.alarm.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.ring.AccessState
import com.paos.locale.PaosDesign
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlarmHandoffUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun registeredNotificationWarningKeepsNextAndControlsButErrorDoesNot() {
        val now = System.currentTimeMillis()
        val access = AccessState(
            exact = true, notifications = false, channelEnabled = true, channel = true,
            fullScreen = false, batteryExempt = false, backgroundRestricted = false, alarmMuted = false, dnd = false
        )
        val record = AlarmRecord(
            "registered", AlarmSpec(7, 30), 1, now, now, nextAt = now + 3_600_000,
            state = "SCHEDULED", issue = "NOTIFICATIONS_DISABLED"
        )
        var opened = 0
        var edits = 0
        val scheduled = mutableStateOf(true)
        compose.setContent {
            PaosDesign {
                AlarmHome(
                    records = listOf(if (scheduled.value) record else record.copy(state = "ERROR")),
                    access = access, busy = false, onEdit = { edits++ }, onToggle = { _, _ -> },
                    onDelete = {}, onSettings = {},
                    onOpenRinging = if (scheduled.value) ({ opened++ }) else null
                )
            }
        }
        compose.onNodeWithTag("alarm_assistant").assertIsDisplayed()
        compose.onNodeWithTag("alarm_open_ring").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, opened)
            assertEquals(0, edits)
        }
        compose.onNodeWithTag("alarm_next").assertExists().performClick()
        compose.runOnIdle {
            assertEquals(1, edits)
            scheduled.value = false
        }
        compose.onNodeWithTag("alarm_open_ring").assertDoesNotExist()
        compose.onNodeWithTag("alarm_next").assertDoesNotExist()
        compose.onNodeWithTag("alarm_access_warning").assertExists()
    }
}
