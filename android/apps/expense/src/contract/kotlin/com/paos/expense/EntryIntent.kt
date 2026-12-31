package com.paos.expense

import java.time.*

/** Shared by the interactive confirmation and the ledger. Unsupported wording requires clarification. */
object EntryIntent {
    private val money = Regex("""(?:CNY|USD|JPY)\s*[0-9]+(?:\.[0-9]+)?|[0-9]+(?:\.[0-9]+)?\s*(?:美元|日元|人民币|块钱|块|元|CNY|USD|JPY)""",RegexOption.IGNORE_CASE)
    private val dates = Regex("""今天|今日|昨天|[0-9]{4}-[0-9]{2}-[0-9]{2}|today|yesterday""",RegexOption.IGNORE_CASE)
    private val times = Regex("""[0-9]{2}:[0-9]{2}""")
    private val categories = mapOf("food" to "餐饮|午饭|早饭|晚饭|咖啡|food|lunch|coffee",
        "transport" to "交通|地铁费|地铁|公交|打车|transport|subway","shopping" to "购物|shopping",
        "entertainment" to "娱乐|entertainment","housing" to "居住|housing","daily" to "日常生活|daily living","other" to "其他|other")
    private val request = Regex("""记账|记一笔|记录一笔|记一下|记录一下|记到账本里|\b(?:record|log) (?:an? )?expense\b|confirm separate entry|确认另记一笔""",RegexOption.IGNORE_CASE)
    private val filler = Regex("""确认另记一笔|记录一笔|记一笔|记账|记一下|记录一下|记到账本里|的|请|帮我|金额|消费|买了?|花了?|支出|一杯|坐|confirm separate entry|(?:record|log) (?:an? )?expense|for|spent|[、，,。.!！\s]""",RegexOption.IGNORE_CASE)
    private val labels = categories.mapValues { Regex(it.value, RegexOption.IGNORE_CASE) }
    private fun recognized(rest: String) = labels.filterValues { it.containsMatchIn(rest) }.keys
    fun label(id: String, zh: Boolean) = if (zh) categories[id]?.substringBefore('|') ?: id else id
    fun defaultDate(goal: String) = !dates.containsMatchIn(goal)
    fun separate(goal: String) = goal.contains("确认另记一笔") || goal.contains("confirm separate entry",true)
    fun valid(a: Map<String,String>, clock: Clock = Clock.systemUTC()): Boolean = runCatching {
        val goal = a.getValue("originalRequest").trim()
        if (goal.length !in 1..180 || a.values.any { it.any { ch -> ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt() } }) return false
        val match = money.findAll(goal).singleOrNull() ?: return false
        if (goal.getOrNull(match.range.first - 1) == '.') return false
        val value = match.value
        val code = when {
            value.contains("美元") || value.contains("USD",true) -> "USD"
            value.contains("日元") || value.contains("JPY",true) -> "JPY"
            else -> "CNY"
        }
        val amount = a.getValue("amount")
        val supplied = value.filter { it.isDigit() || it == '.' }.toBigDecimal()
        val scale = if (code=="JPY") 0 else 2
        if (supplied.scale() > scale || supplied.movePointRight(scale).longValueExact() <= 0) return false
        if (a["currency"] != code || !decimal.matches(amount) ||
            amount.toBigDecimal().compareTo(supplied) != 0 ||
            amount.toBigDecimal().scale() > scale) return false
        val today = LocalDate.now(clock.withZone(ZoneId.of(a.getValue("timeZone"))))
        val marks = dates.findAll(goal).map { it.value.lowercase() }.toList()
        if (marks.size > 1) return false
        val date = when(val mark = marks.firstOrNull()) {
            null,"今天","今日","today" -> today
            "昨天","yesterday" -> today.minusDays(1)
            else -> LocalDate.parse(mark)
        }
        val time = times.findAll(goal).map { it.value }.toList()
        if (date > today || date.toString()!=a["date"] || time.size > 1 || (time.firstOrNull() ?: "12:00") != a["time"] ||
            a["timeSource"] != (if (time.isEmpty()) "default" else "user")) return false
        val local = date.atTime(LocalTime.parse(a.getValue("time")))
        if (ZoneId.of(a.getValue("timeZone")).rules.getValidOffsets(local).size != 1) return false
        if (!request.containsMatchIn(goal)) return false
        var rest = times.replace(dates.replace(money.replace(goal,""),""),"")
        val cat = recognized(rest).singleOrNull() ?: return false
        if (a["category"] != cat) return false
        rest = labels.getValue(cat).replace(rest,"")
        // Closed vocabulary keeps quotes, negations, prices, conditions, extra amounts and dates out.
        val unused = filler.replace(rest,"")
        unused.isEmpty() && listOf("note","title").all { a[it].isNullOrEmpty() || a.getValue(it) in goal }
    }.getOrDefault(false)

