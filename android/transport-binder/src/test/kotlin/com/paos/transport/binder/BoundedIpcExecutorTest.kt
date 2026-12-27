package com.paos.transport.binder

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BoundedIpcExecutorTest {
    @Test fun timeoutBeforeSubmissionIsDistinctFromDroppedReply() = runBlocking {
        val worker = BoundedIpcExecutor(maxConcurrentCalls = 1)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            val submitted = java.util.concurrent.atomic.AtomicInteger(0)
            val first = async(Dispatchers.Default) {
                runCatching {
                    worker.executeWithTimeout(180, onSubmitted = { submitted.incrementAndGet() }) {
                        started.countDown()
                        finish.await(3, TimeUnit.SECONDS)
                    }
                }.exceptionOrNull()
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val second = runCatching {
                worker.executeWithTimeout(50, onSubmitted = { submitted.incrementAndGet() }) { error("must not run") }
            }.exceptionOrNull()
            assertTrue(second is TimeoutCancellationException)
            assertTrue(first.await() is TimeoutCancellationException)
            assertEquals(1, submitted.get())
        } finally {
            finish.countDown()
            worker.shutdown()
        }
    }


    @Test
    fun blockingCallTimesOutPromptlyWithoutWaitingForThreadSleep() = runBlocking {
        val executor = BoundedIpcExecutor(maxConcurrentCalls = 2, threadNamePrefix = "test-ipc")
        try {
            val startMs = System.currentTimeMillis()
            var timedOut = false
            try {
                executor.executeWithTimeout(timeoutMs = 150L) {
                    Thread.sleep(2_000L)
                    "late-result"
                }
            } catch (_: TimeoutCancellationException) {
                timedOut = true
            }
            val elapsed = System.currentTimeMillis() - startMs
            assertTrue("Expected TimeoutCancellationException", timedOut)
            assertTrue("Timeout should return promptly (< 700ms), actual=${elapsed}ms", elapsed < 700L)
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun concurrencyLimitPreventsUnboundedWorkerExpansion() = runBlocking {
        val executor = BoundedIpcExecutor(maxConcurrentCalls = 1, threadNamePrefix = "test-cap")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val first = async(Dispatchers.Default) {
                executor.executeWithTimeout(timeoutMs = 3_000L) {
                    started.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    "first-done"
                }
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))

            // Second call must wait for the single permit and time out cleanly
            var secondTimedOut = false
            try {
                executor.executeWithTimeout(timeoutMs = 150L) { "second" }
            } catch (_: TimeoutCancellationException) {
                secondTimedOut = true
            }
            assertTrue("Second concurrent call should time out when pool is saturated", secondTimedOut)

            release.countDown()
            assertEquals("first-done", first.await())

            // After first completes, permit is freed and a subsequent call succeeds
            val third = executor.executeWithTimeout(timeoutMs = 1_000L) { "third-ok" }
            assertEquals("third-ok", third)
        } finally {
            release.countDown()
            executor.shutdown()
        }
    }

    @Test
    fun callerCancellationPropagatesAndReleasesSemaphoreWithoutCorruptingNextTask() = runBlocking {
        val executor = BoundedIpcExecutor(maxConcurrentCalls = 1, threadNamePrefix = "test-cancel")
        val releaseFirst = CountDownLatch(1)
        val firstStarted = CountDownLatch(1)
        try {
            // Occupy the sole permit with a slow task
            val slowJob = launch(Dispatchers.Default) {
                runCatching {
                    executor.executeWithTimeout(timeoutMs = 3_000L) {
                        firstStarted.countDown()
                        releaseFirst.await(3, TimeUnit.SECONDS)
                        "late-slow-response"
                    }
                }
            }
            assertTrue(firstStarted.await(1, TimeUnit.SECONDS))

            // Start a second caller waiting on semaphore and cancel it mid-wait
            var caughtCancel = false
            var caughtTimeout = false
            val waitingJob = launch(Dispatchers.Default) {
                try {
                    executor.executeWithTimeout(timeoutMs = 3_000L) { "should-not-run" }
                } catch (_: TimeoutCancellationException) {
                    caughtTimeout = true
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
            }
            delay(100L)
            waitingJob.cancel()
            waitingJob.join()

            assertTrue("Expected CancellationException propagation", caughtCancel)
            assertFalse("Caller cancel must not be misreported as timeout", caughtTimeout)

            // Release slow task and verify late response does not leak into next call & permit count recovers
            releaseFirst.countDown()
            slowJob.join()
            val deadline = System.currentTimeMillis() + 500L
            while (executor.availablePermits() != 1 && System.currentTimeMillis() < deadline) {
                delay(10L)
            }
            assertEquals(1, executor.availablePermits())

            val fresh = executor.executeWithTimeout(timeoutMs = 1_000L) { "fresh-result" }
            assertEquals("fresh-result", fresh)
        } finally {
            releaseFirst.countDown()
            executor.shutdown()
        }
    }

    @Test
    fun multipleSimultaneousTimeoutsRemainBoundedAndIsolateLateResponses() = runBlocking {
        val executor = BoundedIpcExecutor(maxConcurrentCalls = 2, threadNamePrefix = "test-multi-to")
        val release = CountDownLatch(1)
        try {
            val timedOutFlags = (1..3).map { idx ->
                async(Dispatchers.Default) {
                    try {
                        executor.executeWithTimeout(timeoutMs = 120L) {
                            release.await(2, TimeUnit.SECONDS)
                            "stale-$idx"
                        }
                        false
                    } catch (_: TimeoutCancellationException) {
                        true
                    }
                }
            }.map { it.await() }

            assertTrue("All 3 simultaneous slow calls must time out", timedOutFlags.all { it })
            release.countDown()
            delay(200L)
            assertEquals(2, executor.availablePermits())

            val clean = executor.executeWithTimeout(timeoutMs = 1_000L) { "clean-after-burst" }
            assertEquals("clean-after-burst", clean)
        } finally {
            release.countDown()
            executor.shutdown()
        }
    }
}
