package com.paos.expense

import android.os.Bundle
import android.os.SystemClock
import androidx.room.Room
import java.time.*
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ManualEntryGateHostTest {
    private fun fields() = Bundle().apply {
        putString("currency","CNY")
        putString("amount","45.00")
        putString("category","food")
        putString("date","2024-01-07")
        putString("time","12:00")
        putString("title","Garden")
        putString("note","Lunch")
        putLong("issued",SystemClock.elapsedRealtime())
    }

    private fun decode(book: Book, input: Bundle) = ManualExpense.decode(UUID.randomUUID().toString(),book,input)
    private fun database() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),ExpenseDatabase::class.java).build()

    @Test fun invalidDraftsHaveNoSavePath() {
        val b = Book(currency=Money.CNY,zone="America/New_York")
        for ((key,value) in listOf("date" to "2024-02-31", "date" to "9999-10-01", "time" to "25:00",
            "currency" to "JPY", "amount" to "0.00", "amount" to "1.234", "amount" to "1e2",
            "category" to "anything", "note" to "a".repeat(501), "title" to "a\u202Eb", "uri" to "content://wrong")) {
            check(decode(b,fields().apply { putString(key,value) }) == null)
        }
        for (day in listOf("2024-03-10" to "02:30","2024-11-03" to "01:30"))
            check(decode(b,fields().apply { putString("date",day.first);putString("time",day.second) }) == null)
        check(decode(b,fields().apply { putLong("issued",SystemClock.elapsedRealtime()-300_001) }) == null)
        val jpy = fields().apply { putString("currency","JPY") }
        check(decode(b.copy(currency=Money.JPY),jpy)==null)
        check(decode(b.copy(currency=Money.JPY),jpy.apply { putString("amount","45") })?.row?.minor==45L)
        check(decode(b.copy(currency=Money.USD),fields().apply { putString("currency","USD") })?.row?.minor==4500L)
    }

    @Test fun noAutomaticSaveDenialAndConcurrentSaveUseOneId() = runBlocking {
        val db = database()
        try {
            val dao = db.ledger()
            dao.setup(Money.CNY)
            val review = checkNotNull(decode(checkNotNull(dao.book()),fields()))
            val row = review.row
            check(dao.empty())
            suspend fun save(allowed: Boolean) =
                review.save(db,4099L,Category.transport,row.time,"Edited","",false) { allowed }
            check(save(false) == ManualExpense.Outcome.EXPIRED && dao.empty())
            val outcomes = List(2) { async(Dispatchers.IO) { save(true) } }.awaitAll()
            check(outcomes.count { it == ManualExpense.Outcome.SAVED } == 1)
            val saved = dao.snapshot().records.single()
            check(saved.minor == 4099L && saved.title == "Edited" && saved.id == row.id &&
                saved.category == Category.transport)
            dao.delete(saved)
            check(save(true) == ManualExpense.Outcome.EXPIRED && dao.empty())
        } finally { db.close() }
    }

    @Test fun sameAmountNeedsSeparateUserDecisionAndLedgerRecheck() = runBlocking {
        val db = database()
        try {
            val dao = db.ledger()
            dao.setup(Money.CNY)
            val day = checkNotNull(decode(checkNotNull(dao.book()),fields())).row
            dao.save(null,day.minor,day.category,day.time,"old","")
            val review = checkNotNull(decode(checkNotNull(dao.book()),fields()))
            val calls = AtomicInteger()
            suspend fun attempt(separate: Boolean) =
                review.save(db,day.minor,day.category,day.time,"new","",separate) { calls.incrementAndGet();true }
            check(attempt(false) == ManualExpense.Outcome.DUPLICATE)
            check(calls.get() == 0 && dao.snapshot().records.size == 1)
            check(attempt(true) == ManualExpense.Outcome.SAVED)
            check(calls.get() == 1 && dao.snapshot().records.size == 2)
            val pending = checkNotNull(decode(checkNotNull(dao.book()),fields()))
            val outcome = pending.save(db,20L,day.category,day.time,"unwanted","",false) {
                dao.save(null,1000L,day.category,day.time,"other","")
                true
            }
            check(outcome == ManualExpense.Outcome.EXPIRED && dao.snapshot().records.none { it.title=="unwanted" })
        } finally { db.close() }
    }
}
