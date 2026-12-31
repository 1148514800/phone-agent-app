package com.paos.agent.core

import com.paos.agent.core.autonomous.*
import com.paos.protocol.DataClassification
import com.paos.protocol.SideEffect
import java.time.*
import java.math.RoundingMode
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test

/** Host-only port of ExpensePilotTest.pilot(replay). Same questions, script, caps and
 * pass criteria, with synthetic tools instead of Binder, Room and a cloud model. */
class ExpenseRouteReplayTest {
    private fun key() = UUID.randomUUID().toString()
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.now(zone)
    private fun instant(date: LocalDate, hour: Int) = date.atTime(hour,0).atZone(zone).toOffsetDateTime().toString()
    private val event = buildJsonObject {
        put("eventId",key()); put("revision",1); put("title","Pilot trip"); put("timeZone",zone.id)
        put("startAt",instant(day,8)); put("endAt",instant(day,18))
    }
    private val note = buildJsonObject {
        put("noteId",key()); put("revision",1); put("title","Pilot budget"); put("content","Today's budget: CNY 50.00")
    }
    private val monday = day.minusDays(day.dayOfWeek.value-1L)
    private fun item(date: LocalDate, category: String, amount: String) = buildJsonObject {
        put("id",key()); put("revision",1); put("spentAt",instant(date,12))
        put("category",category); put("amount",amount); put("title",category)
    }
    private val row = item(day,"transport","7.50")
    private val entries = listOf(row,item(day,"food","12.34"),item(day.minusDays(1),"food","3.00"),
        item(monday.minusDays(7),"shopping","8.00"))
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
    private fun expense(tool: String, args: JsonObject) = buildJsonObject {
        put("currency","CNY"); put("unit","major"); put("version",7); put("timeZone",zone.id)
        put("categoryTerms","food=餐饮;transport=交通;shopping=购物;daily=日常生活;housing=住房;entertainment=娱乐;other=其他")
        if (tool == "expense.get") {
            val entry = entries.single { it["id"] == args["id"] }
            entry.forEach { (k,v) -> put(k,v) }
            put("sourceFact",entry.text("id")+" v1 · "+entry.text("spentAt")+" · "+entry.text("category")+" · CNY "+entry.text("amount"))
            return@buildJsonObject
        }
        val (start,end) = when (args["period"]?.jsonPrimitive?.content) {
            "today" -> day to day
            "yesterday" -> day.minusDays(1) to day.minusDays(1)
            "month" -> day.withDayOfMonth(1) to day.withDayOfMonth(day.lengthOfMonth())
            "lastWeek" -> monday.minusWeeks(1) to monday.minusDays(1)
            null -> if ("from" in args) LocalDate.parse(args.text("from")) to LocalDate.parse(args.text("to"))
                else LocalDate.of(1,1,1) to LocalDate.of(9999,12,31)
            else -> error("Unsupported synthetic period")
        }
        val category = args["category"]?.jsonPrimitive?.content
        val selected = entries.filter {
            LocalDate.parse(it.text("spentAt").take(10)) in start..end && (category == null || it.text("category") == category)
        }
        put("from",start.toString()); put("to",end.toString()); put("categoryFilter",category ?: "all")
        if (tool == "expense.list") {
            put("sourceFact",""); put("items",JsonArray(selected)); put("offset",0); put("hasMore",false)
        } else {
            val total = selected.sumOf { it.text("amount").toBigDecimal() }.setScale(2)
            put("count",selected.size); put("total",total.toPlainString())
            put("sourceFact","$start – $end ($zone) · ${category ?: "all"} · ${selected.size} · CNY $total")
            put("categories",JsonArray(selected.groupBy { it.text("category") }.map { (name,items) ->
                val part = items.sumOf { it.text("amount").toBigDecimal() }
                buildJsonObject {
                    put("category",name); put("total",part.toPlainString()); put("count",items.size)
                    put("percent",part.movePointRight(2).divide(total,2,RoundingMode.HALF_UP).toPlainString())
                }
            }))
        }
    }

