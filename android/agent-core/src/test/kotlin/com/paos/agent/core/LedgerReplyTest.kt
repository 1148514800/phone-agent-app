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
}
