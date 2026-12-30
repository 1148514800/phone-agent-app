package com.paos.agent.core.autonomous

import com.paos.agent.core.*
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Real execution and ledger paths, with a stateful in-process synthetic Notes/Todo store. */
class OperationResumeTest {
    private val dual = "创建笔记《行程》，再创建笔记《清单》"
    private val triple = "创建笔记《行程》和待办《订票》和笔记《清单》"
    private val first = ToolCallSpec("a", "notes__create", """{"title":"行程","content":"原文"}""")
    private val repeat = ToolCallSpec("b", "notes__create", """{"title":"行程","content":"不同正文"}""")
    private val second = ToolCallSpec("c", "notes__create", """{"title":"清单","content":"新对象"}""")
    private val todo = ToolCallSpec("d", "todo__create", """{"title":"订票"}""")
    private fun action(vararg calls: ToolCallSpec) = ModelResult.Success(null, calls.toList())
    private fun answer(s: String = "已完成") = ModelResult.Success(s, emptyList())
    private val plan = answer("""{"goal":"Notes","steps":[{"stepId":"remaining","stepGoal":"Add notes","suggestedTools":["notes__create"]}]}""")

    private class Provider(private vararg val turns: ModelResult) : ModelProvider {
        override val providerName = "fixture"
        override val modelId = "fixture"
        override val providerFingerprint = "fixture"
        override val endpointHost = "mock.local"
        override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD, false, ToolCallingSupport.NATIVE, 32000, 2048)
        override suspend fun testConnection() = ConnectionTestReport(true, true, true, "ok")
        var calls = 0
        override suspend fun complete(request: ModelRequest) = turns.getOrNull(calls++) ?: ModelResult.Success("Done", emptyList())
    }

    private class Store(readBack: Boolean = false) : AgentToolExecutor, ApprovalGate {
        private val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                for (field in listOf("title", "content", "todoId", "noteId")) putJsonObject(field) { put("type", "string") }
            }
        }
        private val tools = (listOf("notes.create", "todo.create", "todo.complete") + if (readBack) listOf("notes.get") else emptyList()).map { name ->
            val app = name.substringBefore('.')
            val ref = AgentAppTrustRef("local-android", "android-binder", "cert-$app", "paos.$app", app)
            scenarioTool(ref, name, name, if (name=="notes.get") SideEffect.READ_ONLY else SideEffect.WRITE, schema, schema, DataClassification.PUBLIC)
        }
        val rows = mutableListOf<String>()
        val completed = mutableSetOf<String>()
        val dispatches = mutableListOf<AgentToolCallRequest>()
        val ledger = InMemoryAutonomousOperationLedger()
        var stopAfter = 100
        var generation = "original"
        var authorized = true
        var unknown = false
        var rejectOnce: String? = null
        var approvals = 0
        override suspend fun listAuthorizedTools() = if (authorized) tools else emptyList()
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = generation
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            if (++approvals > stopAfter) throw CancellationException("user cancelled before approval")
            return request.approve()
        }
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            dispatches.add(request)
            if (request.aapToolName == rejectOnce) {
                rejectOnce = null
                return AgentToolCallResult(ToolExecutionStatus.BUSINESS_REJECTED, safeErrorMessage = "temporary conflict")
            }
            if (request.aapToolName=="notes.get") return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                put("noteId",request.arguments.getValue("noteId")); put("revision",1); put("title",rows.single())
            })
            val patch = request.aapToolName == "todo.complete"
            val id = if (patch) request.arguments.getValue("todoId").jsonPrimitive.content.also { completed.add(it) }
                else {
                    rows += request.arguments.getValue("title").jsonPrimitive.content
                    "row-" + rows.size
                }
            if (unknown) return AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN)
            return AgentToolCallResult(ToolExecutionStatus.SUCCESS, buildJsonObject {
                put(if (request.aapToolName.startsWith("todo.")) "todoId" else "noteId", id)
                if (patch) put("status", "completed")
                put("revision", 1)
            })
        }
        val orchestrator = AutonomousTaskOrchestrator(AgentRuntime(
            secureExecutor = SecureToolExecutor(this, this, InMemoryPendingWriteJournal(), autonomousOperationLedger = ledger),
            cloudEgressStore = InMemoryCloudEgressStore(),
            cloudEgressPrompt = object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ALWAYS
            }
        ), operationLedger = ledger)
        suspend fun execute(goal: String, vararg turns: ModelResult, slow: Boolean = false) =
            orchestrator.execute(goal, emptyList(), Provider(*turns), enableSemanticVerification = false,
                forcePath = if (slow) TaskExecutionPath.SLOW else null)
    }

    @Test fun onlyWholeUnconditionalRequestsWithDistinctSlotsQualify() {
        assertEquals(2, OperationGoals.parse("""Create a note titled "A" and a note titled "B".""").size)
        assertEquals(2, OperationGoals.parse("请 先 建一条 待办《尝试》，然后 再建笔记《复核》").size)
        for (goal in listOf("创建待办《一》和待办《一》", "$dual，并删除另一条", "如果有空，$dual", "创建笔记《说明》和待办")) {
            assertTrue(OperationGoals.parse(goal).isEmpty())
        }
    }

    @Test fun sameAppDifferentUserTargetsCanCommitOnceEvenAfterReorderedCalls() = runBlocking {
        val db = Store()
        val result = db.execute("创建笔记《行程》和笔记《清单》", action(second, first, repeat))
        assertEquals(listOf("清单", "行程"), db.rows)
        assertEquals(2, db.approvals)
        assertEquals(2, db.dispatches.map { it.idempotencyKey }.distinct().size)
        assertTrue(result.evidenceRefs.any { it.status == "DUPLICATE_WRITE_PREVENTED" })
        assertEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
        val ledger = (db.ledger.listForTask(result.taskId) as LedgerReadResult.Success).value
        assertEquals(listOf(1, 0), ledger.map { it.goalSlot })
    }

    @Test fun titlePrefixMustNotConsumeTheLongerTitlesReceipt() = runBlocking {
        val db = Store()
        val longer = ToolCallSpec("l", "notes__create", """{"title":"行程表","content":"细节"}""")
        val result = db.execute("创建笔记《行程》和笔记《行程表》", action(longer, first))
        assertEquals(listOf("行程表", "行程"), db.rows)
        assertEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
    }

    @Test fun ambiguousUnboundNamesDoNotAuthorizeAnArbitraryDestination() = runBlocking {
        val goal = "创建笔记《行程》，核对资料以后再创建笔记《清单》。"
        assertTrue(OperationGoals.parse(goal).isEmpty())
        val db = Store()
        val result = db.execute(goal, action(second, first))
        assertTrue(db.rows.isEmpty())
        assertEquals(0, db.approvals)
        assertNotEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
    }

    @Test fun bodyAndUnsupportedDependenciesCannotFallBackToUnorderedWrites() = runBlocking {
        val goal = "先创建笔记《行程》，正文为“原文”，再创建待办《订票》"
        assertEquals(2, OperationGoals.parse(goal).size)
        val reversed = Store()
        reversed.execute(goal, action(todo, first))
        assertFalse("订票" in reversed.rows)
        val wrong = Store()
        wrong.execute(goal, action(repeat, todo))
        assertTrue(wrong.rows.isEmpty())
        val unknown = Store()
        unknown.execute("先创建带附件的笔记《行程》，检查完整性后再创建待办《订票》", action(todo, first))
        assertTrue(unknown.dispatches.isEmpty())
        val ordered = Store()
        ordered.execute(goal, action(first, todo))
        assertEquals(listOf("行程", "订票"), ordered.rows)
    }

    @Test fun explicitOrderCannotBeReversedOrSatisfiedByAnAttempt() = runBlocking {
        val db = Store()
        val result = db.execute(dual, action(second, first))
        assertEquals(listOf("行程"), db.rows)
        assertEquals(1, db.approvals)
        assertNotEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
        val rejected = Store().apply { rejectOnce = "todo.create" }
        val next = rejected.execute("建待办《订票》之后再建笔记《行程》，请不要重复添加。", action(todo, first))
        assertEquals(listOf("todo.create"), rejected.dispatches.map { it.aapToolName })
        assertTrue(rejected.rows.isEmpty())
        assertNotEquals(GoalVerificationStatus.COMPLETED, next.verification.status)
    }

    @Test fun englishTitleAndDestinationStayBoundEvenIfThePlanChangesThem() = runBlocking {
        val db = Store()
        val goal = "Please add a task called “订票” followed by a note named “行程”."
        val swapped = db.execute(goal, action(
            todo.copy(argumentsJson = """{"title":"行程"}"""),
            first.copy(argumentsJson = """{"title":"订票","content":"错配"}""")
        ))
        assertTrue(db.rows.isEmpty())
        assertEquals(0, db.approvals)
        assertNotEquals(GoalVerificationStatus.COMPLETED, swapped.verification.status)
        val fresh = Store()
        val correct = fresh.execute(goal, action(todo, first))
        assertEquals(listOf("订票", "行程"), fresh.rows)
        assertEquals(GoalVerificationStatus.COMPLETED, correct.verification.status)
        val single = Store()
        single.execute("Create a note titled “单据”.", action(first))
        assertTrue(single.dispatches.isEmpty())
    }

    @Test fun orderedGroupRequiresEveryEarlierReceiptButNotOrderingInsideTheGroup() {
        val paired = OperationGoals.parse("Add a note “Rain” and a task “Sun” then add a note “Cloud”.")
        assertEquals(listOf(0, 0, 2), paired.map { it.requiredPriorCount })
        val later = OperationGoals.parse("先建笔记《相册》，再建待办《排版》和笔记《归档》")
        assertEquals(listOf(0, 1, 1), later.map { it.requiredPriorCount })
    }

    @Test fun completeRefersOnlyToTheCreatedObject() = runBlocking {
        for (id in listOf("row-1", "other")) {
            val db = Store()
            val complete = ToolCallSpec("e", "todo__complete", """{"todoId":"$id"}""")
            val result = db.execute("创建待办《订票》，然后标记为完成", action(todo), action(complete))
            assertEquals(listOf("订票"), db.rows)
            assertEquals(if (id == "row-1") 2 else 1, db.dispatches.size)
            assertEquals(if (id == "row-1") setOf("row-1") else emptySet<String>(), db.completed)
            assertEquals(id == "row-1", result.verification.status == GoalVerificationStatus.COMPLETED)
        }
    }

    @Test fun fastCommitCanFinishClosedUserGoalsWithoutAnotherWriteOrPlanner() = runBlocking {
        val db = Store()
        val result = db.execute("请建待办《订票》 和笔记《行程》。", action(first), action(todo), action(repeat))
        assertEquals(listOf("行程", "订票"), db.rows)
        assertEquals(2, result.budgetUsage.modelCallsUsed)
        assertEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
    }

    @Test fun escalationPreservesTwoPriorOperationsAndAllowsThirdInSameApp() = runBlocking {
        val db = Store()
        val result = db.execute(triple, action(first, todo), plan, action(repeat, second))
        assertEquals(TaskExecutionPath.FAST_ESCALATED_TO_SLOW, result.executionPath)
        assertEquals(listOf("行程", "订票", "清单"), db.rows)
        assertEquals(3, db.dispatches.size)
        assertEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
    }

    @Test fun actualReplanCannotReopenClaimedSlotEvenUnderRenamedStep() = runBlocking {
        val db = Store().apply { rejectOnce = "todo.create" }
        val initial = answer("""{"goal":"plan","steps":[{"stepId":"a","stepGoal":"first","suggestedTools":["notes__create"]},{"stepId":"b","dependencies":["a"],"stepGoal":"todo","suggestedTools":["todo__create"]},{"stepId":"c","dependencies":["b"],"stepGoal":"next","suggestedTools":["notes__create"]}]}""")
        val changed = answer("""{"goal":"fix","steps":[{"stepId":"new","dependencies":["a"],"stepGoal":"remaining","suggestedTools":["notes__create","todo__create"]}]}""")
        val result = db.execute(triple, initial, action(first), answer(), action(todo), answer(), changed,
            action(repeat, second, todo.copy(id = "e")), answer(), slow = true)
        assertTrue(result.plan!!.planRevision > 1)
        assertEquals(listOf("行程", "清单", "订票"), db.rows)
        assertEquals(4, db.dispatches.size)
        assertEquals(GoalVerificationStatus.COMPLETED, result.verification.status)
    }

    @Test fun cancelThenExplicitlyResumePartialStepWithoutRepeatingCommittedSlot() = runBlocking {
        val db = Store().apply { stopAfter = 1 }
        val interrupted = db.execute(dual, plan, action(first, second), slow = true)
        assertEquals(listOf("行程"), db.rows)
        assertEquals(GoalVerificationStatus.CANCELLED, interrupted.verification.status)
        val stopped = interrupted.runResult.partialAssistantText.orEmpty()
        assertTrue(stopped, "1 项操作" in stopped && "行程" !in stopped)
        db.stopAfter = 100
        val cp = interrupted.checkpoint!!
        val resumed = db.orchestrator.resumeFromCheckpoint(cp, Provider(action(repeat, second)), enableSemanticVerification = false)
        assertEquals(listOf("行程", "清单"), db.rows)
        assertEquals(2, db.dispatches.size)
        assertEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
    }

    @Test fun crashBeforeSavingSingleToolStepMustNotLoseItsOtherTarget() = runBlocking {
        val db = Store().apply { stopAfter = 1 }
        val cp = db.execute(dual, plan, action(first, second), slow = true).checkpoint!!
        // The interrupted task saved the pre-execution step, and only the ledger has the first receipt.
        val original = cp.plan!!
        val stale = cp.copy(evidenceRefs = emptyList(), nextOperationSequence = 1,
            plan = original.copy(steps = original.steps.map { it.copy(status = PlanStepStatus.IN_PROGRESS, evidenceRefs = emptyList()) }))
        db.stopAfter = 100
        val resumed = db.orchestrator.resumeFromCheckpoint(stale, Provider(action(repeat, second)), enableSemanticVerification = false)
        assertEquals(listOf("行程", "清单"), db.rows)
        assertEquals(2, db.dispatches.size)
        assertEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
    }

    @Test fun permissionOrInstanceChangeStopsRemainingActionBeforeAnyNewDispatch() = runBlocking {
        for (revoke in listOf(true, false)) {
            val db = Store().apply { stopAfter = 1 }
            val interrupted = db.execute(dual, plan, action(first, second), slow = true)
            db.stopAfter = 100
            if (revoke) db.authorized = false else db.generation = "replacement"
            val next = Provider(action(second))
            val resumed = db.orchestrator.resumeFromCheckpoint(interrupted.checkpoint!!, next, enableSemanticVerification = false)
            assertEquals(listOf("行程"), db.rows)
            assertEquals(1, db.dispatches.size)
            assertEquals(0, next.calls)
            assertNotEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
        }
    }

    @Test fun missingReceiptBlocksEvenExplicitIndependentGoal() = runBlocking {
        val db = Store().apply { unknown = true }
        val interrupted = db.execute(dual, plan, action(first, second), slow = true)
        assertTrue(interrupted.hasUncertainWrite)
        val resumed = db.orchestrator.resumeFromCheckpoint(interrupted.checkpoint!!, Provider(action(second)), enableSemanticVerification = false)
        assertEquals(listOf("行程"), db.rows)
        assertEquals(1, db.dispatches.size)
        assertNotEquals(GoalVerificationStatus.COMPLETED, resumed.verification.status)
    }

    @Test fun verifiedLastTurnAndProviderFailureDoNotRepeatCreates() = runBlocking {
        for (path in listOf(TaskExecutionPath.FAST,TaskExecutionPath.SLOW)) {
            for (error in listOf(null,ModelErrorType.NETWORK_ERROR,ModelErrorType.PROVIDER_ERROR)) {
                val store = Store()
                val turns = buildList {
                    if (path == TaskExecutionPath.SLOW) add(plan)
                    add(action(first))
                    if (error != null) add(ModelResult.Failure(ModelError(error,"offline")))
                }
                val provider = Provider(*turns.toTypedArray())
                val result = store.orchestrator.execute("创建笔记《行程》",emptyList(),provider,
                    forcePath = path, budgetConfig = AutonomousExecutionBudgetConfig(maxModelCalls = turns.size))
                assertEquals(listOf("行程"),store.rows)
                assertEquals(turns.size,provider.calls)
                assertEquals("$path $error ${result.verification}",RunState.COMPLETED,result.runResult.finalState)
                assertTrue(result.runResult.assistantMessage.orEmpty().contains("笔记"))
                val records = (store.ledger.listForTask(result.taskId) as LedgerReadResult.Success).value
                assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS,records.single().state)
            }
        }
    }

    @Test fun priorCommittedStepSurvivesLastReadTurn() = runBlocking {
        val store = Store(readBack = true)
        val read = ToolCallSpec("r","notes__get","""{"noteId":"row-1"}""")
        val steps = answer("""{"goal":"Notes","steps":[
            {"stepId":"a","stepGoal":"创建笔记","suggestedTools":["notes__create"]},
            {"stepId":"b","stepGoal":"核对笔记","dependsOn":["a"],"suggestedTools":["notes__get"]}]}""")
        val provider = Provider(steps,action(first),answer(),action(read))
        val run = store.orchestrator.execute("创建笔记《行程》",emptyList(),provider,
            forcePath=TaskExecutionPath.SLOW,budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=4),enableSemanticVerification=false)
        assertEquals(listOf("notes.create","notes.get"),store.dispatches.map { it.aapToolName })
        assertEquals(4,provider.calls)
        assertEquals(run.verification.toString(),RunState.COMPLETED,run.runResult.finalState)
        assertTrue(run.runResult.assistantMessage.orEmpty().contains("笔记"))
    }

    @Test fun activeTimeoutRetainsCommittedOperation() = runBlocking {
        val store = Store()
        val provider = object : ModelProvider by Provider() {
            override suspend fun complete(request: ModelRequest): ModelResult {
                if (store.rows.isNotEmpty()) kotlinx.coroutines.delay(2000)
                return action(first)
            }
        }
        val run = store.orchestrator.execute("创建笔记《行程》",emptyList(),provider,
            forcePath=TaskExecutionPath.FAST,budgetConfig=AutonomousExecutionBudgetConfig(maxActiveDurationMs=1000))
        assertEquals(listOf("行程"),store.rows)
        assertEquals(run.verification.toString(),RunState.COMPLETED,run.runResult.finalState)
    }

    @Test fun partialAndUnknownAreNeverCompleteOnFinalTurn() = runBlocking {
        for (unknown in listOf(true,false)) {
            val db = Store().also { it.unknown = unknown }
            val result = db.orchestrator.execute(dual,emptyList(),Provider(action(first)),forcePath=TaskExecutionPath.FAST,
                budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=1))
            assertEquals(1,db.dispatches.size)
            assertNotEquals(RunState.COMPLETED,result.runResult.finalState)
            if (unknown) assertTrue(result.hasUncertainWrite)
            else assertEquals(GoalVerificationStatus.PARTIALLY_COMPLETED,result.verification.status)
        }
    }
}
