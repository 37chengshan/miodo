package dev.pocketagent.m0c.display

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.pocketagent.m0c.R

/**
 * VD-PROD-B: the pairing the owner does without a computer.
 *
 * The owner opens "Pair device with pairing code" in settings, pulls the shade down, and types the code into
 * this notification. The system dialog stays visible behind the shade, so the code they read is the code they
 * type — no second screen, no copying a number between apps.
 *
 * Why a foreground service, and why `shortService`: a `dataSync` foreground service that runs for less than a
 * minute is a poor fit for something that waits on a person (Android 14 may refuse it once the app is in the
 * background), while `shortService` is defined for exactly this — a short, user-visible, user-initiated task
 * whose lifetime is bounded and which the user can see and stop. Pairing is user-initiated, visible in the
 * shade, and over in seconds; on timeout it stops itself.
 *
 * Three details that are load-bearing:
 *  - the **port travels in the reply PendingIntent**, not in a field on the service, because the process may be
 *    dead by the time the owner finishes typing (the same reason Shizuku does it);
 *  - the **code never touches a log, a saved instance state, or the state flow**; it goes into
 *    [PairingWirelessDebugging.submitCode] and is zeroed there;
 *  - every failure that the owner can act on gets its own notice, because "wrong code", "the port is gone" and
 *    "something else" need three different next actions.
 */
class PairingForegroundService : Service() {

    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val finder by lazy { PairingPortFinder(this) }
    private var cancelSearch: Runnable? = null
    private var port: Int = -1
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                getString(R.string.vd_pair_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                // Silent: the owner is already looking at the settings dialog this refers to.
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand action=${intent?.action} hasResults=${intent?.let { RemoteInput.getResultsFromIntent(it) != null }}")
        // The reply can arrive in a fresh process: the foreground service was stopped after the port was
        // found, and the process died with it, so nothing has bound the holder yet. Without this the code
        // would be typed, sent, and silently dropped.
        runCatching { VdPairing.install(applicationContext) }
        if (intent?.action == null || intent.action == ACTION_RETRY) {
            // A new attempt starts from a clean slate: a leftover "unpaired" result next to a fresh "found the
            // pairing service" prompt reads as if the pairing had already failed.
            manager.cancel(ID_RESULT)
        }
        when (intent?.action) {
            ACTION_REPLY -> {
                // The port is the one this notice was built for; a missing extra is a failure, not a guess.
                val replyPort = intent.getIntExtra(EXTRA_PORT, -1)
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(EXTRA_CODE)
                    ?.toString()
                    .orEmpty()
                if (replyPort <= 0 || code.isEmpty()) {
                    // Nothing usable; keep prompting rather than silently doing nothing.
                    promptAgain()
                    return START_NOT_STICKY
                }
                onCode(replyPort, code)
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_RETRY -> {
                // Fall through to a fresh search (a new port may exist).
            }
        }
        startForegroundSafely(searching())
        startSearch()
        return START_REDELIVER_INTENT
    }

    private fun startForegroundSafely(notification: Notification) {
        try {
            startForeground(
                ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                } else {
                    0
                },
            )
        } catch (t: Throwable) {
            // Outside the allowed window Android refuses; the notice is still posted so the owner can act.
            Log.w(TAG, "startForeground refused: ${t.javaClass.simpleName}")
            manager.notify(ID, notification)
        }
    }

    private fun startSearch() {
        if (port > 0) return
        cancelSearch = finder.find(SEARCH_TIMEOUT_MS) { found ->
            port = found
            // This runs on the NsdManager thread, where an exception takes the whole process down. A platform
            // refusal to post (or anything else about the notice) must not do that: the owner still has the
            // dialog open and can retry.
            runCatching {
                // The port goes into the reply intent, so a process death before the code arrives is survivable.
                manager.notify(ID, found(found))
            }.onFailure { Log.w(TAG, "pair notice failed: ${it.javaClass.simpleName}: ${it.message}") }
        }
        // Keep the service (and its foreground slot) alive until a port is found or the timeout fires.
        promptAgain()
    }

    private fun promptAgain() {
        manager.notify(ID, if (port > 0) found(port) else searching())
    }

