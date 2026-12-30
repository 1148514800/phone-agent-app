package com.paos.agent.core

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceFactsTest {
    private val id = "b7b858de-f9b3-4732-bb99-08f24b49f74e"
    private val fact = "$id v1 · 2025-02-03 · food · CNY 12.34"
    private val source = buildJsonObject { put("sourceFact",fact); put("version",1) }
    private fun body(text: String) = buildJsonObject { put("description",text) }

    @Test fun sourceMustBeBoundAndUnchanged() {
        val set = SourceFacts()
        assertFalse(set.permits(id,body(fact)))
        set.observe("scope","ledger.get",body(id),source,id)
        assertTrue(set.permits(id,body(fact)))
        assertFalse(set.permits("将统计写入笔记",body(fact)))
        assertEquals(body(fact),set.bind(body("@sourceFact")))
        assertFalse(set.permits(id,set.bind(body("total @sourceFact"))))
        for (other in listOf("2025-02-04",id.replace("b7","c7"))) assertFalse(set.permits(other,body(fact)))
        for (wrong in listOf("1234","19.84","7.50")) assertFalse(set.permits(id,body(fact.replace("12.34",wrong))))
        assertFalse(set.permits(id,body(fact.replace("CNY","JPY"))))
        set.observe("scope","ledger.get",body(id),JsonObject(source + ("version" to JsonPrimitive(2))),id)
        assertFalse(set.permits(id,body(fact)))
    }

    @Test fun namedUnknownExtensionIsSelectedAlongsideKnownApps() {
        assertEquals(setOf("paos.fresh","paos.notes"),CapabilityDemand.select("将PAOS Fresh 今天的统计写入笔记"))
        assertEquals(emptySet<String>(),CapabilityDemand.select("你好"))
    }

    @Test fun partialPagesAndWrongPeriodsCannotSupportTotals() {
        val set = SourceFacts()
        set.observe("scope","ledger.list",body(id),buildJsonObject { put("hasMore",true); put("version",1) },"")
        assertTrue(set.partialClaim("全部消费合计 12.34"))
        assertFalse(set.permits("",body(fact)))
        set.observe("scope","ledger.summary",body(id),buildJsonObject {
            put("sourceFact",fact); put("version",1); put("timeZone","UTC")
            put("from","2001-01-01"); put("to","2001-01-31")
        },"今天的统计")
        assertFalse(set.permits("今天的统计",body(fact)))
    }

    private val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
    private fun summary(goal: String, category: String, start: java.time.LocalDate, end: java.time.LocalDate,
                        facts: SourceFacts = SourceFacts(), unit: String = "major"): SourceFacts {
        val range = buildJsonObject {
            put("from",start.toString()); put("to",end.toString())
            if (category != "all") put("category",category)
        }
        facts.observe("scope","ledger.summary",range,buildJsonObject {
            put("version",7); put("unit",unit); put("timeZone","UTC"); put("currency","CNY")
            put("from",start.toString()); put("to",end.toString()); put("categoryFilter",category)
            put("categoryTerms","food=餐饮;transport=交通;shopping=购物")
            put("total","12.34"); put("sourceFact","$start – $end $category CNY 12.34")
        },goal)
        return facts
    }

    @Test fun scopeAndDestinationMustMatchBeforeAnyApproval() {
        val goal = "将本月餐饮支出统计整理成笔记"
        val first = today.withDayOfMonth(1)
        val last = first.plusMonths(1).minusDays(1)
        fun ok(f: SourceFacts,title: String = "餐饮",g: String = goal) =
            f.permits(g,f.bind(buildJsonObject { put("title",title); put("content","@sourceFact") }))
        val good = summary(goal,"food",first,last)
        assertTrue(ok(good))
        for (bad in listOf("全部交通","购物","USD 12.34","CNY 1234","上月餐饮","单笔")) assertFalse(ok(good,bad))
        assertFalse(ok(summary(goal,"all",first,last)))
        assertFalse(ok(summary("交通统计","shopping",first,last),"交通","交通统计"))
        assertFalse(ok(summary(goal,"food",first,last,unit="minor")))
        assertFalse(ok(summary(goal,"food",first.minusMonths(1),first.minusDays(1))))
        val exact = "$first 至 $last 统计"
        assertFalse(ok(summary(exact,"all",first,last.plusDays(1)),"统计",exact))
        val monday = today.minusDays(today.dayOfWeek.value - 1L)
        for ((label,from,to) in listOf(Triple("今天",today,today),Triple("昨天",today.minusDays(1),today.minusDays(1)),
            Triple("上周",monday.minusWeeks(1),monday.minusDays(1)),Triple("本周",monday,monday.plusDays(6)))) {
            assertTrue(ok(summary(label,"all",from,to),"统计",label))
            assertFalse(ok(summary(label,"all",from,to.plusDays(1)),"统计",label))
        }
        val corrected = summary(goal,"all",first,last)
        assertTrue(ok(summary(goal,"food",first,last,corrected)))
        val ambiguous = summary("统计","all",first,last)
        assertFalse(ok(summary("统计","all",today,today,ambiguous),"统计","统计"))
    }

    @Test fun readScopeAndWriteInvalidation() {
        val goal = "今天餐饮合计"
        val ok = summary(goal,"food",today,today)
        assertTrue(ok.validRead(goal))
        assertFalse(ok.validRead("今天交通合计"))
        assertFalse(ok.validRead("昨天餐饮合计"))
        assertFalse(ok.validRead("今天餐饮合计 $id"))
        ok.invalidate("scope")
        assertFalse(ok.validRead(goal))
        assertFalse(summary(goal,"all",today,today).validRead(goal))
    }

    @Test fun calendarDatesAreNotEvidenceOfPurpose() {
        fun checkTrip(end: java.time.LocalDate):SourceFacts {
            val f = SourceFacts()
            val event = buildJsonObject {
                put("eventId",id); put("startAt","${today}T08:00Z"); put("endAt","${today.plusDays(1)}T10:00Z")
            }
            f.event(event,event)
            return summary("统计", "all",today,end,f)
        }
        assertTrue(checkTrip(today).invalidCalendarClaim("同期合计"))
        val full = checkTrip(today.plusDays(1))
        assertFalse(full.invalidCalendarClaim("同期合计"))
        assertTrue(full.invalidCalendarClaim("确认为旅行消费"))
    }

    @Test fun sameTitlesDoNotSubstituteForIdentityOrRevision() {
        val goal = "将这笔 $id 的详情写入待办"
        fun SourceFacts.detail(key: String, revision: Int = 1, queryId: String = key) {
            observe("scope","ledger.get",buildJsonObject { put("id",queryId) },buildJsonObject {
                put("id",key); put("title","Sample"); put("revision",revision); put("version",7)
                put("spentAt","2025-02-03T12:00:00Z"); put("timeZone","UTC")
                put("categoryTerms","food=餐饮"); put("category","food")
                put("unit","major"); put("currency","CNY"); put("amount","12.34")
                put("sourceFact",fact.replace(id,key).replace("v1","v$revision"))
            },goal)
        }
        val other = id.replace("b7","c7")
        val f = SourceFacts()
        f.detail(other)
        assertFalse(f.permits(goal,body(fact.replace(id,other))))
        f.detail(id)
        assertTrue(f.permits(goal,body(fact)))
        fun withTitle(title:String) = JsonObject(body(fact) + ("title" to JsonPrimitive(title)))
        assertTrue(f.permits(goal,withTitle("报销准备：02-03 餐饮 CNY 12.34")))
        assertFalse(f.permits(goal,withTitle("报销准备：02-04 餐饮 CNY 12.34")))
        assertFalse(f.permits(goal,withTitle("报销准备：02-03 餐饮 CNY 12.35")))
        assertFalse(f.permits(goal,withTitle("报销准备：02-03 11:00 餐饮 CNY 12.34")))
        f.detail(id,2)
        assertFalse(f.permits(goal,body(fact)))
        assertFalse(SourceFacts().apply { detail(id,queryId=other) }.permits(goal,body(fact)))
    }
}
