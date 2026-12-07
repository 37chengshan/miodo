package dev.pocketagent.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.delay

/** Keeps the app process out of CAC while a user-started task runs. */
class AgentRunService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        state = State.Starting
        failureReason = null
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
            // The manifest declares specialUse, a type API 34 introduces. On 34+ name it at the call site; on 33 the
            // two-argument form is the platform's own route (the type flag is not part of that framework).
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(id, notification)
            }
            state = State.Foreground
            ensureRuntime?.invoke(applicationContext)
            return START_NOT_STICKY
        } catch (t: Throwable) {
            failureReason = describe(t)
            state = State.Failed
            Log.e(TAG, "foreground start failed", t)
            stopSelf()
            return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        // A failure stays readable until the next start; a normal release clears the run state.
        if (state != State.Failed) state = State.Stopped
        super.onDestroy()
    }

    /** Creates the run channel if it is missing. Also used by scheduled-task notices, which share it. */
    fun ensureChannel() {
        ensureChannel(this)
    }

    /** Where the last start request is in its lifecycle. [awaitForeground] reads this before planning. */
    enum class State { Stopped, Starting, Foreground, Failed }

    /** What [start] did to the platform. A rejection is a reason the caller can report, not a silent log. */
    sealed interface StartResult {
        data class Accepted(val component: ComponentName?) : StartResult
        data class Rejected(val reason: String) : StartResult
    }

    /** The result of waiting for [start]'s service to actually enter the foreground. */
    sealed interface ForegroundAwait {
        data object Ready : ForegroundAwait
        data class Failed(val reason: String) : ForegroundAwait
        data object TimedOut : ForegroundAwait
    }

    companion object {
        /** Creates this service's notification channel on a host that only needs to notify (a reminder). */
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                // b8-4: the channel's name is copy the owner reads, so it follows the app's language, not the
                // system's — it was the literal "Agent task" on a zh-CN app.
                val localized = localized(context)
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, localized.getString(localized.applicationInfo.labelRes), NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        /**
         * The context in the app's own language.
         *
         * The application context's resources follow the *system* locale; the owner picked the app's language
         * separately (Android 13+ app languages). Notification text built from the former came out English on a
         * zh-CN app (b8-4).
         */
        private fun localized(base: Context): Context {
            val locales = runCatching { base.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
            if (locales == null || locales.isEmpty) return base
            val config = android.content.res.Configuration(base.resources.configuration).apply { setLocales(locales) }
            return base.createConfigurationContext(config)
        }

        const val CHANNEL = "agent_run"
        const val DEFAULT_NOTIFICATION_ID = 0x4147454e
        private const val TAG = "AgentRunService"

        @Volatile
        var notificationFactory: ((Context) -> Pair<Int, Notification>)? = null

        /** Installed by the Application, so a cold alarm can establish the same session without an Activity. */
        @Volatile
        var ensureRuntime: ((Context) -> Unit)? = null

        @Volatile
        var state: State = State.Stopped
            private set

        @Volatile
        var failureReason: String? = null
            private set

        fun start(context: Context): StartResult {
            state = State.Starting
            failureReason = null
            return try {
                val intent = Intent(context, AgentRunService::class.java)
                val component = if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                StartResult.Accepted(component)
            } catch (t: Throwable) {
                failureReason = describe(t)
                state = State.Failed
                Log.w(TAG, "foreground start rejected", t)
                StartResult.Rejected(failureReason.orEmpty())
            }
        }

        /**
         * Waits, bounded, for the service to call `startForeground`.
         *
         * `startForegroundService` only promises the start was accepted; on Android 12+ the service can still be
         * refused at `startForeground` (notification channel, type, permission). The caller must know that before
         * its first slow planning request, not after the run has burned a model call.
         */
        suspend fun awaitForeground(timeoutMs: Long = FOREGROUND_TIMEOUT_MS): ForegroundAwait {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                when (state) {
                    State.Foreground -> return ForegroundAwait.Ready
                    State.Failed -> return ForegroundAwait.Failed(failureReason ?: "unknown")
                    State.Stopped, State.Starting -> {
                        if (System.currentTimeMillis() >= deadline) return ForegroundAwait.TimedOut
                        delay(25L)
                    }
                }
            }
        }

        /** Starts, then waits for the real foreground transition. The one call a planner needs before its first request. */
        suspend fun startAndAwait(
            context: Context,
            timeoutMs: Long = FOREGROUND_TIMEOUT_MS,
        ): ForegroundAwait = when (val result = start(context)) {
            is StartResult.Rejected -> ForegroundAwait.Failed(result.reason)
            is StartResult.Accepted -> awaitForeground(timeoutMs)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AgentRunService::class.java)) }
            if (state != State.Failed) state = State.Stopped
        }

        /** Test only: a process-wide service state must not leak from one Robolectric test to the next. */
        internal fun resetForTest() {
            state = State.Stopped
            failureReason = null
            notificationFactory = null
            ensureRuntime = null
        }

        private fun describe(t: Throwable): String {
            val message = t.message?.take(160)?.replace('\n', ' ')
            return if (message.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $message"
        }

        /** Long enough for a busy boot, short enough that planning is not held hostage by a broken service. */
        const val FOREGROUND_TIMEOUT_MS = 2_000L
    }
}
