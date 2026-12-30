package com.paos.expense

import android.app.Application
import androidx.room.*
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
data class Book(@PrimaryKey val id: Int = 1, val currency: Money, val zone: String, val version: Long = 0)

@Entity(indices = [Index("time", "id"), Index("category", "time", "id")])
data class Expense(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val minor: Long, val category: Category, val time: Long,
    val title: String = "", val note: String = "",
    val created: Long = System.currentTimeMillis(), val updated: Long = created, val revision: Long = 1
)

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
    val days = sortedMapOf<LocalDate, BigInteger>()
    val total = rows.fold(BigInteger.ZERO) { sum, row ->
        val amount = row.minor.toBigInteger()
        val day = Instant.ofEpochMilli(row.time).atZone(zone).toLocalDate()
        categories[row.category] = (categories[row.category] ?: BigInteger.ZERO) + amount
        days[day] = (days[day] ?: BigInteger.ZERO) + amount
        sum + amount
    }
    fun percent(amount: BigInteger) = if (total.signum() == 0) BigDecimal.ZERO else
        amount.toBigDecimal().movePointRight(2).divide(total.toBigDecimal(), 1, RoundingMode.HALF_UP)
}

@Dao
abstract class Ledger {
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

    @Insert protected abstract suspend fun insert(row: Expense)
    @Update protected abstract suspend fun replace(row: Expense)
    @Delete protected abstract suspend fun remove(row: Expense)
    @Query("UPDATE Book SET version=version+1 WHERE id=1") protected abstract suspend fun changed(): Int

    @Transaction open suspend fun save(old: Expense?, minor: Long, category: Category, time: Long, title: String, note: String) {
        require(minor > 0 && title.length <= 100 && note.length <= 500)
        val zone = ZoneId.of(checkNotNull(book()).zone)
        require(Instant.ofEpochMilli(time).atZone(zone).year in 1..9999)
        if (old == null) insert(Expense(minor = minor, category = category, time = time, title = title, note = note))
        else {
            check(get(old.id) == old)
            replace(old.copy(minor = minor, category = category, time = time, title = title, note = note,
                updated = System.currentTimeMillis(), revision = Math.addExact(old.revision, 1)))
        }
        check(changed() == 1)
    }

    @Transaction open suspend fun delete(row: Expense) {
        check(get(row.id) == row)
        remove(row)
        check(changed() == 1)
    }
}

@Database(entities = [Book::class, Expense::class], version = 1, exportSchema = false)
abstract class ExpenseDatabase : RoomDatabase() {
    abstract fun ledger(): Ledger
}

class ExpenseApplication : Application() {
    val db by lazy { Room.databaseBuilder(this, ExpenseDatabase::class.java, "paos_expense.db").build() }
}
