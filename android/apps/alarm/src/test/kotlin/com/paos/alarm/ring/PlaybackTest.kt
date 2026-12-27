package com.paos.alarm.ring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackTest {
    private class Driver : AudioDriver {
        var initial = Focus.GRANTED
        var silent = false
        var failure: String? = null
        val calls = mutableListOf<String>()
        val events = mutableListOf<AudioStatus>()

        fun player(scope: CoroutineScope, vibration: Boolean = false) =
            Playback(scope, this, vibration) { events += it }

        fun call(name: String) {
            calls += name
            if (name == failure) error(name)
        }

        override fun requestFocus(): Focus {
            call("focus")
            return initial
        }

        override fun muted() = silent
        override fun prepareTone() = call("tone")
        override fun prepareBeep() = call("beep")
        override fun play() = call("play")
        override fun pause() = call("pause")
        override fun release() = call("release")
    }

    @Test
    fun cannotPlayUntilPreparedAndFocusedThenPausesAndResumesOnlyOnce() = runTest {
        val driver = Driver().apply { initial = Focus.DELAYED }
        val player = driver.player(this)
        player.start(useBeep = false)
        player.toneReady()
        assertEquals(listOf("focus", "tone"), driver.calls)
        player.focus(Focus.GRANTED)
        player.focus(Focus.GRANTED)
        player.focus(Focus.INTERRUPTED)
        advanceTimeBy(9_999)
        player.focus(Focus.GRANTED)
        advanceTimeBy(10_000)
        player.close()
        player.close()
        assertEquals(listOf("focus", "tone", "play", "pause", "play", "release"), driver.calls)
        assertEquals(
            listOf(AudioPhase.WAITING_FOCUS, AudioPhase.PLAYING, AudioPhase.INTERRUPTED, AudioPhase.PLAYING),
            driver.events.map { it.phase }
        )
    }

    @Test
    fun repeatedInterruptionsCannotExtendFocusTimeoutOrReviveClosedOutput() = runTest {
        val driver = Driver()
        val player = driver.player(this)
        player.start(useBeep = true)
        player.focus(Focus.INTERRUPTED)
        advanceTimeBy(9_999)
        player.focus(Focus.INTERRUPTED)
        advanceTimeBy(1)
        runCurrent()
        player.focus(Focus.GRANTED)
        player.toneReady()
        player.toneFailed()
        assertEquals(listOf("focus", "beep", "play", "pause", "release"), driver.calls)
        assertEquals(AudioPhase.FAILED, driver.events.last().phase)
        assertEquals("FOCUS_TIMEOUT", driver.events.last().issue)
    }

    @Test
    fun delayedFocusAndRequestFailureHaveDistinctReasonsAndNoPlayback() = runTest {
        val delayed = Driver().apply { initial = Focus.DELAYED }
        delayed.player(this).start(useBeep = true)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("FOCUS_TIMEOUT", delayed.events.last().issue)
        assertEquals(listOf("focus", "beep", "release"), delayed.calls)
        val denied = Driver().apply { failure = "focus" }
        denied.player(this).start(useBeep = false)
        assertEquals("FOCUS_DENIED", denied.events.single().issue)
        assertEquals(listOf("focus", "release"), denied.calls)
    }

    @Test
    fun permanentLossCannotResumeAndDoesNotSwitchPlayers() = runTest {
        val driver = Driver()
        val player = driver.player(this, vibration = true)
        player.start(useBeep = false)
        player.toneReady()
        player.focus(Focus.LOST)
        player.focus(Focus.GRANTED)
        assertEquals(listOf("focus", "tone", "play", "release"), driver.calls)
        assertEquals(AudioPhase.VIBRATION_ONLY, driver.events.last().phase)
        assertEquals("FOCUS_LOST", driver.events.last().issue)
    }

    @Test
    fun providerFailureAndDecoderTimeoutBothUseOneOfflineSource() = runTest {
        for (failure in listOf("tone", null)) {
            val driver = Driver().apply { this.failure = failure }
            val player = driver.player(this)
            player.start(useBeep = false)
            advanceTimeBy(2_500)
            runCurrent()
            player.toneReady()
            player.toneFailed()
            assertEquals(listOf("focus", "tone", "beep", "play"), driver.calls)
            assertEquals(AudioPhase.FALLBACK_PLAYING, driver.events.last().phase)
            player.close()
        }
    }

    @Test
    fun midPlaybackDecoderErrorChangesToBeepAndReportsSubsequentLoss() = runTest {
        val driver = Driver()
        val player = driver.player(this)
        player.start(useBeep = false)
        player.toneReady()
        player.toneFailed()
        player.toneFailed()
        player.focus(Focus.LOST)
        assertEquals(listOf("focus", "tone", "play", "beep", "play", "release"), driver.calls)
        assertEquals(
            listOf(AudioPhase.PREPARING, AudioPhase.PLAYING, AudioPhase.FALLBACK_PLAYING, AudioPhase.FAILED),
            driver.events.map { it.phase }
        )
    }

    @Test
    fun failedOfflinePreparationAndStartAreTerminalUnlessVibrationIsAvailable() = runTest {
        for (vibration in listOf(false, true)) {
            for (fault in listOf("beep", "play")) {
                val driver = Driver().apply { failure = fault }
                val player = driver.player(this, vibration)
                player.start(useBeep = false)
                if (fault == "play") player.toneReady() else player.toneFailed()
                player.close()
                assertEquals(1, driver.calls.count { it == "beep" })
                assertEquals(1, driver.calls.count { it == "release" })
                assertEquals("FALLBACK_FAILED", driver.events.last().issue)
                assertEquals(if (vibration) AudioPhase.VIBRATION_ONLY else AudioPhase.FAILED, driver.events.last().phase)
                assertTrue(driver.events.none { it.phase == AudioPhase.PLAYING || it.phase == AudioPhase.FALLBACK_PLAYING })
            }
        }
    }

    @Test
    fun laterAudioTrackFailureTerminatesPlaybackAndIgnoresStaleCallbacks() = runTest {
        val driver = Driver()
        val player = driver.player(this)
        player.start(useBeep = true)
        player.beepFailed()
        player.beepFailed()
        player.focus(Focus.GRANTED)
        assertEquals(listOf("focus", "beep", "play", "release"), driver.calls)
        assertEquals("FALLBACK_FAILED", driver.events.last().issue)
        assertEquals(AudioPhase.FAILED, driver.events.last().phase)
    }

    @Test
    fun mutedAlarmStreamIsNotReportedAsSuccessfulPlayback() = runTest {
        val driver = Driver().apply { silent = true }
        driver.player(this).start(useBeep = true)
        assertEquals(listOf("focus", "beep", "release"), driver.calls)
        assertEquals(AudioPhase.FAILED, driver.events.last().phase)
        assertEquals("AUDIO_MUTED", driver.events.last().issue)
    }
}
