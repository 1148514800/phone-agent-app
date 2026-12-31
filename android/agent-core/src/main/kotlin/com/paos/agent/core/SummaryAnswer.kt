package com.paos.agent.core

import kotlinx.serialization.json.*
import java.time.*

/** Rebuild financial facts from pinned reads. Keep non-numeric commentary separate. */
internal object SummaryAnswer {
    private val advice = Regex("建议|省钱|节省|(?:如何|怎么)(?:省|减少|控制)|advice|tips?|suggest|recommend",RegexOption.IGNORE_CASE)
    private val analysis = Regex("解释|分析|原因|评价|explain|analy[sz]|why",RegexOption.IGNORE_CASE)
    private val summary = Regex("总结|概括|小结|summari[sz]|recap",RegexOption.IGNORE_CASE)
    private val compare = Regex("比较|对比|相比|compare|versus| vs ",RegexOption.IGNORE_CASE)
    private val budget = Regex("预算|budget",RegexOption.IGNORE_CASE)
    private val quantity = Regex(
        """([零一二两三四五六七八九十百\d]+)\s*(?:条|个|点|项|种)[^，。；、\n]{0,14}?(?:建议|方法|办法|技巧|措施|方案|提示)|\b(\d+|one|two|three|four|five|six|seven|eight|nine|ten)\s+(?!(?:days?|months?|weeks?|years?)\b)(?:[\w-]+\s+){0,3}(?:tips?|suggestions?|recommendations?|pieces of advice)\b""",
        RegexOption.IGNORE_CASE)
    private val numbers = "one two three four five six seven eight nine ten".split(" ")
    // A count is tied to the requested suggestions, never to a reporting period.
    private fun requestedCount(match: MatchResult?): Int? {
        if (match == null) return 1
        val n = match.groupValues[1].ifEmpty { match.groupValues[2] }
        val value = n.toIntOrNull() ?: when {
            n == "两" -> 2
            n.length == 1 -> "零一二三四五六七八九十".indexOf(n)
            else -> numbers.indexOf(n)+1
        }
        return value.takeIf { it in 1..10 }
    }
    private val numbering = Regex("""^\s*(?:[-•]|(?:\d{1,2}|[一二三四五六七八九十])[.、)）:：](?!\d))\s*""")
    private val heading = Regex("""(?:对比结果|消费结构|统计结果|说明|解释|总结|分析|小结|(?:[一二两三四五六七八九十]+条)?(?:省钱|节省开支)?建议|tips?|suggestions?|summary|analysis|comparison)""",RegexOption.IGNORE_CASE)
    private val reason = Regex("""原因|由于|因为|因此|导致|说明|影响|反映|because|due to|driven by""",RegexOption.IGNORE_CASE)
    private val claim = Regex("""[0-9０-９%％¥￥$]|[零一二三四五六七八九十百千万]+[元块笔成]|去年|上月|上周|以往|曾经|历史|经常|已经|昨天|之前|过去|实际|花了|你有|last week|you spent|yesterday|previously""",RegexOption.IGNORE_CASE)
    private val tip = Regex("可以|可先|尝试|优先|减少|控制|设置|设定|避免|改用|尽量|选择|制定|提前|带饭|自带|改为|少买|少点|自制|比价|预留|\\b(?:try|consider|avoid|limit|plan|use|set|reduce|choose|bring|cook|pack|save)\\b",RegexOption.IGNORE_CASE)
    private const val missing = "未完成部分 · "
    private const val missingEn = "Incomplete · "
    fun incomplete(s: String) = "\n$missing" in s || "\n$missingEn" in s

