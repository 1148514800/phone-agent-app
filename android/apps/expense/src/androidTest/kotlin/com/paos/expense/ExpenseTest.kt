package com.paos.expense

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.*

class ExpenseTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val dao get() = ApplicationProvider.getApplicationContext<ExpenseApplication>().db.ledger()

    @Test fun change(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("synthetic") == "change")
        val old = dao.list(0, Long.MAX_VALUE, Category.transport, 1, 0).single()
        check(old.note == "Synthetic" && old.minor == 750L && dao.book()?.version == 7L)
        dao.save(old,old.minor,old.category,old.time,old.title,"Updated")
        check(dao.book()?.version == 8L)
    }

    @Test fun ledger(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("synthetic") == "yes")
        val ledger = dao
        check(ledger.book() == null)
        compose.onNodeWithText("CNY").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("add").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("add").performClick()
        compose.onNodeWithTag("amount").performTextInput("12.34")
        compose.onNodeWithTag("commit").performClick()
        compose.waitUntil(5000) { runBlocking { ledger.book()?.version == 1L } }
        val zone = ZoneId.of(ledger.book()!!.zone)
        val day = LocalDate.now(zone)
        val range = Period(day,day,zone)
        val old = ledger.list(range.start,range.end,null,1,0).single()
        check(old.minor == 1234L && runCatching { ledger.setup(Money.USD) }.isFailure)
        ledger.save(old,5678,Category.transport,old.time,"Bus","")
        val updated = ledger.get(old.id)!!
        check(updated.revision == 2L && ledger.stats(range).total.toLong() == 5678L)
        check(runCatching { ledger.delete(old) }.isFailure)
        ledger.delete(updated)
        check(ledger.stats(range).count == 0)
        suspend fun add(d: LocalDate, value: Long, category: Category) {
            ledger.save(null,value,category,d.atTime(12,0).atZone(zone).toInstant().toEpochMilli(),"Sample","Synthetic")
        }
        add(day,1234,Category.food)
        add(day,750,Category.transport)
        add(day.minusDays(1),300,Category.food)
        add(Period.week(day,zone).from.minusDays(1),800,Category.shopping)
        val page = ledger.list(range.start,range.end,null,2,0)
        check(page.size == 2 && page[0].id > page[1].id && page.drop(1) == ledger.list(range.start,range.end,null,1,1))
        check(page.sumOf { it.minor } == ledger.stats(range).total.longValueExact())
        check(ledger.stats(range,Category.food).total.toLong() == 1234L)
    }
}
