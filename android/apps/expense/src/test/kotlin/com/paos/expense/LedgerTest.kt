package com.paos.expense

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class LedgerTest {
    @Test fun exactMinorUnitsAndLimits() {
        assertEquals(30L,Money.CNY.parse("0.1")+Money.CNY.parse("0.20"))
        assertEquals("0.10",Money.USD.show(10L))
        assertEquals("500",Money.JPY.show(500L))
        assertEquals(Long.MAX_VALUE,Money.CNY.parse("92233720368547758.07"))
        for (bad in listOf("0","0.00","-1",".01","1e6","1.001","NaN","92233720368547758.08"))
            assertTrue(runCatching { Money.CNY.parse(bad) }.isFailure)
        assertTrue(runCatching { Money.JPY.parse("1.0") }.isFailure)
    }

    @Test fun totalsBeyondLongAreExact() {
        val rows = listOf(Category.food,Category.transport).map { Charge(Long.MAX_VALUE,it,0) }
        val s = Stats(rows,ZoneOffset.UTC)
        assertEquals("184467440737095516.14",Money.USD.show(s.total))
        assertEquals(s.total,s.categories.values.reduce { a,b -> a+b })
        assertEquals(s.total,s.days.values.single())
        assertEquals("50.0",s.percent(s.categories.getValue(Category.food)).toString())
    }

    @Test fun civilBoundaries() {
        val zone = ZoneId.of("America/New_York")
        val day = LocalDate.of(2024,3,10)
        val sunday = Period(day,day,zone)
        assertEquals(23L*3600000,sunday.end-sunday.start)
        assertEquals(sunday.end, Period.week(day,zone).end)
        assertEquals(Period.month(day.minusMonths(1),zone).end,Period.month(day,zone).start)
        assertEquals(29,Period.month(day.minusMonths(1),zone).to.dayOfMonth)
        assertTrue(runCatching { Period(day,day.minusDays(1),zone) }.isFailure)
    }
}
