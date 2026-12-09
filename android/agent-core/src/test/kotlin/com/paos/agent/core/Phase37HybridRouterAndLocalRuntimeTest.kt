package com.paos.agent.core

import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM tests for Phase 3.7:
 * - HybridModelRouter (Cloud, Strict Local, Auto, Local First, privacy & side-effect fallback safety)
 * - LocalStructuredToolCallParser (strict JSON validation, unregistered tool & missing args rejection)
 * - AgentRuntime on-device local model integration (zero cloud egress popups, read-only enforcement)
 */
class Phase37HybridRouterAndLocalRuntimeTest {

    private val router = HybridModelRouter()

    @Test
    fun hybridRouterEnforcesAllFourModesAndStrictLocalNeverFallsBackToCloud() {
        // 1. CLOUD mode preserves cloud behavior
        val cloudDec = router.route(
            RoutingContext(
                userMessage = "你好，你是谁？",
                mode = ModelRoutingMode.CLOUD,
                localModelInstalled = true,
                localModelState = ModelAvailabilityState.READY,
                localModelName = "Qwen2.5-1.5B",
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, cloudDec.target)

        // 2. STRICT LOCAL mode NEVER falls back to cloud even when local model is missing/failed & cloud is ready!
        val strictBlocked = router.route(
            RoutingContext(
                userMessage = "帮我制定明天完整的工作计划并创建日程",
                mode = ModelRoutingMode.LOCAL,
                allowCloudFallbackInLocalFirst = true,
                localModelInstalled = false,
                localModelState = ModelAvailabilityState.NOT_INSTALLED,
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.BLOCKED, strictBlocked.target)
        assertEquals("LOCAL_MODEL_NOT_INSTALLED", strictBlocked.reasonCode)

        // 3. AUTO mode sends simple chat/summarize/read to Local LLM, complex/write/multi-APP to Cloud LLM
        val autoSimple = router.route(
            RoutingContext(
                userMessage = "帮我总结这段文字：今天完成了 PAOS 端侧模型设计。",
                mode = ModelRoutingMode.AUTO,
                localModelInstalled = true,
                localModelState = ModelAvailabilityState.READY,
                localModelName = "Qwen2.5-1.5B",
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.LOCAL_LLM, autoSimple.target)
        assertEquals(TaskComplexity.SUMMARIZE_OR_TRANSLATE, autoSimple.complexity)

        val autoComplex = router.route(
            RoutingContext(
                userMessage = "根据我的项目笔记、未完成待办和明天的日程，制定工作计划并创建日程",
                mode = ModelRoutingMode.AUTO,
                localModelInstalled = true,
                localModelState = ModelAvailabilityState.READY,
                localModelName = "Qwen2.5-1.5B",
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, autoComplex.target)
        assertEquals(TaskComplexity.MULTI_APP_COLLABORATION, autoComplex.complexity)

        // 4. LOCAL_FIRST respects explicit user cloud fallback authorization & privacy priority
        val localFirstNoAuth = router.route(
            RoutingContext(
                userMessage = "你好",
                mode = ModelRoutingMode.LOCAL_FIRST,
                allowCloudFallbackInLocalFirst = false,
                localModelInstalled = false,
                localModelState = ModelAvailabilityState.NOT_INSTALLED,
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.BLOCKED, localFirstNoAuth.target)

        val localFirstAuth = router.route(
            RoutingContext(
                userMessage = "你好",
                mode = ModelRoutingMode.LOCAL_FIRST,
                allowCloudFallbackInLocalFirst = true,
                localModelInstalled = false,
                localModelState = ModelAvailabilityState.NOT_INSTALLED,
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true
            )
        )
        assertEquals(ExecutionRouteTarget.CLOUD_LLM, localFirstAuth.target)
        assertTrue(localFirstAuth.didFallback)

        // Privacy restriction overrides authorized cloud fallback!
        val privacyBlocks = router.route(
            RoutingContext(
                userMessage = "你好",
                mode = ModelRoutingMode.LOCAL_FIRST,
                allowCloudFallbackInLocalFirst = true,
                localModelInstalled = false,
                localModelState = ModelAvailabilityState.NOT_INSTALLED,
                cloudConfigured = true,
                cloudModelName = "gpt-4o-mini",
                networkAvailable = true,
                privacyRequiresLocalOnly = true
            )
        )
        assertEquals(ExecutionRouteTarget.BLOCKED, privacyBlocks.target)
        assertEquals("PRIVACY_BLOCKS_CLOUD_FALLBACK", privacyBlocks.reasonCode)
    }

    @Test
    fun safePostFailureFallbackBlocksReplayAfterSideEffectsOrStrictLocalMode() {
        // Pre-side-effect failure in AUTO allows safe cloud fallback
        val ok = router.evaluateFallbackAfterLocalFailure(
            mode = ModelRoutingMode.AUTO,
            allowCloudFallbackInLocalFirst = false,
            hadSideEffects = false,
            hasUncertainWrite = false,
            producedVisibleOutput = false,
            privacyRequiresLocalOnly = false,
            cloudConfigured = true,
            networkAvailable = true
        )
        assertTrue(ok.allowCloudFallback)

        // Side effects triggered -> MUST block cloud fallback to prevent duplicate writes!
        val blockedSideEffect = router.evaluateFallbackAfterLocalFailure(
            mode = ModelRoutingMode.AUTO,
            allowCloudFallbackInLocalFirst = true,
            hadSideEffects = true,
            hasUncertainWrite = false,
            producedVisibleOutput = false,
            privacyRequiresLocalOnly = false,
            cloudConfigured = true,
            networkAvailable = true
        )
        assertFalse(blockedSideEffect.allowCloudFallback)
        assertEquals("FALLBACK_BLOCKED_SIDE_EFFECTS_OR_UNCERTAIN", blockedSideEffect.reasonCode)

        // Strict LOCAL mode -> NEVER falls back!
        val blockedStrictLocal = router.evaluateFallbackAfterLocalFailure(
            mode = ModelRoutingMode.LOCAL,
            allowCloudFallbackInLocalFirst = true,
            hadSideEffects = false,
            hasUncertainWrite = false,
            producedVisibleOutput = false,
            privacyRequiresLocalOnly = false,
            cloudConfigured = true,
            networkAvailable = true
        )
        assertFalse(blockedStrictLocal.allowCloudFallback)
    }

    @Test
    fun structuredToolCallParserValidatesExactRegisteredToolAndRejectsMalformedOrArbitraryText() {
        val allowed = listOf(
            ModelToolDefinition(
                name = "todo__list",
                description = "List todos",
                parametersSchema = buildJsonObject { put("type", "object") }
            )
        )

        // Valid JSON tool call
        val valid = LocalStructuredToolCallParser.parse(
            """{"tool_call":{"name":"todo__list","arguments":{"status":"pending"}}}""",
            allowed
        )
        assertTrue(valid is ParsedLocalModelOutput.ToolCall)
        assertEquals("todo__list", (valid as ParsedLocalModelOutput.ToolCall).spec.name)

        // Unregistered/injected write tool MUST be rejected!
        val evil = LocalStructuredToolCallParser.parse(
            """{"tool_call":{"name":"todo__complete","arguments":{"todoId":"1"}}}""",
            allowed
        )
        assertTrue(evil is ParsedLocalModelOutput.InvalidToolCall)
        assertEquals("LOCAL_TOOL_NOT_ALLOWED", (evil as ParsedLocalModelOutput.InvalidToolCall).reasonCode)

        // Missing arguments MUST be rejected (never auto-filled as {})
        val missingArgs = LocalStructuredToolCallParser.parse(
            """{"tool_call":{"name":"todo__list"}}""",
            allowed
        )
        assertTrue(missingArgs is ParsedLocalModelOutput.InvalidToolCall)
        assertEquals("LOCAL_TOOL_ARGUMENTS_INVALID", (missingArgs as ParsedLocalModelOutput.InvalidToolCall).reasonCode)

        // Plain natural-language text stays PlainText (never executed as command)
        val plain = LocalStructuredToolCallParser.parse("你好！我可以帮你查询今天的待办事项。", allowed)
        assertTrue(plain is ParsedLocalModelOutput.PlainText)
    }

    @Test
    fun agentRuntimeWithLocalProviderSkipsCloudEgressPromptsAndBlocksUnsupportedLocalWrites() = runBlocking {
        val todoTrust = AgentAppTrustRef("local", "android-binder", "com.paos.todo:cert", "paos.todo", "PAOS Todo")
        val readTool = AgentCallableTool(
            trustRef = todoTrust,
            aapToolName = "todo.list",
            description = "List todos",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("status", buildJsonObject { put("type", "string") }) })
            },
            outputSchema = buildJsonObject { put("type", "object") },
            requiredPermissions = listOf("todo.read"),
            sideEffect = SideEffect.READ_ONLY,
            idempotencyRequired = false,
            outputDataClassification = DataClassification.PRIVATE_CONTENT
        )
        val writeTool = readTool.copy(
            aapToolName = "todo.create",
            requiredPermissions = listOf("todo.write"),
            sideEffect = SideEffect.WRITE,
            idempotencyRequired = true
        )

        val egressPrompted = AtomicBoolean(false)
        val writeCalled = AtomicInteger(0)
        val executor = object : AgentToolExecutor {
            override suspend fun listAuthorizedTools() = listOf(readTool, writeTool)
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                if (request.aapToolName == "todo.create") writeCalled.incrementAndGet()
                return AgentToolCallResult(
                    status = ToolExecutionStatus.SUCCESS,
                    output = buildJsonObject { put("items", kotlinx.serialization.json.buildJsonArray {}) }
                )
            }
        }
        val runtime = AgentRuntime(
            toolExecutor = executor,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest) = request.reject()
            },
            cloudEgressStore = InMemoryCloudEgressStore(), // ZERO cloud egress grants!
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest): CloudEgressPromptDecision {
                    egressPrompted.set(true)
                    return CloudEgressPromptDecision.DENY
                }
            }
        )

        val turn = AtomicInteger(0)
        val localProvider = object : ModelProvider {
            override val providerName = "Local LiteRT-LM"
            override val modelId = "Qwen2.5-1.5B-Instruct"
            override val providerFingerprint = "local:qwen2.5-1.5b"
            override val endpointHost = "on-device"
            override val streamingEnabled = true
            override val capabilities = ModelCapabilities(
                kind = ModelProviderKind.LOCAL,
                supportsStreaming = true,
                toolCallingSupport = ToolCallingSupport.STRUCTURED_JSON,
                maxContextTokens = 2048,
                maxOutputTokens = 512,
                supportsWriteTools = false,
                backendName = "LiteRT-LM"
            )
            override suspend fun complete(request: ModelRequest): ModelResult {
                // Verify writeTool was NOT even exposed to local read-only model!
                assertTrue(request.tools.none { it.name.contains("create") })
                return if (turn.getAndIncrement() == 0) {
                    val listAlias = request.tools.first().name
                    ModelResult.Success(null, listOf(ToolCallSpec("ltc-1", listAlias, """{"status":"pending"}""")), finishReason = "tool_calls")
                } else {
                    ModelResult.Success("今天没有待办事项。", emptyList(), finishReason = "stop")
                }
            }
            override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ready")
        }

        val res = runtime.executeRun("查询今天的待办", emptyList(), localProvider)
        assertEquals(RunState.COMPLETED, res.finalState)
        assertFalse("On-device local model must NEVER trigger cloud egress prompts!", egressPrompted.get())
        assertEquals(0, writeCalled.get())
        assertFalse(res.hadSideEffects)
        assertTrue(res.toolRecords.any { it.aapToolName == "todo.list" && it.status == "SUCCESS" })
    }
}