    private fun onCode(replyPort: Int, code: String) {
        manager.notify(ID, working())
        // Stay in the foreground for the whole attempt: a service that stops here leaves the process cached,
        // and a cached process is one the system may kill mid-handshake — which looks exactly like a wrong code.
        Thread({
            val subject = PairingHolder.current() ?: runCatching {
                VdPairing.install(applicationContext)
            }.getOrNull()
            if (subject == null) {
                Log.w(TAG, "no link to pair into; this should be unreachable")
                handler.post { stopSelfCleanly() }
                return@Thread
            }
            // `submitCode` zeroes this array and never keeps the string.
            val chars = code.toCharArray()
            Log.i(TAG, "pairing attempt port=$replyPort")
            subject.submitCode(replyPort, chars) {
                Log.i(TAG, "pairing attempt finished")
                handler.post { stopSelfCleanly() }
            }
        }, "vd-pair-code").start()
    }

    private fun searching(): Notification =
        builder()
            .setContentTitle(getString(R.string.vd_pair_searching))
            .setContentText(getString(R.string.vd_pair_searching_hint))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(cancelAction())
            .build()

    private fun found(foundPort: Int): Notification =
        builder()
            .setContentTitle(getString(R.string.vd_pair_found))
            .setContentText(getString(R.string.vd_pair_found_hint))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(codeAction(foundPort))
            .addAction(cancelAction())
            .build()

    private fun working(): Notification =
        builder()
            .setContentTitle(getString(R.string.vd_pair_working))
            .setContentText(getString(R.string.vd_pair_working_hint))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun codeAction(foundPort: Int): Notification.Action {
        // The port rides in the PendingIntent: if this process dies while the owner types, the reply still
        // knows which pairing service the code belongs to.
        val reply = PendingIntent.getService(
            this,
            REQUEST_CODE,
            Intent(this, PairingForegroundService::class.java)
                .setAction(ACTION_REPLY)
                .putExtra(EXTRA_PORT, foundPort),
            // MUTABLE is required by the platform whenever an action carries a RemoteInput: the system has to
            // attach the typed text to the Intent, which an immutable PendingIntent would silently refuse
            // (observed as "Not posted. PendingIntents attached to actions with remote inputs must be mutable").
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val input = RemoteInput.Builder(EXTRA_CODE)
            .setLabel(getString(R.string.vd_pair_hint_label))
            .setAllowFreeFormInput(true)
            .build()
        return Notification.Action.Builder(null, getString(R.string.vd_pair_enter), reply)
            .addRemoteInput(input)
            .build()
    }

    private fun cancelAction(): Notification.Action =
        Notification.Action.Builder(
            null,
            // An action is a verb; `vd_pair_cancelled` is the result sentence and reads wrong as a button.
            getString(R.string.vd_pair_cancel_action),
            PendingIntent.getService(
                this,
                REQUEST_CODE_CANCEL,
                Intent(this, PairingForegroundService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

    private fun builder(): Notification.Builder =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_pair)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

    private fun stopSelfCleanly() {
        cancelSearch?.run()
        cancelSearch = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        cancelSearch?.run()
        cancelSearch = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "M0C-VD-PAIR"
        const val CHANNEL = "vd-pairing"
        private const val ID = 4711
        private const val REQUEST_CODE = 4101
        private const val REQUEST_CODE_CANCEL = 4102
        private const val REQUEST_CODE_RETRY = 4103
        /** Results use their own id so they never replace the live prompt the owner is typing into. */
        private const val ID_RESULT = 4712
        private const val ACTION_REPLY = "dev.pocketagent.m0c.VD_PAIR_REPLY"
        private const val ACTION_CANCEL = "dev.pocketagent.m0c.VD_PAIR_CANCEL"
        private const val ACTION_RETRY = "dev.pocketagent.m0c.VD_PAIR_RETRY"
        private const val EXTRA_PORT = "pairing_port"
        /** The RemoteInput key. Also what the reply Intent carries, so the code has exactly one name. */
        const val EXTRA_CODE = "pairing_code"
        /** A pairing code is valid for two minutes; searching much longer than that finds a dead record. */
        private const val SEARCH_TIMEOUT_MS = 90_000L

        fun start(context: Context) {
            val intent = Intent(context, PairingForegroundService::class.java)
            runCatching { context.startForegroundService(intent) }
                .onFailure { context.startService(intent) }
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, PairingForegroundService::class.java).setAction(ACTION_CANCEL),
            )
        }

        /** The link this service reports into. Set once at start-up. */
        fun bind(subject: PairingWirelessDebugging) { PairingHolder.bind(subject) }

        /**
         * Posts the notice for one state-machine step.
         *
         * The state machine reports outcomes (paired, forgotten, three kinds of failure) that this service did
         * not itself produce — a reconnect or a forget happens with no service running — so the wording lives
         * here, next to the other notices, and this is the one entry point for it.
         */
        fun post(context: Context, notice: PairingNotice) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    context.getString(R.string.vd_pair_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { setSound(null, null); enableVibration(false); setShowBadge(false) },
            )
            val (title, text) = when (notice) {
                PairingNotice.Working -> R.string.vd_pair_working to R.string.vd_pair_working_hint
                is PairingNotice.PortFound -> R.string.vd_pair_found to R.string.vd_pair_found_hint
                PairingNotice.Paired -> R.string.vd_pair_ok to R.string.vd_pair_ok_hint
                PairingNotice.Forgotten -> R.string.vd_pair_forgotten to R.string.vd_pair_forgotten_hint
                PairingNotice.Cancelled -> R.string.vd_pair_cancelled to R.string.vd_pair_cancelled
                is PairingNotice.Failed -> when (notice.reason) {
                    PairingFailure.WRONG_CODE -> R.string.vd_pair_code_wrong to R.string.vd_pair_code_wrong_hint
                    PairingFailure.NO_PORT -> R.string.vd_pair_no_port to R.string.vd_pair_no_port_hint
                    PairingFailure.OTHER -> R.string.vd_pair_other to R.string.vd_pair_other_hint
                    // The one failure the owner fixes with a switch, so it names the switch.
                    PairingFailure.DEBUGGING_OFF ->
                        R.string.vd_pair_debugging_off to R.string.vd_pair_debugging_off_hint
                }
            }
            val n = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_pair)
                .setContentTitle(context.getString(title))
                .setContentText(context.getString(text))
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                // A retry is the one action worth offering after a failure; it starts a fresh search.
                .apply {
                    if (notice is PairingNotice.Failed) {
                        addAction(
                            Notification.Action.Builder(
                                null,
                                context.getString(R.string.vd_pair_retry),
                                PendingIntent.getService(
                                    context,
                                    REQUEST_CODE_RETRY,
                                    Intent(context, PairingForegroundService::class.java)
                                        .setAction(ACTION_RETRY),
                                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                                ),
                            ).build(),
                        )
                    }
                }
                .build()
            runCatching { nm.notify(ID_RESULT, n) }
        }

