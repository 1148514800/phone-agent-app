package com.paos.phoneagent.session.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ConversationEntity::class,
        ChatMessageEntity::class,
        ToolExecutionSummaryEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class SessionDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao

    companion object {
        const val DB_NAME = "paos_sessions.db"

        fun create(context: Context, dbName: String = DB_NAME): SessionDatabase =
            Room.databaseBuilder(context.applicationContext, SessionDatabase::class.java, dbName)
                .build()

        fun createInMemory(context: Context): SessionDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, SessionDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
