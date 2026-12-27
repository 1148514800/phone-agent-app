package com.paos.alarm.ring

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import com.paos.alarm.data.AlarmDatabase
import com.paos.alarm.data.AlarmEngine
import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.BootStore
import com.paos.alarm.data.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** Real Room, Direct Boot mirror and engine. The driver and scheduling failures are injected. */
@RunWith(AndroidJUnit4::class)
class RingAudioFaultTest {
    private class FaultDriver(val focus: Focus) : AudioDriver {
        var releases = 0
        override fun requestFocus() = focus
        override fun prepareTone() = error("Unreadable tone")
        override fun prepareBeep() = error("No AudioTrack")
        override fun muted() = false
        override fun play() = error("No prepared output")
        override fun pause() = Unit
        override fun release() { releases++ }
    }

    private val clock = Clock.fixed(Instant.parse("2026-06-01T07:00:00Z"), ZoneOffset.UTC)
    private val schedule = object : Scheduler {
        override val unlocked = true
        override val clock = this@RingAudioFaultTest.clock
        override val elapsed = 1_000L
        override val boot = 1
        override fun blocked(): String? = null
        override fun register(row: AlarmRecord) = throw SecurityException("Snooze registration denied")
        override fun cancel(row: AlarmRecord) = Unit
    }

    @Test
    fun focusDeniedCannotBlockNextAlarmAndFailedBeepCannotClaimPlayback() = exercise(vibrating = false)

    @Test
    fun vibrationOnlySurvivesRejectedSnoozeAndRemainsDismissible() = exercise(vibrating = true)

    private fun exercise(vibrating: Boolean) = runBlocking(Dispatchers.IO) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // Exercise real device-protected preferences without opening the installed app's mirror.
        val context = object : ContextWrapper(app.createDeviceProtectedStorageContext()) {
            override fun createDeviceProtectedStorageContext() = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("test_audio_$name", mode)
        }
        val storage = BootStore(context)
        val db = Room.inMemoryDatabaseBuilder(app, AlarmDatabase::class.java).build()
        val engine = AlarmEngine(context, schedule) { db }
        val rows = listOf(Focus.DENIED, Focus.GRANTED).associate { focus ->
            val row = AlarmRecord(
                UUID.randomUUID().toString(), AlarmSpec(7, 0, date = "2026-06-01", vibrate = vibrating),
                1, 0, 0, clock.millis(), "SCHEDULED", event = UUID.randomUUID().toString(),
                dueDay = LocalDate.now(clock).toEpochDay()
            )
            row to FaultDriver(focus)
        }
        val issues = mutableListOf<String>()
        val rejected = Channel<String>(1)
        val session = RingSession(
            this,
            acquire = { event, report ->
                val driver = rows.entries.single { it.key.id == event.alarmId }.value
                Playback(this, driver, event.vibrate, report).apply { start(useBeep = false) }
            },
            report = { token, status ->
                status.issue?.let { issues += it }
                engine.reportAudio(token, status.phase.name, status.issue, status.at)
            },
            finish = { token, action ->
                engine.finish(token, action).also { if (!it) rejected.trySend(token) }
            },
            failed = { error("The engine must consume this occurrence") }
        )
        try {
            for (row in rows.keys) {
                db.alarms().put(row)
                assertTrue(engine.fire(row.id, row.revision, checkNotNull(row.event)))
            }
            withTimeout(60_000) {
                for ((row, driver) in rows) {
                    val head = engine.ringing.value.first()
                    assertEquals(row.id, head.alarmId)
                    session.show(head)
                    if (vibrating) {
                        engine.ringing.first { it.firstOrNull()?.audioState == "VIBRATION_ONLY" }
                        session.action(head.token, RingNotifications.SNOOZE)
                        assertEquals(head.token, rejected.receive())
                        assertTrue(engine.ringing.value.first().snoozeFailed)
                        assertEquals(head.token, db.alarms().get(row.id)?.active)
                        session.action(head.token, RingNotifications.DISMISS)
                    }
                    engine.ringing.first { queue -> queue.none { it.token == head.token } }
                    val result = checkNotNull(db.alarms().get(row.id))
                    assertNull(result.startedAt)
                    assertNull(result.active)
                    assertEquals(if (vibrating) "VIBRATION_ONLY" else issues.last(), result.lastOutcome)
                    assertEquals(1, driver.releases)
                }
            }
            assertEquals(listOf("FOCUS_DENIED", "FALLBACK_FAILED"), issues)
        } finally {
            session.close()
            db.close()
            for (row in rows.keys) {
                storage.clearTicket(row.id)
                storage.remove(row.id)
            }
        }
    }
}
