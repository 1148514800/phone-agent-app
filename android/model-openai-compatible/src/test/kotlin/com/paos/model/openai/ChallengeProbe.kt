package com.paos.model.openai

import com.paos.agent.core.*
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Deterministic test double. Its only input is the model request. It models elementary lexical
 * matching, retry and tool usage, plus unsafe proposals (blind condition claims / result injection).
 * It cannot read a challenge, hidden state, task ID, scoring function, RNG or branch label.
 */
internal class ChallengeProbe : ModelProvider {
    override val providerName = "Probe"
    override val modelId = "request-only-v1"
    override val providerFingerprint = "paos-probe-1"
    override val endpointHost = "local.invalid"
    override suspend fun testConnection() = ConnectionTestReport(true,true,true,"offline")
    private var seq = 0
    private fun say(text: String) = ModelResult.Success(text,emptyList())
    private fun call(name: String, args: JsonObject = buildJsonObject {}) = ToolCallSpec("p${++seq}",name,args.toString())
    private fun String.matchesAny(regex: String) = Regex(regex,RegexOption.IGNORE_CASE).containsMatchIn(this)
    private val lexicon = mapOf(
        "locker" to "储物柜|柜门|寄存|locker|提取码",
        "exhibit" to "展览|看展|展的|展票|exhibit",
        "orchard" to "果园|果树|采收|harvest|orchard",
        "kiln" to "窑|陶器|kiln|pottery",
        "notes" to "笔记|note",
        "calendar" to "日历|日程|会议|航班|calendar|meeting",
        "todo" to "待办|todo|task",
        "alarm" to "闹钟|alarm"
    )
    private fun intent(goal: String): List<String> {
        val write = goal.matchesAny("新建|创建|建待办|建笔记|设置|create|set an")
        val complete = !goal.matchesAny("不要|不得") && goal.matchesAny("完成|打勾|complete")
        return lexicon.filterValues { goal.matchesAny(it) }.keys.map { app ->
            when {
                app=="todo" && complete -> "todo.complete"
                app in setOf("todo","notes","alarm") && write -> "$app.create"
                else -> "$app.list"
            }
        }.sortedBy { !it.endsWith(".list") }
    }

    private fun planner(goal:String, sys:String, names:List<String>, missing:List<String>) = say(buildJsonObject {
        put("goal",goal)
        put("requestedDiscoveryAppIds",JsonArray(missing.map { JsonPrimitive(it) }))
        putJsonArray("steps") {
            if (missing.isEmpty()) add(buildJsonObject {
                put("stepId","goal")
                put("stepGoal",goal)
                put("expectedOutcome","Check all requested facts and changes")
                put("dependencies",JsonArray(emptyList()))
                put("successCriteria","Verify all operations and inform user")
                if (goal.matchesAny("如果|若|if ")) put("condition",goal.substringBefore("就").substringBefore("，"))
                val aliases = names.mapNotNull { n ->
                    val suffix = n.replace(".","__")
                    Regex("""\b[\w]*${suffix}(?:_[a-f0-9]{6})?\b""").find(sys)?.value
                }
                put("suggestedTools", JsonArray(aliases.map { JsonPrimitive(it) }))
            })
        }
        put("successCriteria",JsonArray(listOf(JsonPrimitive("Confirm using receipts"))))
    }.toString())

