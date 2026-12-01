package dev.pocketagent.appui.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.pocketagent.appui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The microphone foreground service: what keeps a voice call alive while the user is in M0 Inbox.
 *
 * A call is only a call if it survives leaving this app. Without a foreground service Android freezes
 * the process in the background and the frames stop — the failure that looks like "the cat goes deaf
 * the moment the task starts". So the service exists for exactly one reason, and everything in it
 * serves that:
 *
 * - **It starts the microphone only after [startForeground] succeeded.** A process that opens a
 *   microphone and then fails to become foreground is killed, and a half-started call is worse than
 *   no call. [onReady] is the signal the controller waits for.
 * - **Its notification is the only way back to the call** while the user is elsewhere, and its
 *   "结束语音" action is the only way out that does not require finding the panel.
 * - **It stops for the reasons the phone dictates**, not for reasons the UI guesses: [MicPolicy] holds
 *   those rules, this class only applies them.
 *
 * The microphone itself is claimed from [MicOwner] as a lease before capture and released after, so the composer's
 * recorder bar and a live call can never both hold `AudioRecord`.
 */
class VoiceCallService : Service() {

    /** What the service is doing, for the notification and for tests. */
    enum class Phase {
        /** Between `onCreate` and a successful `startForeground`. */
        Starting,

        /** Foreground and capturing. */
        Listening,

        /** Foreground but not capturing (a system unlock, a locked screen, a route change). */
        Paused,

        /** Ended; the service is stopping. */
        Ended,
    }

    private val owner = MicOwner.shared

    /** This call's claim on the microphone; null when it does not hold one. */
    @Volatile private var lease: MicOwner.Lease? = null
    @Volatile private var phase: Phase = Phase.Starting

    /**
     * What is currently holding capture paused, keyed by the *event* that caused it.
     *
     * Keyed by event rather than by a message: only the fact that caused a pause may lift it, so a
     * screen unlock cannot resume capture that a route change is still holding. Two pauses coexist
     * and the last one to clear is the one that resumes.
     */
    private val pauses = java.util.concurrent.ConcurrentHashMap.newKeySet<Class<*>>()

    private var notifications: CallNotifications? = null

    /** The phone's events. Null until a test or the real `onCreate` installs one. */
    @Volatile private var signals: SystemSignals? = null

    /** Owns audio focus, `MODE_IN_COMMUNICATION` (hardware AEC), and earpiece/speaker/SCO routing. */
    @Volatile private var audioRouter: CallAudioRouter? = null

    /** Current call audio route (earpiece / speaker / Bluetooth SCO). */
    val audioRoute: StateFlow<CallAudioRoute>
        get() = audioRouter?.route ?: DEFAULT_ROUTE_FLOW

    /** Currently available call audio routes. */
    val availableAudioRoutes: StateFlow<Set<CallAudioRoute>>
        get() = audioRouter?.availableRoutes ?: DEFAULT_ROUTES_FLOW

    /** Switches call audio route (听筒 / 免提 / 蓝牙 SCO) while the call is active. */
    fun setAudioRoute(route: CallAudioRoute): Boolean = audioRouter?.setRoute(route) ?: false