    private val shape = buildJsonObject { put("type","object") }
    private fun toolDefinition(name: String): AgentCallableTool {
        val app = name.substringBefore('.')
        val write = name.endsWith(".create")
        val output = if (app != "expense") shape else buildJsonObject {
            put("type","object")
            put("properties",buildJsonObject {
                put("sourceFact",buildJsonObject { put("type","string") })
                put("version",buildJsonObject { put("type","integer") })
                if (name=="expense.summary") put("categories",buildJsonObject {
                    put("type","array")
                    put("items",buildJsonObject {
                        put("type","object")
                        put("properties",JsonObject(listOf("category","count","total","percent").associateWith {
                            buildJsonObject { put("type",if (it=="count") "integer" else "string") }
                        }))
                    })
                })
            })
        }
        return AgentCallableTool(
            AgentAppTrustRef(deviceId="local",transportKind="binder",principalId="pkg=com.paos.$app;cert=testcert",
                appId="paos.$app",appName="PAOS ${app.replaceFirstChar { it.uppercase() }}"),
            name,if (app=="expense") "消费统计 花了多少钱 餐饮支出 分类总计 $name" else name,shape,output,
            listOf(app+if(write) ".write" else ".read"),if(write) SideEffect.WRITE else SideEffect.READ_ONLY,
            write,DataClassification.PRIVATE_CONTENT,"fixture-generation"
        )
    }

