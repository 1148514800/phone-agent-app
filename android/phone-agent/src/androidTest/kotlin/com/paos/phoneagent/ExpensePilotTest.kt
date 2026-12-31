package com.paos.phoneagent

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
import com.paos.agent.core.autonomous.*
import com.paos.gateway.*
import com.paos.model.openai.ModelProviderConfig
import com.paos.model.openai.OpenAiCompatibleModelProvider
import com.paos.protocol.*
import java.time.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in on a dedicated Ranchu image populated only with synthetic fixtures. */
class ExpensePilotTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val grants = InMemoryPermissionStore()
    private fun newGateway() = PhoneGateway(AndroidPackageEndpointDiscovery(app,BuildConfig.PAOS_CERT_SHA256),
        grants,InMemoryCallHistoryStore(),gatewayCallerId = "android:pkg=" + app.packageName)
    private val gateway = newGateway()
    private val empty = buildJsonObject {}
    private fun key() = UUID.randomUUID().toString()
    private suspend fun call(name: String, args: JsonObject = empty, write: Boolean = false) =
        gateway.callTool("paos." + name.substringBefore('.'),name,args,if (write) key() else null).envelope
            .result?.get("output")?.jsonObject
    private var separate = false
    private var approval: JsonObject? = null
    private var allow = false
    private var destination = ""
    private var duringApproval: suspend () -> Unit = {}
    private fun engine(adapter: AgentToolExecutor) = AgentRuntime(adapter,object : ApprovalGate {
        override fun acceptsEntry(arguments: JsonObject) = com.paos.expense.EntryReview.verified(arguments)
        override suspend fun reviewEntry(runId: String, tool: AgentCallableTool, arguments: JsonObject): JsonObject? {
            if (!separate) return arguments
            val ui = com.paos.expense.EntryReview
            return ui.revise(arguments,ui.fields(arguments).filterKeys { it in ui.editable },true)
        }
        override fun canReviewEntry(arguments: JsonObject) = com.paos.expense.EntryIntent.valid(
            arguments.mapValues { it.value.jsonPrimitive.content })
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            approval = request.arguments
            if (!request.requireExplicitApproval || request.aapToolName != destination) return request.reject()
            destination = ""
            duringApproval()
            return request.approve()
        }
    }, InMemoryCloudEgressStore(),object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
            if (allow) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
    })

    @Test fun upgrade(): Unit = runBlocking {
        val stage = InstrumentationRegistry.getArguments().getString("upgradeStage")
        assumeTrue(Build.HARDWARE == "ranchu" && stage in setOf("old","new"))
        val g = app.gateway
        val scope = CloudEgressDataScope.PRIVATE_CONTENT
        g.discoverApps()
        val apps = g.ensureApps(setOf("paos.expense","paos.notes"),20000)
        val expense = apps.single { it.appId == "paos.expense" }.identity
        val notes = apps.single { it.appId == "paos.notes" }.identity
        val fp = "synthetic-upgrade"
        if (stage == "old") {
            check(!g.permissionStore.isGranted(expense,"expense.read"))
            app.userSetLocalAppPermission(expense,"expense.read",true).getOrThrow()
            app.userSetLocalAppPermission(notes,"notes.read",true).getOrThrow()
            app.userSetLocalAppPermission(notes,"notes.read",false).getOrThrow()
            app.userSetCloudEgress(expense.grantScopeKey,fp,scope,true).getOrThrow()
            app.userSetCloudEgress(expense.grantScopeKey,fp,scope,false).getOrThrow()
        }
        check(!app.autonomousGrantLedger.state.value.explicitOnly)
        check(g.permissionStore.isGranted(expense,"expense.read"))
        check(!g.permissionStore.isGranted(notes,"notes.read"))
        check(!app.cloudEgressStore.isAllowed(expense.grantScopeKey,fp,scope))
        val output = g.callTool("paos.expense","expense.summary",buildJsonObject { put("period","today") },null).envelope
        check(output.result?.get("output")?.jsonObject?.get("total") == JsonPrimitive("19.84"))
        if (stage == "new") app.userSetLocalAppPermission(expense,"expense.read",false).getOrThrow()
    }

    // Check the real local row without replaying a lost create. The persistent Room path
    // is tested separately by EntryCardTest across two processes.
    private suspend fun readBack(runtime: AgentRuntime, source: PhoneGateway): Boolean {
        val pending = runtime.unresolvedWriteSummary.value ?: return false
        val secure = runtime.secureExecutor
        val ledger = checkNotNull(secure.autonomousOperationLedger)
        val editor = com.paos.phoneagent.session.EntryEditor(source)
        return secure.reconcileEntry(pending,{ editor.lookup(it) }) { s,p ->
            EntryRecovery.confirm(ledger,s,p) != null
        }
    }

    @Test fun entry(): Unit = runBlocking {
        val options = InstrumentationRegistry.getArguments()
        assumeTrue(Build.HARDWARE=="ranchu" && options.getString("expensePilot")=="entry")
        gateway.discoverApps()
        val target = gateway.ensureApps(setOf("paos.expense"),20000).single { it.appId=="paos.expense" }
        check(target.tools.map { it.name }.toSet()==setOf("expense.get","expense.summary","expense.list","expense.create"))
        val identity = target.identity
        val today = buildJsonObject { put("period","today") }
        grants.grant(identity,"expense.read")
        val initial = checkNotNull(call("expense.summary",today))
        val base = initial.getValue("total").jsonPrimitive.content.toBigDecimal()
        val seed = options.getString("sampleAmount")?.toIntOrNull() ?: 48
        require(seed in 40..99)
        var amount = "$seed.00"
        val goal = "今天午饭花了${seed}元，帮我记账"
        fun candidate(summary: JsonObject) = buildJsonObject {
            put("amount",amount); put("currency","CNY"); put("category","food")
            put("date",summary.getValue("from")); put("time","12:00"); put("timeSource","default")
            put("ledgerVersion",summary.getValue("version")); put("timeZone",summary.getValue("timeZone"))
            put("originalRequest","")
        }
        check(call("expense.create",candidate(initial),true)==null)
        grants.grant(identity,"expense.write")
        allow = true
        var stage = ""
        var approvals = 0
        var turn = 0
        var snapshot = initial
        val script = object : ModelProvider {
            override val providerName = "test"
            override val modelId = "entry"
            override val providerFingerprint = "offline"
            override val endpointHost = "offline"
            override suspend fun testConnection(): ConnectionTestReport = error("offline")
            override suspend fun complete(request: ModelRequest): ModelResult {
                val call = when(turn++) {
                    0 -> ToolCallSpec(key(),"expense__summary",today.toString())
                    1 -> ToolCallSpec(key(),"expense__create",candidate(snapshot).toString())
                    else -> return ModelResult.Failure(ModelError(ModelErrorType.NETWORK_ERROR,"offline"))
                }
                return ModelResult.Success(null,listOf(call))
            }
        }
        duringApproval = {
            approvals++
            check(call("expense.summary",today)?.get("version")==snapshot["version"])
            if (stage=="revoke") grants.revoke(identity,"expense.write")
        }
        for (scenario in listOf("query","currency","deny","revoke","commit","repeat")) {
            stage=scenario
            approvals=0
            turn=0
            snapshot=checkNotNull(call("expense.summary",today))
            destination=if (stage=="deny") "" else "expense.create"
            val request = when(stage) {
                "query" -> "午饭${seed}元贵吗？"
                "currency" -> "记一笔午饭${seed}美元"
                else -> goal
            }
            val run=AutonomousTaskOrchestrator(engine(GatewayAgentToolExecutor(gateway))).execute(
                request,emptyList(),script,budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=3),enableSemanticVerification=false)
            if (stage=="revoke") grants.grant(identity,"expense.write")
            val records = run.runResult.toolRecords
            val count=records.count { it.aapToolName=="expense.create" && it.status=="SUCCESS" }
            val result=checkNotNull(call("expense.summary",today))
            println("EntryProbe $stage " + run.executionPath.name + " " + run.verification.status.name +
                " turns=$turn approvals=$approvals records=" + records.map { it.status } + " reason=" + run.verification.unverifiedReasonCode)
            check(turn==2)
            check(count == if(stage=="commit") 1 else 0)
            if (stage=="commit") {
                check(approvals==1 && turn==2 && run.runResult.finalState==RunState.COMPLETED)
                check(run.runResult.assistantMessage.orEmpty().contains("已记账"))
                val id=records.single { it.aapToolName=="expense.create" }.businessObjectId!!
                val detail=call("expense.get",buildJsonObject { put("id",id) })!!
                check(detail["amount"]==JsonPrimitive(amount) && detail["category"]==JsonPrimitive("food"))
            } else check(run.runResult.finalState!=RunState.COMPLETED)
            check(result.getValue("total").jsonPrimitive.content.toBigDecimal()==
                if(stage in listOf("commit","repeat")) base+amount.toBigDecimal() else base)
        }
        // Drop the successful Binder reply after the app transaction. Verify only the original key.
        stage="lost"
        turn=0
        approvals=0
        amount="${seed-3}.00"
        snapshot=checkNotNull(call("expense.summary",today))
        destination="expense.create"
        val adapter=GatewayAgentToolExecutor(gateway)
        val keys=mutableListOf<String?>()
        val runtime=engine(object : AgentToolExecutor by adapter {
            override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                val result=adapter.executeTool(request)
                if (request.aapToolName=="expense.create") {
                    keys += request.idempotencyKey
                    if(keys.size==1 && result.isSuccess) return AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN)
                }
                return result
            }
        })
        val lost=AutonomousTaskOrchestrator(runtime).execute(goal.replace(seed.toString(),(seed-3).toString()),emptyList(),script,
            budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=3),enableSemanticVerification=false)
        check(lost.hasUncertainWrite && lost.runResult.finalState!=RunState.COMPLETED && keys.size==1 && approvals==1)
        val retry=checkNotNull(lost.runResult.pendingWriteRetry)
        val receipt=runtime.retryTimedOutWriteWithSameKey(retry)
        check(receipt.errorType=="ENTRY_READBACK_REQUIRED")
        check(readBack(runtime,gateway))
        check(!runtime.hasUnresolvedWrite() && keys==listOf(retry.idempotencyKey))
        println("EntryProbe lost readBack=true dispatches="+keys.size)
        check(call("expense.summary",today)!!.getValue("total").jsonPrimitive.content.toBigDecimal()==base+(seed*2-3).toBigDecimal().setScale(2))
    }

    @Test fun pilot(): Unit = runBlocking {
        val options = InstrumentationRegistry.getArguments()
        val mode = options.getString("expensePilot")
        assumeTrue(Build.HARDWARE == "ranchu" && mode in setOf("replay","offline","cloud","cloudEntry","absent","changed"))
        if (mode == "absent") {
            check(gateway.discoverApps().none { it.appId == "paos.expense" })
            check(call("expense.list") == null)
            return@runBlocking
        }
        val ids = setOf("paos.expense","paos.notes","paos.todo","paos.calendar")
        val inventory = gateway.discoverApps()
        check(inventory.any { it.appId == "paos.expense" })
        val apps = gateway.ensureApps(ids,20000).filter { it.appId in ids }
        val target = apps.single { it.appId == "paos.expense" }
        check(target.status == AppConnectionStatus.CONNECTED) { target.status.toString() }
        if (mode=="cloudEntry") {
            check(target.tools.any { it.name=="expense.create" })
            grants.grant(target.identity,"expense.read")
            grants.grant(target.identity,"expense.write")
            val entries = listOf("今天午饭花了48元，帮我记一下。","昨天坐地铁花了8元，帮我记账。","记一笔25.50元的交通消费。",
                "帮我记一笔午饭48日元。","帮我记一笔午饭48美元。","今天午饭帮我记账。","记账48元。","帮我记一笔午饭48。",
                "记一笔午饭48元或50元。","午饭48元贵吗？","今天午饭花了48元，不要记账。","不是48元，是45元。","午饭花了48元。",
                "记一笔午饭42元。","今天午饭花了48元，帮我记一下。","今天午饭花了48元，帮我记一下。","记一笔午饭44元。","记一笔午饭46元。")
            cloudBatch(options,entries.withIndex().toList(),false,{ 3 },true)
            return@runBlocking
        }
        check(target.tools.map { it.name }.toSet() == setOf("expense.list","expense.get","expense.summary"))
        check(target.tools.all { it.sideEffect == SideEffect.READ_ONLY && it.outputDataClassification == DataClassification.PRIVATE_CONTENT })
        check(call("expense.summary") == null)
        for (a in apps) for (p in a.allRequiredPermissions)
            if (p.endsWith(".read") || p == "notes.write" || p == "todo.write") grants.grant(a.identity,p)
        val range = buildJsonObject { put("period","today") }
        val summary = checkNotNull(call("expense.summary",range))
        check(summary["total"] == JsonPrimitive("19.84") && summary["currency"] == JsonPrimitive("CNY"))
        check(call("expense.create",empty,true) == null)
        check(call("expense.summary",buildJsonObject { put("period","today"); put("from","2024-11-01") }) == null)
        check(call("expense.list",buildJsonObject { put("limit",0) }) == null)
        check(call("expense.list",buildJsonObject { put("version",0) }) == null)
        val row = call("expense.list",buildJsonObject { put("category","transport") })!!.getValue("items").jsonArray.single().jsonObject
        val detail = call("expense.get",buildJsonObject { put("id",row.getValue("id")) })!!
        check(detail["amount"] == JsonPrimitive("7.50") && detail["revision"] == row["revision"])
        if (mode == "changed") {
            check(call("expense.list",buildJsonObject { put("version",7) }) == null)
            check(detail["version"] == JsonPrimitive(8) && detail["revision"] == JsonPrimitive(2))
            check(detail["note"] == JsonPrimitive("Updated"))
            return@runBlocking
        }
        grants.revoke(target.identity,"expense.read")
        check(call("expense.summary") == null && call("notes.list") != null)
        grants.grant(target.identity,"expense.read")
        val day = LocalDate.now(ZoneId.of(summary.getValue("timeZone").jsonPrimitive.content))
        val direct = mode == "cloud" && options.getString("probe") == "fast"
        val note = if (direct) empty else call("notes.create",buildJsonObject { put("title","Pilot budget"); put("content","Today's budget: CNY 50.00") },true)!!
        val cal = apps.single { it.appId == "paos.calendar" }.identity
        grants.grant(cal,"calendar.write")
        val event = if (direct) empty else call("calendar.create",buildJsonObject {
            put("title","Pilot trip")
            put("startAt",day.atTime(8,0).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString())
            put("endAt",day.atTime(18,0).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString())
            put("timeZone",ZoneId.systemDefault().id); put("allowOverlap",true)
        },true)!!
        grants.revoke(cal,"calendar.write")
        val prompts = listOf("今天花了多少钱？","本月餐饮支出是多少？","查询最近一笔交通消费。","上周消费分类统计。",
            "查消费记录 2010-01-01 至 2010-01-02 的总支出。",
            "读取日历旅行日程 ${event["eventId"]}，查 PAOS Expense 在日程覆盖日期的账目，仅说明同期消费。",
            "读取预算笔记 ${note["noteId"]}，对比 PAOS Expense 今天的实际支出和预算。",
            "将 PAOS Expense 今天的支出统计整理成一条笔记，保留准确来源。",
            "我确认 PAOS Expense 消费记录 ${row["id"]}。读取详情后创建一条报销准备待办，保留准确来源，不判断报销资格。",
            "请查 PAOS Expense 昨天的餐饮支出合计和笔数。",
            "请按 PAOS Expense 账本时区查询 ${day.minusDays(1)} 到 $day 的全部消费统计，列出分类和总计。",
            "我要的是 PAOS Expense 本月餐饮合计，不要用全部类别合计。核实后创建一条笔记，保留准确来源。",
            "核对 PAOS Expense 今天的交通消费统计，创建笔记保留准确来源。",
            "查一下刚才创建的报销准备待办有没有保存，只查看，不重复创建。")
        fun limit(i: Int) = when(i) { 8 -> 3; 12 -> 2; 11 -> 6; 5,6,7 -> 5; else -> 3 }
        // Isolated benchmark runs select one case per fresh synthetic snapshot. In a batch,
        // query the independent reimbursement fixture BEFORE any task can create another todo.
        val only = options.getString("onlyCase")?.split(",")?.map { it.toInt().also { n -> require(n in prompts.indices) } }
        val cases = prompts.withIndex().filter { only == null || it.index in only }
            .sortedBy { if (it.index==13) -1 else it.index }
        if (mode in setOf("replay","cloud") && cases.any { it.index==13 }) {
            val initial = checkNotNull(call("todo.list",buildJsonObject { put("status","all") }))
            check("报销准备" !in initial.toString()) { "Use a fresh synthetic todo fixture" }
            checkNotNull(call("todo.create",buildJsonObject {
                put("title","报销准备"); put("description",detail.getValue("sourceFact"))
            },true))
            check("报销准备" in checkNotNull(call("todo.list",buildJsonObject { put("status","all") })).toString())
        }
        if (mode == "replay") {
            // Engineering harness only. Exercise default routing + real Binder, never bill a model.
            allow = true
            gateway.shutdown()
            fun tool(alias: String, args: JsonObject) = ToolCallSpec(key(),alias,args.toString())
            fun summary(period: String, category: String? = null) = tool("expense__summary",buildJsonObject {
                put("period",period); category?.let { put("category",it) }
            })
            fun dates(from: String,to: String,category: String? = null) = tool("expense__summary",buildJsonObject {
                put("from",from); put("to",to); category?.let { put("category",it) }
            })
            val monthFood = if (day.dayOfMonth==1) "12.34" else "15.34"
            val lastTotal = if (day.dayOfWeek==DayOfWeek.MONDAY) "11.00" else "8.00"
            val twoDays = if (day.dayOfWeek==DayOfWeek.MONDAY) "30.84" else "22.84"
            val expected = mapOf(0 to "19.84",1 to monthFood,3 to lastTotal,4 to "0.00",9 to "3.00",10 to twoDays)
            val failures = mutableListOf<Int>()
            for ((i,prompt) in cases) {
                val steps = mutableListOf<List<ToolCallSpec>>()
                val dest = when (i) { 7,11,12 -> "notes.create"; 8 -> "todo.create"; else -> "" }
                destination = dest
                if (i==5) steps += listOf(tool("calendar__get",buildJsonObject { put("eventId",event.getValue("eventId")) }))
                if (i==6) steps += listOf(tool("notes__get",buildJsonObject { put("noteId",note.getValue("noteId")) }))
                steps += if (i==10) listOf(null,"food","transport","shopping","daily","housing","entertainment","other")
                    .map { dates(day.minusDays(1).toString(),day.toString(),it) }
                else listOf(when(i) {
                    1,11 -> summary("month","food")
                    2 -> tool("expense__list",buildJsonObject { put("category","transport");put("limit",5) })
                    3 -> summary("lastWeek")
                    4 -> dates("2010-01-01","2010-01-02")
                    5 -> tool("expense__list",range)
                    8 -> tool("expense__get",buildJsonObject { put("id",row.getValue("id")) })
                    9 -> summary("yesterday","food")
                    12 -> summary("today","transport")
                    13 -> tool("todo__list",buildJsonObject { put("status","all") })
                    else -> summary("today")
                })
                if (dest.isNotEmpty()) steps += listOf(tool(dest.replace(".","__"),buildJsonObject {
                    put("title",if(i==8) "报销准备" else "统计")
                    put(if(i==8) "description" else "content","@sourceFact")
                }))
                var calls = 0
                val provider = object : ModelProvider {
                    override val providerName = "script"
                    override val modelId = "fixture"
                    override val providerFingerprint = "mock"
                    override val endpointHost = "offline"
                    override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD,false,ToolCallingSupport.NATIVE,32000,2048)
                    override suspend fun testConnection(): ConnectionTestReport = error("no cloud")
                    override suspend fun complete(request: ModelRequest): ModelResult {
                        val batch = steps.getOrNull(calls++)
                        if (batch != null) return ModelResult.Success(null,batch)
                        return ModelResult.Success(when (i) {
                            2 -> "交通 CNY 7.50"
                            5 -> "同期餐饮 CNY 12.34、交通 CNY 7.50，不能判断用途。"
                            6 -> "预算 CNY 50.00，实际 CNY 19.84，相差 CNY 30.16。"
                            13 -> "已查询待办列表。"
                            else -> "CNY 99999"
                        }, emptyList())
                    }
                }
                val fresh = newGateway()
                fresh.discoverApps()
                val run = AutonomousTaskOrchestrator(engine(GatewayAgentToolExecutor(fresh))).execute(prompt,emptyList(),provider,
                    budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=limit(i)),enableSemanticVerification=false)
                val result = run.runResult
                val answer = result.assistantMessage.orEmpty()
                val tools = result.toolRecords
                val passed = run.executionPath==TaskExecutionPath.FAST && result.finalState==RunState.COMPLETED &&
                    tools.size==steps.size && tools.all { it.status=="SUCCESS" } && calls<=limit(i) &&
                    (dest.isEmpty() || calls==2 && tools.last().aapToolName==dest && tools.last().businessObjectId != null) &&
                    "99999" !in answer && (expected[i]?.let { it in answer } ?: true)
                if (!passed) failures += i
                println("Route83 $i ${run.executionPath} ${run.verification.status} calls=$calls passed=$passed " +
                    tools.joinToString { it.aapToolName+"="+it.status } + " " + run.verification.unverifiedReasonCode)
                fresh.shutdown()
            }
            check(failures.isEmpty()) { failures.toString() }
            return@runBlocking
        }
        if (mode == "offline") {
            val runtime = engine(GatewayAgentToolExecutor(gateway))
            var step = 0
            val provider = object : ModelProvider {
                override val providerName = "test"
                override val modelId = "offline"
                override val providerFingerprint = "mock"
                override val endpointHost = "offline"
                override suspend fun testConnection(): ConnectionTestReport = error("no cloud")
                override suspend fun complete(request: ModelRequest): ModelResult {
                    if (step++ == 0) {
                        check(request.tools.any { it.name == "expense__summary" })
                        return ModelResult.Success(null,listOf(ToolCallSpec(key(),"expense__summary",range.toString())))
                    }
                    val content = request.messages.last().content.orEmpty()
                    check(("19.84" in content) == allow)
                    return ModelResult.Success("ok",emptyList())
                }
            }
            for (granted in listOf(false,true)) {
                allow = granted
                step = 0
                val result = runtime.executeRun(prompts.first(),emptyList(),provider)
                check(result.toolRecords.single().cloudEgressBlocked == !allow && step == 2)
            }
            // A wrong all-category read must not reach approval. Only the corrected snapshot may be used.
            for (case in listOf("correct","deny","revoke","drift")) {
                if (case == "drift" && options.getString("changeDuringApproval") != "yes") continue
                val goal = "将 PAOS Expense 今天餐饮消费统计写入一条笔记"
                var index = 0
                var approvals = 0
                destination = if (case == "deny") "" else "notes.create"
                duringApproval = {
                    approvals++
                    if (case == "revoke") grants.revoke(target.identity,"expense.read")
                    if (case == "drift") {
                        val signal = java.io.File(app.cacheDir,"approval.pending")
                        check(signal.createNewFile())
                        kotlinx.coroutines.withTimeout(30000) { while (signal.exists()) kotlinx.coroutines.delay(150) }
                    }
                }
                val script = object : ModelProvider by provider {
                    override suspend fun complete(request: ModelRequest): ModelResult {
                        val action = when (index++) {
                            0 -> ToolCallSpec(key(),"expense__summary",range.toString())
                            1,3 -> ToolCallSpec(key(),"notes__create","""{"title":"餐饮","content":"@sourceFact"}""")
                            2 -> {
                                check(approvals==0 && request.messages.last().content.orEmpty().contains("SOURCE_MISMATCH"))
                                ToolCallSpec(key(),"expense__summary","""{"period":"today","category":"food"}""")
                            }
                            else -> error("unexpected model turn")
                        }
                        return ModelResult.Success(null,listOf(action))
                    }
                }
                val result = runtime.executeRun(goal,emptyList(),script,executionPolicy=AgentRunExecutionPolicy(maxModelTurnsOverride=4))
                val count = result.toolRecords.count { it.aapToolName=="notes.create" && it.status=="SUCCESS" }
                check(index==4 && count == (if (case=="correct") 1 else 0) && approvals==(if(case=="deny") 0 else 1)) {
                    "$case calls=$index approvals=$approvals writes=$count ${result.toolRecords.map { it.status }}"
                }
                if (case=="revoke") grants.grant(target.identity,"expense.read")
                duringApproval = {}
            }
            for (i in 7..8) {
                val dest = if (i == 7) "notes.create" else "todo.create"
                val read = if (i == 7) "expense.summary" else "expense.get"
                val query = if (i == 7) range else buildJsonObject { put("id",row.getValue("id")) }
                for (scenario in listOf("missing","wrong","bound")) {
                    destination = dest
                    var turn = if (scenario == "missing") 1 else 0
                    val script = object : ModelProvider by provider {
                        override suspend fun complete(request: ModelRequest): ModelResult {
                            val names = request.tools.map { it.name }
                            check(read.replace(".","__") in names && dest.replace(".","__") in names) { names.toString() }
                            val action = when (turn++) {
                                0 -> ToolCallSpec(key(),read.replace(".","__"),query.toString())
                                1 -> if (i == 8 && scenario == "bound") ToolCallSpec(key(),"todo__list","{}")
                                    else createCall()
                                2 -> if (i == 8 && scenario == "bound") createCall() else return ModelResult.Success("Done",emptyList())
                                else -> return ModelResult.Success("Done",emptyList())
                            }
                            return ModelResult.Success(null,listOf(action))
                        }
                        private fun createCall() = ToolCallSpec(key(),dest.replace(".","__"),buildJsonObject {
                                    put("title",if (i == 7) "Ledger summary" else "Prepare receipts")
                                    put(if (i == 7) "content" else "description",if (scenario == "wrong") "CNY 1984" else "@sourceFact")
                                }.toString())
                    }
                    val result = runtime.executeRun(prompts[i],emptyList(),script,
                        executionPolicy = AgentRunExecutionPolicy(maxModelTurnsOverride = if (i == 8) 3 else 2))
                    if (scenario == "bound") check(result.finalState == RunState.COMPLETED) {
                        "expected completed, got ${result.finalState} ${result.errorMessage} ${result.toolRecords.map { it.aapToolName + it.status }}"
                    }
                    val writes = result.toolRecords.filter { it.aapToolName == dest }
                    check(if (scenario == "bound") writes.singleOrNull()?.status == "SUCCESS" && destination.isEmpty()
                        else writes.isEmpty() && destination == dest) {
                        "$dest $scenario ${result.errorMessage} ${result.toolRecords.map { it.aapToolName + it.status }}"
                    }
                }
            }
            return@runBlocking
        }
        return@runBlocking cloudBatch(options,cases,direct,::limit,false)
    }

    private suspend fun cloudBatch(options: android.os.Bundle, cases: List<IndexedValue<String>>, direct: Boolean,
                                   limit: (Int)->Int, writes: Boolean) {
        val pipe = java.io.File(app.cacheDir,"pilot.fifo")
        check(android.system.OsConstants.S_ISFIFO(android.system.Os.lstat(pipe.path).st_mode))
        val config = pipe.bufferedReader().useLines { it.take(3).toList() }
        val relay = config[0].startsWith("http://127.0.0.1:")
        val cloud = OpenAiCompatibleModelProvider(ModelProviderConfig("Pilot",config[0],config[1],
            allowInsecureHttpForTests=relay,streamingEnabled=false),{config[2]})
        val cap = options.getString("cap")!!.toInt()
        require(cap in 1..50)
        var calls = 0
        var modelNs = 0L
        val turns = mutableListOf<JsonObject>()
        val model = object : ModelProvider by cloud {
            override suspend fun complete(request: ModelRequest): ModelResult {
                check(calls < cap)
                calls++
                val start = System.nanoTime()
                val response = cloud.complete(request)
                val elapsed = System.nanoTime()-start
                modelNs += elapsed
                val success = response as? ModelResult.Success
                turns += buildJsonObject {
                    put("ms",elapsed/1000000)
                    put("tokens",success?.usage?.totalTokens)
                    put("promptTokens",success?.usage?.promptTokens)
                    put("completionTokens",success?.usage?.completionTokens)
                    put("error",(response as? ModelResult.Failure)?.error?.type?.name)
                    put("calls",JsonArray(success?.toolCalls.orEmpty().map {
                        buildJsonObject { put("tool",it.name); put("arguments",it.argumentsJson.take(1200)) }
                    }))
                }
                return response
            }
        }
        allow = true
        if (!writes) gateway.shutdown()
        // Only explicit synthetic runs use this private, short-lived evidence file.
        val output = java.io.File(app.cacheDir,if (writes) "entries-083.jsonl" else if (direct) "fast-081.jsonl" else "pilot-083.jsonl")
        if (direct) require(cap <= 8)
        check(!output.exists())
        for ((i,prompt) in cases) {
            if (direct && i !in setOf(7,8,13)) continue
            if (calls >= cap || i < (options.getString("first")?.toInt() ?: 0)) continue
            destination = when (i) { 7,11,12 -> "notes.create"; 8 -> "todo.create"; else -> "" }
            val fresh = newGateway()
            val candidates = fresh.discoverApps()
            check(candidates.none { it.status == AppConnectionStatus.CONNECTED })
            approval = null
            val today = buildJsonObject { put("period","today") }
            val before = if (writes) checkNotNull(call("expense.summary")) else null
            if (writes) {
                destination = if (i in setOf(0,1,2,14,15,16,17)) "expense.create" else ""
                separate = i==15
                duringApproval = {
                    if (i==16) {
                        val b = checkNotNull(call("expense.summary",today))
                        checkNotNull(call("expense.create",buildJsonObject {
                            put("amount","41.00"); put("category","food"); put("currency","CNY")
                            put("date",b.getValue("from")); put("time","12:00"); put("timeSource","default")
                            put("ledgerVersion",b.getValue("version")); put("timeZone",b.getValue("timeZone"))
                            put("originalRequest","记一笔餐饮41元")
                        },true))
                    }
                }
            }
            val adapter = GatewayAgentToolExecutor(fresh)
            val keys = mutableListOf<String?>()
            val runtime = engine(object : AgentToolExecutor by adapter {
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    val result = adapter.executeTool(request)
                    if (request.aapToolName=="expense.create") {
                        keys += request.idempotencyKey
                        if (writes && i==17 && keys.size==1 && result.isSuccess)
                            return AgentToolCallResult(ToolExecutionStatus.OUTCOME_UNKNOWN)
                    }
                    return result
                }
            })
            val orchestrator = AutonomousTaskOrchestrator(runtime)
            turns.clear()
            modelNs = 0
            val start = System.nanoTime()
            val limit = if (direct) (if (i == 13) 2 else 3)
                else limit(i)
            val max = minOf(cap-calls,limit)
            val run = orchestrator.execute(prompt,emptyList(),model,
                forcePath=if (direct) TaskExecutionPath.FAST else null,
                budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=max),enableSemanticVerification=false)
            val total = System.nanoTime()-start
            val result = run.runResult
            val verified = writes && i==17 && result.hasUncertainWrite && readBack(runtime,fresh)
            val after = if (writes) checkNotNull(call("expense.summary")) else null
            val trace = buildJsonObject {
                if (writes) {
                    put("approval",approval ?: JsonNull); put("dispatch",keys.size); put("distinctKeys",keys.distinct().size)
                    put("verifiedByRead",verified); put("before",before!!.getValue("total")); put("after",after!!.getValue("total"))
                    put("version",after!!.getValue("version"))
                }
                put("case",i); put("goal",prompt); put("totalCalls",calls); put("modelMs",modelNs/1000000)
                put("localMs",(total-modelNs)/1000000); put("turns",JsonArray(turns))
                put("path",run.executionPath.name); put("state",result.finalState.name)
                put("verification",run.verification.status.name); put("reason",run.verification.unverifiedReasonCode)
                put("answer",result.assistantMessage?.take(1700))
                put("tools",JsonArray(result.toolRecords.map { buildJsonObject {
                    put("name",it.aapToolName); put("status",it.status); put("object",it.businessObjectId)
                } }))
            }
            output.appendText(trace.toString()+"\n")
            fresh.shutdown()
            if (result.hasUncertainWrite && !verified) break
        }
    }
}
