package com.paos.expense

import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.paos.locale.PaosDesign
import com.paos.transport.binder.ExpenseDraftContract as Contract
import java.time.*
import kotlinx.coroutines.*

internal fun validText(value: String, limit: Int) = value.length <= limit &&
    value.none { it.isISOControl() || it.category == CharCategory.FORMAT }

/** A draft is not an AAP write. Validate again in the ledger's currency and zone. */
internal class ManualExpense(val book: Book, val row: Expense, val issued: Long) {
    fun fresh() = SystemClock.elapsedRealtime() - issued in 0 until Contract.LIFETIME_MS
    companion object {
        private val keys = setOf("amount","currency","category","date","time","title","note","issued")
        fun decode(id: String, book: Book, fields: Bundle): ManualExpense? = runCatching {
            require(fields.keySet() == keys && fields.getString("currency") == book.currency.name)
            fun field(k: String) = checkNotNull(fields.getString(k))
            val day = LocalDate.parse(field("date"))
            val time = LocalTime.parse(field("time"))
            val zone = ZoneId.of(book.zone)
            require(field("date").length == 10 && day.year in 1..9999 && day <= LocalDate.now(zone) &&
                field("time").length == 5)
            val local = day.atTime(time)
            val instant = local.toInstant(zone.rules.getValidOffsets(local).single())
            val minor = book.currency.parse(field("amount"))
            require(book.currency.show(minor) == field("amount"))
            require(validText(field("title"),100) && validText(field("note"),500))
            val row = Expense(id,minor,Category.valueOf(field("category")),instant.toEpochMilli(),
                field("title"),field("note"))
            ManualExpense(book,row,fields.getLong("issued",-1)).also { require(it.issued >= 0 && it.fresh()) }
        }.getOrNull()
    }

    enum class Outcome { DUPLICATE, EXPIRED, SAVED }

    /** Invoke only from the user's Save action. No provider or model calls inside a Room transaction. */
    suspend fun save(db: ExpenseDatabase, amount: Long, category: Category, time: Long,
                     title: String, note: String, separate: Boolean, authorize: suspend () -> Boolean): Outcome {
        val zone = ZoneId.of(book.zone)
        val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
        val range = Period(day,day,zone)
        val dao = db.ledger()
        if (!fresh() || amount <= 0 || !validText(title,100) || !validText(note,500) ||
            day > LocalDate.now(zone) || dao.book() != book || dao.get(row.id) != null) return Outcome.EXPIRED
        if (!separate && dao.similar(amount,range.start,range.end)) return Outcome.DUPLICATE
        if (!authorize()) return Outcome.EXPIRED
        return db.withTransaction {
            if (!fresh() || dao.book() != book || dao.get(row.id) != null) return@withTransaction Outcome.EXPIRED
            dao.save(null,amount,category,time,title,note,row.id)
            Outcome.SAVED
        }
    }
}

internal class ManualReviewState : ViewModel() {
    var pending: Deferred<ManualExpense?>? = null
    var setupComplete by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var finished by mutableStateOf<ManualExpense.Outcome?>(null)
    var duplicate by mutableStateOf<Expense?>(null)

    fun submit(draft: ManualExpense, db: ExpenseDatabase, row: Expense, separate: Boolean,
               authorize: suspend () -> Boolean) {
        if (busy || finished != null || separate && duplicate != row) return
        busy = true
        duplicate = null
        viewModelScope.launch {
            try {
                val result = draft.save(db,row.minor,row.category,row.time,row.title,row.note,separate,authorize)
                if (result == ManualExpense.Outcome.DUPLICATE) duplicate = row else finished = result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finished = ManualExpense.Outcome.EXPIRED
            } finally {
                busy = false
            }
        }
    }
}

