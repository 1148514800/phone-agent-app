package com.paos.expense

import android.app.Application
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.*
import java.util.UUID
import kotlinx.coroutines.flow.Flow

enum class Money(val scale: Int) {
    CNY(2), JPY(0), USD(2);

    fun parse(input: String): Long {
        val text = input.trim()
        require(text.length <= 22 && text.matches(Regex("[0-9]+(\\.[0-9]+)?")))
        val value = BigDecimal(text)
        require(value.scale() <= scale)
        return value.movePointRight(scale).longValueExact().also { require(it > 0) }
    }

    fun show(minor: BigInteger) = BigDecimal(minor, scale).toPlainString()
    fun show(minor: Long) = show(minor.toBigInteger())
}

enum class Category { food, transport, shopping, entertainment, housing, daily, other }

@Entity
data class Book(
    @PrimaryKey val id: Int = 1, val currency: Money, val zone: String, val version: Long = 0,
    // Local opt-in, never exported. Zero disables entry. Each enable invalidates older approvals.
    @ColumnInfo(defaultValue = "0") val entrySince: Long = 0
)

internal val entryPilot get() = BuildConfig.DEBUG && BuildConfig.ENTRY_PILOT

internal val entryGateMigration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE Book ADD COLUMN entrySince INTEGER NOT NULL DEFAULT 0")
    }
}

@Entity(indices = [Index("time", "id"), Index("category", "time", "id")])
@kotlinx.serialization.Serializable
data class Expense(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val minor: Long, val category: Category, val time: Long,
    val title: String = "", val note: String = "",
    val created: Long = System.currentTimeMillis(), val updated: Long = created, val revision: Long = 1
) : java.io.Serializable

data class Period(val from: LocalDate, val to: LocalDate, val zone: ZoneId) {
    init { require(from <= to && from.year >= 1 && to.year <= 9999) }
    val start = from.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    companion object {
        fun week(day: LocalDate, zone: ZoneId): Period {
            val monday = day.minusDays(day.dayOfWeek.value - 1L)
            return Period(monday, monday.plusDays(6), zone)
        }
        fun month(day: LocalDate, zone: ZoneId) = Period(day.withDayOfMonth(1), day.withDayOfMonth(day.lengthOfMonth()), zone)
    }
}

data class Charge(val minor: Long, val category: Category, val time: Long)
class Stats(rows: List<Charge>, zone: ZoneId) {
    val count = rows.size
    val categories = mutableMapOf<Category, BigInteger>()
    val counts = mutableMapOf<Category,Int>()
    val days = sortedMapOf<LocalDate, BigInteger>()
    val total = rows.fold(BigInteger.ZERO) { sum, row ->
        val amount = row.minor.toBigInteger()
        val day = Instant.ofEpochMilli(row.time).atZone(zone).toLocalDate()
        counts[row.category] = (counts[row.category] ?: 0) + 1
        categories[row.category] = (categories[row.category] ?: BigInteger.ZERO) + amount
        days[day] = (days[day] ?: BigInteger.ZERO) + amount
        sum + amount
    }
    fun percent(amount: BigInteger) = if (total.signum() == 0) BigDecimal.ZERO else
        amount.toBigDecimal().movePointRight(2).divide(total.toBigDecimal(), 1, RoundingMode.HALF_UP)
}

@Dao
abstract class Ledger {
    @Query("SELECT * FROM EntryReceipt WHERE caller=:caller AND `key`=:key")
    abstract suspend fun receipt(caller: String, key: String): EntryReceipt?
    @Insert abstract suspend fun insertReceipt(row: EntryReceipt)
    @Query("SELECT EXISTS(SELECT 1 FROM Expense WHERE minor=:minor AND time>=:start AND time<:end)")
    abstract suspend fun similar(minor: Long, start: Long, end: Long): Boolean
    @Query("SELECT * FROM Book WHERE id=1") abstract fun watch(): Flow<Book?>
    @Query("SELECT * FROM Book WHERE id=1") abstract suspend fun book(): Book?
    @Insert protected abstract suspend fun initBook(value: Book)
    @Transaction open suspend fun setup(currency: Money) {
        check(book() == null)
        initBook(Book(currency = currency, zone = ZoneId.systemDefault().id))
    }

