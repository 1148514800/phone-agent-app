package com.paos.todo.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [TodoEntity::class, TodoIdempotencyRecordEntity::class],
    version = 1,
    exportSchema = false
)
abstract class TodoDatabase : RoomDatabase() {
    abstract fun todoDao(): TodoDao
    abstract fun idempotencyDao(): TodoIdempotencyDao

    companion object {
        const val DB_NAME = "paos_todo.db"

        fun create(context: Context): TodoDatabase =
            Room.databaseBuilder(context.applicationContext, TodoDatabase::class.java, DB_NAME)
                .build()

        fun createInMemory(context: Context): TodoDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, TodoDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
