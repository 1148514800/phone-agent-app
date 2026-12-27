package com.paos.alarm.ring

import android.app.NotificationManager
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class RingService : Service() {
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var validating = 0
    private var promoted = false
    private var deliveryLock: PowerManager.WakeLock? = null
    private val engine get() = (application as AlarmApplication).engine
    private var observer: Job? = null
    private var lastStartId = 0
    private var visible: Pair<String, Int?>? = null
    private val session by lazy {
        RingSession(
            scope,
            acquire = { event, report ->
                promote(event)
                RingOutput.open(this, event, report)
            },
            report = { token, status ->
                engine.reportAudio(token, status.phase.name, status.issue, status.at)
            },
            finish = { token, action -> engine.finish(token, action) },
            failed = { token ->
                if (engine.ringing.value.firstOrNull()?.token == token) shutdown()
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val receivedAt = System.currentTimeMillis()
        if (intent?.action == FIRE) {
            deliver(intent, receivedAt)
            return START_NOT_STICKY
        }
        val head = engine.ringing.value.firstOrNull()
        when {
            head == null -> shutdown()
            intent?.action == START -> observe()
            observer == null -> shutdown()
            intent?.data?.lastPathSegment == head.token -> session.action(head.token, intent.action.orEmpty())
        }
        return START_NOT_STICKY
    }

    private val serviceType: Int
        get() = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0

    private fun deliver(intent: Intent, receivedAt: Long) {
        val uri = intent.data
        if (uri?.scheme != "paos-alarm" || uri.host != "fire" || uri.pathSegments.size != 3) {
            if (observer == null) shutdown()
            return
        }
        val (id, version, token) = uri.pathSegments
        val revision = version.toLongOrNull()
        if (revision == null) {
            if (observer == null) shutdown()
            return
        }
        if (!promoted) {
            promoted = try {
                startForeground(RingNotifications.ID, RingNotifications.validating(this))
                true
            } catch (_: RuntimeException) {
                // Keep the occurrence fail-closed. If the process survives, the engine
                // records the miss and arms the next regular instance.
                false
            }
        }
        val granted = promoted
        validating++
        if (validating == 1) {
            deliveryLock = runCatching {
                getSystemService(PowerManager::class.java)?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "PAOS:Delivery"
                )?.apply { acquire(45_000L) }
            }.getOrNull()
        }
        scope.launch {
            try {
                engine.fire(id, revision, token, receivedAt, foregroundGranted = granted)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                android.util.Log.w("PaosAlarm", "Unable to validate scheduled occurrence")
            } finally {
                validating--
                if (engine.ringing.value.isNotEmpty()) observe() else shutdown()
                if (validating == 0) releaseDeliveryLock()
            }
        }
    }

    private fun releaseDeliveryLock() {
        runCatching { deliveryLock?.let { if (it.isHeld) it.release() } }
        deliveryLock = null
    }

    private fun observe() {
        if (observer != null) return
        observer = scope.launch(start = CoroutineStart.LAZY) {
            engine.ringing.collect { queue ->
                val next = queue.firstOrNull()
                if (next == null) {
                    shutdown()
                } else {
                    session.show(next)
                    if (visible?.first == next.token && visible?.second != RingNotifications.hint(next)) {
                        runCatching { promote(next, refresh = true) }
                    }
                }
            }
        }
        observer?.start()
    }

    private fun promote(event: RingEvent, refresh: Boolean = false) {
        if (!refresh) RingNotifications.ensureChannel(this)
        fun post(fullScreen: Boolean) {
            ServiceCompat.startForeground(
                this, RingNotifications.ID, RingNotifications.build(this, event, fullScreen, refresh), serviceType
            )
            promoted = true
            visible = event.token to RingNotifications.hint(event)
        }
        val allowed = !refresh && AlarmAccess.fullScreen(this)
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
        visible = null
        session.close()
        if (validating > 0) return
        promoted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    override fun onDestroy() {
        scope.cancel()
        releaseDeliveryLock()
        session.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal const val FIRE = "com.paos.alarm.ring.FIRE"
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
        fun open(context: Context, event: RingEvent, report: (AudioStatus) -> Unit): RingOutput {
            val output = RingOutput()
            try {
                val power = context.getSystemService(PowerManager::class.java)
                output.wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PAOS:AlarmRing")
                output.wakeLock?.acquire(MAX_RING_MS + 5_000L)
                if (event.vibrate) runCatching {
                    val motor = context.getSystemService(Vibrator::class.java)
                    val filter = context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
                    if (motor?.hasVibrator() == true && filter != NotificationManager.INTERRUPTION_FILTER_NONE) {
                        val pulse = VibrationEffect.createWaveform(longArrayOf(0, 350, 150, 350, 1_200), 0)
                        motor.vibrate(pulse, alarmAttributes)
                        output.vibrator = motor
                    }
                }
                val vibrating = output.vibrator != null
                try {
                    output.audio = AlarmAudio.start(
                        context, event.ringtone, event.gradual, vibrating = vibrating, report = report
                    )
                } catch (_: Exception) {
                    val phase = if (vibrating) AudioPhase.VIBRATION_ONLY else AudioPhase.FAILED
                    report(AudioStatus(phase, "OUTPUT_FAILED"))
                }
                return output
            } catch (error: Exception) {
                output.close()
                throw error
            }
        }
    }
}
