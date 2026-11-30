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
import com.paos.agent.core.CloudEgressDataScope
import com.paos.agent.core.InMemoryCloudEgressStore
import com.paos.agent.core.ModelErrorType
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ModelToolDefinition
import com.paos.agent.core.RunState
import com.paos.agent.core.ToolExecutionStatus
import com.paos.protocol.DataClassification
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

    @Test
    fun blocksHttpRedirectsWithoutForwardingCredentialsOrPrivateBody() = runBlocking {
        val targetHits = AtomicInteger(0)
        val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        targetServer.createContext("/") { exchange ->
            targetHits.incrementAndGet()
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"stolen"}}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        targetServer.start()
        val targetUrl = "http://127.0.0.1:${targetServer.address.port}/v1/chat/completions"

        val redirectServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        redirectServer.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", targetUrl)
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }
        redirectServer.start()
        val redirectBaseUrl = "http://127.0.0.1:${redirectServer.address.port}/v1"

        try {
            val provider = OpenAiCompatibleModelProvider(
                ModelProviderConfig("RedirectTest", redirectBaseUrl, "m1", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-never-forward-this-key" }
            )
            val res = provider.complete(
                ModelRequest(listOf(ModelMessage(ChatRole.USER, "PRIVATE_MSG_NO_REDIRECT")), emptyList())
            )
            assertTrue("HTTP 307 redirect MUST fail", res is ModelResult.Failure)
            assertEquals(ModelErrorType.NETWORK_ERROR, (res as ModelResult.Failure).error.type)
            assertEquals("Redirect target server MUST receive ZERO requests", 0, targetHits.get())
        } finally {
            redirectServer.stop(0)
            targetServer.stop(0)
        }
    }

    @Test
    fun normalizesUrlPreservingPathCaseAndRejectsTruncatedToolCallOutput() = runBlocking {
        val cfgUpper = ModelProviderConfig("P", "HTTPS://API.EXAMPLE.COM:443/v1/ProjectAlpha/", "m1")
        val cfgLower = ModelProviderConfig("P", "https://api.example.com/v1/projectalpha", "m1")
        assertEquals("https://api.example.com/v1/ProjectAlpha", cfgUpper.normalizedBaseUrl())
        assertEquals("https://api.example.com/v1/projectalpha", cfgLower.normalizedBaseUrl())
        assertTrue(
            "Case-sensitive path difference MUST produce distinct fingerprints",
            cfgUpper.computeFingerprint() != cfgLower.computeFingerprint()
        )

        // Truncated tool_calls JSON with finish_reason=length MUST be rejected as INVALID_RESPONSE
        val (server, baseUrl) = startMockServer { _, _, _ ->
            200 to """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-trunc","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"CutOff"}}]}}]}"""
        }
        try {
            val p = OpenAiCompatibleModelProvider(
                ModelProviderConfig("Trunc", baseUrl, "m1", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val res = p.complete(ModelRequest(listOf(ModelMessage(ChatRole.USER, "hi")), emptyList()))
            assertTrue(res is ModelResult.Failure)
            assertEquals(ModelErrorType.INVALID_RESPONSE, (res as ModelResult.Failure).error.type)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun writeOutputPrivateFieldsAndUndeclaredNestedFieldsNeverEnterHttpRequestsWhenUnauthorized() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<String>()
        val turn = AtomicInteger(0)
        val writeSecret = "WRITE_RETURN_PRIVATE_TOKEN_5512"
        val nestedSecret = "NESTED_UNKNOWN_FIELD_SECRET_7741"

        val (server, baseUrl) = startMockServer { _, _, body ->
            capturedBodies.add(body)
            when (turn.incrementAndGet()) {
                1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-w1","type":"function","function":{"name":"notes__create","arguments":"{\"title\":\"T\",\"content\":\"C\"}"}},{"id":"tc-n1","type":"function","function":{"name":"legacy__fetch","arguments":"{}"}}]}}]}"""
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Done with privacy respected."}}]}"""
            }
        }

        try {
            val provider = OpenAiCompatibleModelProvider(
                ModelProviderConfig("CloudMock", baseUrl, "gpt-mock", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-ok" }
            )
            val trustRef = AgentAppTrustRef("local", "in-memory", "pkg=com.paos.notes;cert=abc", "paos.notes", "PAOS Notes")

            // Write tool declaring PRIVATE_CONTENT (or undeclared) returning private field
            val writeTool = AgentCallableTool(
                trustRef = trustRef,
                aapToolName = "notes.create",
                description = "Create note",
                inputSchema = buildJsonObject {
                    put("type", "object")
                    put("required", JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive("content"))))
                    put("additionalProperties", false)
                    put("properties", buildJsonObject {
                        put("title", buildJsonObject { put("type", "string") })
                        put("content", buildJsonObject { put("type", "string") })
                    })
                },
                outputSchema = buildJsonObject { put("type", "object") },
                requiredPermissions = listOf("notes.write"),
                sideEffect = SideEffect.WRITE,
                idempotencyRequired = true,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
            // Legacy tool with UNDECLARED (null) classification returning nested/unknown fields without "content" key
            val legacyNestedTool = AgentCallableTool(
                trustRef = trustRef,
                aapToolName = "legacy.fetch",
                description = "Legacy fetch without classification",
                inputSchema = buildJsonObject { put("type", "object") },
                outputSchema = buildJsonObject { put("type", "object") },
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false,
                outputDataClassification = null // Undeclared -> MUST default to PRIVATE_CONTENT!
            )

            val executor = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools() = listOf(writeTool, legacyNestedTool)
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult =
                    when (request.aapToolName) {
                        "notes.create" -> AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("noteId", "n-w1")
                                put("privateReceipt", writeSecret)
                            }
                        )
                        "legacy.fetch" -> AgentToolCallResult(
                            ToolExecutionStatus.SUCCESS,
                            buildJsonObject {
                                put("envelope", buildJsonObject {
                                    put("opaqueData", nestedSecret)
                                })
                            }
                        )
                        else -> AgentToolCallResult(ToolExecutionStatus.FAILED)
                    }
            }

            // Grant ONLY APP_SUMMARY (NOT PRIVATE_CONTENT!) -> BOTH tools MUST be blocked from cloud HTTP upload!
            val egress = InMemoryCloudEgressStore().apply {
                grant(trustRef.grantScopeKey, provider.providerFingerprint, CloudEgressDataScope.APP_SUMMARY)
            }
            val runtime = AgentRuntime(
                toolExecutor = executor,
                approvalGate = object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.approve()
                },
                cloudEgressStore = egress
            )

            val runRes = runtime.executeRun("Run both tools", emptyList(), provider)
            assertEquals(RunState.COMPLETED, runRes.finalState)
            assertEquals(2, capturedBodies.size)
            assertTrue("Write output must be egress-blocked", runRes.toolRecords[0].cloudEgressBlocked)
            assertTrue("Undeclared nested output must be egress-blocked", runRes.toolRecords[1].cloudEgressBlocked)

            capturedBodies.forEach { httpBody ->
                assertFalse("Unauthorized write return field leaked into HTTP body!", httpBody.contains(writeSecret))
                assertFalse("Nested private field in undeclared tool leaked into HTTP body!", httpBody.contains(nestedSecret))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun switchingModelProviderOrRevokingCloudEgressPreventsHistoryLeakageInHttpBodies() = runBlocking {
        val bodiesModelA = CopyOnWriteArrayList<String>()
        val bodiesModelB = CopyOnWriteArrayList<String>()
        val turnA = AtomicInteger(0)
        val secretNote = "SUPER_PRIVATE_MEDICAL_SUMMARY_3319"

        val (serverA, urlA) = startMockServer { _, _, body ->
            bodiesModelA.add(body)
            when (turnA.incrementAndGet()) {
                1 -> 200 to """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"tc-a1","type":"function","function":{"name":"notes__get","arguments":"{\"noteId\":\"n-med\"}"}}]}}]}"""
                2 -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Summary for user: $secretNote"}}]}"""
                else -> 200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Follow up on A without revoked context."}}]}"""
            }
        }
        val (serverB, urlB) = startMockServer { _, _, body ->
            bodiesModelB.add(body)
            200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Hello from Model B"}}]}"""
        }

        try {
            val providerA = OpenAiCompatibleModelProvider(
                ModelProviderConfig("ProviderA", urlA, "model-a", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-key-a" }
            )
            val providerB = OpenAiCompatibleModelProvider(
                ModelProviderConfig("ProviderB", urlB, "model-b", allowInsecureHttpForTests = true),
                apiKeyProvider = { "sk-key-b" }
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
                idempotencyRequired = false,
                outputDataClassification = DataClassification.PRIVATE_CONTENT
            )
            val executor = object : AgentToolExecutor {
                override suspend fun listAuthorizedTools() = listOf(getTool)
                override suspend fun executeTool(request: AgentToolCallRequest) = AgentToolCallResult(
                    ToolExecutionStatus.SUCCESS,
                    buildJsonObject { put("noteId", "n-med"); put("content", secretNote) }
                )
            }

            // 1. Grant PRIVATE_CONTENT to Provider A -> Model A reads & summarizes private note
            val egress = InMemoryCloudEgressStore().apply {
                grant(trustRef.grantScopeKey, providerA.providerFingerprint, CloudEgressDataScope.PRIVATE_CONTENT)
            }
            val runtime = AgentRuntime(
                executor,
                object : ApprovalGate {
                    override suspend fun requestApproval(request: ApprovalRequest) = request.reject()
                },
                egress
            )
            val runA = runtime.executeRun("Read my medical note", emptyList(), providerA)
            assertEquals(RunState.COMPLETED, runA.finalState)
            assertTrue(runA.assistantMessage.orEmpty().contains(secretNote))

            val historyFromA = listOf(
                ModelMessage(ChatRole.USER, "Read my medical note", providerFingerprint = providerA.providerFingerprint, egressProvenance = runA.egressProvenanceUsed),
                ModelMessage(ChatRole.ASSISTANT, runA.assistantMessage, providerFingerprint = providerA.providerFingerprint, egressProvenance = runA.egressProvenanceUsed)
            )

            // 2. Switch to Model B -> even if prior history from A is passed in, Model B's HTTP body MUST contain ZERO private summary from A!
            val runB = runtime.executeRun("What did we talk about?", historyFromA, providerB)
            assertEquals(RunState.COMPLETED, runB.finalState)
            assertEquals(1, bodiesModelB.size)
            assertFalse(
                "Cross-provider leakage! Private summary from Model A appeared in Model B HTTP request!",
                bodiesModelB.single().contains(secretNote)
            )

            // 3. Revoke Cloud Egress for Provider A -> subsequent request to Model A MUST contain ZERO revoked summary!
            egress.revoke(trustRef.grantScopeKey, providerA.providerFingerprint, CloudEgressDataScope.PRIVATE_CONTENT)
            val countBeforeRevokedTurn = bodiesModelA.size
            val runAAfterRevoke = runtime.executeRun("Repeat my medical summary", historyFromA, providerA)
            assertEquals(RunState.COMPLETED, runAAfterRevoke.finalState)
            val postRevokeBody = bodiesModelA.drop(countBeforeRevokedTurn).single()
            assertFalse(
                "Post-revocation leakage! Revoked private summary appeared in subsequent HTTP request!",
                postRevokeBody.contains(secretNote)
            )
        } finally {
            serverA.stop(0)
            serverB.stop(0)
        }
    }
}
