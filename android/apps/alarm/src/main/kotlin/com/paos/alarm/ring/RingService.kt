package com.paos.alarm.ring

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.ServiceCompat
import com.paos.alarm.AlarmApplication
import com.paos.alarm.data.RingEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class RingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine get() = (application as AlarmApplication).engine
    private var observer: Job? = null
    private var lastStartId = 0
    private lateinit var session: RingSession

    override fun onCreate() {
        super.onCreate()
        session = RingSession(
            scope,
            acquire = { event, playing ->
                promote(event)
                RingOutput.open(this, event, playing)
            },
            started = { engine.markStarted(it) },
            finish = { token, action -> engine.finish(token, action) },
            failed = { token ->
                if (engine.ringing.value.firstOrNull()?.token == token) shutdown()
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val head = engine.ringing.value.firstOrNull()
        when {
            head == null -> shutdown()
            intent?.action == START -> {
                if (observer == null) {
                    observer = scope.launch(start = CoroutineStart.LAZY) {
                        engine.ringing.collect { queue ->
                            val next = queue.firstOrNull()
                            if (next == null) shutdown() else session.show(next)
                        }
                    }
                    // StateFlow immediately supplies the head. Promote before audio focus or disk IO.
                    observer?.start()
                }
            }
            observer == null -> shutdown()
            else -> {
                val token = intent?.data?.lastPathSegment
                if (token == head.token) session.action(head.token, intent?.action.orEmpty())
            }
        }
        // Never reconstruct a stopped alarm from a redelivered service intent.
        return START_NOT_STICKY
    }

    private fun promote(event: RingEvent) {
        RingNotifications.ensureChannel(this)
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        fun post(fullScreen: Boolean) {
            ServiceCompat.startForeground(
                this, RingNotifications.ID, RingNotifications.build(this, event, fullScreen), type
            )
        }
        val allowed = AlarmAccess.fullScreen(this)
        try {
            post(allowed)
        } catch (denied: SecurityException) {
            if (!allowed) throw denied
            // Special access may have changed between the check and posting the notification.
            post(false)
        }
    }

    private fun shutdown() {
        observer?.cancel()
        observer = null
        session.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    override fun onDestroy() {
        scope.cancel()
        session.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val START = "com.paos.alarm.ring.START"

        /** Invoked by the exact alarm receiver only after it has validated and queued the occurrence. */
        fun start(context: Context): Boolean = runCatching {
            context.startForegroundService(Intent(context, RingService::class.java).setAction(START)) != null
        }.getOrDefault(false)
    }
}

private class RingOutput : AutoCloseable {
    private var wakeLock: PowerManager.WakeLock? = null
    private var audio: AlarmAudio? = null
    private var vibrator: Vibrator? = null

    override fun close() {
        runCatching { audio?.close() }
        audio = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    companion object {
        @Suppress("DEPRECATION")
        fun open(context: Context, event: RingEvent, playing: () -> Unit): RingOutput {
            val output = RingOutput()
            try {
                val power = context.getSystemService(PowerManager::class.java)
                output.wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PAOS:AlarmRing")
                output.wakeLock?.acquire(MAX_RING_MS + 5_000L)
                if (event.vibrate) runCatching {
                    val motor = context.getSystemService(Vibrator::class.java)
                    if (motor?.hasVibrator() == true) {
                        val pulse = VibrationEffect.createWaveform(longArrayOf(0, 350, 150, 350, 1_200), 0)
                        motor.vibrate(pulse, alarmAttributes)
                        output.vibrator = motor
                    }
                }
                output.audio = AlarmAudio.start(context, event.ringtone, event.gradual, onPlaying = playing)
                return output
            } catch (error: Exception) {
                output.close()
                throw error
            }
        }
    }
}
