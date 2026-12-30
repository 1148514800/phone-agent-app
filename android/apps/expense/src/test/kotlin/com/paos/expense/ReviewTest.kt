package com.paos.expense

import kotlinx.serialization.json.*
import org.junit.Test
import java.time.*

class ReviewTest {
    private val day = LocalDate.now(ZoneId.of("Asia/Shanghai"))
    private fun row(goal: String, amount: String="48", category: String="food", currency: String="CNY") = buildJsonObject {
        put("timeZone","Asia/Shanghai"); put("date",if ("昨天" in goal) day.minusDays(1).toString() else day.toString())
        put("currency",currency); put("ledgerVersion",7); put("amount",amount); put("category",category)
        put("time","12:00"); put("timeSource","default"); put("originalRequest",goal)
    }

    @Test fun commonPhrasing() {
        for (candidate in listOf(row("今天午饭花了48元，帮我记一下。"),row("昨天坐地铁花了8元，帮我记账。","8","transport"),
            row("记一笔25.50元的交通消费。","25.50","transport"),row("帮我记一下今天的午饭，48元。"),
            row("今天打车花了32块，记到账本里。","32","transport"),row("昨天买咖啡花了25元，记录一下。","25"),
            row("帮我记一笔8元的地铁费。","8","transport"),row("午饭48日元记账",currency="JPY"),
            row("午饭48美元记账",currency="USD"))) check(EntryReview.verified(candidate)) { candidate }
        for (bad in listOf("午饭花了48元","午饭48元吗，记账？","帮我记一下午饭48","记账午饭48元和25元",
            "不要记录一下午饭48元","记一笔午饭48日元","午饭48美元记到账本里","午饭不是45元是48元，帮我记一下",
            "记一笔午饭48.000元","记一笔午饭-48元","记一笔午饭.48元","请记一笔午饭 4 8元","记一笔今天昨天午饭48元")) {
            val a = row(bad)
            check(!EntryReview.verified(a) && EntryIntent.missing(EntryReview.fields(a))==null) { bad }
        }
    }

    @Test fun revisionBindsEveryField() {
        val a = row("午饭48元记账")
        val form = EntryReview.fields(a).filterKeys { it in EntryReview.editable } + mapOf("amount" to "25.50",
            "time" to "18:09","category" to "transport","date" to day.minusDays(1).toString(),"title" to "晚车","note" to "同事垫付")
        val reviewed = EntryReview.revise(a,form,false)!!
        check(EntryReview.verified(reviewed) && !EntryIntent.valid(EntryReview.fields(reviewed)))
        for (k in reviewed.keys) check(!EntryReview.verified(JsonObject(reviewed+(k to JsonPrimitive("changed"))))) { k }
        for (bad in listOf("amount" to "0","amount" to "25.501","time" to "29:00","category" to "madeup",
            "date" to day.plusDays(1).toString(),"note" to "\u202e","currency" to "USD"))
            check(EntryReview.revise(a,form+bad,false)==null) { bad }
        for ((goal,field) in listOf("帮我记账48元" to "category","今天午饭记账" to "amount")) {
            val r = row(goal)
            check(EntryIntent.missing(EntryReview.fields(r))==field)
            check(EntryReview.revise(r,form+(field to ""),false)==null)
            check(EntryReview.revise(r,form,false)!=null)
        }
        check(EntryReview.revise(row("不要记账午饭48元"),form,false)==null)
        check(EntryReview.revise(a,form,true)!=reviewed)
    }
}
