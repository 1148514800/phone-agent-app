package com.paos.model.openai

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRuntime
import com.paos.agent.core.AgentToolCallRequest
import com.paos.agent.core.AgentToolCallResult
import com.paos.agent.core.AgentToolExecutor
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.ChatRole
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelToolDefinition
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.SideEffect
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class OpenAiCompatibleModelProviderTest {

    private fun startMockServer(
        handler: (path: String, authHeader: String?, body: String) -> Pair<Int, String>
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val auth = exchange.requestHeaders.getFirst("Authorization")
            val (status, resp) = handler(exchange.requestURI.path, auth, body)
            val bytes = resp.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/v1"
        return server to url
    }

    @Test
    fun rejectsInsecureHttpByDefaultAndAllowsLoopbackOnlyForTests() = runBlocking {
        val prodProvider = OpenAiCompatibleModelProvider(
            config = ModelProviderConfig("Prod", "http://127.0.0.1:8080/v1", "gpt-4o-mini", allowInsecureHttpForTests = false),
            apiKeyProvider = { "sk-test" }
        )
        val res = prodProvider.complete(ModelRequest(listOf(ModelMessage(ChatRole.USER, "hi")), emptyList()))
        assertTrue(res is ModelResult.Failure)
        assertEquals(ModelErrorType.NETWORK_ERROR, (res as ModelResult.Failure).error.type)

        // Even with allowInsecureHttpForTests=true, non-loopback HTTP MUST be rejected!
        val remoteHttp = OpenAiCompatibleModelProvider(
            config = ModelProviderConfig("Bad", "http://api.example.com/v1", "gpt-4o-mini", allowInsecureHttpForTests = true),
            apiKeyProvider = { "sk-test" }
        )
        val res2 = remoteHttp.complete(ModelRequest(listOf(ModelMessage(ChatRole.USER, "hi")), emptyList()))
        assertTrue(res2 is ModelResult.Failure)
        assertEquals(ModelErrorType.NETWORK_ERROR, (res2 as ModelResult.Failure).error.type)
    }

    @Test
    fun verifiesRealHttpHeadersToolSchemasToolCallIdsAndErrors() = runBlocking {
        val capturedAuths = CopyOnWriteArrayList<String>()
        val capturedBodies = CopyOnWriteArrayList<String>()

        val (server, baseUrl) = startMockServer { path, auth, body ->
            assertEquals("/v1/chat/completions", path)
            auth?.let { capturedAuths.add(it) }
            capturedBodies.add(body)
            val reqObj = Json.parseToJsonElement(body).jsonObject
            val hasTools = reqObj.containsKey("tools")
            if (hasTools) {
                200 to """{"id":"cmpl-1","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_abc_1","type":"function","function":{"name":"notes__list","arguments":"{\"limit\":5}"}}]}}],"usage":{"prompt_tokens":20,"completion_tokens":10,"total_tokens":30}}"""
            } else {
                200 to """{"id":"cmpl-2","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Hello from mock!"}}]}"""
            }
        }

        try {
            val provider = OpenAiCompatibleModelProvider(
                config = ModelProviderConfig("MockProvider", baseUrl, "mock-model-1", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-secret-key-999" }
            )

            val toolDef = ModelToolDefinition(
                name = "notes__list",
                description = "List notes",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject { put("limit", buildJsonObject { put("type", "integer") }) })
                }
            )
            val res = provider.complete(
                ModelRequest(
                    messages = listOf(ModelMessage(ChatRole.USER, "List my notes")),
                    tools = listOf(toolDef),
                    maxOutputTokens = 256
                )
            )
            assertTrue(res is ModelResult.Success)
            val ok = res as ModelResult.Success
            assertEquals(1, ok.toolCalls.size)
            assertEquals("call_abc_1", ok.toolCalls.first().id)
            assertEquals("notes__list", ok.toolCalls.first().name)
            assertEquals("{\"limit\":5}", ok.toolCalls.first().argumentsJson)
            assertEquals(30, ok.usage?.totalTokens)

            // Verify Authorization header & request JSON structure
            assertEquals("Bearer sk-secret-key-999", capturedAuths.first())
            val sentJson = Json.parseToJsonElement(capturedBodies.first()).jsonObject
            assertEquals("mock-model-1", sentJson["model"]!!.jsonPrimitive.content)
            assertEquals(1, sentJson["tools"]!!.jsonArray.size)
            assertEquals("notes__list", sentJson["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun threeStageTestConnectionDistinguishesAuthAndToolCallingCapability() = runBlocking {
        // 1. Auth failure (401) -> networkReachable=true, authValid=false
        val (authServer, authUrl) = startMockServer { _, _, _ ->
            401 to """{"error":{"message":"Invalid API key"}}"""
        }
        try {
            val p = OpenAiCompatibleModelProvider(
                ModelProviderConfig("AuthFail", authUrl, "m1", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-bad-secret-value" }
            )
            val report = p.testConnection()
            assertTrue(report.networkReachable)
            assertFalse(report.authValid)
            assertFalse(report.toolCallingSupported)
            assertFalse("API key must never appear in report", report.summary.contains("sk-bad-secret-value"))
        } finally {
            authServer.stop(0)
        }

        // 2. Auth succeeds, but model does NOT support Native Tool Calling (returns text instead of tool_calls)
        val (noToolServer, noToolUrl) = startMockServer { _, _, _ ->
            200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}"""
        }
        try {
            val p = OpenAiCompatibleModelProvider(
                ModelProviderConfig("NoTools", noToolUrl, "plain-chat-model", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val report = p.testConnection()
            assertTrue(report.networkReachable)
            assertTrue(report.authValid)
            assertFalse(report.toolCallingSupported)
            assertEquals(ModelErrorType.TOOL_CALLING_UNSUPPORTED, report.error?.type)
        } finally {
            noToolServer.stop(0)
        }

        // 3. Full success: network + auth + native tool calling probe succeeds
        val (okServer, okUrl) = startMockServer { _, _, body ->
            val hasTools = Json.parseToJsonElement(body).jsonObject.containsKey("tools")
            if (hasTools) {
                200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"probe-1","type":"function","function":{"name":"paos_capability_probe","arguments":"{\"ping\":\"ok\"}"}}]}}]}"""
            } else {
                200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}"""
            }
        }
        try {
            val p = OpenAiCompatibleModelProvider(
                ModelProviderConfig("FullOk", okUrl, "tool-capable-model", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val report = p.testConnection()
            assertTrue(report.fullyReady)
            assertTrue(report.networkReachable)
            assertTrue(report.authValid)
            assertTrue(report.toolCallingSupported)
        } finally {
            okServer.stop(0)
        }
    }

    @Test
    fun handlesHttpTimeoutCleanly() = runBlocking {
        val (slowServer, slowUrl) = startMockServer { _, _, _ ->
            Thread.sleep(1_200L)
            200 to """{"choices":[{"message":{"role":"assistant","content":"late"}}]}"""
        }
        try {
            val p = OpenAiCompatibleModelProvider(
                ModelProviderConfig("Slow", slowUrl, "m1", timeoutMs = 500L, allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val res = p.complete(ModelRequest(listOf(ModelMessage(ChatRole.USER, "hi")), emptyList(), timeoutMs = 500L))
            assertTrue(res is ModelResult.Failure)
            assertEquals(ModelErrorType.TIMEOUT, (res as ModelResult.Failure).error.type)
        } finally {
            slowServer.stop(0)
        }
    }

    @Test
    fun deniedCloudEgressDataNeverAppearsInOutgoingHttpRequestBody() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<String>()
        val turn = AtomicInteger(0)
        val secretNoteBody = "TOP_SECRET_BANK_PIN_994812_DO_NOT_UPLOAD"

        val (server, baseUrl) = startMockServer { _, _, body ->
            capturedBodies.add(body)
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-get-1","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"n-secret\"}"}}]}}]}"""
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"I cannot summarize this note because cloud upload is blocked."}}]}"""
            }
        }

        try {
            val provider = OpenAiCompatibleModelProvider(
                ModelProviderConfig("CloudMock", baseUrl, "gpt-mock", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val trustRef = AgentAppTrustRef("local", "in-memory", "pkg=com.paos.notes;cert=abc", "paos.notes", "PAOS Notes")
            val getTool = AgentCallableTool(
                trustRef = trustRef,
                aapToolName = "notes.get",
                description = "Read note",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("noteId"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject { put("noteId", buildJsonObject { put("type", "string") }) })
                },
                outputSchema = buildJsonObject { put("type", "object") },
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false
            )
            val fakeExecutor = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools() = listOf(getTool)
                override suspend fun executeTool(request: AgentToolCallRequest) = AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject {
                        put("noteId", "n-secret")
                        put("title", "Private Note")
                        put("content", secretNoteBody)
                    }
                )
            }

            // CloudEgressStore is EMPTY (default DENY) -> note body MUST NEVER enter HTTP request!
            val runtime = AgentRuntime(
                toolExecutor = fakeExecutor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.reject()
                },
                cloudEgressStore = InMemoryCloudEgressStore()
            )

            val runResult = runtime.executeRun("Read and summarize my secret note", emptyList(), provider)
            assertEquals(RunState.COMPLETED, runResult.finalState)
            assertEquals(2, capturedBodies.size)
            assertTrue(runResult.toolRecords.single().cloudEgressBlocked)

            // CRITICAL SECURITY ASSERTION: verify secret note content is ABSENT from ALL HTTP bodies
            capturedBodies.forEach { rawHttpBody ->
                assertFalse("Forbidden private content leaked into HTTP request body!", rawHttpBody.contains(secretNoteBody))
            }
            assertTrue(
                "Expected CLOUD_EGRESS_DENIED marker in 2nd HTTP turn",
                capturedBodies[1].contains("CLOUD_EGRESS_DENIED")
            )
        } finally {
            server.stop(0)
        }
    }
}
