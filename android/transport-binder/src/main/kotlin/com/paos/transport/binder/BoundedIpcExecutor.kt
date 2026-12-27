package com.paos.transport.binder

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded-concurrency executor for synchronous blocking Binder IPC calls.
 *
 * Phase 1 hardening (4.3):
 * - Distinguishes caller coroutine cancellation ([CancellationException]) from timeout
 *   ([TimeoutCancellationException]) and propagates caller cancellation accurately.
 * - Eliminates semaphore acquire/cancellation permit leaks via an explicit `permitHeld` guard.
 * - Isolates each request to its own [CompletableDeferred] so late responses from timed-out or
 *   cancelled calls can never be delivered to a subsequent task.
 */
class BoundedIpcExecutor(
    val maxConcurrentCalls: Int = DEFAULT_MAX_CONCURRENT_CALLS,
    threadNamePrefix: String = "paos-binder-ipc"
) {
    private val semaphore = Semaphore(maxConcurrentCalls)
    private val threadCounter = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(maxConcurrentCalls) { runnable ->
        Thread(runnable, "$threadNamePrefix-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    suspend fun <T> executeWithTimeout(timeoutMs: Long, block: () -> T): T =
        executeWithTimeout(timeoutMs, {}, block)

    internal suspend fun <T> executeWithTimeout(timeoutMs: Long, onSubmitted: () -> Unit, block: () -> T): T {
        require(timeoutMs > 0L) { "timeoutMs must be > 0" }
        val startNs = System.nanoTime()
        var acquired = false

        try {
            withTimeout(timeoutMs) {
                semaphore.acquire()
                acquired = true
            }
        } catch (e: TimeoutCancellationException) {
            if (acquired) semaphore.release()
            throw e
        } catch (e: CancellationException) {
            if (acquired) semaphore.release()
            throw e
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val remainingMs = (timeoutMs - elapsedMs).coerceAtLeast(1L)

        // Ownership of the semaphore permit transfers to the worker task once submitted.
        val permitReleased = AtomicBoolean(false)
        fun releaseOnce() {
            if (permitReleased.compareAndSet(false, true)) {
                semaphore.release()
            }
        }

        val deferred = CompletableDeferred<Result<T>>()
        try {
            executor.execute {
                try {
                    val value = block()
                    deferred.complete(Result.success(value))
                } catch (t: Throwable) {
                    deferred.complete(Result.failure(t))
                } finally {
                    releaseOnce()
                }
            }
        } catch (e: RejectedExecutionException) {
            releaseOnce()
            throw e
        } catch (e: Throwable) {
            releaseOnce()
            throw e
        }

        onSubmitted()
        // Wait up to remainingMs; if caller is cancelled, CancellationException propagates untouched.
        // Note: if timed out or cancelled after submission, the remote blocking call may finish in
        // the background and release its permit via finally; its deferred is discarded by this caller.
        val result = withTimeout(remainingMs) {
            deferred.await()
        }
        return result.getOrThrow()
    }

    fun availablePermits(): Int = semaphore.availablePermits

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CALLS = 4
        val shared: BoundedIpcExecutor by lazy { BoundedIpcExecutor() }
    }
}
