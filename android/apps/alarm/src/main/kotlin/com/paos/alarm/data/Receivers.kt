package com.paos.alarm.data

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.paos.alarm.AlarmApplication
import com.paos.alarm.ring.RingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private fun BroadcastReceiver.submit(context: Context, work: suspend (AlarmApplication) -> Unit) {
    val result = goAsync()
    val app = context.applicationContext as AlarmApplication
    val wake = app.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PAOS:Delivery")
    runCatching { wake?.acquire(15_000L) }
    CoroutineScope(Dispatchers.IO).launch {
        try {
            work(app)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An unavailable store must not crash another alarm already playing in
            // this process. The next lifecycle reconciliation retries durable intents.
            android.util.Log.w("PaosAlarm", "System alarm operation could not be completed")
        } finally {
            runCatching { if (wake?.isHeld == true) wake.release() }
            result.finish()
        }
    }
}

class FireReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val receivedAt = System.currentTimeMillis()
        val uri = intent.data ?: return
        if (uri.scheme != "paos-alarm" || uri.host != "fire" || uri.pathSegments.size != 3) return
        val (id, version, token) = uri.pathSegments
        val revision = version.toLongOrNull() ?: return
        submit(context) { app ->
            if (app.engine.fire(id, revision, token, receivedAt) && !RingService.start(app)) {
                app.engine.finish(token, "FAILED")
            }
        }
    }
}

class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED, Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED ->
                submit(context) { it.engine.restoreSystemPlans() }
        }
    }
}
