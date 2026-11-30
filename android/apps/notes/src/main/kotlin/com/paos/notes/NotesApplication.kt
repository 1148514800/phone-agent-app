package com.paos.notes

import android.app.Application
import com.paos.notes.data.NotesDatabase
import com.paos.notes.data.NotesRepository

class NotesApplication : Application() {
    val database: NotesDatabase by lazy { NotesDatabase.create(this) }
    val repository: NotesRepository by lazy { NotesRepository(database) }
}
