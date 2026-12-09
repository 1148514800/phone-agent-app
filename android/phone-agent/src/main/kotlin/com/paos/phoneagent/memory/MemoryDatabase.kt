package com.paos.phoneagent.memory

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Dedicated encrypted Room database for Long-Term Memory (`paos_memory.db`),
 * strictly separated from `paos_sessions.db`, `paos_proactive.db`, and Notes/Todo/Calendar databases
 * (Phase 3.6 Section 5 & Section 6).
 */
@Database(
    entities = [
        MemoryEntryEntity::class,
        MemoryGrantEntity::class,
        DeletedMemoryTombstoneEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao

    companion object {
        const val DB_NAME = "paos_memory.db"

        fun create(context: Context, dbName: String = DB_NAME): MemoryDatabase =
            Room.databaseBuilder(context.applicationContext, MemoryDatabase::class.java, dbName)
                .build()

        fun createInMemory(context: Context): MemoryDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, MemoryDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
