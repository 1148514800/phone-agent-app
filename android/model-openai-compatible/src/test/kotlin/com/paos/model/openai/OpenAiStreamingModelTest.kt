package com.paos.model.openai

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal suspend fun withServer(
    handler: (reqBody: String, exchange: com.sun.net.httpserver.HttpExchange) -> Unit,
    block: suspend (baseUrl: String) -> Unit
) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/chat/completions") { ex ->
        val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
        handler(body, ex)
    }
    server.start()
    try {
        block("http://127.0.0.1:${server.address.port}/v1")
    } finally {
        server.stop(0)
    }
}

internal fun providerFor(baseUrl: String, timeoutMs: Long = 5_000L, streamingEnabled: Boolean = true) =
    OpenAiCompatibleModelProvider(
        config = ModelProviderConfig(
            providerName = "MockStream",
            baseUrl = baseUrl,
            modelId = "mock-stream-v1",
            timeoutMs = timeoutMs,
            allowInsecureHttpForTests = true,
            streamingEnabled = streamingEnabled
        ),
        apiKeyProvider = { "sk-stream-test-key" }
    )

internal fun simpleRequest() = ModelRequest(
    messages = listOf(ModelMessage(role = ChatRole.USER, content = "Hello")),
    tools = emptyList()
)

internal fun com.sun.net.httpserver.HttpExchange.respond(body: String, type: String = "text/event-stream", status: Int = 200) {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", type)
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

/**
 * Pure-JVM tests for OpenAI-compatible SSE streaming (Phase 3.4 Sections 3 & 10):
 * - Incremental text streaming + suppression of hidden reasoning_content
 * - Multi-chunk tool call name & arguments stitching by index/id
 * - Multiple tool calls in one streaming response
 * - Truncated / incomplete tool call arguments rejected
 * - Abrupt SSE EOF / network interruption handled cleanly (no silent retry after output)
 * - Cancellation stops reading promptly
 * - Safe pre-output fallback when provider explicitly rejects stream=true
 */
class OpenAiStreamingModelTest {

    @Test fun revokedWhileReadingJsonFallbackSuppressesText() = runBlocking {
        val revoked = java.util.concurrent.atomic.AtomicBoolean()
        for (type in listOf("application/json", "text/plain", "text/event-stream")) {
            revoked.set(false)
            withServer({ _, ex ->
                revoked.set(true)
                val body = if (type == "text/event-stream") {
                    """data: {"choices":[{"delta":{"content":"late"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n"
                } else """{"choices":[{"message":{"content":"late"},"finish_reason":"stop"}]}"""
                ex.respond(body, type)
            }) { url ->
                val provider = OpenAiCompatibleModelProvider(
                    providerFor(url).config, { "test" }, { if (revoked.get()) "revoked" else null }
                )
                val output = mutableListOf<String>()
                val result = provider.completeStream(simpleRequest()) { output.add(it) }
                assertEquals(type, emptyList<String>(), output)
                assertEquals(type, ModelErrorType.AUTHORIZATION_REVOKED, (result as? ModelResult.Failure)?.error?.type)
            }
        }
    }

    @Test
    fun `streams incremental text deltas and suppresses hidden reasoning_content`() = runBlocking {
        val ssePayload = listOf(
            """data: {"id":"c1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"HIDDEN_THOUGHT_SECRET"},"finish_reason":null}]}""",
            """data: {"id":"c1","choices":[{"index":0,"delta":{"content":"Hello "},"finish_reason":null}]}""",
            """data: {"id":"c1","choices":[{"index":0,"delta":{"content":"PAOS "},"finish_reason":null}]}""",
            """data: {"id":"c1","choices":[{"index":0,"delta":{"content":"World!"},"finish_reason":"stop"}]}""",
            """data: [DONE]"""
        ).joinToString("\n\n") + "\n\n"

        var capturedReqBody = ""
        withServer({ reqBody, ex ->
            capturedReqBody = reqBody
            ex.respond(ssePayload)
        }) { baseUrl ->
            val deltas = CopyOnWriteArrayList<String>()
            val result = providerFor(baseUrl).completeStream(simpleRequest()) { deltas.add(it) }
            assertTrue("Expected stream=true in request payload", capturedReqBody.contains("\"stream\":true"))
            assertTrue(result is ModelResult.Success)
            val ok = result as ModelResult.Success
            assertEquals("Hello PAOS World!", ok.assistantText)
            assertEquals(listOf("Hello ", "PAOS ", "World!"), deltas.toList())
            assertFalse("Hidden reasoning_content must never appear in text", ok.assistantText!!.contains("HIDDEN_THOUGHT_SECRET"))
            assertEquals("stop", ok.finishReason)
        }
    }

    @Test
    fun `aggregates multi-chunk tool_calls name and arguments across multiple tool calls by index`() = runBlocking {
        val ssePayload = listOf(
            """data: {"id":"t1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"calendar__","arguments":""}}]},"finish_reason":null}]}""",
            """data: {"id":"t1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"list","arguments":"{\"rangeStart\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"t1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"todo__list","arguments":"{\"status\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"t1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"2026-12-09T00:00:00+08:00\",\"rangeEnd\":\"2026-12-10T00:00:00+08:00\"}"}}]},"finish_reason":null}]}""",
            """data: {"id":"t1","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\"pending\"}"}}]},"finish_reason":"tool_calls"}]}""",
            """data: [DONE]"""
        ).joinToString("\n\n") + "\n\n"

        withServer({ _, ex ->
            ex.respond(ssePayload)
        }) { baseUrl ->
            val deltas = CopyOnWriteArrayList<String>()
            val result = providerFor(baseUrl).completeStream(simpleRequest()) { deltas.add(it) }
            assertTrue(result is ModelResult.Success)
            val ok = result as ModelResult.Success
            assertTrue(deltas.isEmpty())
            assertEquals(2, ok.toolCalls.size)
            assertEquals("call_a", ok.toolCalls[0].id)
            assertEquals("calendar__list", ok.toolCalls[0].name)
            assertEquals(
                """{"rangeStart":"2026-12-09T00:00:00+08:00","rangeEnd":"2026-12-10T00:00:00+08:00"}""",
                ok.toolCalls[0].argumentsJson
            )
            assertEquals("call_b", ok.toolCalls[1].id)
            assertEquals("todo__list", ok.toolCalls[1].name)
            assertEquals("""{"status":"pending"}""", ok.toolCalls[1].argumentsJson)
        }
    }

    @Test
    fun `rejects truncated tool_call arguments on finish_reason length`() = runBlocking {
        val ssePayload = listOf(
            """data: {"id":"t2","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_trunc","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"unterminated"}}]},"finish_reason":"length"}]}""",
            """data: [DONE]"""
        ).joinToString("\n\n") + "\n\n"

        withServer({ _, ex ->
            ex.respond(ssePayload)
        }) { baseUrl ->
            val result = providerFor(baseUrl).completeStream(simpleRequest()) {}
            assertTrue(result is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (result as ModelResult.Failure).error.type)
        }
    }

    @Test
    fun `fails cleanly on abrupt SSE EOF without DONE or finish_reason and does not silently retry`() = runBlocking {
        val reqCount = AtomicInteger(0)
        val truncatedSse = """data: {"id":"eof1","choices":[{"index":0,"delta":{"content":"Partial "},"finish_reason":null}]}""" + "\n\n"

        withServer({ _, ex ->
            reqCount.incrementAndGet()
            ex.respond(truncatedSse)
        }) { baseUrl ->
            val deltas = CopyOnWriteArrayList<String>()
            val result = providerFor(baseUrl).completeStream(simpleRequest()) { deltas.add(it) }
            assertEquals(listOf("Partial "), deltas.toList())
            assertTrue(result is ModelResult.Failure)
            assertEquals(ModelErrorType.NETWORK_ERROR, (result as ModelResult.Failure).error.type)
            assertEquals("Must NOT silently retry after partial output", 1, reqCount.get())
        }
    }

    @Test
    fun `safely falls back once to non-streaming when provider rejects stream parameter before any output`() = runBlocking {
        val reqCount = AtomicInteger(0)
        val nonStreamResp = """{"id":"fb1","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Non-stream fallback OK"}}]}"""

        withServer({ reqBody, ex ->
            val n = reqCount.incrementAndGet()
            if (n == 1 && reqBody.contains("\"stream\":true")) {
                val err = """{"error":{"message":"Parameter 'stream' is unsupported by this model"}}"""
                ex.respond(err, "application/json", 400)
            } else {
                ex.respond(nonStreamResp, "application/json", 200)
            }
        }) { baseUrl ->
            val result = providerFor(baseUrl).completeStream(simpleRequest()) {}
            assertEquals(2, reqCount.get())
            assertTrue(result is ModelResult.Success)
            assertEquals("Non-stream fallback OK", (result as ModelResult.Success).assistantText)
        }
    }

    @Test
    fun `cancelling streaming request stops reading promptly`() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val cancelled = CountDownLatch(1)
        val deltas = CopyOnWriteArrayList<String>()
        withServer({ _, ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.bufferedWriter().use { out ->
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"First \"}}]}\n\n")
                out.flush()
                cancelled.await(2, TimeUnit.SECONDS)
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"NeverReached\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }) { url ->
            val job = launch {
                providerFor(url, timeoutMs = 10_000L).completeStream(simpleRequest()) {
                    deltas.add(it)
                    first.complete(Unit)
                }
            }
            try {
                withTimeout(3_000L) { first.await() }
                val start = System.nanoTime()
                job.cancelAndJoin()
                assertTrue("Cancellation waited for the next chunk", System.nanoTime() - start < 1_000_000_000L)
            } finally {
                cancelled.countDown()
            }
        }
        assertEquals(listOf("First "), deltas.toList())
    }
}
