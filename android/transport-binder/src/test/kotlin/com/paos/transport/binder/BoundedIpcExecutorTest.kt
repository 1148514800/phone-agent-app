package com.paos.transport.binder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BoundedIpcExecutorTest {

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
}
