package com.paos.alarm.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Entity(tableName = "writes")
data class Receipt(@PrimaryKey val key: String, val hash: String, val snapshot: String) {
    fun replay(request: WriteRequest): AlarmRecord {
        if (request.hash != hash) throw AlarmFailure("IDEMPOTENCY_CONFLICT")
        return Json.decodeFromString<AlarmRecord>(snapshot).also { it.replayed = true }
    }

    companion object {
        // A write tool returns only an opaque receipt. Never retain labels, sound URIs
        // or a copy of a deleted user's schedule in the retry ledger.
        fun of(request: WriteRequest, row: AlarmRecord): Receipt {
            val status = AlarmRecord(
                id = row.id, spec = AlarmSpec(0, 0, enabled = row.spec.enabled), revision = row.revision,
                createdAt = 0, updatedAt = 0, nextAt = row.nextAt?.let { 0L },
                state = row.state, issue = row.issue
            )
            return Receipt(request.key, request.hash, Json.encodeToString(status))
        }
    }
}

@Entity
data class Epoch(@PrimaryKey val singleton: Int = 1, val uuid: String = UUID.randomUUID().toString())

@Dao
interface AlarmDao {
    @Query("SELECT * FROM alarms ORDER BY hour, minute, createdAt, id")
    fun observe(): Flow<List<AlarmRecord>>

    @Query("SELECT * FROM alarms ORDER BY hour, minute, createdAt, id LIMIT :limit OFFSET :offset")
    fun list(limit: Int, offset: Int): List<AlarmRecord>

    @Query("SELECT * FROM alarms WHERE enabled = 1")
    fun enabled(): List<AlarmRecord>

    @Query("SELECT * FROM alarms WHERE state IN ('SCHEDULED','SNOOZED','RINGING') AND nextAt >= :now AND (issue IS NULL OR issue IN ('NOTIFICATIONS_DISABLED','CHANNEL_BLOCKED')) ORDER BY nextAt, id LIMIT 1")
    fun next(now: Long): AlarmRecord?

    @Query("SELECT * FROM alarms WHERE id = :id")
    fun get(id: String): AlarmRecord?

    @Query("SELECT COUNT(*) FROM alarms")
    fun count(): Int

    @Upsert fun put(row: AlarmRecord)

    @Query("DELETE FROM alarms WHERE id = :id")
    fun remove(id: String)

    @Query("SELECT * FROM writes WHERE `key` = :key")
    fun receipt(key: String): Receipt?

    @Upsert fun record(entry: Receipt)

    @Query("DELETE FROM writes WHERE rowid IN (SELECT rowid FROM writes ORDER BY rowid DESC LIMIT -1 OFFSET 2048)")
    fun trimReceipts()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun ensureEpoch(value: Epoch)

    @Query("SELECT uuid FROM Epoch WHERE singleton = 1")
    fun epoch(): String?
}

@Database(entities = [AlarmRecord::class, Receipt::class, Epoch::class], version = 1, exportSchema = false)
abstract class AlarmDatabase : RoomDatabase() {
    abstract fun alarms(): AlarmDao

    companion object {
        fun open(context: Context): AlarmDatabase =
            Room.databaseBuilder(context, AlarmDatabase::class.java, "paos_alarm.db").build()
    }
}
