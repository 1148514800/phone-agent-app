package com.paos.agent.core

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext

/** One monotonic deadline per sequential run. Child probes and nested source reads
 * inherit it. Only foreground decisions pause accounting. Never persisted on retry. */
internal class ActiveDeadline(
    private val limitMs: Long,
    private val onWait: ((Long) -> Unit)? = null,
    private val nanoTime: () -> Long = System::nanoTime
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveDeadline> {
        suspend fun remaining(): Long = currentCoroutineContext()[Key]?.remainingMs() ?: Long.MAX_VALUE
    }

    private val start = nanoTime()
    private var excludedNs = 0L
    fun elapsedMs() = (nanoTime() - start - excludedNs).coerceAtLeast(0L) / 1_000_000L
    fun remainingMs() = (limitMs - elapsedMs()).coerceAtLeast(0L)

    suspend fun <T> awaitingUser(block: suspend () -> T): T {
        val before = nanoTime()
        try {
            return block()
        } finally {
            val wait = nanoTime() - before
            excludedNs += wait
            onWait?.invoke(wait)
        }
    }
}
