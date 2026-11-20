package dev.pocketagent.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Keeps the app process out of CAC while a user-started task runs. */
class AgentRunService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val factory = notificationFactory
        val (id, notification) = if (factory != null) {
            factory(this)
        } else {
            ensureChannel()
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(this, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            DEFAULT_NOTIFICATION_ID to builder
                .setContentTitle("Pocket Agent")
                .setContentText("Task running")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build()
        }
            startForeground(id, notification)
            return START_NOT_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "foreground start failed", t)
            stopSelf()
            return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    /** Creates the run channel if it is missing. Also used by scheduled-task notices, which share it. */
    fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Agent task", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    companion object {
        /** Creates this service's notification channel on a host that only needs to notify (a reminder). */
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Agent task", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        const val CHANNEL = "agent_run"
        const val DEFAULT_NOTIFICATION_ID = 0x4147454e
        private const val TAG = "AgentRunService"

        @Volatile
        var notificationFactory: ((Context) -> Pair<Int, Notification>)? = null

        fun start(context: Context) {
            try {
                val intent = Intent(context, AgentRunService::class.java)
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "foreground start rejected", t)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AgentRunService::class.java)) }
        }
    }
}