    /** The permission answer to re-check before every resume. */
    @Volatile private var permissions: VoiceCallService.CallPermissions = VoiceCallService.CallPermissions.System

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = CallNotifications(this)
        val router = CallAudioRouter(
            context = this,
            onFocusPreempted = { onEvent(MicEvent.PhoneCall) },
            onRouteChanged = { route, available -> listener?.onAudioRouteChanged(route, available) },
        )
        audioRouter = router
        // The real signals; a test replaces this before `onStartCommand` runs.
        signals = AndroidSystemSignals(
            context = this,
            ownsCommunication = { router.ownsCommunicationMode },
            hasAudioFocus = { router.hasAudioFocus },
        )
        listener?.onServiceCreated(this)
    }

    /**
     * Installs the seams. For a test that wants to push phone events without a phone; the production
     * path uses [AndroidSystemSignals] and never calls this.
     */
    internal fun install(signals: SystemSignals, permissions: VoiceCallService.CallPermissions = this.permissions) {
        this.signals = signals
        this.permissions = permissions
    }

    /** The phone's events, as this service sees them; exposed so a test can assert on them. */
    internal fun signals(): SystemSignals? = signals

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_END -> {
                // The notification's "结束语音": the same path as the panel's end button.
                ending = true
                listener?.onEndRequested()
                stopEverything()
                return START_NOT_STICKY
            }
            else -> Unit
        }
        if (phase != Phase.Starting) return START_NOT_STICKY

        // Foreground *first*, microphone second: this order is the whole contract.
        val started = try {
            val (id, notification) = requireNotNull(notifications).build(phase = Phase.Listening, pausedBecause = null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(id, notification)
            }
            true
        } catch (t: Throwable) {
            // A service that cannot be foreground must not be capturing: a background capture is
            // killed within seconds anyway, and failing loudly here is what makes that visible.
            Log.e(TAG, "foreground start rejected", t)
            false
        }
        if (!started) {
            stopEverything()
            return START_NOT_STICKY
        }

        // The caller may already hold a Call lease on our behalf (`CallEntry` takes it, then starts us).
        // Adopting it is correct: MicOwner hands out one lease per feature, and this service *is* the
        // feature that was asked for.
        val existing = owner.lease?.takeIf { it.feature == MicOwner.Feature.Call }
        val claimed = existing ?: owner.acquire(MicOwner.Feature.Call)
        if (claimed == null) {
            // The recorder bar has the microphone; a call cannot start on top of it.
            Log.w(TAG, "microphone held by ${owner.current}")
            listener?.onBlocked(owner.current)
            stopEverything()
            return START_NOT_STICKY
        }
        lease = claimed
        phase = Phase.Listening
        val router = audioRouter
        if (router != null) {
            if (!router.start()) {
                Log.w(TAG, "audio focus request denied; ending voice call")
                stopEverything()
                return START_NOT_STICKY
            }
            listener?.onAudioRouteChanged(router.route.value, router.availableRoutes.value)
        }
        // Only now: registering before the microphone is ours would let a phone call stop a service
        // that never started.
        signals?.register { event -> onEvent(event) }
        listener?.onReady()
        listener?.onStateChanged(phase, null)
        onEvent(MicEvent.AppLeft)
        return START_NOT_STICKY
    }

    /**
     * One phone fact, resolved through [MicPolicy]. Every caller in this app goes through here, so the
     * rules live in one place rather than being re-derived by each listener.
     */
    fun onEvent(event: MicEvent) {
        val decision = MicPolicy.decide(event)
        when (decision) {
            MicDecision.Listen -> when (event) {
                // Only the fact that caused a pause may lift it: a screen unlock must not resume
                // capture that a route change is still holding paused.
                MicEvent.ScreenUnlocked -> {
                    pauses.remove(MicEvent.Verifying::class.java)
                    pauses.remove(MicEvent.ScreenLocked::class.java)
                    resumeIfPossible()
                }
                else -> resumeIfPossible()
            }
            is MicDecision.Pause -> {
                // A route change is the one pause that lifts itself once the new path settles.
                if (event is MicEvent.RouteChanged) {
                    audioRouter?.refreshAvailableRoutes()?.let { available ->
                        listener?.onAudioRouteChanged(audioRoute.value, available)
                    }
                    pauses.add(event.javaClass)
                    pause(decision.reason)
                    scheduleRouteSettle(event.javaClass)
                } else {
                    pauses.add(event.javaClass)
                    pause(decision.reason)
                }
            }
            is MicDecision.End -> {
                ending = true
                listener?.onStateChanged(phase, decision.reason)
                stopEverything()
            }
        }
    }

    private fun pause(reason: String) {
        if (phase == Phase.Ended || phase == Phase.Starting) return
        phase = Phase.Paused
        listener?.onPause(reason)
        notifications?.update(phase, reason)
        listener?.onStateChanged(phase, reason)
    }

    /**
     * Lifts a route-change pause after [MicPolicy.ROUTE_SETTLE_MS]. Android's own teardown of the old
     * audio path takes a moment; capturing through it would feed the AEC state of one route to the
     * gate of another.
     */
    private fun scheduleRouteSettle(key: Class<*>) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.postDelayed({
            pauses.remove(key)
            resumeIfPossible()
        }, MicPolicy.ROUTE_SETTLE_MS)
    }

    private fun resumeIfPossible() {
        if (ending || phase == Phase.Ended || phase == Phase.Starting) return
        if (pauses.isNotEmpty()) return
        // Every resume re-asks the OS rather than trusting what was true at start: a permission can be
        // revoked from Settings while the call runs, and resuming a microphone that is gone would
        // reopen the device into a silent stream.
        if (!runCatching { permissions.hasMicrophone(this) }.getOrDefault(false)) {
            Log.w(TAG, "microphone permission is gone; ending the call")
            onEvent(MicEvent.PermissionRevoked)
            return
        }
        if (lease == null) return
        phase = Phase.Listening
        listener?.onResume()
        notifications?.update(phase, null)
        listener?.onStateChanged(phase, null)
    }

    /**
     * Stops capture, the notification and the service — in that order, and idempotently.
     *
     * Called from the notification, from the controller, from a policy decision and from
     * `onDestroy`; all four can happen in one teardown, so every step tolerates being second.
     */
    private fun stopEverything() {
        val first = phase != Phase.Ended
        phase = Phase.Ended
        if (!first) return
        // Stop listening to the phone first: a callback delivered during teardown must find nothing.
        signals?.unregister()
        runCatching { audioRouter?.stop() }
        // Release this call's own lease before the service dies: handing back a *stale* lease would be
        // refused by MicOwner and would leave the bar locked out until the process restarted.
        lease?.let { owner.release(it) }
        lease = null
        pauses.clear()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        listener?.onStateChanged(Phase.Ended, null)
        listener?.onStopped()
        stopSelf()
    }

    override fun onDestroy() {
        // Every teardown path lands here; the listener is told once, by stopEverything() or by a
        // direct stopService that never ran it.
        ending = true
        // Idempotent, and the pair to `register`: a receiver that outlives the service keeps it alive.
        signals?.unregister()
        runCatching { audioRouter?.stop() }
        lease?.let { owner.release(it) }
        lease = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        val first = phase != Phase.Ended
        phase = Phase.Ended
        if (first) listener?.onStopped()
        super.onDestroy()
    }

    private var ending = false

    /** What the service is doing right now; a test reads this where a device would read the panel. */
    fun phase(): Phase = phase

    companion object {
        const val TAG = "VoiceCallService"
        const val CHANNEL = "voice_call"
        const val NOTIFICATION_ID = 0x5643414c
        const val ACTION_END = "dev.pocketagent.appui.voice.END"
        const val EXTRA_LOCALE = "locale"
        private val DEFAULT_ROUTE_FLOW = MutableStateFlow(CallAudioRoute.Speaker)
        private val DEFAULT_ROUTES_FLOW = MutableStateFlow(setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker))

        /**
         * The controller half, installed by whoever owns the call (the panel, or a test).
         *
         * A listener rather than a bound service: the service must stay alive when the panel does not,
         * and a binder would tie the microphone to a composable's lifetime — the opposite of the point.
         */
        @Volatile
        var listener: Listener? = null

        /**
         * Starts the call. Returns false when it must not start: no microphone permission (the service
         * would be killed), or the microphone belongs to someone else.
         *
         * Callers must be *visible* — Android rejects a microphone FGS started from the background —
         * which is exactly the moment the user tapped the voice-call entry.
         *
         * [permissions] is the one OS question asked before opening a microphone. It is a parameter
         * rather than a direct `checkSelfPermission` call because "the owner revoked the microphone
         * while a call was running" is a real device path that no test can reproduce by toggling a
         * shadow: the granted-permission table is process-global and Robolectric cannot revoke it.
         */
        fun start(context: Context, permissions: CallPermissions = CallPermissions.System): Boolean {
            // A lease already held *for this feature* is the caller's own — `CallEntry` takes it, then
            // asks the service to start. Refusing here would make every real call impossible; only a
            // different feature holding the microphone means a call cannot start.
            val held = MicOwner.shared.lease
            if (held != null && held.feature != MicOwner.Feature.Call) {
                Log.w(TAG, "not starting: microphone held by ${held.feature}")
                return false
            }
            if (!permissions.hasMicrophone(context)) {
                Log.w(TAG, "not starting: no microphone permission")
                return false
            }
            return try {
                val intent = Intent(context, VoiceCallService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (t: Throwable) {
                // Android 12+ rejects a background start with ForegroundServiceStartNotAllowedException.
                Log.w(TAG, "foreground start rejected", t)
                false
            }
        }

        /** Ends the call from outside the service (the panel's red button). Idempotent. */
        fun end(context: Context) {
            runCatching { context.stopService(Intent(context, VoiceCallService::class.java)) }
        }

        /** Sends the notification's end action; separated so a test can drive the same path. */
        fun endIntent(context: Context): Intent = Intent(context, VoiceCallService::class.java).setAction(ACTION_END)
    }

    /**
     * The microphone permission, as a swappable question.
     *
     * One method, because it is one question, and because the answer cannot be faked inside a process
     * where it was already granted: the shadow's grant table is static and irreversible.
     */
    interface CallPermissions {
        fun hasMicrophone(context: Context): Boolean

        companion object {
            /** What a real device answers. */
            val System: CallPermissions = object : CallPermissions {
                override fun hasMicrophone(context: Context): Boolean =
                    CallNotifications.hasMicrophonePermission(context)
            }
        }
    }

    /**
     * Everything the service tells its owner. One interface, so "what a device does" is the same shape
     * as "what a test pretends", and the controller listens to one thing rather than to four.
     */
    interface Listener {
        /** `onCreate` ran; the service object exists but is not foreground yet. */
        fun onServiceCreated(service: VoiceCallService) = Unit

        /** Foreground *and* holding the microphone: capture may start. */
        fun onReady() = Unit

        /** Another component holds the microphone, so the call cannot start. */
        fun onBlocked(feature: MicOwner.Feature?) = Unit

        /** Stop delivering frames; the conversation stays alive. */
        fun onPause(reason: String) = Unit

        /** Capture may resume. */
        fun onResume() = Unit

        /** The notification's "结束语音". */
        fun onEndRequested() = Unit

        /** The service is gone; nothing may capture any more. */
        fun onStopped() = Unit

        /** For a panel that wants to show why it is paused. */
        fun onStateChanged(phase: Phase, reason: String?) = Unit

        /** Active call audio route or available routes changed (听筒 / 免提 / 蓝牙 SCO). */
        fun onAudioRouteChanged(route: CallAudioRoute, available: Set<CallAudioRoute>) = Unit
    }
}

