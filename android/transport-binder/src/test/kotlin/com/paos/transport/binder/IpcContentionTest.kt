package com.paos.transport.binder

import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceResult
import com.paos.protocol.TraceStage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Same synchronous worker pool used by Android. The simulated service never calls Binder. */
class IpcContentionTest {
    private suspend fun <T> BoundedIpcExecutor.request(key: String, timeout: Long, body: () -> T): T =
        executeWithTimeout(timeout, {}, targetPackage = key, block = body)

    @Test fun oneBlockedPackageLeavesCapacityForOtherApps() = runBlocking {
        val worker = BoundedIpcExecutor(threadNamePrefix = "isolation-ipc")
        val entered = AtomicInteger()
        val release = CountDownLatch(1)
        try {
            val blocked = List(4) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        worker.request("slow", 500) {
                            entered.incrementAndGet()
                            release.await(20, TimeUnit.SECONDS)
                        }
                    }.exceptionOrNull()
                }
            }
            assertTrue(blocked.awaitAll().all { it is TimeoutCancellationException })
            val free = worker.availablePermits()
            val times = List(20) {
                val start = System.nanoTime()
                val ok = runCatching { worker.request("other", 200) { 42 } }.getOrNull() == 42
                (System.nanoTime() - start) / 1000 to ok
            }
            val successes = times.count { it.second }
            println("PAOS_IPC_STALL blocked=${entered.get()} permits=$free healthy=$successes/20 " +
                times.joinToString(",") { "${it.first}:${if (it.second) 1 else 0}" })
            assertEquals(2, entered.get())
            assertEquals(2, free)
            assertEquals(20, successes)
        } finally {
            release.countDown()
            withTimeout(2000) { while (worker.availablePermits() < 4) delay(5) }
            worker.shutdown()
        }
    }

    @Test fun releasingFiftyPeersAlsoReleasesIdleWorkers() = runBlocking {
        val prefix = "idle-ipc-test"
        val worker = BoundedIpcExecutor(threadNamePrefix = prefix)
        fun threads() = Thread.getAllStackTraces().keys.count { it.name.startsWith(prefix) && it.isAlive }
        try {
            repeat(50) { peer ->
                assertEquals(peer, worker.request("target-$peer", 1000) { peer })
            }
            withTimeout(2000) { while (worker.availablePermits() < 4) delay(5) }
            val peak = threads()
            val idleMs = if (System.getenv("PAOS_IPC_IDLE") == "true") 35_000L else 0L
            delay(idleMs)
            val after = threads()
            println("PAOS_IPC_IDLE cycles=50 permits=${worker.availablePermits()} " +
                "before=$peak waitedMs=$idleMs after=$after")
            assertEquals(0, worker.targetCount)
            assertEquals(0, worker.queuedCalls)
            assertTrue(peak in 1..4)
            if (idleMs > 0) assertEquals(0, after)
        } finally {
            worker.shutdown()
        }
    }

    @Test fun cancellationDrainsOnlyTheQueueAndKeepsActiveWorkersBounded() = runBlocking {
        val worker = BoundedIpcExecutor(2)
        val active = CountDownLatch(1)
        val release = CountDownLatch(1)
        val submitted = AtomicInteger()
        try {
            val running = async(start = CoroutineStart.UNDISPATCHED) {
                worker.request("x", 5000) {
                    active.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
            assertTrue(active.await(1, TimeUnit.SECONDS))
            val trace = TaskTrace()
            val pending = List(8) {
                async(trace, start = CoroutineStart.UNDISPATCHED) {
                    worker.executeWithTimeout(2000, { submitted.incrementAndGet() }, "x") { 9 }
                }
            }
            assertEquals(8, worker.queuedCalls)
            pending.forEach { it.cancelAndJoin() }
            assertEquals(0, worker.queuedCalls)
            assertEquals(1, worker.availablePermits())
            assertEquals(1, worker.targetCount)
            assertEquals(8, trace.snapshot().count { it.stage == TraceStage.IPC_QUEUE && it.result == TraceResult.CANCELLED })
            release.countDown()
            assertTrue(running.await())
            assertEquals(0, worker.targetCount)
            assertEquals(0, submitted.get())
        } finally {
            release.countDown()
            worker.shutdown()
        }
    }

    @Test fun blockedIdentityLookupCannotDispatchAfterDeadlineOrSendUnknownOutcome() = runBlocking {
        val worker = BoundedIpcExecutor(2)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val submitted = AtomicInteger()
        val sent = AtomicInteger()
        try {
            val timeout = runCatching {
                worker.executeWithTimeout(200, { submitted.incrementAndGet() }, "x", beforeDispatch = {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }) { sent.incrementAndGet() }
            }.exceptionOrNull()
            assertTrue(timeout is TimeoutCancellationException)
            assertEquals(0L, entered.count)
            assertEquals(1, worker.availablePermits())
            release.countDown()
            withTimeout(2000) { while (worker.targetCount > 0) delay(5) }
            assertEquals(0, submitted.get())
            assertEquals(0, sent.get())
            assertEquals(2, worker.availablePermits())
        } finally {
            release.countDown()
            worker.shutdown()
        }
    }
}
