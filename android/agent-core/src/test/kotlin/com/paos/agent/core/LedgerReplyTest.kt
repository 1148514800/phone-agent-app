package com.paos.agent.core

import java.time.*
import kotlinx.serialization.json.*
import org.junit.Test

class LedgerReplyTest {
    private val zone = "Pacific/Kiritimati"
    private val day = LocalDate.now(ZoneId.of(zone))
    private val monday = day.minusDays(day.dayOfWeek.value-1L)
    private fun read(goal: String, from: LocalDate=day, to: LocalDate=day, facts: SourceFacts=SourceFacts(),
                     version: Int=7, amount: String="19.84", all: Boolean=false): SourceFacts {
        val args = buildJsonObject {
            if (all) put("period","all") else { put("from",from.toString()); put("to",to.toString()) }
        }
        facts.observe("local","expense.summary",args,buildJsonObject {
            put("version",version); put("timeZone",zone); put("categoryFilter","all"); put("currency","CNY")
            put("unit","major"); put("total",amount); put("count",1)
            put("categoryTerms","food=餐饮;transport=交通;shopping=购物")
            put("from",from.toString()); put("to",to.toString())
            put("sourceFact","$from – $to CNY $amount")
            put("categories",buildJsonArray { add(buildJsonObject {
                put("category","food"); put("total",amount); put("percent","100"); put("count",1)
            }) })
        },goal)
        return facts
    }

    @Test fun dates() {
        for ((text,from,to) in listOf(Triple("最近三天",day.minusDays(2),day),
            Triple("过去七天",day.minusDays(7),day.minusDays(1)),Triple("上个周末",monday.minusDays(2),monday.minusDays(1)))) {
            check(read(text,from,to).validRead(text))
            check(!read(text,from,to.plusDays(1)).validRead(text))
            check(!read(text,LocalDate.of(1,1,1),LocalDate.of(9999,12,31),all=true).validRead(text))
            check(!read(text,from,to,all=true).validRead(text))
        }
        check(LedgerDates.ranges("消费总计",day)?.isEmpty()==true)
        for (text in listOf("这几天","最近一段时间","过去两个月","2025-02-30","最近三天不含今天","周末","2026/11/8"))
            check(!read(text).validRead(text)) { text }
    }

    @Test fun datedTitlesMustAgree() {
        val goal = "今天支出统计"
        val f = read(goal)
        fun ok(facts:SourceFacts,g:String,title:String):Boolean {
            val body = facts.bind(buildJsonObject { put("title",title); put("content","@sourceFact") })
            return facts.permits(g,body)
        }
        check(ok(f,goal,"PAOS Expense 今日支出统计 · $day"))
        check(!ok(f,goal,"今日支出统计 · ${day.minusDays(1)}"))
        val m = YearMonth.from(day)
        val month = read("本月合计",m.atDay(1),m.atEndOfMonth())
        check(ok(month,"本月合计","本月合计（$m）"))
        check(!ok(month,"本月合计","本月合计（${m.minusMonths(1)}）"))
        check(!ok(f,goal,"今日支出统计 · $m"))
    }

    @Test fun visibleOutput() {
        val q = "今天花了多少钱？根据消费情况再给我三条节省开支的建议。"
        val f = read(q)
        val tips = "CNY 99999。购物经常超支。1. 试着减少外卖。2. 优先自带午饭。3. 提前规划菜单。"
        val answer = f.summaryReply(q,tips)!!
        check(listOf("19.84","减少外卖","自带午饭","规划菜单").all { it in answer } &&
            listOf("99999","购物","未完成").none { it in answer }) { answer }
        check(SummaryAnswer.incomplete(f.summaryReply(q,"花了 19.84")!!))
        val plain = f.summaryReply("今天花了多少钱？","支出9999")!!
        check("19.84" in plain && "9999" !in plain)
        val structure = f.summaryReply("今天消费分类并解释消费结构","餐饮占主导。购物也很多。")!!
        check("餐饮占主导" in structure && "购物" !in structure)
        val note = "00000000-0000-0000-0000-000000000001"
        val ask = "查预算笔记 $note 今天消费后剩余额度并提供建议"
        f.note(note,"Today's budget: CNY 50.00")
        val multi = f.summaryReply(ask,"预算999。优先自带午饭。",true)!!
        check("30.16" in multi && "999" !in multi && "自带午饭" in multi) { multi }
        val compare = f.summaryReply("读取预算笔记 $note，对比 PAOS Expense 今天的实际支出和预算。",
            "*对比结果**\n预算 CNY 100。建议设置上限。",true)!!
        check("30.16" in compare && "CNY 100" !in compare && "对比结果" !in compare && "*" !in compare &&
            "模型解读" !in compare && !SummaryAnswer.incomplete(compare)) { compare }
        f.note(note,"USD 900")
        check(SummaryAnswer.incomplete(f.summaryReply(ask,tips,true)!!))
    }

