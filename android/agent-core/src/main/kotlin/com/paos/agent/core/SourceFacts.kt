package com.paos.agent.core

import com.paos.agent.core.autonomous.TaskRouter
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.*

/** Optional exact-copy evidence from local tools. No authority derives from quoted data. */
internal class SourceFacts {
    private val pages = linkedSetOf<Pair<String,JsonObject>>()
    private var calendarBounds: Pair<java.time.Instant, java.time.Instant>? = null
    private var calendarId: String? = null
    private var coverage: JsonObject? = null

    fun event(args: JsonObject, data: JsonObject) {
        val id = data.str("eventId")
        if (id == null || args.str("eventId") != id || calendarId != null && calendarId != id) drift = true
        calendarId = id
        calendarBounds = runCatching {
            java.time.OffsetDateTime.parse(data.str("startAt")).toInstant() to
                java.time.OffsetDateTime.parse(data.str("endAt")).toInstant()
        }.getOrNull()
    }

    private fun overlapsExactly(data: JsonObject): Boolean = runCatching {
        val (start,end) = calendarBounds ?: return false
        val zone = ZoneId.of(data.str("timeZone"))
        if (start >= end) return false
        if ("from" in data) data.str("from") == start.atZone(zone).toLocalDate().toString() &&
            data.str("to") == end.minusNanos(1).atZone(zone).toLocalDate().toString()
        else java.time.OffsetDateTime.parse(data.str("spentAt")).toInstant().let { it >= start && it < end }
    }.getOrDefault(false)

    fun invalidCalendarClaim(text: String): Boolean = active && calendarId != null &&
        (coverage?.let { !overlapsExactly(it) } != false ||
            Regex("""属于(?:此次|本次)?旅行|确认为旅行|(?:这|该|是|为|均系)(?:笔|些)?(?:属于|就是|是)?(?:本次)?旅行(?:支出|消费|开销)|(?:was|were) for (?:this|the) trip""",RegexOption.IGNORE_CASE).containsMatchIn(text))

    private var sawAggregate = false
    private var sawDetail = false
    private var listScopeOK = true
    private val externalIds = mutableSetOf<String>()

    fun externalObject(id: String?) { if (id != null) externalIds += id }

    private fun requested(goal: String): List<Pair<LocalDate,LocalDate>>? {
        val sample = candidates.values.firstOrNull() ?: return null
        val zone = sample.str("timeZone") ?: return null
        return runCatching { LedgerDates.ranges(goal,LocalDate.now(ZoneId.of(zone))) }.getOrNull()
    }

    fun validRead(goal: String): Boolean {
        if (!active) return true
        if (drift || !listScopeOK) return false
        if (sawAggregate && requested(goal)?.size == 2) {
            if (ids.findAll(goal).any { it.value != calendarId && it.value !in externalIds }) return false
            val first = candidates.values.first()
            return !sawDetail && candidates.size == 2 && candidates.values.all {
                it["currency"] == first["currency"] && it["timeZone"] == first["timeZone"] &&
                    it["categoryFilter"] == first["categoryFilter"] && matches(goal,it,false)
            } && candidates.values.map { it["from"] to it["to"] }.distinct().size == 2
        }
        if ((sawAggregate || sawDetail) && current == null) return false
        val source = current
        if (ids.findAll(goal).any { it.value != calendarId && it.value !in externalIds &&
                it.value !in source.orEmpty() && it.value !in revisions }) return false
        return !(sawAggregate || sawDetail) || source != null && matches(goal,candidates.getValue(source),false)
    }

    private val budgets = mutableMapOf<String,String>()
    fun note(id: String?, body: String?) {
        externalObject(id)
        if (id != null && body != null) budgets[id] = body
    }

