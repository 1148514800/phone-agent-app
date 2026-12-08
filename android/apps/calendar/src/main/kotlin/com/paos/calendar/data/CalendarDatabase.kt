package com.paos.calendar.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [CalendarEventEntity::class, CalendarIdempotencyRecordEntity::class],
    version = 1,
    exportSchema = false
)
abstract class CalendarDatabase : RoomDatabase() {
    abstract fun eventDao(): CalendarEventDao
    abstract fun idempotencyDao(): CalendarIdempotencyDao

    companion object {
        fun create(context: Context, dbName: String = "paos_calendar.db"): CalendarDatabase =
            Room.databaseBuilder(context.applicationContext, CalendarDatabase::class.java, dbName)
                .build()

        fun createInMemory(context: Context): CalendarDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, CalendarDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
