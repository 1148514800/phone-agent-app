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

    @Test fun duringApproval(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("synthetic") == "drift")
        val old = dao.list(0,Long.MAX_VALUE,Category.transport,1,0).single()
        check(old.title == "Sample" && old.minor == 750L && old.note.startsWith("Updated"))
        dao.save(old,old.minor,old.category,old.time,old.title,"Updated ${old.revision}")
    }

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

    @Test fun pilotSwitch(): Unit = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("synthetic")
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && mode in setOf("enable-pilot", "disable-pilot"))
        check(entryPilot)
        val enabled = mode == "enable-pilot"
        val original = checkNotNull(dao.book())
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("tab-2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tab-2").performClick()
        val gate = compose.onNodeWithTag("entry-gate").performScrollTo()
        if ((original.entrySince > 0L) != enabled) gate.performClick()
        compose.waitUntil(5_000) { runBlocking { (checkNotNull(dao.book()).entrySince > 0L) == enabled } }
        compose.waitForIdle()
        if (enabled) gate.assertIsOn() else gate.assertIsOff()
    }

    @Test fun durableEntryReceipt() {
        Assume.assumeTrue(Build.HARDWARE=="ranchu" && InstrumentationRegistry.getArguments().getString("synthetic")=="entry")
        EntryGateChecks(ApplicationProvider.getApplicationContext()).durableEntryReceipt()
    }

    @Test fun backupAndScale(): Unit = runBlocking {
        Assume.assumeTrue(Build.HARDWARE == "ranchu" && InstrumentationRegistry.getArguments().getString("synthetic") == "scale")
        val app = ApplicationProvider.getApplicationContext<ExpenseApplication>()
        for (count in listOf(1000,10000)) {
            val db = androidx.room.Room.inMemoryDatabaseBuilder(app,ExpenseDatabase::class.java).build()
            try {
                val test = db.ledger()
                val now = System.currentTimeMillis()
                val zone = ZoneId.of("Asia/Shanghai")
                val day = LocalDate.now(zone)
                val start = Period(day,day,zone).start
                val rows = List(count) { i -> Expense(minor=i+1L,category=Category.entries[i%7],time=start+i,created=now,title="Same") }
                val file = LedgerFile(1,Money.CNY,2,zone.id,count.toLong(),rows)
                val bytes = file.bytes()
                check(readFile(bytes.inputStream()) == file)
                for (bad in listOf(bytes.copyOf(bytes.size-1),bytes.decodeToString().replaceFirst("Same","Fake").encodeToByteArray()))
                    check(runCatching { readFile(bad.inputStream()) }.isFailure)
                for (bad in listOf(file.copy(format=0),file.copy(zone="Invalid"),file.copy(scale=0),
                    file.copy(records=rows.dropLast(1)+rows.first()),file.copy(records=rows.dropLast(1)+rows.last().copy(minor=0)))) {
                    check(runCatching { test.restore(bad) }.isFailure)
                    check(test.empty() && test.book()==null)
                }
                test.restore(file)
                check(test.book()?.version == count+1L && test.snapshot().records == rows)
                check(runCatching { test.restore(file) }.isFailure)
                val month = Period.month(day,zone)
                val times = List(5) {
                    val t = System.nanoTime()
                    val page = test.list(month.start,month.end,null,31,0)
                    val split = System.nanoTime()
                    val stats = test.stats(month)
                    val end = System.nanoTime()
                    check(page.first()==rows.last() && stats.total.longValueExact()==count.toLong()*(count+1)/2)
                    (split-t)/1000 to (end-split)/1000
                }
                println("LedgerScale size=$count pageStatsMicros=$times")
                val old = rows.first()
                test.save(old,2,old.category,old.time,"Edited","")
                check(test.get(old.id)?.let { it.created==old.created && it.revision==2L } == true)
                val draft = java.util.UUID.randomUUID().toString()
                repeat(2) { test.save(null,100,Category.food,start,"","",draft) }
                check(test.stats(month).count == count+1)
            } finally { db.close() }
        }
    }
}