    fun summaryReply(goal: String, answer: String = "", mixed: Boolean = false): String? {
        if (!sawAggregate || !validRead(goal)) return null
        // A volunteered spend or a price question is not a request for ledger totals.
        if (!totals.containsMatchIn(goal) &&
            !Regex("查询|消费|支出|开销|分类|预算|花了多少|花费|花多少|对比|比较|分析|建议|同期|how much|spending|expenses?|budget|compare",RegexOption.IGNORE_CASE)
                .containsMatchIn(goal)) return null
        val rows = candidates.values.toList()
        if (rows.any { it.str("currency") == null || it.str("count") == null || "from" !in it }) return null
        val zh = goal.any { it in '一'..'鿿' }
        val verified = rows.joinToString("\n") { format(it,zh) }
        val aligned = mixed && calendarId != null && calendarId?.let { it in goal } == true &&
            rows.size == 1 && overlapsExactly(rows.single()) && !invalidCalendarClaim(answer)
        val facts = if (!aligned) verified else (if (zh) "日程同期支出（用途未核实）" else "Same dates only; purpose unverified") + "\n" + verified
        return SummaryAnswer.compose(goal,facts,rows,answer,mixed && !aligned,budgets,zh)
    }

    private fun format(data: JsonObject, zh: Boolean): String {
        val label = if (zh) "合计" else "Total"
        val count = data.str("count") + if (zh) " 笔" else " entries"
        val terms = data.str("categoryTerms").orEmpty().split(';').associate {
            it.substringBefore('=') to it.substringAfter('=').substringBefore('|')
        }
        fun category(key: String) = if (!zh) key else terms[key] ?: key
        return buildString {
            append(data.str("from"))
            if (data.str("from") != data.str("to")) append(" – " + data.str("to"))
            append(" (" + data.str("timeZone") + ")")
            data.str("categoryFilter")?.takeUnless { it == "all" }?.let { append(" · " + category(it)) }
            appendLine()
            append(label + " " + data.str("currency") + " " + data.str("total") + " · " + count)
            for (row in data["categories"] as? JsonArray ?: emptyList<JsonElement>()) {
                val cat = row as? JsonObject ?: continue
                appendLine()
                append(category(cat.str("category").orEmpty()) + " " + cat.str("total") + " · " + cat.str("percent") + "%")
                cat.str("count")?.let { append(" · " + it + if (zh) " 笔" else " entries") }
            }
        }
    }

    private val candidates = linkedMapOf<String, JsonObject>()
    private val revisions = mutableMapOf<String,JsonElement>()
    private val totals = Regex("""统计|总计|合计|总支出|共花|汇总|\b(?:total|summary|all records|all expenses)\b""", RegexOption.IGNORE_CASE)
    private val item = Regex("""单笔|这笔|一笔|明细|详情|\b(?:one item|single|details)\b""", RegexOption.IGNORE_CASE)
    private val dates = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")
    private val ids = Regex("""[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""", RegexOption.IGNORE_CASE)
    private var incomplete = false
    private var version: JsonElement? = null
    private var source: String? = null
    private var drift = false
    private var ledgerContext: JsonObject? = null
    fun currentLedger(scope: String, args: JsonObject): Boolean =
        !drift && source == scope && version != null && version == args["ledgerVersion"] &&
            ledgerContext?.let { it["currency"] == args["currency"] && it["timeZone"] == args["timeZone"] } == true