    @Test fun compareOnlyMatchingVersions() {
        val goal = "比较本周与上周消费"
        for (v in listOf(7,8)) {
            val f = read(goal,monday,monday.plusDays(6))
            check(!f.validRead(goal))
            read(goal,monday.minusDays(7),monday.minusDays(1),f,v,"8.00")
            val answer = f.summaryReply(goal,"有增长。差额777元")
            if (v==7) check(answer!=null && "11.84" in answer && "有增长" in answer && "777" !in answer)
            else check(answer==null)
        }
    }

    @Test fun rangesUseLedgerCivilDays() {
        val leap = LocalDate.of(2024,3,1)
        val newYear = LocalDate.of(2024,1,1)
        check(LedgerDates.ranges("最近三天",leap) == listOf(LocalDate.of(2024,2,28) to leap))
        check(LedgerDates.ranges("过去七天",newYear) == listOf(LocalDate.of(2023,12,25) to LocalDate.of(2023,12,31)))
        check(LedgerDates.ranges("上个周末",newYear) == listOf(LocalDate.of(2023,12,30) to LocalDate.of(2023,12,31)))
        for (q in listOf("最近几天","近期","这阵子过去的支出","recent expenses","spending lately","2025-01-01 至 2024-01-01"))
            check(LedgerDates.ranges(q,leap) == null) { q }
    }

    @Test fun suggestionCountAndMarkdown() {
        val f = read("今天的消费")
        val goal = "查询今天的消费，并给我五条节省开支的建议。"
        val short = f.summaryReply(goal,"### 建议\n**对比结果**\n1. **优先自带午饭**。\n2. 优先自带午饭。控制在99元。")!!
        check("还缺 4 条" in short && "对比结果" !in short && "*" !in short && "99" !in short) { short }
        val tips = "**建议**\n1. 优先自带午饭。2. 减少外卖。3. 提前规划菜单。4. 设定上限。5. 尽量比价。"
        val good = f.summaryReply(goal,tips)!!
        check(!SummaryAnswer.incomplete(good) && good.count { it == '•' } == 5 && "*" !in good) { good }
        for (quantity in listOf("5","五","两","十","11","十一"))
            check(SummaryAnswer.incomplete(f.summaryReply("今天的消费和${quantity}条建议","优先自带午饭")!!))
        val plain = f.summaryReply("今天消费情况如何？","今天花了999元")!!
        check(!SummaryAnswer.incomplete(plain) && "999" !in plain)
        val en = "Today's spending and two savings tips"
        check(SummaryAnswer.incomplete(f.summaryReply(en,"Try meal planning")!!))
        check(!SummaryAnswer.incomplete(f.summaryReply(en,"1. Try meal planning\n2. Pack lunch")!!))
        val three = read("最近三天",day.minusDays(2),day)
        check(!SummaryAnswer.incomplete(three.summaryReply("最近三天消费和一条建议","试着减少外卖")!!))
        check(!SummaryAnswer.incomplete(three.summaryReply("last three days spending and tips","Pack lunch")!!))
    }

    @Test fun separateAdditionalGoals() {
        val f = read("今天消费")
        val both = "查询今天消费，总结并解释原因，再给一条建议"
        val summary = "餐饮占主导。"
        val why = "主要是因为午饭费用集中。"
        val tip = "建议优先自带午饭。"
        check("缺少解释" in f.summaryReply(both,summary+tip)!!)
        check("缺少总结" in f.summaryReply(both,why+tip)!!)
        check("还缺 1 条" in f.summaryReply(both,summary+why)!!)
        check(!SummaryAnswer.incomplete(f.summaryReply(both,summary+why+tip)!!))
        check(SummaryAnswer.incomplete(f.summaryReply("对比今天的消费","### **对比结果**\n有增长")!!))
        check(SummaryAnswer.incomplete(f.summaryReply("今天消费和总结","**消费结构**\n### 总结\n • \n**")!!))
    }
}
