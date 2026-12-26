package com.paos.alarm

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import androidx.core.content.ContextCompat
import com.paos.alarm.data.AlarmDatabase
import com.paos.alarm.data.AlarmEngine
import com.paos.alarm.data.AlarmRepository
import com.paos.alarm.data.RestoreReceiver
import com.paos.alarm.ring.RingNotifications

class AlarmApplication : Application() {
    private val database by lazy { AlarmDatabase.open(this) }
    val engine by lazy { AlarmEngine(this) { database } }
    val repository by lazy { AlarmRepository(database, engine) }

    override fun onCreate() {
        super.onCreate()
        RingNotifications.ensureChannel(this)
        if (getSystemService(UserManager::class.java)?.isUserUnlocked == false) {
            ContextCompat.registerReceiver(this, RestoreReceiver(), IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }
}
