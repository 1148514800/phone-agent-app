package com.paos.gallery

import com.paos.gallery.ai.CancelSignal
import com.paos.gallery.ai.GalleryVisionRequest
import com.paos.gallery.ai.OpenAiGalleryVisionProvider
import com.paos.gallery.model.GalleryModelCredentials
import com.paos.gallery.model.GalleryVisionGoal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OpenAiGalleryVisionProviderTest {

    private class MiniLoopbackHttpServer(
        private val handler: (reqNum: Int) -> Triple<Int, Map<String, String>, String>
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val hits = AtomicInteger(0)
        private val pool = Executors.newCachedThreadPool()

        val port: Int get() = server.localPort
        val hitCount: Int get() = hits.get()

        init {
            pool.execute {
                while (running.get()) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    pool.execute {
                        sock.use { s ->
                            runCatching {
                                val input = BufferedInputStream(s.getInputStream())
                                val headerBuf = StringBuilder()
                                var prev = -1
                                var contentLength = 0
                                while (true) {
                                    val b = input.read()
                                    if (b == -1) break
                                    headerBuf.append(b.toChar())
                                    if (headerBuf.endsWith("\r\n\r\n")) break
                                    prev = b
                                }
                                Regex("(?i)Content-Length:\\s*(\\d+)").find(headerBuf)?.groupValues?.get(1)?.toIntOrNull()?.let {
                                    contentLength = it
                                }
                                var remaining = contentLength
                                val discard = ByteArray(4096)
                                while (remaining > 0) {
                                    val r = input.read(discard, 0, minOf(discard.size, remaining))
                                    if (r <= 0) break
                                    remaining -= r
                                }
                                val n = hits.incrementAndGet()
                                val (code, extraHeaders, body) = handler(n)
                                val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
                                val resp = buildString {
                                    append("HTTP/1.1 $code OK\r\n")
                                    append("Content-Type: application/json\r\n")
                                    append("Content-Length: ${bodyBytes.size}\r\n")
                                    append("Connection: close\r\n")
                                    extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                                    append("\r\n")
                                }
                                s.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                                s.getOutputStream().write(bodyBytes)
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun productionProviderRejectsCleartextHttp() {
        val provider = OpenAiGalleryVisionProvider(allowLoopbackHttp = false)
        val creds = GalleryModelCredentials("http://127.0.0.1:8080/v1", "gpt-4o-mini", "sk-test-1234567890")
        val res = provider.analyzePhoto(
            GalleryVisionRequest(creds, byteArrayOf(1, 2, 3), GalleryVisionGoal.DESCRIBE),
            CancelSignal()
        )
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is SecurityException)
    }

    @Test
    fun singleUploadZeroAutoRetryAndRedirectRefusedAndKeyRedacted() {
        MiniLoopbackHttpServer { n ->
            when (n) {
                1 -> Triple(302, mapOf("Location" to "https://evil.example/steal"), """{"error":{"message":"redirect"}}""")
                2 -> Triple(500, emptyMap(), """{"error":{"message":"Upstream failed for Bearer sk-gallery-super-secret-9999"}}""")
                else -> Triple(
                    200,
                    emptyMap(),
                    """{"model":"vision-1","choices":[{"finish_reason":"stop","message":{"content":"{\"description\":\"Red square\",\"scene\":\"studio\",\"objects\":[\"square\"],\"ocrText\":\"\",\"tags\":[\"red\"],\"uncertainty\":\"\",\"fields\":[]}"}}]}"""
                )
            }
        }.use { server ->
            val baseUrl = "http://127.0.0.1:${server.port}/v1"
            val creds = GalleryModelCredentials(baseUrl, "vision-1", "sk-gallery-super-secret-9999", timeoutSeconds = 10)
            val provider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true)

            // 1. 302 redirect refused (zero retry)
            val r1 = provider.analyzePhoto(GalleryVisionRequest(creds, byteArrayOf(1, 2, 3), GalleryVisionGoal.DESCRIBE), CancelSignal())
            assertTrue(r1.isFailure)
            assertTrue(r1.exceptionOrNull()?.message.orEmpty().contains("redirect", ignoreCase = true))
            assertEquals("Must not auto-retry on redirect", 1, server.hitCount)

            // 2. 500 error: zero auto-retry + API key redacted from error message
            val r2 = provider.analyzePhoto(GalleryVisionRequest(creds, byteArrayOf(1, 2, 3), GalleryVisionGoal.DESCRIBE), CancelSignal())
            assertTrue(r2.isFailure)
            val errMsg = r2.exceptionOrNull()?.message.orEmpty()
            assertFalse("Error message must redact secret key", errMsg.contains("sk-gallery-super-secret-9999"))
            assertEquals("Must not auto-retry on HTTP 500", 2, server.hitCount)

            // 3. Explicit new call succeeds
            val r3 = provider.analyzePhoto(GalleryVisionRequest(creds, byteArrayOf(1, 2, 3), GalleryVisionGoal.DESCRIBE), CancelSignal())
            assertTrue(r3.isSuccess)
            assertEquals(3, server.hitCount)
            assertEquals("vision-1", r3.getOrThrow().modelReturned)
        }
    }

    @Test
    fun cancelSignalAbortsInFlightUploadPromptly() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        MiniLoopbackHttpServer { _ ->
            arrived.countDown()
            release.await(5, TimeUnit.SECONDS)
            Triple(200, emptyMap(), """{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}""")
        }.use { server ->
            try {
                val provider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true)
                val creds = GalleryModelCredentials("http://127.0.0.1:${server.port}/v1", "m", "sk-cancel-1234567890", timeoutSeconds = 10)
                val cancel = CancelSignal()
                val worker = Thread {
                    arrived.await(3, TimeUnit.SECONDS)
                    cancel.cancel()
                }
                worker.start()
                val result = provider.analyzePhoto(GalleryVisionRequest(creds, byteArrayOf(7, 8, 9), GalleryVisionGoal.READ), cancel)
                worker.join(3_000L)
                assertTrue(result.isFailure)
                assertTrue(cancel.isCancelled)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun testConnectionVerifiesTwoColorChart() {
        MiniLoopbackHttpServer { _ ->
            Triple(200, emptyMap(), """{"model":"vision-ok","choices":[{"finish_reason":"stop","message":{"content":"Red Blue"}}]}""")
        }.use { server ->
            val provider = OpenAiGalleryVisionProvider(allowLoopbackHttp = true)
            val creds = GalleryModelCredentials("http://127.0.0.1:${server.port}/v1", "vision-ok", "sk-test-conn-123456")
            val report = provider.testConnection(creds, CancelSignal())
            assertTrue(report.success)
            assertEquals(200, report.httpStatusCode)
            assertEquals("vision-ok", report.modelEcho)
        }
    }
}