    @Query("SELECT * FROM Expense WHERE id=:id") abstract suspend fun get(id: String): Expense?
    @Query("SELECT * FROM Expense WHERE time>=:start AND time<:end AND (:category IS NULL OR category=:category) ORDER BY time DESC,id DESC LIMIT :size OFFSET :offset")
    abstract suspend fun list(start: Long, end: Long, category: Category?, size: Int, offset: Int): List<Expense>
    @Query("SELECT minor,category,time FROM Expense WHERE time>=:start AND time<:end AND (:category IS NULL OR category=:category)")
    protected abstract suspend fun charges(start: Long, end: Long, category: Category?): List<Charge>
    suspend fun stats(range: Period, category: Category? = null) =
        Stats(charges(range.start, range.end, category), range.zone)

    @Query("SELECT NOT EXISTS(SELECT 1 FROM Expense)") abstract suspend fun empty(): Boolean
    @Query("SELECT * FROM Expense ORDER BY time,id") protected abstract suspend fun all(): List<Expense>
    @Insert protected abstract suspend fun insertAll(rows: List<Expense>)
    @Update protected abstract suspend fun replaceBook(value: Book)
    @Transaction open suspend fun setEntryEnabled(enabled: Boolean) {
        check(entryPilot)
        val b = checkNotNull(book())
        if ((b.entrySince > 0) == enabled) return
        val next = if (enabled) Math.addExact(b.version, 1L) else b.version
        replaceBook(b.copy(version = next, entrySince = if (enabled) next else 0L))
    }

    @Transaction open suspend fun snapshot(): LedgerFile {
        val b = checkNotNull(book())
        return LedgerFile(1,b.currency,b.currency.scale,b.zone,b.version,all())
    }
    @Transaction open suspend fun restore(file: LedgerFile) {
        file.validate()
        check(empty())
        val b = book()
        check(b == null || b.currency == file.currency && b.zone == file.zone)
        val next = Math.addExact(maxOf(b?.version ?: 0, file.version),1)
        require(next < Long.MAX_VALUE)
        val updated = Book(currency = file.currency,zone = file.zone,version = next)
        if (b == null) initBook(updated) else replaceBook(updated)
        insertAll(file.records)
    }

    @Insert protected abstract suspend fun insert(row: Expense)
    @Update protected abstract suspend fun replace(row: Expense)
    @Delete protected abstract suspend fun remove(row: Expense)
    @Query("UPDATE Book SET version=version+1 WHERE id=1 AND version<9223372036854775807") protected abstract suspend fun changed(): Int

    @Transaction open suspend fun save(old: Expense?, minor: Long, category: Category, time: Long, title: String, note: String, draftId: String = UUID.randomUUID().toString()) {
        require(minor > 0 && title.length <= 100 && note.length <= 500)
        val zone = ZoneId.of(checkNotNull(book()).zone)
        require(Instant.ofEpochMilli(time).atZone(zone).year in 1..9999)
        if (old == null) {
            val existing = get(draftId)
            if (existing != null) {
                check(existing.revision == 1L && existing.minor == minor && existing.category == category &&
                    existing.time == time && existing.title == title && existing.note == note)
                return
            }
            insert(Expense(id = draftId, minor = minor, category = category, time = time, title = title, note = note))
        }
        else {
            check(get(old.id) == old)
            replace(old.copy(minor = minor, category = category, time = time, title = title, note = note,
                updated = maxOf(old.updated, System.currentTimeMillis()), revision = Math.addExact(old.revision, 1)))
        }
        check(changed() == 1)
    }

    @Transaction open suspend fun delete(row: Expense) {
        check(get(row.id) == row)
        remove(row)
        check(changed() == 1)
    }
}

@Database(entities = [Book::class, Expense::class, EntryReceipt::class], version = 3, exportSchema = false)
abstract class ExpenseDatabase : RoomDatabase() {
    abstract fun ledger(): Ledger
}

class ExpenseApplication : Application() {
    val db by lazy { Room.databaseBuilder(this, ExpenseDatabase::class.java, "paos_expense.db").addMigrations(ledgerMigration, entryGateMigration).build() }
}