    // Only a missing field in an otherwise verifiable request may be completed locally.
    // Never seed that field with a model guess.
    fun missing(a: Map<String,String>): String? {
        val goal = a["originalRequest"] ?: return null
        if (money.findAll(goal).count() == 1 &&
            recognized(goal).isEmpty() &&
            valid(a + mapOf("category" to "food","originalRequest" to (goal + "餐饮")))) return "category"
        if (!money.containsMatchIn(goal) && a["currency"] in setOf("USD","CNY","JPY") &&
            valid(a + mapOf("amount" to "1","originalRequest" to (goal + " " + a["currency"] + " 1")))) return "amount"
        return null
    }

    // Conversation hint only. A reply produces another user request, never a tool argument
    // or a substitute for valid(), review, duplicate checks or final approval.
    enum class Gap { AMOUNT, CURRENCY, CATEGORY, DATE, TIME }

    private fun bare(text: String) = decimal.matches(text) && text.toBigDecimal().signum() > 0
    private val decimal = Regex("""[0-9]+(?:\.[0-9]+)?""")
    private fun bareAmount(goal: String): MatchResult? {
        // Mask dates and times in place so a repeated digit won't modify the date.
        val body = times.replace(dates.replace(goal) { " ".repeat(it.value.length) }) { " ".repeat(it.value.length) }
        return decimal.findAll(body).singleOrNull()?.takeIf {
            bare(it.value) && body.getOrNull(it.range.first - 1) != '.'
        }
    }

    fun gap(goal: String): Gap? {
        if (goal.length !in 1..180 || !request.containsMatchIn(goal) || goal.any(Char::isISOControl)) return null
        val amounts = money.findAll(goal).toList()
        val days = dates.findAll(goal).toList()
        val hours = times.findAll(goal).toList()
        val body = times.replace(dates.replace(money.replace(goal,""),""),"")
        val cats = recognized(body)
        val residue = cats.fold(body) { rest, cat -> labels.getValue(cat).replace(rest,"") }
        // Bare numbers count as amounts only if the request is otherwise closed.
        if (amounts.isEmpty() && cats.size == 1) {
            val number = bareAmount(goal)
            if (number != null && filler.replace(residue.replaceFirst(number.value,""),"").isEmpty())
                return Gap.CURRENCY
            if (filler.replace(residue,"").isEmpty()) return Gap.AMOUNT
            return null
        }
        if (filler.replace(residue,"").isNotEmpty() || cats.size > 1) return null
        return when {
            amounts.size > 1 -> Gap.AMOUNT
            amounts.isEmpty() -> null
            cats.isEmpty() -> Gap.CATEGORY
            days.size > 1 || days.any { day -> day.value.first().isDigit() &&
                runCatching { LocalDate.parse(day.value) }.isFailure } -> Gap.DATE
            hours.size > 1 || hours.any { runCatching { LocalTime.parse(it.value) }.isFailure } -> Gap.TIME
            else -> null
        }
    }

    fun supplement(goal: String, reply: String): String? {
        if (reply.length !in 1..60) return null
        return when (gap(goal)) {
            Gap.AMOUNT -> if (money.matches(reply) || bare(reply)) money.replace(goal,"") + " " + reply else null
            Gap.CURRENCY -> {
                val unit = reply.uppercase()
                if (!unit.all(Char::isLetter) || !money.matches("1$unit")) return null
                val amount = bareAmount(goal) ?: return null
                goal.replaceRange(amount.range,amount.value + unit)
            }
            Gap.CATEGORY -> if (labels.values.any { it.matches(reply) }) "$goal $reply" else null
            Gap.DATE -> if (dates.matches(reply)) dates.replace(goal,"") + " " + reply else null
            Gap.TIME -> if (times.matches(reply)) times.replace(goal,"") + " " + reply else null
            null -> null
        }
    }

    fun correct(original: String, reply: String): String? {
        val amounts = Regex("""不是([0-9.]+)元[，,]?是([0-9.]+)元[。.]?""").matchEntire(reply)
        if (amounts != null && money.findAll(original).singleOrNull()?.value == amounts.groupValues[1]+"元")
            return money.replace(original,amounts.groupValues[2]+"元")
        val target = Regex("""这笔应该算(.+?)[。.]?""").matchEntire(reply)?.groupValues?.get(1) ?: return null
        if (categories.values.none { it.substringBefore('|') == target }) return null
        val old = categories.values.map(::Regex).filter { it.containsMatchIn(original) }.singleOrNull() ?: return null
        return old.replace(original,target)
    }
}
