package com.paos.notes.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

data class NotePreview(
    val noteId: String,
    val title: String,
    val preview: String,
    val createdAtIso: String
)

@Entity(tableName = "notes", indices = [Index(value = ["createdAtEpochMs", "noteId"])])
data class NoteEntity(
    @PrimaryKey val noteId: String,
    val title: String,
    val content: String,
    val createdAtEpochMs: Long,
    val createdAtIso: String,
    val updatedAtIso: String
)

@Entity(
    tableName = "idempotency_records",
    primaryKeys = ["callerId", "toolName", "idempotencyKey"]
)
data class IdempotencyRecordEntity(
    val callerId: String,
    val toolName: String,
    val idempotencyKey: String,
    val requestHash: String,
    val responseJson: String,
    val createdAtEpochMs: Long
)

@Dao
interface NoteDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(note: NoteEntity)

    @Query("SELECT * FROM notes ORDER BY createdAtEpochMs DESC, noteId DESC")
    fun observeAll(): Flow<List<NoteEntity>>

    @Query(
        "SELECT noteId, title, substr(content, 1, 160) AS preview, createdAtIso " +
            "FROM notes ORDER BY createdAtEpochMs DESC, noteId DESC"
    )
    fun observePreviews(): Flow<List<NotePreview>>

    @Query("SELECT * FROM notes WHERE noteId = :noteId")
    fun observeNote(noteId: String): Flow<NoteEntity?>

    @Query("SELECT * FROM notes ORDER BY createdAtEpochMs DESC, noteId DESC LIMIT :limit OFFSET :offset")
    suspend fun listPage(limit: Int, offset: Int): List<NoteEntity>

    @Query("SELECT COUNT(*) FROM notes")
    suspend fun countAll(): Int

    @Query("SELECT * FROM notes WHERE noteId = :noteId LIMIT 1")
    suspend fun getById(noteId: String): NoteEntity?

    @Query("DELETE FROM notes WHERE noteId = :noteId")
    suspend fun deleteById(noteId: String): Int
}

@Dao
interface IdempotencyDao {
    @Query(
        "SELECT * FROM idempotency_records " +
            "WHERE callerId = :callerId AND toolName = :toolName AND idempotencyKey = :idempotencyKey LIMIT 1"
    )
    suspend fun find(callerId: String, toolName: String, idempotencyKey: String): IdempotencyRecordEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: IdempotencyRecordEntity)
}

@Database(
    entities = [NoteEntity::class, IdempotencyRecordEntity::class],
    version = 2,
    exportSchema = false
)
abstract class NotesDatabase : RoomDatabase() {
    abstract fun noteDao(): NoteDao
    abstract fun idempotencyDao(): IdempotencyDao

    companion object {
        private const val DB_NAME = "paos_notes.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_notes_createdAtEpochMs_noteId ON notes(createdAtEpochMs, noteId)")
            }
        }

        fun create(context: Context): NotesDatabase =
            Room.databaseBuilder(context.applicationContext, NotesDatabase::class.java, DB_NAME)
                .addMigrations(MIGRATION_1_2)
                .build()

        fun createInMemory(context: Context): NotesDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, NotesDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
