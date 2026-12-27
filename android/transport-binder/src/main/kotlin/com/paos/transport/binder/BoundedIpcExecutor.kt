package com.paos.transport.binder

import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceResult
import com.paos.protocol.TraceStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A blocking call owns its permits until it actually returns, even after the caller leaves. */
class BoundedIpcExecutor(
    val maxConcurrentCalls: Int = DEFAULT_MAX_CONCURRENT_CALLS,
    threadNamePrefix: String = "paos-binder-ipc"
) {
    private val semaphore = Semaphore(maxConcurrentCalls)
    private val threadCounter = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        maxConcurrentCalls, maxConcurrentCalls, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(maxConcurrentCalls),
        java.util.concurrent.ThreadFactory { runnable ->
            Thread(runnable, "$threadNamePrefix-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
        }
    ).apply { allowCoreThreadTimeOut(true) }

    // Shared across transport replacements, including stale calls to a package after its Binder died.
    private class Target(val limit: Semaphore, var users: Int = 0)
    private val targets = mutableMapOf<String, Target>()
    internal val targetCount get() = synchronized(targets) { targets.size }
    internal val queuedCalls get() = synchronized(targets) {
        targets.values.sumOf { it.users } - (maxConcurrentCalls - semaphore.availablePermits)
    }.coerceAtLeast(0)

    suspend fun <T> executeWithTimeout(timeoutMs: Long, block: () -> T): T =
        executeWithTimeout(timeoutMs, {}, block = block)

    internal suspend fun <T> executeWithTimeout(
        timeoutMs: Long, onSubmitted: () -> Unit, targetPackage: String? = null,
        beforeDispatch: () -> Unit = {}, block: () -> T
    ): T {
        require(timeoutMs > 0L) { "timeoutMs must be > 0" }
        val startNs = System.nanoTime()
        val trace = TaskTrace.current()
        val target = targetPackage?.let { key ->
            synchronized(targets) {
                targets.getOrPut(key) { Target(Semaphore((maxConcurrentCalls / 2).coerceAtLeast(1))) }
                    .also { it.users++ }
            }
        }
        var ownsTarget = false
        var ownsGlobal = false
        fun release() {
            if (ownsGlobal) semaphore.release()
            if (target != null) {
                if (ownsTarget) target.limit.release()
                synchronized(targets) { if (--target.users == 0) targets.remove(targetPackage) }
            }
        }

        val delivery = CompletableDeferred<Result<T>>()
        val gate = Any()
        var queued = true
        var closed = false
        var accepted = false
        var failure = TraceResult.REJECTED
        try {
            return withTimeout(timeoutMs) {
                // Do not take a shared worker while queued behind the same stalled package.
                target?.limit?.acquire()
                ownsTarget = target != null
                semaphore.acquire()
                ownsGlobal = true
                val owner = coroutineContext.job
                fun expired() = closed || !owner.isActive || (System.nanoTime() - startNs) / 1_000_000 >= timeoutMs
                executor.execute {
                    val result = try {
                        runCatching {
                            synchronized(gate) {
                                if (expired()) return@execute
                                queued = false
                            }
                            trace?.record(TraceStage.IPC_QUEUE, System.nanoTime() - startNs)
                            beforeDispatch() // PackageManager may block. Never hold the cancellation gate here.
                            synchronized(gate) {
                                if (expired()) return@execute
                                onSubmitted()
                            }
                            block()
                        }
                    } finally {
                        release()
                    }
                    delivery.complete(result)
                }
                accepted = true
                delivery.await().getOrThrow()
            }
        } catch (cancel: CancellationException) {
            failure = if (cancel is TimeoutCancellationException) TraceResult.TIMEOUT else TraceResult.CANCELLED
            throw cancel
        } finally {
            if (!accepted) release()
            // Serialize cancellation with the worker claiming the request. A late worker cannot
            // start a write after its caller was informed that dispatch did not happen.
            synchronized(gate) {
                if (queued) trace?.record(TraceStage.IPC_QUEUE, System.nanoTime() - startNs, failure)
                closed = true
            }
        }
    }

    fun availablePermits(): Int = semaphore.availablePermits

    fun shutdown() {
        // Drain accepted workers so their finally blocks always release their permits.
        executor.shutdown()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CALLS = 4
        val shared: BoundedIpcExecutor by lazy { BoundedIpcExecutor() }
    }
}
