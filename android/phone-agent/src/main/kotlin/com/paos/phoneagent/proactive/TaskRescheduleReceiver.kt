package com.paos.phoneagent.proactive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.paos.phoneagent.PhoneAgentApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Recovers proactive WorkManager schedules after device reboot, system time/timezone changes,
 * or app package updates without requesting exact alarms or permanent foreground services
 * (Phase 3.5 Section 6).
 */
class TaskRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        val app = context.applicationContext as? PhoneAgentApplication ?: return
        val pending = goAsync()
        val isClockChange = action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                app.proactiveTaskEngine.reconcileAllSchedules(clockChanged = isClockChange)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }
}
