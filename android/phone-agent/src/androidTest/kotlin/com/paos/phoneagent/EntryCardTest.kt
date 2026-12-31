package com.paos.phoneagent

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
import com.paos.agent.core.autonomous.*
import com.paos.gateway.*
import com.paos.phoneagent.ui.MainActivity
import com.paos.protocol.CanonicalJson
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*

/** Real Compose, local Binder and Room. Only model turns and loss of the return channel are scripted. */
class EntryCardTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val g get() = app.gateway
    private val gate get() = app.interactionCoordinator
    private val options get() = InstrumentationRegistry.getArguments()
    private fun awaitTag(tag: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun click(tag: String) { awaitTag(tag); ui.onNodeWithTag(tag).performClick() }
    private suspend fun read() = g.callTool("paos.expense","expense.summary",buildJsonObject {
        put("period","today")
    }).envelope.result!!.getValue("output").jsonObject

    @Test fun missingFieldsBeforeModel(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE=="ranchu" && options.getString("synthetic")=="card" &&
            options.getString("restore") != "yes" && app.pendingWriteJournal.load() == null)
        app.onboardingStore.markCompleted()
        val appInfo = g.ensureApps(setOf("paos.expense"),20000).single { it.appId=="paos.expense" }
        check(appInfo.tools.any { it.name=="expense.create" })
        for (permission in listOf("expense.read","expense.write"))
            app.userSetLocalAppPermission(appInfo.identity,permission,true).getOrThrow()
        val session = app.sessionController
        val summary = read()
        session.startNewChat()
        check(session.recoverableCheckpoint.value?.isResumable != true)
        val prior = session.lastAutonomousResult.value
        for ((text,zh,en) in listOf(Triple("今天午饭帮我记账","多少钱","How much"),
            Triple("48","币种","currency"), Triple("今天帮我记账48元","哪一类","category"))) {
            session.sendMessage(text)
            withTimeout(20000) { session.awaitActiveRunForTests() }
            val reply = session.messages.value.last()
            check(!reply.isUser && !reply.isError && (zh in reply.text || en in reply.text))
            check(session.lastAutonomousResult.value === prior && gate.entryEditor.pending.value == null)
        }
        check(summary == read() && app.pendingWriteJournal.load() == null)
        session.startNewChat()
    }

    @Test fun card(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE=="ranchu" && options.getString("synthetic")=="card")
        app.onboardingStore.markCompleted()
        val appInfo = g.ensureApps(setOf("paos.expense"),20000).single { it.appId=="paos.expense" }
        val identity = appInfo.identity
        if (options.getString("restore")=="yes") {
            val pending = checkNotNull(app.pendingWriteJournal.load())
            check(pending.entryHash != null && app.sessionController.pendingWriteRetry.value == null)
            app.userSetLocalAppPermission(identity,"expense.read",false).getOrThrow()
            check(!gate.entryEditor.confirmed(pending) && app.pendingWriteJournal.load()==pending)
            app.userSetLocalAppPermission(identity,"expense.read",true).getOrThrow()
            check(gate.entryEditor.confirmed(pending))
            check(!gate.entryEditor.confirmed(pending.copy(idempotencyKey="wrong")))
            val before = read()
            suspend fun op() = (app.sessionController.autonomousOperationLedger
                .findByIdempotencyKey(pending.idempotencyKey) as LedgerReadResult.Success).value!!
            val old = op()
            check(old.state == AutonomousOperationState.OUTCOME_UNKNOWN)
            check(app.sessionRepository.loadCheckpoint(old.taskId)?.hasUncertainWrite == true)
            check(!app.sessionController.dismissPendingWrite())
            app.sessionController.checkEntry(pending)
            app.sessionController.checkEntry(pending)
            ui.waitUntil(10000) { app.pendingWriteJournal.load() == null }
            check(before==read())
            val updated = op()
            check(updated.logicalOperationId==old.logicalOperationId && updated.canonicalArgsHash==old.canonicalArgsHash)
            check(updated.state==AutonomousOperationState.CONFIRMED_SUCCESS && updated.businessRevision==1)
            val cp = checkNotNull(app.sessionRepository.loadCheckpoint(old.taskId))
            check(!cp.hasUncertainWrite && cp.evidenceRefs.single { it.logicalOperationId==old.logicalOperationId }
                .let { it.writeCommitted && !it.outcomeUncertain && it.businessObjectId==updated.businessObjectId })
            println("Card83 restored by original key; denied without read; no extra write")
            return@runBlocking
        }
        check(appInfo.tools.any { it.name=="expense.create" })
        for (permission in listOf("expense.read","expense.write"))
            app.userSetLocalAppPermission(identity,permission,true).getOrThrow()
        val seed = options.getString("sampleAmount")!!.toInt().also { require(it in 50..89) }
        var previous = ""
        val stages = if (options.getString("fault") == "disconnect") listOf("disconnect")
            else listOf("amount","category","dismiss","reject","edit","existing","check","separate","lost")
        for (stage in stages) {
            val summary = read()
            val base = summary.getValue("total").jsonPrimitive.content.toBigDecimal()
            val amount = when(stage) {
                "existing","check","separate" -> seed+1
                "lost" -> seed+2
                else -> seed
            }
            var turns = 0
            val args = buildJsonObject {
                put("amount","$amount.00"); put("category","food"); put("currency","CNY")
                put("timeZone",summary.getValue("timeZone")); put("ledgerVersion",summary.getValue("version"))
                put("date",summary.getValue("from")); put("time","12:00"); put("timeSource","default")
                put("originalRequest","确认另记一笔")
            }
            val provider = object : ModelProvider {
                override val providerName = "script"
                override val modelId = "synthetic"
                override val providerFingerprint = "offline"
                override val endpointHost = "offline"
                override suspend fun testConnection(): ConnectionTestReport = error("offline")
                override suspend fun complete(request: ModelRequest): ModelResult {
                    if (stage == "disconnect" && turns > 0) {
                        turns++
                        return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR, "synthetic disconnect"))
                    }
                    val id = UUID.randomUUID().toString()
                    return ModelResult.Success(null,listOf(when(turns++) {
                        0 -> ToolCallSpec(id,"expense__summary","""{"period":"today"}""")
                        1 -> ToolCallSpec(id,"expense__create",args.toString())
                        else -> error("extra model call")
                    }))
                }
            }
            val adapter = GatewayAgentToolExecutor(g)
            val writes = mutableListOf<AgentToolCallRequest>()
            val runtime = AgentRuntime(object : AgentToolExecutor by adapter {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    val result = adapter.executeTool(request)
                    if (request.aapToolName=="expense.create") {
                        writes += request
                        if (stage=="lost" && result.isSuccess) return AgentToolCallResult(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN)
                    }
                    return result
                }
            },gate,InMemoryCloudEgressStore(),object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            },pendingWriteJournal=app.pendingWriteJournal)
            val goal = when (stage) {
                "amount" -> "今天午饭帮我记账"
                "category" -> "今天记账${amount}元"
                else -> "今天午饭花了${amount}元，帮我记一下。"
            }
            val job = async(Dispatchers.IO) {
                AutonomousTaskOrchestrator(runtime,operationLedger=app.sessionController.autonomousOperationLedger)
                    .execute(goal,emptyList(),provider,checkpointSink=TaskCheckpointSink { cp,keys,once,tokens ->
                        app.sessionRepository.saveAutonomousCheckpoint(cp,keys,once,tokens)
                    },
                    budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=3),enableSemanticVerification=false)
            }
            println("Card83 start $stage")
            if (stage == "disconnect") {
                val result = withTimeout(30000) { job.await() }
                check(turns in 2..3 && writes.isEmpty() && !result.hasUncertainWrite)
                check(result.runResult.finalState != RunState.COMPLETED)
                check(gate.entryEditor.pending.value == null && gate.pendingApproval.value == null)
                check(app.pendingWriteJournal.load() == null && read() == summary)
                println("Card83 disconnect turns=$turns dispatch=0 unchanged=true state=${result.runResult.finalState}")
                continue
            }
            awaitTag("entry_review")
            val original = checkNotNull(gate.entryEditor.pending.value)
            if (stage=="amount" || stage=="category") {
                check(original.values[stage] == "")
                ui.onNodeWithTag("entry_next").assertIsNotEnabled()
                if (stage=="amount") ui.onNodeWithTag("entry_amount").performTextReplacement("$amount")
                else {
                    click("entry_category")
                    click("entry_choose_transport")
                }
                ui.onNodeWithTag("entry_next").assertIsEnabled()
            }
            if (stage=="edit") {
                ui.onNodeWithTag("entry_amount").performTextReplacement("0")
                ui.onNodeWithTag("entry_next").assertIsNotEnabled()
                ui.onNodeWithTag("entry_amount").performTextReplacement("${seed+1}.00")
                click("entry_category")
                click("entry_choose_transport")
                ui.onNodeWithTag("entry_title").performScrollTo().performTextReplacement("Metro")
                ui.onNodeWithTag("entry_note").performScrollTo().performTextReplacement("Synthetic")
            }
            if (stage in listOf("dismiss","amount","category")) click("entry_cancel") else {
                click("entry_next")
                if (stage in listOf("existing","check","separate")) {
                    awaitTag("entry_existing")
                    click(when(stage) { "existing" -> "entry_existing"; "check" -> "entry_cancel"; else -> "entry_next" })
                }
                if (stage !in listOf("existing","check")) {
                    awaitTag("btn_approve_action")
                    val req = gate.pendingApproval.value!!.request
                    check(req.approvalId!=original.id && req.approvalId!=previous)
                    check(req.canonicalArgsHash==CanonicalJson.sha256Hex(req.arguments))
                    if (stage=="edit") {
                        check(req.arguments["category"]==JsonPrimitive("transport") && req.arguments["title"]==JsonPrimitive("Metro"))
                        check(req.canonicalArgsHash!=CanonicalJson.sha256Hex(original.original))
                    }
                    gate.resolveApproval(true,previous)
                    gate.resolveApproval(true,original.id)
                    check(gate.pendingApproval.value?.request==req)
                    previous=req.approvalId
                    click(if (stage=="reject") "btn_deny_action" else "btn_approve_action")
                    gate.resolveApproval(true,previous)
                }
            }
            val result = withTimeout(30000) { job.await() }
            val answer = result.runResult.assistantMessage.orEmpty()
            when (stage) {
                "edit" -> {
                    check("CNY ${seed+1}.00" in answer && "交通" in answer && "PAOS Expense" in answer)
                    check("CNY $seed.00" !in answer && summary.getValue("from").jsonPrimitive.content in answer)
                    check("Synthetic" !in answer)
                }
                "lost" -> check("已记账" !in answer)
                "separate" -> check("CNY ${seed+1}.00" in answer)
                else -> {
                    check(result.runResult.finalState == RunState.CANCELLED)
                    check((if (stage=="reject") "拒绝" else "取消") in answer && "未新增" in answer)
                }
            }
            val expected = stage in listOf("edit","separate","lost")
            val total = read().getValue("total").jsonPrimitive.content.toBigDecimal()
            println("Card83 $stage turns=$turns dispatch=${writes.size} delta=${total-base} state=${result.runResult.finalState}")
            check(turns==2 && writes.size==if(expected) 1 else 0)
            val delta = if (expected) (if(stage=="lost") seed+2 else seed+1) else 0
            check((total-base).compareTo(delta.toBigDecimal())==0)
            if (stage=="lost") check(result.hasUncertainWrite && app.pendingWriteJournal.load()!=null)
            else check((result.runResult.finalState==RunState.COMPLETED)==expected)
        }
    }
}
