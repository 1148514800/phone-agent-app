package com.paos.alarm.ring

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.alarm.AlarmApplication
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.identity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** Opt-in only: -e paosAlarmDelivery true on an explicitly selected, disposable emulator. */
@RunWith(AndroidJUnit4::class)
class AlarmDeliveryTest {
    private val app: AlarmApplication get() = ApplicationProvider.getApplicationContext()
    private val notifications get() = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val alarms get() = checkNotNull(app.getSystemService(AlarmManager::class.java))

    @Test
    fun systemDeliversBothAlarmsThenNotificationActionsAdvanceAndRelease() = runBlocking {
        assumeTrue("Select an isolated emulator and pass -e paosAlarmDelivery true",
            InstrumentationRegistry.getArguments().getString("paosAlarmDelivery") == "true")
        assumeTrue("Physical devices are excluded",
            Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
        val access = AlarmAccess.read(app)
        assumeTrue("Exact alarm access required", access.exact)
        assumeTrue("Grant notifications and enable the alarm channel", access.notifications && access.channelEnabled)
        val repo = app.repository
        assumeTrue("Requires an empty emulator alarm database", repo.observe().first().isEmpty())
        assumeTrue("Requires no existing device alarm clock", alarms.nextAlarmClock == null)
        assumeTrue("Requires no other alarm playback", activePlayers() == 0)
        val created = mutableListOf<AlarmRecord>()
        try {
            val due = ZonedDateTime.now().plusSeconds(30).plusMinutes(1).truncatedTo(ChronoUnit.MINUTES)
            val at = due.toInstant().toEpochMilli()
            val onceSpec = AlarmSpec(
                due.hour, due.minute, label = "PRIVATE_TEST_LABEL", ringtone = AlarmTones.BEEP,
                vibrate = false, gradual = true, snoozeMinutes = 5
            )
            val once = repo.create(onceSpec).also { created.add(it) }
            val daily = repo.create(onceSpec.copy(days = 127)).also { created.add(it) }
            created.forEach {
                assertEquals("SCHEDULED", it.state)
                assertEquals(at, it.nextAt)
                assertNotNull(operation(it))
            }
            assertEquals(at, alarms.nextAlarmClock?.triggerTime)
            println("PAOS_DELIVERY_SCHEDULED due=$at leadMs=${at - System.currentTimeMillis()}")
            await("two simultaneous system deliveries", at - System.currentTimeMillis() + 90_000L) {
                app.engine.ringing.value.size == 2
            }
            val queue = app.engine.ringing.value
            assertEquals(setOf(once.id, daily.id), queue.map { it.alarmId }.toSet())
            queue.forEach { assertEquals(at, it.triggerAt) }
            var previous: PendingIntent? = null
            var snoozeRequestedAt: Long? = null
            for (event in queue) {
                await("exclusive output and notification for the current head") {
                    val current = notification()
                    current?.actions?.size == 2 &&
                        current.actions[0].actionIntent != previous &&
                        app.engine.ringing.value.firstOrNull()?.token == event.token &&
                        repo.get(event.alarmId)?.startedAt != null && activePlayers() == 1
                }
                val row = checkNotNull(repo.get(event.alarmId))
                val started = checkNotNull(row.startedAt)
                assertEquals(event.token, row.active)
                assertEquals(event.receivedAt, row.receivedAt)
                assertTrue(event.receivedAt in at..started)
                println("PAOS_TIMING planned=$at received=${event.receivedAt} playback=$started offsetMs=${started - at}")
                val visible = checkNotNull(notification())
                assertFalse(visible.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains(onceSpec.label))
                assertEquals(Notification.CATEGORY_ALARM, visible.category)
                assertTrue(serviceActive())
                assertTrue("Ring wake lock not held", wakeHeld())
                // Real, immutable notification PendingIntents. Delivery order is not guaranteed.
                previous = visible.actions[0].actionIntent
                val action = visible.actions[if (event.alarmId == once.id) 1 else 0].actionIntent
                if (event.alarmId == once.id) snoozeRequestedAt = SystemClock.elapsedRealtime()
                action.send()
                await("notification action to commit") { app.engine.ringing.value.none { it.token == event.token } }
                println("PAOS_END planned=$at endMs=${System.currentTimeMillis()} snoozed=${event.alarmId == once.id}")
            }
            await("notification, playback and service release") {
                notification() == null && activePlayers() == 0 && !serviceActive()
            }
            assertFalse("Ring wake lock leaked", wakeHeld())
            val snoozed = checkNotNull(repo.get(once.id))
            val tomorrow = checkNotNull(repo.get(daily.id))
            assertEquals("SNOOZED", snoozed.state)
            assertNotEquals(once.event, snoozed.event)
            assertTrue(checkNotNull(snoozed.snoozeElapsed) - SystemClock.elapsedRealtime() in 1L..300_000L)
            assertNotNull(operation(snoozed))
            assertEquals("COMPLETED", tomorrow.lastOutcome)
            assertEquals("SCHEDULED", tomorrow.state)
            assertNotEquals(daily.event, tomorrow.event)
            assertEquals(due.plusDays(1).toInstant().toEpochMilli(), tomorrow.nextAt)
            assertNotNull(operation(tomorrow))
            assertEquals(tomorrow.nextAt, alarms.nextAlarmClock?.triggerTime)
            // Wait in real elapsed time. Only Android delivers the second occurrence.
            val expected = checkNotNull(snoozed.nextAt)
            val elapsedDeadline = checkNotNull(snoozed.snoozeElapsed)
            val requestedAt = checkNotNull(snoozeRequestedAt)
            assertTrue("Snooze was scheduled too early", elapsedDeadline - requestedAt >= 300_000L)
            val until = elapsedDeadline - SystemClock.elapsedRealtime()
            if (until > 1_000) delay(until - 1_000)
            await("real five minute snooze delivery", 100_000L) {
                app.engine.ringing.value.singleOrNull()?.token == snoozed.event &&
                    repo.get(once.id)?.startedAt != null && activePlayers() == 1 && notification()?.actions?.size == 2
            }
            val active = checkNotNull(repo.get(once.id))
            assertTrue(SystemClock.elapsedRealtime() >= elapsedDeadline)
            assertEquals(snoozed.event, active.active)
            assertEquals("RINGING", active.state)
            assertTrue(checkNotNull(active.receivedAt) <= checkNotNull(active.startedAt))
            println("PAOS_SNOOZE_ELAPSED request=$requestedAt due=$elapsedDeadline observed=${SystemClock.elapsedRealtime()}")
            println("PAOS_SNOOZE_RECEIVED planned=$expected received=${active.receivedAt} playback=${active.startedAt}")
            val snoozeNotification = checkNotNull(notification())
            assertNotEquals(previous, snoozeNotification.actions[0].actionIntent)
            snoozeNotification.actions[0].actionIntent.send()
            await("second release", 65_000L) {
                app.engine.ringing.value.isEmpty() && !serviceActive() && activePlayers() == 0 && notification() == null
            }
            val ended = checkNotNull(repo.get(once.id))
            assertFalse(ended.spec.enabled)
            assertEquals("COMPLETED", ended.state)
            assertEquals("COMPLETED", ended.lastOutcome)
            assertFalse(wakeHeld())
            println("PAOS_SNOOZE planned=$expected received=${active.receivedAt} playback=${active.startedAt} endMs=${System.currentTimeMillis()}")
            println("PAOS_DELIVERY_OK receivedMs=${queue.map { it.receivedAt - at }} snoozed=true repeated=true")
        } finally {
            // This is the only direct engine action and is limited to test-owned records on failure.
            for (createdRow in created) {
                val row = repo.get(createdRow.id) ?: continue
                row.active?.let { app.engine.finish(it, "DISMISS") }
                repo.delete(row.id, row.revision)
            }
        }
        assertTrue(repo.observe().first().isEmpty())
    }

    private fun notification(): Notification? = notifications.activeNotifications
        .singleOrNull { it.id == RingNotifications.ID }?.notification

    private fun operation(record: AlarmRecord): PendingIntent? = PendingIntent.getForegroundService(
        app, 0, Intent(app, RingService::class.java).setAction(RingService.FIRE).setData(Uri.parse(record.identity())),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )

    private fun activePlayers(): Int = checkNotNull(app.getSystemService(AudioManager::class.java))
        .activePlaybackConfigurations.count { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }

    @Suppress("DEPRECATION")
    private fun serviceActive(): Boolean = checkNotNull(app.getSystemService(ActivityManager::class.java))
        .getRunningServices(Int.MAX_VALUE).any { it.service.className == RingService::class.java.name }

    private fun wakeHeld(): Boolean {
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        return ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand("dumpsys power"))
            .bufferedReader().useLines { lines ->
                lines.any { it.trimStart().startsWith("PARTIAL_WAKE_LOCK") && it.contains("PAOS:AlarmRing") }
            }
    }

    private suspend fun await(description: String, timeout: Long = 45_000L, ready: suspend () -> Boolean) {
        val result = withTimeoutOrNull(timeout) {
            while (!ready()) delay(100L)
            true
        }
        if (result != true) {
            val rows = app.repository.list(8, 0).joinToString { row ->
                "state=${row.state} issue=${row.issue} outcome=${row.lastOutcome} received=${row.receivedAt} started=${row.startedAt}"
            }
            throw AssertionError("Timed out waiting for $description. queue=${app.engine.ringing.value.size}, " +
                "notification=${notification() != null}, players=${activePlayers()}, $rows")
        }
    }
}