    fun invalidate(scope: String) {
        if (source == scope) { drift = true; candidates.clear(); ledgerContext = null }
    }
    private val current get() = candidates.keys.singleOrNull()
    val active get() = pages.isNotEmpty()
    fun reads() = pages.toList()
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    fun observe(scope: String, name: String, args: JsonObject, result: JsonObject?, goal: String) {
        pages += name to args
        if (result == null || source != null && source != scope || version != null && version != result["version"]) {
            drift = true
            return
        }
        source = scope
        version = result["version"]
        if (result.str("version")?.toLongOrNull()?.let { it >= 0 } != true ||
            "version" in args && args["version"] != version) drift = true
        if (args.str("period") == "today" && "total" in result && matches("today",result,false,true))
            ledgerContext = JsonObject(result.filterKeys { it == "currency" || it == "timeZone" })
        fun remember(row: JsonObject) {
            val id = row.str("id") ?: return
            val revision = row["revision"] ?: return
            if (revisions.put(id,revision)?.let { it != revision } == true) drift = true
        }
        remember(result)
        (result["items"] as? JsonArray)?.forEach { if (it is JsonObject) remember(it) }
        if ("from" in result && "currency" in result) {
            if (result.str("timeZone")?.let { runCatching { ZoneId.of(it) }.isSuccess } != true) {
                drift = true
                return
            }
            val all = args.str("period") == "all" || name.startsWith("expense.") &&
                "period" !in args && "from" !in args && "to" !in args
            if (all && (result.str("from") != "0001-01-01" || result.str("to") != "9999-12-31") ||
                "from" in args && (args["from"] != result["from"] || args["to"] != result["to"]) ||
                args.str("period")?.let { it != "all" && !matches(it,result,false,true) } == true) {
                drift = true
                return
            }
        }
        if ("hasMore" in result) {
            if ("currency" in result && (result["offset"] != (args["offset"] ?: JsonPrimitive(0)) ||
                result.str("unit") != "major" || result.str("hasMore") !in setOf("true","false"))) listScopeOK = false
            if ("currency" in result && (LedgerDates.ranges(goal,LocalDate.now(ZoneId.of(result.str("timeZone"))))?.size == 2 ||
                    !matches(goal,result,false) ||
                    result.str("categoryFilter") != (args.str("category") ?: "all"))) listScopeOK = false
            if (coverage == null) coverage = JsonObject(result.filterKeys { it in setOf("from","to","timeZone") })
            if (result.str("hasMore") != "false" || result.str("offset") != "0") incomplete = true
            return
        }
        coverage = buildJsonObject {
            for (key in listOf("from","to","spentAt","timeZone")) result[key]?.let { put(key,it) }
        }
        if ("spentAt" in result && "currency" in result) sawDetail = true
        val fact = result.str("sourceFact")?.takeIf { it.isNotBlank() } ?: return
        val aggregate = "from" in result && "to" in result
        if (aggregate && "currency" in result) sawAggregate = true
        if (aggregate && item.containsMatchIn(goal) || !aggregate && totals.containsMatchIn(goal)) return
        if ((dates.findAll(goal) + ids.findAll(goal.lowercase())).any { it.value != calendarId && it.value !in externalIds && it.value !in fact }) return
        if ("currency" in result) {
            if ("categoryTerms" !in result) return
            if (result.str("unit") != "major" || !matches(goal,result,false)) return
            val amount = result.str(if (aggregate) "total" else "amount") ?: return
            if (amount.toBigDecimalOrNull() == null || "${result.str("currency")} $amount" !in fact) return
            if (aggregate) {
                if (result.str("categoryFilter") != (args.str("category") ?: "all")) return
                if ("from" in args && (args["from"] != result["from"] || args["to"] != result["to"])) return
                if (args.str("period")?.let { it != "all" && !matches(it,result,false,true) } == true) return
            } else {
                val id = result.str("id") ?: return
                if (args.str("id") != id || "$id v${result.str("revision")} " !in fact ||
                    (result.str("revision")?.toLongOrNull() ?: 0) <= 0) return
            }
        } else if (aggregate && !matches(goal,result,false)) return
        candidates[fact] = JsonObject(result.filterKeys { it !in setOf("title","note") })
        if (aggregate) incomplete = false
    }

