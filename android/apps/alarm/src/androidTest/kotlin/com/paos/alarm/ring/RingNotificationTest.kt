package com.paos.alarm.ring

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.paos.alarm.R
import com.paos.alarm.data.RingEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RingNotificationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun deniedFullScreenKeepsDirectControlsPrivateAndScopedToTheOccurrence() {
        RingNotifications.ensureChannel(context)
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        assertNotNull(manager.getNotificationChannel(RingNotifications.CHANNEL))
        val event = RingEvent("first", "hidden-id", 1L, 1L, null, false, true, 10, "private-label")
        val normal = RingNotifications.build(context, event, fullScreen = false)
        val next = RingNotifications.build(context, event.copy(token = "second"), fullScreen = true)
        assertEquals(Notification.CATEGORY_ALARM, normal.category)
        assertEquals(RingNotifications.CHANNEL, normal.channelId)
        assertNotNull(normal.contentIntent)
        assertNull(normal.fullScreenIntent)
        assertNotNull(next.fullScreenIntent)
        assertTrue(normal.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(2, normal.actions.size)
        assertNotEquals(normal.actions[0].actionIntent, normal.actions[1].actionIntent)
        normal.actions.forEachIndexed { index, action ->
            assertNotEquals(action.actionIntent, next.actions[index].actionIntent)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(action.actionIntent.isImmutable)
        }
        val visible = normal.extras.keySet().joinToString { normal.extras.getCharSequence(it).toString() } +
            normal.actions.joinToString { it.title.toString() }
        assertFalse(visible.contains("private-label"))
        assertFalse(visible.contains("hidden-id"))
        val degraded = event.copy(audioState = "VIBRATION_ONLY", audioIssue = "FOCUS_DENIED")
        for ((updated, hint) in listOf(
            degraded to R.string.ring_vibration_only,
            degraded.copy(snoozeFailed = true) to R.string.ring_snooze_failed
        )) {
            val refresh = RingNotifications.build(context, updated, fullScreen = false, refresh = true)
            assertEquals(context.getString(hint), refresh.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertNull(refresh.fullScreenIntent)
            assertTrue(refresh.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(normal.actions[0].actionIntent, refresh.actions[0].actionIntent)
            assertEquals(normal.actions[1].actionIntent, refresh.actions[1].actionIntent)
        }
    }

    @Test
    fun onlyLocalAlarmSourcesAreSelectableAndOfflineChoicesAreAlwaysPresent() = runBlocking {
        assertEquals(AudioAttributes.USAGE_ALARM, alarmAttributes.usage)
        assertNotNull(AlarmTones.mediaUri("content://media/internal/audio/media/4"))
        assertNull(AlarmTones.mediaUri("https://example.invalid/tone"))
        assertNull(AlarmTones.mediaUri("file:///alarm.ogg"))
        assertNull(AlarmTones.mediaUri("content://other.provider/internal/audio/media/4"))
        assertNull(AlarmTones.mediaUri("content://media/internal/images/media/4"))
        val choices = AlarmTones.list(context)
        assertEquals(null, choices.first().id)
        assertEquals(AlarmTones.BEEP, choices[1].id)
        assertEquals(choices.distinctBy { it.id }, choices)
    }
}
