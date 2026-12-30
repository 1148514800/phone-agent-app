package com.paos.agent.core

import kotlinx.serialization.json.*
import java.time.*

/** Rebuild financial facts from pinned reads. Keep non-numeric commentary separate. */
internal object SummaryAnswer {
    private val advice = Regex("建议|省钱|节省|如何|怎么|advice|tips?|suggest|recommend",RegexOption.IGNORE_CASE)
    private val analysis = Regex("解释|分析|总结|原因|结构|评价|explain|analy[sz]|summari[sz]",RegexOption.IGNORE_CASE)
    private val budget = Regex("预算|budget",RegexOption.IGNORE_CASE)
    private val numbering = Regex("""^\s*(?:[-*•]|[123一二三][.、)）:：])\s*""")
    private val claim = Regex("""[0-9０-９%％¥￥$]|[零一二三四五六七八九十百千万]+[元块笔成]|去年|上月|上周|以往|曾经|历史|经常|已经|昨天|之前|过去|实际|花了|你有|last week|you spent|yesterday|previously""",RegexOption.IGNORE_CASE)
    private val tip = Regex("可|建议|尝试|优先|减少|控制|设置|设定|避免|改用|尽量|选择|制定|提前|带饭|try|consider|avoid|limit|plan|use |set |reduce|choose",RegexOption.IGNORE_CASE)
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
        val wantsTips = advice.containsMatchIn(goal)
        val explains = analysis.containsMatchIn(goal)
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
        if (!wantsTips && !explains && !mixed && !wantsBudget && rows.size==1 &&
            !Regex("另外|并且|同时|再给|再帮|还要|以及|然后|另外|also|and then",RegexOption.IGNORE_CASE).containsMatchIn(goal)) return verified
        val terms = first.text("categoryTerms").split(';')
        val present = rows.flatMap { (it["categories"] as? JsonArray).orEmpty() }.map { it.jsonObject.text("category") }.toSet()
        val unsupported = terms.filter { it.substringBefore('=') !in present }.flatMap { it.split('=','|') }
        val prose = model.split(Regex("[\n；;。]")).map { numbering.replace(it.trim(),"") }.distinct().filter { sentence ->
            sentence.length >= 3 && !sentence.startsWith('|') && !sentence.endsWith(':') &&
                !sentence.endsWith('：') && !claim.containsMatchIn(sentence) &&
                !(direction <= 0 && Regex("上涨|增长|更多|升高|增加了").containsMatchIn(sentence)) &&
                !(direction >= 0 && Regex("下降|下跌|更少|减少了").containsMatchIn(sentence)) &&
                unsupported.none { it.isNotBlank() && sentence.contains(it,true) }
        }
        val tips = prose.filter { tip.containsMatchIn(it) }
        val rest = prose - tips.toSet()
        val count = if (Regex("三条|3条|three|3 tips",RegexOption.IGNORE_CASE).containsMatchIn(goal)) 3 else 1
        if (wantsTips && tips.size < count) gaps += tr("缺少足够的可用建议","Not enough supported suggestions")
        if (explains && rest.isEmpty()) gaps += tr("缺少可核对的解释","Missing analysis")
        if (mixed && !wantsBudget || !wantsTips && !explains && !mixed && !wantsBudget && rows.size==1 && prose.isEmpty())
            gaps += tr("其余请求需要核对来源","Other requested details need source verification")
        if (prose.isNotEmpty()) lines += tr("模型解读与建议（非账本事实）","Model commentary · not ledger facts") +
            "\n" + prose.joinToString("\n") { "• $it" }
        if (gaps.isNotEmpty()) lines += tr(missing,missingEn) + gaps.joinToString(" · ")
        return lines.joinToString("\n")
    }
}
