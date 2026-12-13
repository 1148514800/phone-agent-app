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
        DeletedConversationEntity::class,
        AutonomousCheckpointEntity::class,
        DeletedCheckpointEntity::class,
        AutonomousOperationEntity::class
    ],
    version = 5,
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

        /**
         * Phase 3.9: Adds encrypted `autonomous_task_checkpoints` table preserving all existing
         * encrypted conversations, messages, and tool execution summaries across in-place upgrades.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS autonomous_task_checkpoints (" +
                        "taskId TEXT NOT NULL PRIMARY KEY, " +
                        "conversationId TEXT NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "planRevision INTEGER NOT NULL, " +
                        "hasUncertainWrite INTEGER NOT NULL, " +
                        "isResumable INTEGER NOT NULL, " +
                        "encryptedPayload TEXT NOT NULL, " +
                        "providerFingerprint TEXT, " +
                        "egressGrantKeysCsv TEXT NOT NULL DEFAULT '', " +
                        "usedOneTimeEgress INTEGER NOT NULL DEFAULT 0, " +
                        "memoryProvenanceCsv TEXT NOT NULL DEFAULT '', " +
                        "redactedByRevocation INTEGER NOT NULL DEFAULT 0, " +
                        "updatedAtEpochMs INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_autonomous_task_checkpoints_conversationId ON autonomous_task_checkpoints(conversationId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_autonomous_task_checkpoints_updatedAtEpochMs ON autonomous_task_checkpoints(updatedAtEpochMs)")
            }
        }

        /**
         * Phase 3.9.1: Formal non-destructive migration v4 -> v5.
         * - Preserves all existing conversations, messages, tool summaries, and checkpoints.
         * - Marks pre-existing v4 checkpoints with `checkpointSchemaVersion = 1` so recovery validator
         *   conservatively refuses unsafe blind resume of legacy checkpoints lacking operation ledger history.
         * - Adds encrypted `autonomous_operation_records` ledger and `deleted_checkpoints` tombstone table.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE autonomous_task_checkpoints ADD COLUMN checkpointSchemaVersion INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE autonomous_task_checkpoints ADD COLUMN usedOneTimeMemory INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE autonomous_task_checkpoints ADD COLUMN credentialRevision INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS deleted_checkpoints (" +
                        "taskId TEXT NOT NULL PRIMARY KEY, " +
                        "deletedAtEpochMs INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS autonomous_operation_records (" +
                        "opKey TEXT NOT NULL PRIMARY KEY, " +
                        "taskId TEXT NOT NULL, " +
                        "logicalOperationId TEXT NOT NULL, " +
                        "stepId TEXT NOT NULL, " +
                        "operationSequence INTEGER NOT NULL, " +
                        "targetGrantScopeKey TEXT NOT NULL, " +
                        "aapToolName TEXT NOT NULL, " +
                        "canonicalArgsHash TEXT NOT NULL, " +
                        "idempotencyKey TEXT NOT NULL, " +
                        "state TEXT NOT NULL, " +
                        "encryptedPayload TEXT NOT NULL, " +
                        "updatedAtEpochMs INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_autonomous_operation_records_taskId ON autonomous_operation_records(taskId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_autonomous_operation_records_idempotencyKey ON autonomous_operation_records(idempotencyKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_autonomous_operation_records_updatedAtEpochMs ON autonomous_operation_records(updatedAtEpochMs)")
            }
        }

        fun create(context: Context, dbName: String = DB_NAME): SessionDatabase =
            Room.databaseBuilder(context.applicationContext, SessionDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build()

        fun createInMemory(context: Context): SessionDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, SessionDatabase::class.java)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .allowMainThreadQueries()
                .build()
    }
}
