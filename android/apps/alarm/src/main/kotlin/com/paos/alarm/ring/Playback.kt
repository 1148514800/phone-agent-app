package com.paos.alarm.ring

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class Focus { GRANTED, DELAYED, DENIED, INTERRUPTED, LOST }

internal enum class AudioPhase {
    PREPARING, WAITING_FOCUS, PLAYING, FALLBACK_PLAYING, INTERRUPTED, VIBRATION_ONLY, FAILED
}

internal data class AudioStatus(
    val phase: AudioPhase,
    val issue: String? = null,
    val at: Long = System.currentTimeMillis()
)

/** Platform calls stay in the driver. Focus and decoder callbacks run on the same dispatcher. */
internal interface AudioDriver {
    fun release()
    fun requestFocus(): Focus
    fun prepareTone()
    fun prepareBeep()
    fun muted(): Boolean
    fun play()
    fun pause()
}

/**
 * Each output has a single owner. A failed decoder gets one offline attempt. Focus loss
 * never switches to a different player to evade the platform's audio policy.
 */
internal class Playback(
    private val scope: CoroutineScope,
    private val driver: AudioDriver,
    private val vibrating: Boolean,
    private val report: (AudioStatus) -> Unit
) : AutoCloseable {
    private var focusDeadline: Job? = null
    private var prepareDeadline: Job? = null
    private var focused = false
    private var ready = false
    private var fallback = false
    private var playing = false
    private var closed = false

    fun start(useBeep: Boolean) {
        if (closed) return
        val initial = runCatching { driver.requestFocus() }.getOrDefault(Focus.DENIED)
        focus(initial)
        if (closed) return
        if (useBeep) return switchToBeep()
        prepareDeadline = scope.launch {
            delay(2_500)
            if (!ready) switchToBeep()
        }
        runCatching { driver.prepareTone() }.onFailure { toneFailed() }
    }

    fun focus(change: Focus) {
        if (closed) return
        when (change) {
            Focus.DENIED -> fail("FOCUS_DENIED")
            Focus.LOST -> fail("FOCUS_LOST")
            Focus.GRANTED -> {
                if (focused) return
                focused = true
                focusDeadline?.cancel()
                focusDeadline = null
                if (ready) play() else report(AudioStatus(AudioPhase.PREPARING))
            }
            Focus.INTERRUPTED, Focus.DELAYED -> {
                focused = false
                if (playing) {
                    playing = false
                    if (runCatching { driver.pause() }.isFailure) return fail("FOCUS_LOST")
                }
                // Repeated loss callbacks must not indefinitely postpone failure.
                if (focusDeadline != null) return
                report(AudioStatus(if (change == Focus.DELAYED) AudioPhase.WAITING_FOCUS else AudioPhase.INTERRUPTED))
                focusDeadline = scope.launch {
                    delay(10_000)
                    if (!focused) fail("FOCUS_TIMEOUT")
                }
            }
        }
    }

    fun toneReady() {
        if (closed || fallback || ready) return
        prepareDeadline?.cancel()
        ready = true
        if (focused) play()
    }

    fun toneFailed() {
        if (!closed && !fallback) switchToBeep()
    }

    fun beepFailed() {
        if (!closed && fallback) fail("FALLBACK_FAILED")
    }

    private fun switchToBeep() {
        if (closed || fallback) return
        prepareDeadline?.cancel()
        fallback = true
        playing = false
        ready = false
        if (runCatching { driver.prepareBeep() }.isFailure) return fail("FALLBACK_FAILED")
        ready = true
        if (focused) play()
    }

    private fun play() {
        if (closed || playing || !ready || !focused) return
        if (runCatching { driver.muted() }.getOrDefault(false)) return fail("AUDIO_MUTED")
        if (runCatching { driver.play() }.isFailure) {
            if (fallback) fail("FALLBACK_FAILED") else switchToBeep()
            return
        }
        playing = true
        report(AudioStatus(if (fallback) AudioPhase.FALLBACK_PLAYING else AudioPhase.PLAYING))
    }

    private fun fail(issue: String) {
        if (closed) return
        close()
        report(AudioStatus(if (vibrating) AudioPhase.VIBRATION_ONLY else AudioPhase.FAILED, issue))
    }

    override fun close() {
        if (closed) return
        closed = true
        focusDeadline?.cancel()
        prepareDeadline?.cancel()
        driver.release()
    }
}
