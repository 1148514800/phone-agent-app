package com.paos.alarm.ring

import com.paos.alarm.data.RingEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val MAX_RING_MS = 10 * 60 * 1000L

/**
 * Confined to the service's main dispatcher. The engine owns the queue and validates every
 * transition again in storage. This session owns only the head, including its original deadline.
 */
internal class RingSession(
    private val scope: CoroutineScope,
    private val acquire: (RingEvent, (AudioStatus) -> Unit) -> AutoCloseable,
    private val report: suspend (String, AudioStatus) -> Unit,
    private val finish: suspend (String, String) -> Boolean,
    private val failed: (String) -> Unit
) : AutoCloseable {
    private var token: String? = null
    private var output: AutoCloseable? = null
    private var timer: Job? = null
    private var pending = false
    private var updates: Channel<AudioStatus>? = null
    private var listener: Job? = null

    fun show(event: RingEvent) {
        if (event.token == token) return
        close()
        token = event.token
        // Bind callbacks to this occurrence, including a synchronous failure inside acquire().
        // Closing the channel makes late callbacks harmless, even if a new head is playing.
        val events = Channel<AudioStatus>(8, BufferOverflow.DROP_OLDEST)
        updates = events
        output = try {
            acquire(event) { events.trySend(it) }
        } catch (_: Exception) {
            events.trySend(AudioStatus(AudioPhase.FAILED, "OUTPUT_FAILED"))
            null
        }
        timer = scope.launch {
            delay(MAX_RING_MS)
            if (token == event.token) {
                timer = null
                silence()
                terminal(event.token, "TIMEOUT")
            }
        }
        listener = scope.launch {
            for (status in events) {
                if (event.token != token) break
                val lost = status.phase == AudioPhase.FAILED
                if (lost) {
                    timer?.cancel()
                    silence()
                }
                try {
                    report(event.token, status)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Diagnostics cannot stop a live alarm or suppress the terminal transition.
                }
                if (lost) {
                    terminal(event.token, "FAILED")
                    break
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
                // A denied snooze must still leave Dismiss usable.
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
        updates?.close()
        updates = null
        val previous = output
        output = null
        previous?.close()
    }

    override fun close() {
        timer?.cancel()
        timer = null
        listener?.cancel()
        listener = null
        token = null
        pending = false
        silence()
    }
}
