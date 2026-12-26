package com.paos.alarm.ring

import com.paos.alarm.data.RingEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val MAX_RING_MS = 10 * 60 * 1000L

/**
 * Confined to the service's main dispatcher. The engine owns the queue and validates every
 * transition again in storage. This session owns only the head, including its original deadline.
 */
internal class RingSession(
    private val scope: CoroutineScope,
    private val acquire: (RingEvent, () -> Unit) -> AutoCloseable,
    private val started: suspend (String) -> Unit,
    private val finish: suspend (String, String) -> Boolean,
    private val failed: (String) -> Unit
) : AutoCloseable {
    private var token: String? = null
    private var output: AutoCloseable? = null
    private var timer: Job? = null
    private var pending = false

    fun show(event: RingEvent) {
        if (event.token == token) return
        close()
        token = event.token
        output = try {
            acquire(event) { playbackStarted(event.token) }
        } catch (_: Exception) {
            scope.launch { terminal(event.token, "FAILED") }
            return
        }
        timer = scope.launch {
            delay(MAX_RING_MS)
            if (token == event.token) {
                timer = null
                // Stop even if persistence is unavailable. Never wait on storage to silence the alarm.
                silence()
                terminal(event.token, "TIMEOUT")
            }
        }
    }

    // Opening an output or requesting focus is not evidence of playback.
    private fun playbackStarted(target: String) {
        scope.launch {
            if (target == token) {
                try {
                    started(target)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Diagnostics alone must not interrupt an alarm the user is already hearing.
                }
            }
        }
    }

    fun action(target: String, action: String) {
        if (target != token || output == null || pending) return
        if (action != RingNotifications.DISMISS && action != RingNotifications.SNOOZE) return
        pending = true
        scope.launch {
            val accepted = complete(target, action)
            if (token != target) return@launch
            if (accepted) {
                timer?.cancel()
                silence()
            } else {
                // E.g. a denied snooze must still leave Dismiss usable.
                pending = false
            }
        }
    }

    private suspend fun terminal(target: String, reason: String) {
        if (!complete(target, reason) && token == target) failed(target)
    }

    private suspend fun complete(target: String, reason: String): Boolean {
        if (token != target) return false
        return try {
            finish(target, reason)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    private fun silence() {
        val previous = output
        output = null
        previous?.close()
    }

    override fun close() {
        timer?.cancel()
        timer = null
        token = null
        pending = false
        silence()
    }
}
