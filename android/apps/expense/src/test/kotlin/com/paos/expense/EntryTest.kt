package com.paos.expense

import org.junit.Test
import java.time.*

class EntryTest {
    @Test fun chatSupplementRetainsSuppliedFieldsButIsNeverAnApproval() {
        val original = "今天午饭帮我记账"
        check(EntryIntent.gap(original) == EntryIntent.Gap.AMOUNT)
        check(EntryIntent.supplement(original,"不要记账") == null)
        check(EntryIntent.supplement(original,"48元或50元") == null)
        val amount = checkNotNull(EntryIntent.supplement(original,"48"))
        check(EntryIntent.gap(amount) == EntryIntent.Gap.CURRENCY)
        check(EntryIntent.supplement(amount,"9元") == null)
        check(EntryIntent.supplement(amount,"元") == "$original 48元")
        check(EntryIntent.supplement("log expense lunch 45.50","usd") == "log expense lunch 45.50USD")
        check(EntryIntent.supplement("记账 2026-12-30 12:33 午饭 12","日元") == "记账 2026-12-30 12:33 午饭 12日元")
        check(EntryIntent.supplement("昨天记账48元","交通") == "昨天记账48元 交通")
        check(EntryIntent.supplement("昨天记账48元","今天") == null)
        check(EntryIntent.gap("记账午饭48元、50元") == EntryIntent.Gap.AMOUNT)
        check(EntryIntent.gap("记账今天昨天午饭48元") == EntryIntent.Gap.DATE)
        check(EntryIntent.gap("记账2025-02-29午饭48元") == EntryIntent.Gap.DATE)
        check(EntryIntent.gap("记账29:32午饭48元") == EntryIntent.Gap.TIME)
        val corrected = checkNotNull(EntryIntent.supplement("记账午饭48元、50元","45元"))
        check("48" !in corrected && "50" !in corrected && "45元" in corrected)
        check(EntryIntent.supplement(corrected,"50元") == null)
        for (text in listOf("午饭48元贵吗？","今天午饭花了48元。","今天午饭48元，不要记账。","如果午饭花了48元，就记账。",
            "不要记账午饭","记账午饭48元或50元，暂时不确定","修改昨天记账的午饭","把已记账的午饭改为50元",
            "修改原记录","请记账午饭48元","记账午饭-48","记账午饭4 8","记账午饭.48","午饭48元记账？")) {
            check(EntryIntent.gap(text) == null && EntryIntent.supplement(text,"48元") == null) { text }
        }
    }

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
