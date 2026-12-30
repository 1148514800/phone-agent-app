package com.paos.expense

import android.os.Build
import com.paos.protocol.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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

    @Test fun durableEntryReceipt() = runBlocking {
        Assume.assumeTrue(Build.HARDWARE=="ranchu" && InstrumentationRegistry.getArguments().getString("synthetic")=="entry")
        val app = ApplicationProvider.getApplicationContext<ExpenseApplication>()
        val name = "entry-" + java.util.UUID.randomUUID() + ".db"
        fun open() = androidx.room.Room.databaseBuilder(app,ExpenseDatabase::class.java,name).build()
        val start = open()
        start.ledger().setup(Money.CNY)
        val caller = CallerContext("synthetic",setOf("expense.write"))
        fun request(key: String, version: Long=0, amount: String="48.00", separate: Boolean=false): ToolExecutionContext {
            val args = buildJsonObject {
                put("currency","CNY"); put("timeZone",ZoneId.systemDefault().id); put("ledgerVersion",version)
                put("category","food"); put("date",LocalDate.now().toString()); put("amount",amount)
                put("time","12:00"); put("timeSource","default")
                put("originalRequest",if(separate) "确认另记一笔午饭48元" else "记一笔午饭48元")
            }
            return ToolExecutionContext(caller,"expense.create",args,key,CanonicalJson.sha256Hex(args))
        }
        val original = request("key-first")
        val replies = List(3) { async { start.createEntry(original) } }.awaitAll()
        check(replies.count { !it.replayed }==1 && replies.map { it.output }.distinct().size==1)
        start.close()
        val db = open()
        try {
            val retry = db.createEntry(original)
            check(retry.replayed && retry.output == replies.first().output)
            for (invalid in listOf(request("key-first",1),request("key-stale"),request("key-repeat",1),
                request("key-other",1,"49.00"))) check(runCatching { db.createEntry(invalid) }.exceptionOrNull() is AapException)
            check(db.ledger().snapshot().records.single().minor==4800L)
            check(!db.createEntry(request("key-second",1,separate=true)).replayed)
            check(db.ledger().snapshot().records.size==2 && db.ledger().book()?.version==2L)
        } finally { db.close() }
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
