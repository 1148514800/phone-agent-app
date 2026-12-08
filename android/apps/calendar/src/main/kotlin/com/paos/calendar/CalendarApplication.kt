package com.paos.calendar

import android.app.Application
import com.paos.calendar.data.CalendarDatabase
import com.paos.calendar.data.CalendarRepository

class CalendarApplication : Application() {
    val database: CalendarDatabase by lazy { CalendarDatabase.create(this) }
    val repository: CalendarRepository by lazy { CalendarRepository(database) }
}
