package com.paos.phoneagent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.paos.gateway.PhoneNetworkServer
import com.paos.phoneagent.PhoneAgentApplication
import com.paos.phoneagent.R
import com.paos.phoneagent.ui.MainActivity
import java.util.Locale

data class ForegroundNotificationStrings(
    val channelName: String,
    val channelDescription: String,
    val title: String,
    val contentText: String,
    val stopActionLabel: String
)

/**
 * Explicit Android Foreground Service managing [PhoneNetworkServer] lifecycle (Phase 3.1 Section 5 & Phase 3.3 Section 10.3).
 *
 * Security & Lifecycle invariants:
 * - Default OFF; started only when the user explicitly toggles the LAN service ON in the Devices UI.
 * - Shows a visible persistent notification while listening on LAN mTLS.
 * - Refreshes notification title, content, channel metadata, and Stop action label in-place
 *   when the app language changes WITHOUT restarting [PhoneNetworkServer] or dropping active requests.
 * - Cleanly shuts down the HTTPS socket AND cancels all pending undispatched remote approvals
 *   on explicit stop, notification Stop action, `onTaskRemoved`, or `onDestroy`.
 * - NOT a 24-hour background daemon (`START_NOT_STICKY`).
 */
class PhoneNetworkForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as PhoneAgentApplication
        when (intent?.action) {
            ACTION_STOP -> {
                app.stopNetworkSession()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                if (app.phoneNetworkServer.isRunning.value) {
                    refreshActiveNotification(app)
                } else {
                    stopForegroundCompat()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val bindHost = intent?.getStringExtra(EXTRA_BIND_HOST)?.trim().orEmpty()
                    .ifBlank { PhoneNetworkServer.detectPreferredBindHost() }
                val port = intent?.getIntExtra(EXTRA_PORT, PhoneNetworkServer.DEFAULT_PORT)
                    ?: PhoneNetworkServer.DEFAULT_PORT

                val locCtx = localeAwareContext(this)
                ensureNotificationChannel(locCtx)
                promoteToForeground(
                    buildNotification(
                        locCtx,
                        locCtx.getString(R.string.fgs_notification_starting, bindHost, port)
                    )
                )

                val boundPort = app.phoneNetworkServer.start(bindHost, port)
                if (boundPort <= 0) {
                    stopForegroundCompat()
                    stopSelf()
                } else {
                    app.prepareNetworkApps()
                    val endpoint = app.phoneNetworkServer.listenEndpoint.value ?: "https://$bindHost:$boundPort"
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(
                        NOTIFICATION_ID,
                        buildNotification(locCtx, locCtx.getString(R.string.fgs_notification_listening, endpoint))
                    )
                }
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val app = application as? PhoneAgentApplication ?: return
        if (app.phoneNetworkServer.isRunning.value) {
            refreshActiveNotification(app)
        }
    }

    private fun refreshActiveNotification(app: PhoneAgentApplication) {
        val endpoint = app.phoneNetworkServer.listenEndpoint.value ?: return
        val locCtx = localeAwareContext(this)
        ensureNotificationChannel(locCtx)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(
            NOTIFICATION_ID,
            buildNotification(locCtx, locCtx.getString(R.string.fgs_notification_listening, endpoint))
        )
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Explicit foreground-session boundary: stop listening when user swipes app away
        val app = application as? PhoneAgentApplication
        app?.stopNetworkSession()
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val app = application as? PhoneAgentApplication
        app?.stopNetworkSession()
        super.onDestroy()
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun ensureNotificationChannel(locCtx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                locCtx.getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = locCtx.getString(R.string.fgs_channel_description)
            }
            // Calling createNotificationChannel with existing ID updates localized name & description cleanly
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(locCtx: Context, contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, PhoneNetworkForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(locCtx.getString(R.string.fgs_notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, locCtx.getString(R.string.fgs_action_stop_server), stopPi)
            .build()
    }

    companion object {
        const val ACTION_START = "com.paos.phoneagent.action.START_NETWORK_SERVER"
        const val ACTION_STOP = "com.paos.phoneagent.action.STOP_NETWORK_SERVER"
        const val ACTION_REFRESH_NOTIFICATION = "com.paos.phoneagent.action.REFRESH_NOTIFICATION"
        const val EXTRA_BIND_HOST = "extra_bind_host"
        const val EXTRA_PORT = "extra_port"
        private const val CHANNEL_ID = "paos_lan_network_service"
        private const val NOTIFICATION_ID = 3401

        fun localeAwareContext(base: Context, overrideLocale: Locale? = null): Context {
            val targetLocale = overrideLocale
                ?: AppCompatDelegate.getApplicationLocales()[0]
                ?: return base
            val cfg = Configuration(base.resources.configuration)
            cfg.setLocale(targetLocale)
            return base.createConfigurationContext(cfg)
        }

        fun resolveNotificationStrings(
            base: Context,
            endpoint: String,
            overrideLocale: Locale? = null
        ): ForegroundNotificationStrings {
            val locCtx = localeAwareContext(base, overrideLocale)
            return ForegroundNotificationStrings(
                channelName = locCtx.getString(R.string.fgs_channel_name),
                channelDescription = locCtx.getString(R.string.fgs_channel_description),
                title = locCtx.getString(R.string.fgs_notification_title),
                contentText = locCtx.getString(R.string.fgs_notification_listening, endpoint),
                stopActionLabel = locCtx.getString(R.string.fgs_action_stop_server)
            )
        }

        fun start(context: Context, bindHost: String, port: Int): Boolean {
            val intent = Intent(context, PhoneNetworkForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BIND_HOST, bindHost)
                putExtra(EXTRA_PORT, port)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            val intent = Intent(context, PhoneNetworkForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        /**
         * Refreshes the notification text/buttons in-place when app language changes without restarting the server.
         */
        fun refreshNotificationIfRunning(context: Context) {
            val app = context.applicationContext as? PhoneAgentApplication ?: return
            if (!app.phoneNetworkServer.isRunning.value) return
            val intent = Intent(context, PhoneNetworkForegroundService::class.java).apply {
                action = ACTION_REFRESH_NOTIFICATION
            }
            runCatching { context.startService(intent) }
        }
    }
}