/**
 * The persistent notification: the title, the "结束语音" action, and the way back to the panel.
 *
 * Kept separate from the service so its wording and its intents can be checked without starting one,
 * and so the locale rule lives in one place: the spec asks for 「喵办在听」 in Chinese and
 * 「Miodo is listening」 in English, chosen at build time from the device locale rather than from a
 * resource the service cannot reach while the process is frozen.
 */
class CallNotifications(private val context: Context) {

    /** Builds the notification for [phase]; a paused call says why, because a silent mic is confusing. */
    fun build(phase: VoiceCallService.Phase, pausedBecause: String?): Pair<Int, Notification> {
        ensureChannel()
        val english = !context.resources.configuration.locales[0].language.startsWith("zh")
        val title = if (english) "Miodo is listening" else "喵办在听"
        val text = when {
            pausedBecause != null -> if (english) "Paused: $pausedBecause" else "已暂停：$pausedBecause"
            phase == VoiceCallService.Phase.Paused -> if (english) "Paused" else "已暂停"
            else -> if (english) "Tap to return to the call" else "点一下回到对话"
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, VoiceCallService.CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return VoiceCallService.NOTIFICATION_ID to builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openPanel())
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (english) "End voice" else "结束语音",
                    endPending(),
                ).build(),
            )
            .build()
    }

    /** Re-posts the live notification; a no-op before `startForeground`. */
    fun update(phase: VoiceCallService.Phase, pausedBecause: String?) {
        val (id, notification) = build(phase, pausedBecause)
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.notify(id, notification)
        }
    }

    private fun openPanel(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun endPending(): PendingIntent = PendingIntent.getService(
        context,
        REQUEST_END,
        VoiceCallService.endIntent(context),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(VoiceCallService.CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    VoiceCallService.CHANNEL,
                    "Voice call",
                    // A call is an ongoing activity: low importance keeps it quiet but visible.
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "Microphone in use for a voice conversation" },
            )
        }
    }

    companion object {
        private const val REQUEST_OPEN = 1
        private const val REQUEST_END = 2

        /** The one permission that decides whether a microphone service can exist at all. */
        fun hasMicrophonePermission(context: Context): Boolean =
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

        /**
         * Notifications toggled off in settings is *not* a reason to refuse a call: the service still
         * runs, the microphone still captures, and only the shade entry is missing. This is what the
         * spec means by "Android 13+ 通知权限缺失时仍能工作".
         */
        fun canPostNotifications(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}
