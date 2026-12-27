package com.paos.alarm.ring

import com.paos.alarm.data.RingEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RingSessionTest {
    private val first = RingEvent("a", "alarm1", 0L, 0L, null, true, false, 5)
    private val second = first.copy(token = "b", alarmId = "alarm2")

    @Test
    fun repeatedDeliveriesDoNotRestartOrExtendTheDeadline() = runTest {
        val calls = mutableListOf<String>()
        val session = RingSession(
            this,
            acquire = { _, playing -> calls += "acquire"; playing(AudioStatus(AudioPhase.PLAYING)); AutoCloseable { calls += "release" } },
            report = { _, status -> if (status.phase == AudioPhase.PLAYING) calls += "started" },
            finish = { _, action -> calls += action; true },
            failed = { error("unexpected failure") }
        )
        session.show(first)
        advanceTimeBy(599_999L)
        session.show(first.copy(label = "unlocked"))
        assertEquals(listOf("acquire", "started"), calls)
        advanceTimeBy(1L)
        runCurrent()
        session.close()
        session.close()
        assertEquals(listOf("acquire", "started", "release", "TIMEOUT"), calls)
    }

    @Test
    fun queueChangeNeverOverlapsPlayersAndOldCompletionCannotSilenceNewHead() = runTest {
        val held = CompletableDeferred<Boolean>()
        val commands = mutableListOf<String>()
        val calls = mutableListOf<String>()
        val session = RingSession(
            this,
            acquire = { event, _ ->
                calls += "start ${event.token}"
                AutoCloseable { calls += "stop ${event.token}" }
            },
            report = { _, _ -> },
            finish = { token, action ->
                commands += "$token $action"
                if (token == "a") held.await() else true
            },
            failed = { error("unexpected failure") }
        )
        session.show(first)
        session.action("a", "SNOOZE")
        session.action("a", "DISMISS")
        runCurrent()
        session.show(second)
        held.complete(true)
        runCurrent()
        session.action("a", "DISMISS")
        session.action("b", "TIMEOUT")
        runCurrent()
        assertEquals(listOf("start a", "stop a", "start b"), calls)
        session.action("b", "DISMISS")
        runCurrent()
        session.close()
        advanceTimeBy(MAX_RING_MS * 2)
        assertEquals(listOf("a SNOOZE", "b DISMISS"), commands)
        assertEquals(listOf("start a", "stop a", "start b", "stop b"), calls)
    }

    @Test
    fun rejectedSnoozeLeavesDismissAvailableAndDestroyReleasesExactlyOnce() = runTest {
        var released = 0
        val session = RingSession(
            this, { _, _ -> AutoCloseable { released++ } }, { _, _ -> },
            finish = { _, action -> action == "DISMISS" },
            failed = { error("unexpected failure") }
        )
        session.show(first)
        session.action("a", "SNOOZE")
        runCurrent()
        assertEquals(0, released)
        session.action("a", "DISMISS")
        runCurrent()
        assertEquals(1, released)
        session.show(second)
        session.close()
        advanceTimeBy(MAX_RING_MS * 2)
        assertEquals(2, released)
    }

    @Test
    fun delayedFocusAndSupersededPrepareNeverClaimEarlyPlayback() = runTest {
        val callbacks = mutableListOf<() -> Unit>()
        val starts = mutableListOf<String>()
        val session = RingSession(this,
            acquire = { _, playing -> callbacks += { playing(AudioStatus(AudioPhase.PLAYING)) }; AutoCloseable {} },
            report = { token, _ -> starts += token }, finish = { _, _ -> true }, failed = {})
        session.show(first)
        runCurrent()
        assertEquals(emptyList<String>(), starts)
        session.show(second)
        callbacks.forEach { it() }
        runCurrent()
        assertEquals(listOf("b"), starts)
        session.close()
    }

    @Test
    fun startupFailureIsFinalAndDoesNotStartATimer() = runTest {
        val calls = mutableListOf<String>()
        val session = RingSession(
            this, { _, _ -> throw SecurityException() }, { _, status -> assertEquals(AudioPhase.FAILED, status.phase) },
            finish = { _, reason -> calls += reason; false },
            failed = { calls += "shutdown $it" }
        )
        session.show(first)
        session.show(first)
        advanceTimeBy(MAX_RING_MS * 2)
        assertEquals(listOf("FAILED", "shutdown a"), calls)
    }

    @Test
    fun offlinePulseHasSilentLoopBoundaryAndBoundedAmplitude() {
        val pcm = OfflineBeep.pcm()
        assertEquals(OfflineBeep.SAMPLE_RATE, pcm.size)
        assertEquals(0, pcm.first().toInt())
        assertTrue(pcm.any { it > 10_000 })
        assertTrue(pcm.any { it < -10_000 })
        assertTrue(pcm.all { it.toInt() in -16_000..16_000 })
        assertTrue(pcm.drop(pcm.size / 3).all { it.toInt() == 0 })
    }
}
