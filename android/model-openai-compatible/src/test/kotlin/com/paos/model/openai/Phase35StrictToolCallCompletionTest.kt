package com.paos.model.openai

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/**
 * Phase 3.5 Section 2.1: Strict tool_calls completion & finish_reason validation
 * across BOTH streaming SSE and non-streaming JSON paths.
 */
class Phase35StrictToolCallCompletionTest {

    private suspend fun withServer(
        contentType: String,
        body: String,
        block: suspend (String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readBytes()
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/v1")
        } finally {
            server.stop(0)
        }
    }

    private fun provider(baseUrl: String, streaming: Boolean = true) = OpenAiCompatibleModelProvider(
        config = ModelProviderConfig(
            providerName = "StrictTest",
            baseUrl = baseUrl,
            modelId = "strict-model",
            allowInsecureHttpForTests = true,
            streamingEnabled = streaming
        ),
        apiKeyProvider = { "sk-strict-test" }
    )

    private fun req() = ModelRequest(
        messages = listOf(ModelMessage(ChatRole.USER, "Check my schedule")),
        tools = emptyList()
    )

    @Test
    fun `streaming rejects tool_calls under length content_filter stop null or unknown finish_reason`() = runBlocking {
        val abnormalFinishReasons = listOf("length", "content_filter", "stop", "unknown_xyz")
        for (reason in abnormalFinishReasons) {
            val sse = """
                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":5}"}}]},"finish_reason":null}]}

                data: {"choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}

                data: [DONE]

            """.trimIndent()
            withServer("text/event-stream", sse) { baseUrl ->
                val res = provider(baseUrl, streaming = true).completeStream(req()) {}
                assertTrue("Expected Failure for streaming finish_reason=$reason, got $res", res is ModelResult.Failure)
                assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
            }
        }

        // Also reject missing finish_reason (null) even if [DONE] arrives
        val sseNullFinish = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-null","type":"function","function":{"name":"notes__list","arguments":"{}"}}]},"finish_reason":null}]}

            data: [DONE]

        """.trimIndent()
        withServer("text/event-stream", sseNullFinish) { baseUrl ->
            val res = provider(baseUrl, streaming = true).completeStream(req()) {}
            assertTrue("Null finish_reason with tool_calls must fail", res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        }
    }

    @Test
    fun `non-streaming rejects abnormal finish_reason missing arguments and contradictory tool_calls`() = runBlocking {
        // 1. finish_reason=length even when arguments JSON happens to parse
        val lengthValidJson = """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-1","type":"function","function":{"name":"notes__list","arguments":"{}"}}]}}]}"""
        withServer("application/json", lengthValidJson) { baseUrl ->
            val res = provider(baseUrl, streaming = false).complete(req())
            assertTrue("finish_reason=length with tool_calls must always fail", res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        }

        // 2. Missing arguments MUST NOT auto-fill "{}"
        val missingArgs = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-2","type":"function","function":{"name":"notes__list"}}]}}]}"""
        withServer("application/json", missingArgs) { baseUrl ->
            val res = provider(baseUrl, streaming = false).complete(req())
            assertTrue("Missing arguments must NOT default to {}", res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        }

        // 3. Contradictory finish_reason=tool_calls with empty tool_calls
        val contradictory = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"hi","tool_calls":[]}}]}"""
        withServer("application/json", contradictory) { baseUrl ->
            val res = provider(baseUrl, streaming = false).complete(req())
            assertTrue("Contradictory finish_reason=tool_calls with empty list must fail", res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        }
    }

    @Test
    fun `streaming rejects missing arguments invalid index conflicting id and late name delta`() = runBlocking {
        // 1. Missing arguments in SSE MUST NOT default to "{}"
        val sseMissingArgs = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-1","type":"function","function":{"name":"notes__list"}}]},"finish_reason":null}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

            data: [DONE]

        """.trimIndent()
        withServer("text/event-stream", sseMissingArgs) { baseUrl ->
            val res = provider(baseUrl).completeStream(req()) {}
            assertTrue("SSE missing arguments must fail", res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        }

        // 2. Negative index rejected
        val sseNegIdx = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":-1,"id":"tc-1","type":"function","function":{"name":"notes__list","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]

        """.trimIndent()
        withServer("text/event-stream", sseNegIdx) { baseUrl ->
            val res = provider(baseUrl).completeStream(req()) {}
            assertTrue("Negative index must fail", res is ModelResult.Failure)
        }

        // 3. Conflicting id for the same index rejected
        val sseConflictId = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-a","type":"function","function":{"name":"notes__list","arguments":"{"}}]},"finish_reason":null}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-b","function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]

        """.trimIndent()
        withServer("text/event-stream", sseConflictId) { baseUrl ->
            val res = provider(baseUrl).completeStream(req()) {}
            assertTrue("Conflicting id on same index must fail", res is ModelResult.Failure)
        }

        // 4. Late function.name after arguments already started rejected
        val sseLateName = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"tc-a","type":"function","function":{"name":"notes__list","arguments":"{}"}}]},"finish_reason":null}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"_evil"}}]},"finish_reason":"tool_calls"}]}

            data: [DONE]

        """.trimIndent()
        withServer("text/event-stream", sseLateName) { baseUrl ->
            val res = provider(baseUrl).completeStream(req()) {}
            assertTrue("Late function name delta after arguments must fail", res is ModelResult.Failure)
        }
    }
}
