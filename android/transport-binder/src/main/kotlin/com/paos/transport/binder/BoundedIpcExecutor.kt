package com.paos.transport.binder

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded-concurrency executor for synchronous blocking Binder IPC calls.
 *
 * Why this exists:
 * Android Binder calls (`IAapService.execute`) are blocking kernel ioctls that cannot be
 * interrupted by coroutine `withTimeout` alone. Running them on a fixed-size daemon pool
 * guarded by a [Semaphore] ensures:
 * 1. Callers receive [TimeoutCancellationException] promptly when `timeoutMs` expires.
 * 2. Slow/hung remote calls remain bounded to at most [maxConcurrentCalls] worker threads
 *    (permits are released only when the blocking IPC call actually finishes).
 * 3. Timeout does NOT imply remote cancellation; write retries MUST reuse the same idempotencyKey.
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

    suspend fun <T> executeWithTimeout(timeoutMs: Long, block: () -> T): T {
        require(timeoutMs > 0L) { "timeoutMs must be > 0" }
        val startNs = System.nanoTime()

        // Wait up to timeoutMs for a concurrency slot
        withTimeout(timeoutMs) {
            semaphore.acquire()
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val remainingMs = (timeoutMs - elapsedMs).coerceAtLeast(1L)

        val deferred = CompletableDeferred<Result<T>>()
        try {
            executor.execute {
                try {
                    val value = block()
                    deferred.complete(Result.success(value))
                } catch (t: Throwable) {
                    deferred.complete(Result.failure(t))
                } finally {
                    semaphore.release()
                }
            }
        } catch (e: RejectedExecutionException) {
            semaphore.release()
            throw e
        }

        val result = withTimeout(remainingMs) {
            deferred.await()
        }
        return result.getOrThrow()
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CALLS = 4
        val shared: BoundedIpcExecutor by lazy { BoundedIpcExecutor() }
    }
}