/** Dedicated signature-protected foreground form. Only the opaque handle is in the launch Intent. */
class ManualExpenseActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE)
        enableEdgeToEdge()
        val state = ViewModelProvider(this)[ManualReviewState::class.java]
        val id = Contract.incoming(this) ?: return finish()
        val app = application as ExpenseApplication
        val db = app.db
        if (state.pending == null && savedInstanceState == null) {
            state.pending = state.viewModelScope.async(Dispatchers.IO) {
                runCatching {
                    val fields = Contract.request(app,BuildConfig.PAOS_CERT_SHA256,id,Contract.TAKE)
                        ?: return@async null
                    val stored = db.ledger().book()
                    val proposed = stored ?: Book(currency = Money.valueOf(checkNotNull(fields.getString("currency"))),
                        zone = ZoneId.systemDefault().id)
                    ManualExpense.decode(id,proposed,fields)?.also { state.setupComplete = stored != null }
                }.getOrNull()
            }
        }
        setContent {
            PaosDesign {
                Surface(Modifier.fillMaxSize()) {
                    var form by remember { mutableStateOf<ManualExpense?>(null) }
                    LaunchedEffect(Unit) {
                        form = state.pending?.await()
                        val current = form
                        if (current != null) {
                            delay((Contract.LIFETIME_MS - (SystemClock.elapsedRealtime() - current.issued)).coerceAtLeast(0))
                        }
                        if (!state.busy && state.finished == null) state.finished = ManualExpense.Outcome.EXPIRED
                    }
                    val outcome = state.finished
                    if (outcome != null) {
                        val saved = outcome == ManualExpense.Outcome.SAVED
                        val message = if (saved) tr("已保存到记账","Saved in Expense") else
                            tr("无法继续。请确认已设置账本、币种一致，并从助手重新打开有效草稿。",
                                "Check the ledger setup and currency, then reopen a fresh draft from Phone Agent.")
                        AlertDialog(onDismissRequest = { finish() },text = { Text(message) },
                            confirmButton = { TextButton({ finish() }) { Text(tr("返回","Return")) } })
                    } else {
                        val current = form
                        if (current == null) Box(Modifier.fillMaxSize(),contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        } else if (!state.setupComplete) {
                            val currency = current.book.currency
                            val zone = current.book.zone
                            AlertDialog(onDismissRequest = { if (!state.busy) finish() },
                                title = { Text(tr("设置账本","Set up your ledger")) },
                                text = { Text(tr("账本将固定使用 $currency 和 $zone。设置后仍需手动保存消费。",
                                    "Use $currency and $zone permanently? You will still review the expense before saving.")) },
                                confirmButton = {
                                    Button({
                                        if (!state.busy) {
                                            state.busy = true
                                            state.viewModelScope.launch {
                                                try {
                                                    check(current.fresh() && ZoneId.systemDefault().id == zone)
                                                    db.ledger().setup(currency)
                                                    check(db.ledger().book() == current.book)
                                                    state.setupComplete = true
                                                } catch (e: CancellationException) { throw e }
                                                catch (_: Exception) { state.finished = ManualExpense.Outcome.EXPIRED }
                                                finally { state.busy = false }
                                            }
                                        }
                                    },enabled = !state.busy) { Text(tr("设置为 $currency","Use $currency")) }
                                },
                                dismissButton = {
                                    TextButton({ finish() },enabled = !state.busy) { Text(tr("取消","Cancel")) }
                                })
                        } else Editor(current.book,db.ledger(),null,current.row,state.busy,{ row ->
                            submit(state,current,row,false)
                        }) { finish() }
                        if (current != null) state.duplicate?.let { candidate ->
                            val money = current.book.currency
                            val date = Instant.ofEpochMilli(candidate.time).atZone(ZoneId.of(current.book.zone)).toLocalDate()
                            AlertDialog(onDismissRequest = { state.duplicate = null },
                                text = {
                                    Text("$date · $money ${money.show(candidate.minor)}\n" +
                                        tr("当天已有同金额消费。确认是另一笔吗？",
                                            "This date and amount are already recorded. Save a separate expense?"))
                                },
                                confirmButton = {
                                    TextButton({ submit(state,current,candidate,true) }) {
                                        Text(tr("另存一笔","Save separately"))
                                    }
                                }, dismissButton = {
                                    TextButton({ state.duplicate = null }) { Text(tr("返回核对","Review")) }
                                })
                        }
                    }
                }
            }
        }
    }

    private fun submit(state: ManualReviewState, draft: ManualExpense, row: Expense, separate: Boolean) {
        val app = application as ExpenseApplication
        fun active() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !isFinishing
        state.submit(draft,app.db,row,separate) {
            active() && withContext(Dispatchers.IO) {
                Contract.request(app,BuildConfig.PAOS_CERT_SHA256,draft.row.id,Contract.CHECK)
                    ?.getBoolean("current") == true
            } && active()
        }
    }
}
