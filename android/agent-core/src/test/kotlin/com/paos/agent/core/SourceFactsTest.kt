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
}
