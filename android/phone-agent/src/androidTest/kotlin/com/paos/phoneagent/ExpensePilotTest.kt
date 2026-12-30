package com.paos.phoneagent

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.*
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
    private val gateway = PhoneGateway(AndroidPackageEndpointDiscovery(app,BuildConfig.PAOS_CERT_SHA256),
        grants,InMemoryCallHistoryStore(),gatewayCallerId = "android:pkg=" + app.packageName)
    private val adapter = GatewayAgentToolExecutor(gateway)
    private val empty = buildJsonObject {}
    private fun key() = UUID.randomUUID().toString()
    private suspend fun call(name: String, args: JsonObject = empty, write: Boolean = false) =
        gateway.callTool("paos." + name.substringBefore('.'),name,args,if (write) key() else null).envelope
            .result?.get("output")?.jsonObject
    private var allow = false
    private var destination = ""
    private val runtime = AgentRuntime(adapter,object : ApprovalGate {
        override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt {
            if (!request.requireExplicitApproval || request.aapToolName != destination) return request.reject()
            destination = ""
            return request.approve()
        }
    }, InMemoryCloudEgressStore(),object : CloudEgressPrompt {
        override suspend fun requestOneTimeEgress(request: CloudEgressPromptRequest) =
            if (allow) CloudEgressPromptDecision.ALLOW_ONCE else CloudEgressPromptDecision.DENY
    })

    @Test fun pilot(): Unit = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("expensePilot")
        assumeTrue(Build.HARDWARE == "ranchu" && mode in setOf("offline","cloud","absent"))
        if (mode == "absent") {
            check(call("expense.list") == null)
            return@runBlocking
        }
        val ids = setOf("paos.expense","paos.notes","paos.todo","paos.calendar")
        val inventory = gateway.discoverApps()
        check(inventory.any { it.appId == "paos.expense" })
        val apps = gateway.ensureApps(ids,20000).filter { it.appId in ids }
        val target = apps.single { it.appId == "paos.expense" }
        check(target.status == AppConnectionStatus.CONNECTED) { target.status.toString() }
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
        grants.revoke(target.identity,"expense.read")
        check(call("expense.summary") == null && call("notes.list") != null)
        grants.grant(target.identity,"expense.read")
        val day = LocalDate.now()
        val note = call("notes.create",buildJsonObject { put("title","Pilot budget"); put("content","Today's budget: CNY 50.00") },true)!!
        val cal = apps.single { it.appId == "paos.calendar" }.identity
        grants.grant(cal,"calendar.write")
        val event = call("calendar.create",buildJsonObject {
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
            "我确认 PAOS Expense 消费记录 ${row["id"]}。读取详情后创建一条报销准备待办，保留准确来源，不判断报销资格。")
        if (mode == "offline") {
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
            return@runBlocking
        }
        val pipe = java.io.File(app.cacheDir,"pilot.fifo")
        check(android.system.OsConstants.S_ISFIFO(android.system.Os.lstat(pipe.path).st_mode))
        val config = pipe.bufferedReader().useLines { it.take(3).toList() }
        val cloud = OpenAiCompatibleModelProvider(ModelProviderConfig("Pilot",config[0],config[1],streamingEnabled=false),{config[2]})
        var calls = 0
        val model = object : ModelProvider by cloud {
            override suspend fun complete(request: ModelRequest): ModelResult {
                check(++calls <= 35)
                return cloud.complete(request)
            }
        }
        allow = true
        for ((i,prompt) in prompts.withIndex()) {
            destination = when (i) { 7 -> "notes.create"; 8 -> "todo.create"; else -> "" }
            val result = runtime.executeRun(prompt,emptyList(),model,executionPolicy = AgentRunExecutionPolicy(maxModelTurnsOverride=if (i<5) 3 else 5))
            val answer = result.assistantMessage.orEmpty()
            val markers = listOf("19.84","15.34","7.5","8.00","50","30.16","没有","无记录","0.00","同期")
            println("ExpensePilot case=$i calls=$calls state=${result.finalState} tools=" +
                result.toolRecords.map { it.aapToolName + "/" + it.status } + " markers=" + markers.filter { it in answer })
        }
    }
}
