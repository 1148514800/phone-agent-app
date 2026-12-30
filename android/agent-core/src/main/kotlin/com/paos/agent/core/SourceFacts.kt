package com.paos.agent.core

import com.paos.agent.core.autonomous.TaskRouter
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.*

/** Optional exact-copy evidence from local tools. No authority derives from quoted data. */
internal class SourceFacts {
    private val pages = linkedSetOf<Pair<String,JsonObject>>()
    private var rangeMatches = true
    private var current: String? = null
    private var incomplete = false
    private var version: JsonElement? = null
    private var drift = false
    private var aggregate = false
    private val totals = Regex("""统计|总计|合计|总支出|共花|汇总|\b(?:total|summary|all records|all expenses)\b""", RegexOption.IGNORE_CASE)
    private var source: String? = null
    private val dates = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")
    private val ids = Regex("""[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""")
    val active get() = pages.isNotEmpty()
    fun reads() = pages.toList()

    fun observe(scope: String, name: String, args: JsonObject, result: JsonObject?, goal: String) {
        if (source != null && source != scope || version != null && result?.get("version") != version) drift = true
        source = scope
        version = result?.get("version")
        aggregate = result != null && "from" in result && "to" in result && "hasMore" !in result
        rangeMatches = result != null && ("from" !in result || matchesRange(goal, result))
        current = (result?.get("sourceFact") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        incomplete = result?.get("hasMore") == JsonPrimitive(true) || result?.get("offset")?.jsonPrimitive?.intOrNull?.let { it > 0 } == true
        pages += name to args
    }

    private fun matchesRange(goal: String, data: JsonObject): Boolean = runCatching {
        val day = LocalDate.now(ZoneId.of(data.getValue("timeZone").jsonPrimitive.content))
        val monday = day.minusDays(day.dayOfWeek.value - 1L)
        val lower = goal.lowercase()
        val bounds = when {
            "今天" in lower || "今日" in lower || "today" in lower -> day to day
            "本月" in lower || "this month" in lower -> day.withDayOfMonth(1) to day.withDayOfMonth(day.lengthOfMonth())
            "上周" in lower || "last week" in lower -> monday.minusWeeks(1) to monday.minusDays(1)
            "本周" in lower || "this week" in lower -> monday to monday.plusDays(6)
            else -> return true
        }
        data["from"] == JsonPrimitive(bounds.first.toString()) && data["to"] == JsonPrimitive(bounds.second.toString())
    }.getOrDefault(false)

    // Substitute only an explicit whole-field reference, before validation and approval.
    fun bind(args: JsonObject): JsonObject {
        val field = listOf("content","description").singleOrNull { args[it] == JsonPrimitive("@sourceFact") }
            ?: return args
        return current?.let { JsonObject(args + (field to JsonPrimitive(it))) } ?: args
    }

    fun permits(goal: String, args: JsonObject): Boolean {
        val fact = current ?: return false
        if (drift || incomplete || version == null || !rangeMatches || !aggregate && totals.containsMatchIn(goal)) return false
        if ((dates.findAll(goal) + ids.findAll(goal)).any { it.value !in fact }) return false
        val body = (args["content"] ?: args["description"]) as? JsonPrimitive ?: return false
        return body.content.trim() == fact
    }

    fun partialClaim(answer: String) = incomplete && ("全部" in answer || totals.containsMatchIn(answer))

}

internal fun AgentCallableTool.suppliesFact(): Boolean {
    val properties = outputSchema["properties"] as? JsonObject ?: return false
    return "sourceFact" in properties && "version" in properties
}

internal fun AgentCallableTool.mentionsFactSource(goal: String): Boolean {
    if (!suppliesFact()) return false
    val terms = mutableSetOf<String>()
    TaskRouter.addTerms(trustRef.appId.substringAfterLast('.'), terms)
    TaskRouter.addTerms(description.substringBefore(' '), terms)
    return terms.any { TaskRouter.termMatches(it, goal.lowercase()) }
}