    fun compose(goal: String, verified: String, rows: List<JsonObject>, model: String, mixed: Boolean,
                notes: Map<String,String>, zh: Boolean): String {
        fun tr(c: String,e: String) = if (zh) c else e
        fun JsonObject.text(k: String) = getValue(k).jsonPrimitive.content
        val first = rows.first()
        val unit = first.text("currency")
        val wantsBudget = budget.containsMatchIn(goal)
        val request = quantity.find(goal.lowercase())
        val wantsTips = request != null || advice.containsMatchIn(goal)
        val explains = analysis.containsMatchIn(goal)
        val summarizes = summary.containsMatchIn(goal)
        val compares = compare.containsMatchIn(goal)
        val lines = mutableListOf(verified)
        val gaps = mutableListOf<String>()
        var direction = 0
        if (rows.size == 2) {
            val sorted = rows.sortedBy { it.text("from") }
            val delta = sorted.last().text("total").toBigDecimal() - sorted.first().text("total").toBigDecimal()
            direction = delta.signum()
            lines += tr("后一期减前一期","Later minus earlier")+" · $unit "+delta.toPlainString()
        }
        if (wantsBudget) {
            // Never infer a budget from an arbitrary number in free text.
            val today = LocalDate.now(ZoneId.of(first.text("timeZone"))).toString()
            val body = notes.filterKeys { it in goal }.values.singleOrNull()?.trim().orEmpty()
            val value = Regex("""(?:Today's budget|今日预算|今天的预算)[:：]\s*$unit\s*([0-9]+(?:\.[0-9]{1,2})?)""",RegexOption.IGNORE_CASE)
                .matchEntire(body)?.groupValues?.get(1)
            if (rows.size == 1 && first.text("from")==today && first.text("to")==today &&
                first.text("categoryFilter")=="all" && value != null && (unit!="JPY" || '.' !in value)) {
                val left = value.toBigDecimal() - first.text("total").toBigDecimal()
                lines += tr("笔记预算","Note budget")+" $unit $value · "+tr("剩余","Remaining")+" $unit "+left.toPlainString()
            } else gaps += tr("缺少同日期、同币种的明确预算","No matching dated budget")
        }
        if (compares && !wantsBudget && rows.size < 2)
            gaps += tr("缺少可比较的另一组统计","Missing a second comparable total")
        val other = !wantsTips && !explains && !summarizes && !compares && !mixed && !wantsBudget && rows.size == 1
        if (other &&
            !Regex("另外|并且|同时|再给|再帮|还要|以及|然后|also|and then",RegexOption.IGNORE_CASE).containsMatchIn(goal)) return verified
        val terms = first.text("categoryTerms").split(';')
        val present = rows.flatMap { (it["categories"] as? JsonArray).orEmpty() }.map { it.jsonObject.text("category") }.toSet()
        val unsupported = terms.filter { it.substringBefore('=') !in present }.flatMap { it.split('=','|') }
        val prose = model.replace("*","").replace("__","").replace("`","")
            .split(Regex("[\n；;。]")).mapNotNull { raw ->
                val line = raw.trim()
                if (line.startsWith("#")) null else numbering.replace(line,"").trim()
            }.distinctBy { it.removePrefix("建议").trim().trimEnd('.','！','!').lowercase() }.filter { sentence ->
                sentence.length >= 3 && !heading.matches(sentence) && !sentence.startsWith('|') && !sentence.endsWith(':') &&
                    !sentence.endsWith('：') && !claim.containsMatchIn(sentence) &&
                    !(direction <= 0 && Regex("上涨|增长|更多|升高|增加了").containsMatchIn(sentence)) &&
                    !(direction >= 0 && Regex("下降|下跌|更少|减少了").containsMatchIn(sentence)) &&
                    unsupported.none { it.isNotBlank() && sentence.contains(it,true) }
            }
        val tips = prose.filter { tip.containsMatchIn(it) }
        val rest = prose - tips.toSet()
        val count = requestedCount(request)
        if (wantsTips && count == null)
            gaps += tr("仅支持核对一至十条建议","Only one to ten suggestions can be checked")
        else if (wantsTips && count != null && tips.size < count)
            gaps += tr("还缺 ${count-tips.size} 条可用建议","Supported suggestions ${tips.size} of $count")
        val reasons = rest.filter { reason.containsMatchIn(it) }
        if (explains && (rest.isEmpty() || (summarizes || "原因" in goal || "why" in goal.lowercase()) && reasons.isEmpty()))
            gaps += tr("缺少解释","Missing analysis")
        if (summarizes && (rest.isEmpty() || explains && rest.all { it in reasons }))
            gaps += tr("缺少总结","Missing summary")
        if (mixed && !wantsBudget || other)
            gaps += tr("其余请求需要核对来源","Other requested details need source verification")
        val commentary = buildList {
            if (explains || summarizes || rows.size == 2) addAll(rest)
            if (wantsTips) addAll(tips.take(count ?: 10))
        }
        if (commentary.isNotEmpty()) lines += tr("模型解读与建议（非账本事实）","Model commentary · not ledger facts") +
            "\n" + commentary.joinToString("\n") { "• $it" }
        if (gaps.isNotEmpty()) lines += tr(missing,missingEn) + gaps.joinToString(" · ")
        return lines.joinToString("\n")
    }
}
