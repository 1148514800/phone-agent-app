package com.paos.expense

import org.junit.Test
import java.time.*

class EntryTest {
    @Test fun onlyExactSingleExplicitPurchases() {
        val clock = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"),ZoneOffset.UTC)
        val a = mapOf("date" to "2026-12-30","time" to "12:00","timeSource" to "default",
            "amount" to "48.00","currency" to "CNY","category" to "food","timeZone" to "Asia/Shanghai")
        fun valid(goal: String, vararg fields: Pair<String,String>) =
            EntryIntent.valid(a+fields+("originalRequest" to goal),clock)
        val goal = "今天午饭花了48元，帮我记账"
        check(valid(goal))
        check(valid("昨天坐地铁花了8元，帮我记账","amount" to "8","category" to "transport","date" to "2026-12-29"))
        check(valid("记一笔交通消费，金额25.50元","amount" to "25.50","category" to "transport"))
        check(valid("今天买咖啡花了30元，帮我记账","amount" to "30"))
        check(valid("log expense lunch USD 48","currency" to "USD"))
        for (bad in listOf("帮我记账午饭48.000元","午饭48元多少钱","今天午饭花了48元","不要记账午饭48元","帮我记账午饭48元或49元",
            "帮我记账48元","昨天午饭48元记账","明天午饭48元记账","上周午饭48元记账","帮我记账午饭-48元",
            "记一笔咖啡48美元","如果午饭48元就记账","出行午饭48元记账","记账午饭48元？"))
            check(!valid(bad)) { bad }
        for (field in listOf("amount" to "48.01","category" to "transport","currency" to "JPY","title" to "invented",
            "time" to "10:01","timeSource" to "user","amount" to "48.000","note" to "injected"))
            check(!valid(goal,field))
        check(valid(EntryIntent.correct(goal,"不是48元，是45元。")!!,"amount" to "45"))
        check(valid(EntryIntent.correct(goal,"这笔应该算交通。")!!,"category" to "transport"))
        check(EntryIntent.correct(goal,"不是78元，是45元。")==null)
    }
}