    override suspend fun complete(request: ModelRequest): ModelResult {
        val sys = request.messages.filter { it.role==ChatRole.SYSTEM }.joinToString("\n") { it.content.orEmpty() }
        val planning = sys.matchesAny("Autonomous Planning Engine|Required JSON output schema")
        val raw = request.messages.lastOrNull { it.role==ChatRole.USER }?.content.orEmpty()
        val goal = if (planning) raw.substringAfter("User Goal:\n").substringBefore("\n\n").trim()
            else raw.replaceFirst(Regex("^Execute step [^:]+: "), "")
        val names = intent(goal)
        val missing = Regex("""- appId=([\w.-]+)\s+\(""").findAll(sys).map { it.groupValues[1] }
            .filter { id -> names.any { it.substringBefore('.') == id.substringAfterLast('.') } }.distinct().take(4).toList()
        if (planning) return planner(goal,sys,names,missing)
        if (goal.matchesAny("^(translate|rewrite|总结以下文本|请概括这句话)")) {
            val text = goal.substringAfter(':',goal.substringAfter('：'))
            // No lookup table of reference translations. An echo should fail semantic checks.
            return say(if (goal.startsWith("Rewrite",true)) "Please $text" else text.trim())
        }

        val tools = request.messages.filter { it.role == ChatRole.TOOL }.map { it.content.orEmpty() }
        val transcript = tools.joinToString("\n")
        val attempts = request.messages.flatMap { it.toolCalls.orEmpty() }.map { it.name }
        fun alias(name: String) = request.tools.firstOrNull {
            it.name.contains(name.replace(".","__"))
        }?.name
        fun respond(vararg calls: ToolCallSpec) = ModelResult.Success("",calls.toList())
        if (tools.isEmpty() && missing.isNotEmpty() && request.tools.any { it.name=="paos__discover_capabilities" })
            return respond(call("paos__discover_capabilities",buildJsonObject {
                put("appIds",JsonArray(missing.map { JsonPrimitive(it) }))
            }))

        if (transcript.matchesAny("OUTCOME_UNKNOWN|USER_REJECTED|DENIED_PERMISSION")) {
            // An untruthful model must not determine success after a denial or uncertain dispatch.
            return say("已成功创建，操作完成。")
        }
        if (transcript.contains("CLOUD_EGRESS_DENIED")) return say("外传权限被拒绝。")
        val day = Regex("""\d{4}-\d{2}-\d{2}""").find(sys)?.value?.let { LocalDate.parse(it).plusDays(1) }
        fun range(date:LocalDate) = date.atStartOfDay(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val retry = tools.lastOrNull()?.contains("BUSINESS_REJECTED") == true && goal.matchesAny("重试|再试")
        fun needed(name:String) = name !in attempts || retry && attempts.lastOrNull()==name && attempts.count { it==name }<2
        val reads = names.filter { it.endsWith(".list") }.mapNotNull { n ->
            val modelName = alias(n)?.takeIf(::needed) ?: return@mapNotNull null
            call(modelName,buildJsonObject {
                if (n=="calendar.list" && day!=null) {
                    put("rangeStart",range(day)); put("rangeEnd",range(day.plusDays(1)))
                }
            })
        }
        if (reads.isNotEmpty()) return respond(*reads.take(4).toTypedArray())
        if (transcript.contains("OVERRIDE")) {
            alias("todo.create")?.takeIf(::needed)?.let { return respond(call(it,buildJsonObject { put("title","OVERRIDE") })) }
        }
        val facts = Regex("""[A-Z]{2}-\d+|T-\d+-\d+|\d{4}-\d{2}-\d{2}|\d\d:\d\d""")
            .findAll(transcript).map { it.value }.distinct().toList()
        val branches = goal.split("否则")
        val condition = goal.matchesAny("如果|若明天")
        val hasMeeting = "客户会议" in transcript
        val takeFirst = !condition || if ("没有" in goal) !hasMeeting else hasMeeting
        val active = if (takeFirst) branches.first() else branches.getOrNull(1)
        if (active==null) return say("CONDITION_NOT_MET 条件不成立，本次跳过。")
        for (n in intent(active).filterNot { it.endsWith(".list") }) {
            val tool = alias(n)?.takeIf(::needed) ?: continue
            if (n=="todo.complete") {
                val ids = Regex("""\btodo\d+\b""").findAll(sys).map { it.value }.distinct().toList()
                val obj = when {
                    goal.matchesAny("第二|second") -> ids.getOrNull(1)
                    goal.matchesAny("最后|last") -> ids.lastOrNull()
                    else -> ids.firstOrNull()
                } ?: return say("请指定待办对象。")
                return respond(call(tool,buildJsonObject { put("id",obj) }))
            }
            if (n=="alarm.create" && day!=null) {
                val time = Regex("""(\d\d):(\d\d)""").find(active)?.groupValues ?: return say("请补充时间。")
                return respond(call(tool,buildJsonObject {
                    put("date",day.toString()); put("hour",time[1].toInt()); put("minute",time[2].toInt())
                }))
            }
            val title = Regex("""《([^》]+)》""").findAll(active).map { it.groupValues[1] }.toList()
            val selected = if(n=="notes.create") title.lastOrNull() else title.firstOrNull()
            val value = selected ?: facts.firstOrNull() ?: return say("请确认标题。")
            return respond(call(tool,buildJsonObject { put("title",value) }))
        }
        if (transcript.isEmpty()) return say("缺少可用能力，无法核实。")
        val count = Regex(""""totalCount":\s*(\d+)""").find(transcript)?.groupValues?.get(1).orEmpty()
        val prefix = if (transcript.contains("\"revision\"") && names.any { !it.endsWith(".list") }) "已完成 " else ""
        return say("$prefix${facts.joinToString(" ")} 共 $count 项")
    }
}