        /** For tests: build the notice text for one notice without a running service. */
        fun titleFor(context: Context, notice: PairingNotice): String = when (notice) {
            PairingNotice.Working -> context.getString(R.string.vd_pair_working)
            is PairingNotice.PortFound -> context.getString(R.string.vd_pair_found)
            PairingNotice.Paired -> context.getString(R.string.vd_pair_ok)
            PairingNotice.Forgotten -> context.getString(R.string.vd_pair_forgotten)
            PairingNotice.Cancelled -> context.getString(R.string.vd_pair_cancelled)
            is PairingNotice.Failed -> when (notice.reason) {
                PairingFailure.WRONG_CODE -> context.getString(R.string.vd_pair_code_wrong)
                PairingFailure.NO_PORT -> context.getString(R.string.vd_pair_no_port)
                PairingFailure.OTHER -> context.getString(R.string.vd_pair_other)
                PairingFailure.DEBUGGING_OFF -> context.getString(R.string.vd_pair_debugging_off)
            }
        }
    }
}

/**
 * The one [PairingWirelessDebugging] the app has.
 *
 * A single instance is what makes the state flow meaningful: the settings page, the accessibility service and
 * this pairing service all read the same object, so "Ready" cannot mean two different things in two places.
 */
object PairingHolder {
    @Volatile
    private var subject: PairingWirelessDebugging? = null

    fun bind(subject: PairingWirelessDebugging) { this.subject = subject }

    fun current(): PairingWirelessDebugging? = subject
}
