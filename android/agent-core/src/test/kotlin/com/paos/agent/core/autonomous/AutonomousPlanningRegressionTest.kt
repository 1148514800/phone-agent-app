package com.paos.agent.core.autonomous

import com.paos.agent.core.AgentAppTrustRef
import com.paos.agent.core.AgentCallableTool
import com.paos.agent.core.AgentRunExecutionPolicy
import com.paos.agent.core.ConnectionTestReport
import com.paos.agent.core.ModelCapabilities
import com.paos.agent.core.ModelProvider
import com.paos.agent.core.ModelProviderKind
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelResult
import com.paos.agent.core.ToolCallingSupport
import com.paos.protocol.SideEffect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AutonomousPlanningRegressionTest {
    private val config = AutonomousExecutionBudgetConfig()
    private val catalog = CapabilityCatalog.build(
        listOf(
            AgentCallableTool(
                trustRef = AgentAppTrustRef("local", "binder", "cert", "paos.notes", "PAOS Notes"),
                aapToolName = "notes.list",
                description = "List notes",
                inputSchema = buildJsonObject {},
                outputSchema = buildJsonObject {},
                requiredPermissions = listOf("notes.read"),
                sideEffect = SideEffect.READ_ONLY,
                idempotencyRequired = false
            )
        ),
        AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,
        ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32_768, 1024)
    )

    @Test
    fun repeatedFailureStopsReplanningButFirstConflictIsRecoverable() {
        val budget = ExecutionBudgetTracker()
        budget.recordStepProgress(false, true, "schedule:conflict")
        assertEquals(BudgetCheckResult.Allowed, budget.canReplan())
        budget.recordReplan()
        budget.recordStepProgress(false, true, "schedule:conflict")
        val stopped = budget.canReplan() as BudgetCheckResult.Exhausted
        assertEquals("REPEATED_IDENTICAL_FAILURE", stopped.budgetKind)
        assertEquals(budget.canStartNextStep(), stopped)
        assertEquals(BudgetCheckResult.Allowed, budget.canStartModelCall())
    }

    @Test
    fun wrongGoalShapeUsesBoundedPlannerRepair() = runBlocking {
        val budget = ExecutionBudgetTracker()
        val provider = object : ModelProvider {
            override val providerName = "test"
            override val modelId = "test"
            override val providerFingerprint = "test"
            override val endpointHost = "test.invalid"
            override suspend fun testConnection(): ConnectionTestReport = error("unused")
            override suspend fun complete(request: ModelRequest): ModelResult {
                val text = if (budget.modelCallsUsed == 1) {
                    """{"goal":{"text":"Read notes"},"steps":[]}"""
                } else {
                    """{"goal":"Read notes","steps":[{"stepId":"s","stepGoal":"Read","suggestedTools":["notes.list"]}]}"""
                }
                return ModelResult.Success(text, emptyList())
            }
        }
        val result = PlanningEngine().createInitialPlan("Read notes", catalog, budget, provider, null)
        assertEquals(2, budget.modelCallsUsed)
        assertEquals(listOf("notes__list"), (result as PlanningOutcome.Success).plan.steps.single().suggestedTools)
    }

    @Test
    fun malformedStepFieldsCannotSilentlyEraseDependenciesOrTools() {
        fun errorFor(step: String): String {
            val json = """{"goal":"Read","steps":[$step]}"""
            return (PlanValidator.parseAndValidate(json, catalog, config) as PlanValidationResult.Invalid).errorCode
        }
        assertEquals("PLAN_STEP_MISSING_ID", errorFor("""{"stepId":{},"stepGoal":"Read"}"""))
        assertEquals("PLAN_STEP_MISSING_GOAL", errorFor("""{"stepId":"s","stepGoal":[]}"""))
        assertEquals("PLAN_INVALID_DEPENDENCIES", errorFor("""{"stepId":"s","stepGoal":"Read","dependencies":"prior"}"""))
        assertEquals("PLAN_INVALID_DEPENDENCIES", errorFor("""{"stepId":"s","stepGoal":"Read","dependencies":[{}]}"""))
        assertEquals("PLAN_INVALID_SUGGESTED_TOOLS", errorFor("""{"stepId":"s","stepGoal":"Read","suggestedTools":["notes.list",null]}"""))
    }

    @Test
    fun replanPreservesCompletedStepWhenOldToolIsGoneButStillChecksPendingTools() {
        val done = PlanStep("old", "Original", suggestedTools = listOf("archived__list"), status = PlanStepStatus.COMPLETED)
        fun replan(tool: String) = PlanValidator.parseAndValidate(
            """{"goal":"Read","steps":[
                {"stepId":"old","stepGoal":"Echo","suggestedTools":["archived__list"]},
                {"stepId":"next","stepGoal":"Read","dependencies":["old"],"suggestedTools":["$tool"]}
            ]}""",
            catalog, config, existingPlanId = "p", preservedCompletedSteps = listOf(done)
        )
        val valid = replan("notes.list") as PlanValidationResult.Valid
        assertSame(done, valid.plan.steps.first())
        assertEquals(listOf("old", "next"), valid.topologicalOrder)
        assertEquals("PLAN_UNKNOWN_TOOL", (replan("archived__list") as PlanValidationResult.Invalid).errorCode)
    }

    @Test fun smallStructuredTasksAndBudgetBoundaries() {
        val tools = listOf("notes","todo","calendar","sample").map { key ->
            catalog.registry.registeredTools.first().tool.copy(
                trustRef=AgentAppTrustRef("local","binder","cert","paos.$key",key),aapToolName="$key.get",
                description="read $key",outputSchema=kotlinx.serialization.json.Json.parseToJsonElement(
                    if (key=="sample") """{"properties":{"sourceFact":{},"version":{}}}""" else "{}") as kotlinx.serialization.json.JsonObject)
        }
        val live = CapabilityCatalog.build(tools,AgentRunExecutionPolicy.INTERACTIVE_DEFAULT,catalog.modelCapabilities)
        fun route(goal:String) = TaskRouter().routeInitial(goal,live).path
        for (goal in listOf("读日程，查 PAOS Sample 同期统计","核对 PAOS Sample 今天的数据，创建笔记",
            "读取预算笔记，对比 PAOS Sample 今天的支出","我确认 PAOS Sample 这笔记录。读取详情后创建一条待办"))
            assertEquals(goal,TaskExecutionPath.FAST,route(goal))
        for (goal in listOf("如果 PAOS Sample 超过预算，就创建待办，否则创建笔记",
            "先创建笔记，再根据 PAOS Sample 创建待办","定期查看 PAOS Sample 并批量删除"))
            assertEquals(goal,TaskExecutionPath.SLOW,route(goal))
        val budget = ExecutionBudgetTracker(config.copy(maxToolCalls=1,maxModelCalls=2))
        budget.recordModelCalls(1)
        budget.recordToolCalls(1)
        assertEquals(1,budget.remainingModelCalls())
        assertEquals(0,budget.remainingToolCalls())
        assertEquals(true,budget.canStartNextStep() is BudgetCheckResult.Exhausted)
    }

    @Test
    fun routingIgnoresEnglishCaseAndDistinguishesVersionsFromNumberedSteps() {
        val router = TaskRouter()
        val goal = "First read notes, THEN group titles, THEN draft summary"
        val decision = router.routeInitial(goal, catalog)
        assertEquals(TaskExecutionPath.SLOW, decision.path)
        assertEquals(router.routeInitial(goal.lowercase(), catalog), decision)
        assertEquals(TaskExecutionPath.FAST, router.routeInitial("Compare versions 1.0 and 2.0 of notes", catalog).path)
        assertEquals("EXPLICIT_MULTI_STEP_LIST", router.routeInitial("1. Read notes\n2. Summarize", catalog).reasonCode)
        assertEquals("EXPLICIT_MULTI_STEP_LIST", router.routeInitial("1、查看笔记 2、汇总标题", catalog).reasonCode)
    }
}
