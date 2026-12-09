package com.paos.phoneagent.session.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        ChatMessageEntity::class,
        ToolExecutionSummaryEntity::class,
        DeletedConversationEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class SessionDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao

    companion object {
        const val DB_NAME = "paos_sessions.db"

        /**
         * Preserves existing Phase 3.4 encrypted sessions while marking legacy chat_messages rows
         * with provenanceVersion = 0 so cloud-egress revocation can apply conservative cleanup.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN providerFingerprint TEXT")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN egressGrantKeysCsv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN usedOneTimeEgress INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN provenanceVersion INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN redactedByRevocation INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS deleted_conversations (" +
                        "conversationId TEXT NOT NULL PRIMARY KEY, " +
                        "deletedAtEpochMs INTEGER NOT NULL)"
                )
            }
        }

        /**
         * Phase 3.6: Adds memory provenance tracking (`memoryProvenanceCsv`) to `chat_messages`
         * so revoking/deleting/updating a long-term memory cleanly redacts derived assistant outputs.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN memoryProvenanceCsv TEXT NOT NULL DEFAULT ''")
            }
        }

        fun create(context: Context, dbName: String = DB_NAME): SessionDatabase =
            Room.databaseBuilder(context.applicationContext, SessionDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()

        fun createInMemory(context: Context): SessionDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, SessionDatabase::class.java)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .allowMainThreadQueries()
                .build()
    }
}