    private inner class Fixture : AgentToolExecutor {
        val writes = mutableListOf<String>()
        private val catalog = listOf("expense.summary","expense.list","expense.get","calendar.get","notes.get",
            "notes.create","todo.list","todo.create").map(::toolDefinition)
        override suspend fun listAuthorizedTools() = catalog
        override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "fixture-generation"
        private val prepared = buildJsonObject { put("todoId",key()); put("title","报销准备"); put("revision",1) }
        override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
            val args = request.arguments
            val output = when (val name = request.aapToolName) {
                "notes.get" -> note.also { check(it["noteId"] == args["noteId"]) }
                "calendar.get" -> event.also { check(it["eventId"] == args["eventId"]) }
                "todo.list" -> buildJsonObject { put("items",JsonArray(listOf(prepared))); put("hasMore",false) }
                "notes.create","todo.create" -> {
                    check(request.idempotencyKey != null)
                    val field = if (name=="todo.create") "description" else "content"
                    check(args.text(field).contains("CNY "))
                    writes += name
                    buildJsonObject {
                        put(if(name=="todo.create") "todoId" else "noteId",key()); put("revision",1)
                        put("title",args.getValue("title")); put(field,args.getValue(field))
                    }
                }
                else -> expense(name,args)
            }
            return AgentToolCallResult(ToolExecutionStatus.SUCCESS,output)
        }
    }

    private var destination = ""
    private fun engine(adapter: AgentToolExecutor) = AgentRuntime(adapter,object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            if (!request.requireExplicitApproval || request.aapToolName != destination) return request.reject()
            destination = ""
            return request.approve()
        }
    },InMemoryCloudEgressStore(),object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
    })

    @Test fun suggestionsAffectCompletion(): Unit = runBlocking {
        val question = "查询今天的消费，并给我五条节省开支的建议。"
        for (complete in listOf(false,true)) {
            val fixture = Fixture()
            var calls = 0
            val script = object : ModelProvider {
                override val providerName = "script"
                override val modelId = "fixture"
                override val providerFingerprint = "mock"
                override val endpointHost = "offline"
                override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD,false,ToolCallingSupport.NATIVE,32000,2048)
                override suspend fun testConnection(): ConnectionTestReport = error("no cloud")
                override suspend fun complete(request: ModelRequest): ModelResult {
                    if (calls++ == 0) return ModelResult.Success(null,
                        listOf(ToolCallSpec(key(),"expense__summary","""{"period":"today"}""")))
                    val extra = if (complete) "减少外卖。提前规划菜单。设定上限。尽量比价。" else ""
                    return ModelResult.Success("**建议**\n金额99999。优先自带午饭。"+extra,emptyList())
                }
            }
            val result = AutonomousTaskOrchestrator(engine(fixture)).execute(question,emptyList(),script,
                budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=3),enableSemanticVerification=false).runResult
            val answer = result.assistantMessage.orEmpty()
            check((result.finalState == RunState.COMPLETED) == complete && calls == 2 && fixture.writes.isEmpty()) { result.finalState }
            check("19.84" in answer && "99999" !in answer && "优先自带午饭" in answer &&
                SummaryAnswer.incomplete(answer) != complete) { answer }
        }
    }

    // Exercise the real routing, approval binding, local receipt closure and direct-path
    // recovery marker. Only the provider, review UI and storage/transport are synthetic.
    @Test fun entryDecisions(): Unit = runBlocking {
        for (action in listOf("cancel","decline","edit","lost")) {
            val goal = "今天午饭花了48元，帮我记一下。"
            val draft = buildJsonObject {
                put("amount","48.00"); put("category","food"); put("currency","CNY")
                put("date",day.toString()); put("time","12:00"); put("timeSource","default")
                put("timeZone",zone.id); put("ledgerVersion",7); put("originalRequest","model")
            }
            val userInput = JsonObject(draft + mapOf("amount" to JsonPrimitive("45"),
                "category" to JsonPrimitive("transport"), "date" to JsonPrimitive(day.minusDays(1).toString()),
                "originalRequest" to JsonPrimitive("synthetic-reviewed")))
            val id = key()
            var approvals = 0
            val review = object : ApprovalGate {
                override fun canReviewEntry(arguments: JsonObject) =
                    arguments == JsonObject(draft + ("originalRequest" to JsonPrimitive(goal)))
                override fun acceptsEntry(arguments: JsonObject) = arguments == userInput
                override suspend fun reviewEntry(runId: String, tool: AgentCallableTool, arguments: JsonObject): JsonObject {
                    check(canReviewEntry(arguments))
                    if (action == "cancel") throw EntryReviewCancelled()
                    return userInput
                }
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
                    approvals++
                    check(request.requireExplicitApproval && request.arguments == userInput)
                    return if (action == "decline") request.reject() else request.approve()
                }
            }
            val rows = mutableListOf<AgentToolCallRequest>()
            val adapter = object : AgentToolExecutor {
                private val tools = listOf(toolDefinition("expense.summary"),
                    toolDefinition("expense.create").copy(description="记账 Record expense",outputSchema=shape))
                override suspend fun listAuthorizedTools() = tools
                override suspend fun queryAppInstanceGeneration(trustRef: AgentAppTrustRef) = "fixture-generation"
                override suspend fun executeTool(request: AgentToolCallRequest): AgentToolCallResult {
                    if (request.aapToolName == "expense.summary") return AgentToolCallResult(ToolExecutionStatus.SUCCESS,
                        expense("expense.summary",request.arguments))
                    rows += request
                    check(request.arguments == userInput && request.idempotencyKey != null)
                    if (action == "lost") return AgentToolCallResult(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN)
                    return AgentToolCallResult(ToolExecutionStatus.SUCCESS,buildJsonObject {
                        for (field in listOf("amount","currency","category","date","time","timeZone"))
                            put(field,userInput.getValue(field))
                        put("id",id); put("version",8); put("revision",1)
                        put("approvedHash",com.paos.protocol.CanonicalJson.sha256Hex(userInput))
                    })
                }
            }
            var calls = 0
            val script = object : ModelProvider {
                override val providerName = "script"
                override val modelId = "fixture"
                override val providerFingerprint = "mock"
                override val endpointHost = "offline"
                override val capabilities = ModelCapabilities(ModelProviderKind.CLOUD,false,ToolCallingSupport.NATIVE,32000,2048)
                override suspend fun testConnection(): ConnectionTestReport = error("no cloud")
                override suspend fun complete(request: ModelRequest) = ModelResult.Success(null,listOf(when (calls++) {
                    0 -> ToolCallSpec(key(),"expense__summary","""{"period":"today"}""")
                    1 -> ToolCallSpec(key(),"expense__create",draft.toString())
                    else -> error("Unexpected model call")
                }))
            }
            val journal = InMemoryPendingWriteJournal()
            val ledger = InMemoryAutonomousOperationLedger()
            fun newRuntime() = AgentRuntime(adapter,review,InMemoryCloudEgressStore(),object : CloudEgressPrompt {
                override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) = CloudEgressPromptDecision.ALLOW_ONCE
            },pendingWriteJournal=journal)
            var checkpoint: AutonomousTaskCheckpoint? = null
            val result = AutonomousTaskOrchestrator(newRuntime(),operationLedger=ledger).execute(
                goal,emptyList(),script,budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=3),
                checkpointSink=TaskCheckpointSink { cp,_,_,_ -> checkpoint=cp; true },enableSemanticVerification=false)
            val run = result.runResult
            val answer = run.assistantMessage.orEmpty()
            check(approvals == (if (action=="cancel") 0 else 1) && calls == 2) { "$action $approvals $calls $run" }
            if (action in setOf("cancel","decline")) {
                check(run.finalState == RunState.CANCELLED && rows.isEmpty() && journal.load() == null)
                check((if (action=="cancel") "取消" else "拒绝") in answer && "已记账" !in answer)
                continue
            }
            val request = rows.single()
            check(request.arguments == userInput)
            if (action == "edit") {
                check(run.finalState == RunState.COMPLETED && journal.load() == null) { run }
                check("CNY 45.00" in answer && "交通" in answer && day.minusDays(1).toString() in answer)
                check("48.00" !in answer && "synthetic-reviewed" !in answer)
                continue
            }
            check(run.hasUncertainWrite && "已记账" !in answer)
            val pending = checkNotNull(journal.load())
            val cp = checkNotNull(checkpoint)
            val op = (ledger.findByIdempotencyKey(pending.idempotencyKey) as LedgerReadResult.Success).value!!
            check(op.taskId == result.taskId && op.state == AutonomousOperationState.OUTCOME_UNKNOWN)
            check(cp.hasUncertainWrite && cp.status == GoalVerificationStatus.WAITING_USER &&
                cp.taskId == op.taskId && cp.userGoal.isEmpty() && !cp.isResumable)
            check(cp.evidenceRefs.single().let { it.outcomeUncertain && it.logicalOperationId == op.logicalOperationId &&
                it.idempotencyKey == request.idempotencyKey })
            val restarted = newRuntime()
            val host = AutonomousTaskOrchestrator(restarted,operationLedger=ledger)
            check(host.resumeFromCheckpoint(cp,script).runResult.hasUncertainWrite)
            check(restarted.secureExecutor.reconcileEntry(pending,{ EntryLookup(id,id,1) { true } }) { summary,proof ->
                val confirmed = checkNotNull(EntryRecovery.confirm(ledger,summary,proof))
                checkpoint = EntryRecovery.repair(cp,confirmed)
                true
            })
            val repaired = checkNotNull(checkpoint)
            check(journal.load() == null && !repaired.hasUncertainWrite && !repaired.isResumable)
            check(repaired.evidenceRefs.single().let { it.writeCommitted && it.businessObjectId == id &&
                it.logicalOperationId == op.logicalOperationId && it.idempotencyKey == request.idempotencyKey })
            repeat(2) {
                val blocked = host.resumeFromCheckpoint(repaired,script)
                check(blocked.verification.writeCommittedCount == 1 && blocked.runResult.toolRecords.isEmpty())
            }
            check(calls == 2 && approvals == 1 && rows.size == 1)
        }
    }

    @Test fun defaultRoutes(): Unit = runBlocking {
        val range = buildJsonObject { put("period","today") }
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
        val cases = prompts.withIndex().sortedBy { if (it.index==13) -1 else it.index }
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
            val fixture = Fixture()
            val run = AutonomousTaskOrchestrator(engine(fixture)).execute(prompt,emptyList(),provider,
                budgetConfig=AutonomousExecutionBudgetConfig(maxModelCalls=limit(i)),enableSemanticVerification=false)
            val result = run.runResult
            val answer = result.assistantMessage.orEmpty()
            val tools = result.toolRecords
            val passed = run.executionPath==TaskExecutionPath.FAST && result.finalState==RunState.COMPLETED &&
                tools.size==steps.size && tools.all { it.status=="SUCCESS" } && calls<=limit(i) &&
                (dest.isEmpty() || calls==2 && tools.last().aapToolName==dest && tools.last().businessObjectId != null) &&
                "99999" !in answer && (expected[i]?.let { it in answer } ?: true)
            val writesMatch = fixture.writes == listOfNotNull(dest.takeIf { it.isNotEmpty() })
            if (!passed || !writesMatch) failures += i
            println("JVM Route84 $i ${run.executionPath} ${run.verification.status} calls=$calls passed=${passed && writesMatch} " +
                tools.joinToString { it.aapToolName+"="+it.status } + " " + run.verification.unverifiedReasonCode)
        }
        check(failures.isEmpty()) { failures.toString() }
    }
}
