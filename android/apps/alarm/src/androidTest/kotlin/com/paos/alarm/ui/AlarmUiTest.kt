package com.paos.alarm.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.RingEvent
import com.paos.alarm.ring.AccessPage
import com.paos.alarm.ring.AccessState
import com.paos.alarm.ring.AlarmTones
import com.paos.locale.PaosDesign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlarmUiTest {
    @get:Rule val compose = createComposeRule()

    private val access = AccessState(
        exact = true, notifications = true, channelEnabled = true, channel = true,
        fullScreen = true, batteryExempt = false, backgroundRestricted = false, alarmMuted = false, dnd = false
    )

    @Test
    fun homeExcludesBlockedAlarmsAndKeepsActionsSeparate() {
        val now = System.currentTimeMillis()
        val scheduled = AlarmRecord(
            "ok", AlarmSpec(7, 30, label = "Morning"), 1, now, now,
            nextAt = now + 3_600_000, state = "SCHEDULED"
        )
        val blocked = scheduled.copy(
            id = "blocked", nextAt = now + 60_000, state = "ERROR", issue = "NOTIFICATIONS_DISABLED"
        )
        val list = mutableStateOf(listOf(blocked, scheduled))
        var edited: AlarmRecord? = null
        var toggled: Boolean? = null
        var deleted: AlarmRecord? = null
        compose.setContent {
            PaosDesign {
                AlarmHome(list.value, access, false,
                    onEdit = { edited = it }, onToggle = { _, on -> toggled = on },
                    onDelete = { deleted = it }, onSettings = {})
            }
        }
        compose.onNodeWithTag("alarm_next").performClick()
        assertEquals(scheduled, edited)
        compose.onNodeWithTag("alarm_home").performScrollToNode(hasTestTag("alarm_toggle_ok"))
        compose.onNodeWithTag("alarm_toggle_ok").performScrollTo().performClick()
        assertEquals(false, toggled)
        assertNull(deleted)
        compose.onNodeWithTag("alarm_delete_ok").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(scheduled, deleted)
        compose.runOnIdle { list.value = listOf(blocked) }
        compose.onNodeWithTag("alarm_next").assertDoesNotExist()
    }

    @Test
    fun narrowEditorPreservesDraftAndSwitchesBetweenDateAndWeekdayRules() {
        val draft = mutableStateOf(AlarmSpec(9, 45, date = "2099-05-01"))
        var saved: AlarmSpec? = null
        compose.setContent {
            PaosDesign(dark = true) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.7f)) {
                    Box(Modifier.width(320.dp)) {
                        AlarmEditor(draft.value, existing = false, busy = false,
                            onChange = { draft.value = it }, onChooseTone = {}, onBack = {},
                            onSave = { saved = draft.value }, onDelete = {})
                    }
                }
            }
        }
        compose.onNodeWithTag("alarm_clear_date").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("alarm_repeat_31").performScrollTo().performClick().assertIsSelected()
        assertNull(draft.value.date)
        compose.onNodeWithTag("alarm_date").assertDoesNotExist()
        compose.onNodeWithTag("alarm_day_7").performScrollTo().assertIsOff().performClick().assertIsOn()
        assertEquals(31 or 64, draft.value.days)
        compose.onNodeWithTag("alarm_repeat_96").performScrollTo().performClick()
        assertEquals(96, draft.value.days)
        compose.onNodeWithTag("alarm_repeat_127").performScrollTo().performClick()
        compose.onNodeWithTag("alarm_snooze_5").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("alarm_snooze_15").performScrollTo().performClick()
        compose.onNodeWithTag("alarm_vibrate").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("alarm_gradual").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("alarm_enabled").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("alarm_label").performScrollTo().performTextInput("Breakfast")
        compose.onNodeWithTag("alarm_save").performClick()
        assertEquals(AlarmSpec(9, 45, label = "Breakfast", days = 127, vibrate = false,
            gradual = true, snoozeMinutes = 15, enabled = false), saved)
    }

    @Test
    fun lockedRingingHidesNamesAndBusyQueueCannotAcceptAnotherTap() {
        val locked = mutableStateOf(true)
        val busy = mutableStateOf(false)
        val first = RingEvent("a", "first", 0L, 0L, null, true, false, 5, "Private name")
        val active = mutableStateOf(first)
        val actions = mutableListOf<String>()
        compose.setContent {
            PaosDesign {
                RingScreen(active.value, !locked.value, busy.value, false) { action ->
                    actions += action
                    busy.value = true
                }
            }
        }
        compose.onNodeWithText("Private name").assertDoesNotExist()
        compose.runOnIdle { locked.value = false }
        compose.onNodeWithText("Private name").assertExists()
        compose.onNodeWithTag("alarm_ring_snooze").performClick()
        compose.runOnIdle {
            locked.value = true
            active.value = first.copy(token = "b", label = "Second name", snoozeMinutes = 15)
        }
        compose.onNodeWithText("Private name").assertDoesNotExist()
        compose.onNodeWithText("Second name").assertDoesNotExist()
        compose.onNodeWithTag("alarm_ring_dismiss").assertIsNotEnabled()
        compose.runOnIdle { busy.value = false }
        compose.onNodeWithTag("alarm_ring_dismiss").performClick()
        assertEquals(listOf("SNOOZE", "DISMISS"), actions)
    }

    @Test
    fun defaultAndOfflineTonesCanBeSelectedWithoutStartingPreview() {
        val selected = mutableStateOf<String?>(null)
        compose.setContent {
            PaosDesign {
                TonePicker(selected.value, false, onSelect = { selected.value = it }, onBack = {})
            }
        }
        compose.onNodeWithTag("alarm_tone_0").assertIsSelected()
        compose.onNodeWithTag("alarm_preview_1").assertExists()
        compose.onNodeWithTag("alarm_tone_1").performClick().assertIsSelected()
        assertEquals(AlarmTones.BEEP, selected.value)
        compose.onNodeWithTag("alarm_tone_0").performClick().assertIsSelected()
        assertNull(selected.value)
    }

    @Test
    fun reliabilityCheckOpensTheAffectedSetting() {
        var opened: AccessPage? = null
        compose.setContent {
            PaosDesign {
                AlarmSettings(access.copy(notifications = false), onBack = {}, onOpen = { opened = it })
            }
        }
        compose.onNodeWithTag("alarm_check_NOTIFICATIONS").performScrollTo().performClick()
        assertEquals(AccessPage.NOTIFICATIONS, opened)
        compose.onNodeWithTag("alarm_check_SOUND").performScrollTo().performClick()
        assertEquals(AccessPage.SOUND, opened)
    }
}