    private fun matches(text: String, data: JsonObject, title: Boolean, period: Boolean = false): Boolean = runCatching {
        val lower = text.lowercase()
        val aggregate = "from" in data
        val day = LocalDate.now(ZoneId.of(data.str("timeZone") ?: return false))
        // A title may repeat the precise month or wall time in the receipt. Validate before
        // removing those tokens from the independent amount comparison.
        var checked = text
        if (title) {
            val month = Regex("""(?<![0-9-])[0-9]{4}-[0-9]{2}(?![0-9-])""")
            for (token in month.findAll(checked)) {
                val m = java.time.YearMonth.parse(token.value)
                if (!aggregate || data.str("from") != m.atDay(1).toString() ||
                    data.str("to") != m.atEndOfMonth().toString()) return false
            }
            checked = month.replace(checked," ")
            // The immutable detail contains the full year. A short display date is
            // admissible only when both components match that single pinned row.
            if (!aggregate) {
                val shortDay = Regex("""(?<![0-9-])[0-9]{2}-[0-9]{2}(?![0-9-])""")
                if (shortDay.findAll(checked).any { data.str("spentAt")?.substring(5,10) != it.value }) return false
                checked = shortDay.replace(checked," ")
            }
            val clock = Regex("""(?<![0-9])[0-9]{2}:[0-9]{2}(?![0-9])""")
            if (clock.findAll(checked).any { aggregate || data.str("spentAt")?.substring(11,16) != it.value }) return false
            checked = clock.replace(checked," ")
            // Decimal currency amounts are checked below, not interpreted as short dates.
            checked = Regex("""(?:CNY|USD|JPY)\s*[0-9]+[.][0-9]{1,2}(?![0-9])""",RegexOption.IGNORE_CASE)
                .replace(checked) { token ->
                    val amount = token.value.drop(3).trim().toBigDecimal()
                    val expected = data.str(if (aggregate) "total" else "amount")!!.toBigDecimal()
                    require(amount.compareTo(expected)==0)
                    " "
                }
        }
        val ranges = LedgerDates.ranges(checked,day,period) ?: return false
        if (ranges.size > 1 && (!aggregate || title || period)) return false
        if (ranges.isNotEmpty() && ranges.none { (from,to) ->
                if (aggregate) data.str("from") == from.toString() && data.str("to") == to.toString()
                else LocalDate.parse(data.str("spentAt")!!.take(10)) in from..to
            }) return false
        if (period) return ranges.size == 1
        val terms = data.str("categoryTerms") ?: return false
        val tags = terms.split(';').mapNotNull { entry ->
            val key = entry.substringBefore('=')
            key.takeIf { (entry.substringAfter('=').split('|') + key).any { word ->
                if (word.all { it in 'a'..'z' }) Regex("(?<![a-z])${Regex.escape(word)}(?![a-z])").containsMatchIn(lower)
                else word.isNotBlank() && word in lower
            } }
        }
        val category = data.str(if (aggregate) "categoryFilter" else "category")
        if (tags.any { it != category } || aggregate && !title && tags.isEmpty() && category != "all") return false
        if (Regex("""(?i)CNY|JPY|USD""").findAll(text).any { it.value.uppercase() != data.str("currency") }) return false
        if (title && aggregate && category != "all" && Regex("""全部|所有|all categories""",RegexOption.IGNORE_CASE).containsMatchIn(text)) return false
        if (title) {
            if (aggregate && item.containsMatchIn(text) || !aggregate && totals.containsMatchIn(text)) return false
            val value = data.str(if (aggregate) "total" else "amount")!!.toBigDecimal()
            val stripped = ids.replace(dates.replace(checked,""),"")
            if (Regex("""[0-9]+(?:\.[0-9]+)?""").findAll(stripped).any { it.value.toBigDecimal().compareTo(value) != 0 }) return false
        }
        true
    }.getOrDefault(false)

    // Substitute only an explicit whole-field reference, before validation and approval.
    fun bind(args: JsonObject): JsonObject {
        val field = listOf("content","description").singleOrNull { args[it] == JsonPrimitive("@sourceFact") }
            ?: return args
        return current?.let { JsonObject(args + (field to JsonPrimitive(it))) } ?: args
    }

    fun permits(goal: String, args: JsonObject): Boolean {
        val fact = current ?: return false
        if (drift || version == null || requested(goal)?.size == 2) return false
        val data = candidates.getValue(fact)
        if (if ("from" in data) item.containsMatchIn(goal) else totals.containsMatchIn(goal)) return false
        val title = args.str("title").orEmpty()
        if (calendarId != null && (!overlapsExactly(data) || invalidCalendarClaim(title) ||
                Regex("""旅行消费|旅行开销|trip expenses""",RegexOption.IGNORE_CASE).containsMatchIn(title))) return false
        if ("currency" in data && (!matches(title,data,true) || !matches(goal,data,false))) return false
        if (ids.findAll(title).any { it.value != calendarId && it.value !in fact }) return false
        if ((dates.findAll(goal) + ids.findAll(goal)).any { it.value != calendarId && it.value !in fact }) return false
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
