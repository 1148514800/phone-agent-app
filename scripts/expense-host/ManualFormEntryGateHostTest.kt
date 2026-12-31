package com.paos.expense

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import com.paos.locale.PaosDesign
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Real Compose editor and Room. Only the final cross-process validity recheck is substituted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ManualFormEntryGateHostTest {
    @get:Rule val ui = createComposeRule()

    @Test fun openingAndEditingDoNotInsertAndOnlyExplicitSaveCommitsTheLastAmount() {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),ExpenseDatabase::class.java).build()
        val dao = db.ledger()
        try {
            val book = runBlocking {
                dao.setup(Money.CNY)
                checkNotNull(dao.book())
            }
            val instant = LocalDate.of(2024,2,29).atTime(12,0).atZone(ZoneId.of(book.zone)).toInstant()
            val seed = Expense(UUID.randomUUID().toString(),4800L,Category.food,instant.toEpochMilli(),"Cafe","")
            val form = ManualExpense(book,seed,SystemClock.elapsedRealtime())
            val state = ManualReviewState()
            var submitted = 0
            var visible by mutableStateOf(true)
            ui.setContent {
                PaosDesign {
                    if (visible) Editor(book,dao,null,seed,state.busy,{ changed ->
                        submitted++
                        state.submit(form,db,changed,false) { true }
                    }) { visible = false }
                }
            }
            val amount = ui.onNodeWithTag("amount")
            amount.assertTextContains("48.00").performTextReplacement("41.00")
            ui.onNodeWithTag("expense_cancel").performClick()
            ui.waitForIdle()
            check(submitted == 0 && runBlocking { dao.empty() })
            ui.runOnIdle { visible = true }
            amount.assertTextContains("48.00").performTextReplacement("45.00")
            check(submitted == 0 && runBlocking { dao.empty() })
            ui.onNodeWithTag("commit").assertIsEnabled().performClick()
            ui.waitForIdle()
            check(submitted == 1)
            ui.waitUntil(10_000) {
                // Room resumes the ViewModel on Android's paused main looper.
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                state.finished != null
            }
            check(submitted == 1 && state.finished == ManualExpense.Outcome.SAVED)
            val actual = runBlocking { dao.snapshot().records.single() }
            check(actual.id == seed.id && actual.minor == 4500L && actual.title == "Cafe")
        } finally {
            db.close()
        }
    }
}
