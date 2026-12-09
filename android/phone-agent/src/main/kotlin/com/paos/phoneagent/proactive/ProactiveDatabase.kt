package com.paos.phoneagent.proactive

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ScheduledTaskEntity::class,
        ScheduledTaskRunEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class ProactiveDatabase : RoomDatabase() {
    abstract fun proactiveDao(): ProactiveDao

    companion object {
        const val DB_NAME = "paos_proactive.db"

        /**
         * Phase 3.6: Adds memory provenance tracking (`memoryProvenanceCsv`) to `scheduled_task_runs`
         * so revoking/deleting/updating a long-term memory cleanly redacts affected proactive summaries.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scheduled_task_runs ADD COLUMN memoryProvenanceCsv TEXT NOT NULL DEFAULT ''")
            }
        }

        fun create(context: Context, dbName: String = DB_NAME): ProactiveDatabase =
            Room.databaseBuilder(context.applicationContext, ProactiveDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2)
                .build()

        fun createInMemory(context: Context): ProactiveDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, ProactiveDatabase::class.java)
                .addMigrations(MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()
    }
}
