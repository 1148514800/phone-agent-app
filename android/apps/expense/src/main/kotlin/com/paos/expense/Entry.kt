package com.paos.expense

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.paos.protocol.*
import java.time.*
import kotlinx.serialization.json.*

/** One local transaction per caller + expense.create key. Never part of a portable ledger. */
@Entity(primaryKeys = ["caller","key"])
data class EntryReceipt(val caller: String, val key: String, val hash: String, val output: String)

val ledgerMigration = object : Migration(1,2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS EntryReceipt (caller TEXT NOT NULL, `key` TEXT NOT NULL, hash TEXT NOT NULL, output TEXT NOT NULL, PRIMARY KEY(caller,`key`))")
    }
}

internal suspend fun ExpenseDatabase.createEntry(ctx: ToolExecutionContext, entrySince: Long): ToolExecutionOutcome = withTransaction {
    val dao = ledger()
    val caller = ctx.caller.callerId
    val key = ctx.idempotencyKey ?: throw AapException(AapErrorType.INVALID_ARGUMENTS,"Key required")
    val args = ctx.arguments
    fun reject(): Nothing = throw AapException(AapErrorType.BUSINESS_REJECTED,
        "Check amount, currency, date, category and existing entries. Refresh the ledger before approval.")
    // Recheck the live gate in the same transaction as the write, even for stale handlers.
    val b = dao.book() ?: reject()
    if (!entryPilot || entrySince <= 0L || b.entrySince != entrySince)
        throw AapException(AapErrorType.BUSINESS_REJECTED, "Entry settings changed. Review again.")
    dao.receipt(caller,key)?.let {
        if (it.hash != ctx.canonicalArgsHash) throw AapException(AapErrorType.IDEMPOTENCY_CONFLICT,"Different arguments")
        return@withTransaction ToolExecutionOutcome(Json.parseToJsonElement(it.output).jsonObject,true)
    }
    if (args["ledgerVersion"] != JsonPrimitive(b.version) || args["currency"] != JsonPrimitive(b.currency.name) ||
        args["timeZone"] != JsonPrimitive(b.zone)) reject()
    val fields = args.mapValues { it.value.jsonPrimitive.content }
    if (!EntryReview.verified(args) && !ImageEntry.verified(args)) reject()
    val minor = runCatching { b.currency.parse(fields.getValue("amount")) }.getOrElse { reject() }
    val category = Category.valueOf(fields.getValue("category"))
    val zone = ZoneId.of(b.zone)
    val day = LocalDate.parse(fields.getValue("date"))
    val local = day.atTime(LocalTime.parse(fields.getValue("time")))
    val time = local.toInstant(zone.rules.getValidOffsets(local).singleOrNull() ?: reject()).toEpochMilli()
    val range = Period(day,day,zone)
    // A second real purchase is possible. Require a new, explicit statement and approval.
    if (dao.similar(minor,range.start,range.end) && !EntryIntent.separate(fields.getValue("originalRequest"))) reject()
    val id = EntryReview.entryId(key,ctx.canonicalArgsHash)
    dao.save(null,minor,category,time,fields["title"].orEmpty(),fields["note"].orEmpty(),id)
    val output = buildJsonObject {
        put("id",id); put("revision",1); put("version",b.version+1)
        put("approvedHash",ctx.canonicalArgsHash)
        for (name in listOf("amount","currency","category","date","time","timeZone")) put(name,args.getValue(name))
    }
    dao.insertReceipt(EntryReceipt(caller,key,ctx.canonicalArgsHash,output.toString()))
    ToolExecutionOutcome(output)
}
