package com.paos.todo

import android.app.Application
import com.paos.todo.data.TodoDatabase
import com.paos.todo.data.TodoRepository

class TodoApplication : Application() {
    val database: TodoDatabase by lazy { TodoDatabase.create(this) }
    val repository: TodoRepository by lazy { TodoRepository(database) }
}
