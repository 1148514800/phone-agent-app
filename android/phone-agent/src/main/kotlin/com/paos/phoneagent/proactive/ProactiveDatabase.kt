package com.paos.phoneagent.proactive

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ScheduledTaskEntity::class,
        ScheduledTaskRunEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class ProactiveDatabase : RoomDatabase() {
    abstract fun proactiveDao(): ProactiveDao

    companion object {
        const val DB_NAME = "paos_proactive.db"

        fun create(context: Context, dbName: String = DB_NAME): ProactiveDatabase =
            Room.databaseBuilder(context.applicationContext, ProactiveDatabase::class.java, dbName)
                .build()

        fun createInMemory(context: Context): ProactiveDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, ProactiveDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
