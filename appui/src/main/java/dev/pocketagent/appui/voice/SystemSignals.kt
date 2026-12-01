package dev.pocketagent.appui.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.util.Log

/**
 * The phone's own events, as this app's vocabulary: one interface, one Android implementation, and a
 * service that only ever sees [MicEvent].
 *
 * This seam exists because every signal here is something a JVM test cannot produce honestly — a real
 * incoming call, a real screen lock, a real headset being plugged in. What *is* testable is the
 * service's response, so the service takes this interface and the tests push through it; the Android
 * side is a thin adapter whose only job is to be registered and unregistered as a pair.
 *
 * **Registration is symmetric by construction.** [register] and [unregister] are the only two entry
 * points, [unregister] is idempotent, and every callback is dropped unless registered — so a receiver
 * that Android delivers late, after the service is gone, cannot pause or end anything.
 */
interface SystemSignals {

    /**
     * Starts delivering. Each callback runs on the main thread (Android's own dispatch thread for all
     * three sources), and none of them may block: they arrive while the phone is doing something else.
     */
    fun register(listener: (MicEvent) -> Unit)

    /** Stops delivering. Idempotent, and no callback is delivered after it returns. */
    fun unregister()

    /** True between a successful [register] and [unregister]. */
    val registered: Boolean
}

/**
 * The real signals: audio mode, screen state, audio devices.
 *
 * ## Why each source, and what it can and cannot see
 *
 * - **`AudioManager.mode`** is the honest, permission-free way to learn that a call is happening:
 *   `MODE_IN_CALL` and `MODE_IN_COMMUNICATION` are set by the phone app and by any VoIP app, and a
 *   voice call cannot coexist with either. `TelephonyCallback` would be more precise, but it needs
 *   `READ_PHONE_STATE` — a dangerous permission this app has no business asking the owner for just to
 *   notice a call, so it is **not** used even when available.
 * - **Audio focus loss** catches the apps that take the call route without setting the mode (some
 *   messaging clients). Either one is enough to end a voice call; this uses the mode as the trigger
 *   and keeps the check cheap.
 * - **Screen off / user present** are the only two broadcasts the platform guarantees to a running
 *   foreground service, and both are sent on the main thread.
 * - **Audio device add/remove** is the route change: headphones in or out, Bluetooth connecting.
 *
 * Each registration is undone in [unregister] in the same order, because a leaked receiver keeps the
 * service alive and a leaked `AudioDeviceCallback` keeps the audio server holding a reference.
 */
internal class AndroidSystemSignals(
    private val context: Context,
    /** The mode the audio system reports; a parameter so the adapter itself stays dumb. */
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java),
    private val handler: Handler = Handler(Looper.getMainLooper()),
    /** True while *this* process owns `MODE_IN_COMMUNICATION` for hardware AEC. */
    private val ownsCommunication: () -> Boolean = { false },
    /** True while *this* process holds the active call [android.media.AudioFocusRequest]. */
    private val hasAudioFocus: () -> Boolean = { true },
) : SystemSignals {

    private val lock = Any()
    private var listener: ((MicEvent) -> Unit)? = null
    private var receiver: BroadcastReceiver? = null
    private var devices: AudioDeviceCallback? = null
    private var lastRoute: Route? = null

    override val registered: Boolean get() = synchronized(lock) { listener != null }

    override fun register(listener: (MicEvent) -> Unit) {
        synchronized(lock) {
            if (this.listener != null) {
                // A second register replaces the listener rather than doubling the delivery.
                this.listener = listener
                return
            }
            this.listener = listener
        }
        val screen = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> emit(MicEvent.ScreenLocked)
                    Intent.ACTION_USER_PRESENT -> emit(MicEvent.ScreenUnlocked)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // Not exported: these are our own notifications to ourselves, and an exported receiver would
        // let any app on the device pause a voice call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(screen, filter)
        }
        receiver = screen

        audioManager?.let { manager ->
            lastRoute = routeOf(runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull())
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    val next = routeOf(addedDevices) ?: return
                    lastRoute = next
                    emit(MicEvent.RouteChanged(next))
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (removedDevices.isNullOrEmpty()) return
                    val activeOutputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
                    val remaining = routeOf(activeOutputs) ?: Route.Speaker
                    if (remaining != lastRoute || routeOf(removedDevices) == Route.Headset) {
                        lastRoute = remaining
                        emit(MicEvent.RouteChanged(remaining))
                    }
                }
            }
            manager.registerAudioDeviceCallback(callback, handler)
            devices = callback
            // The mode is only observable by polling: Android has no "mode changed" callback. One
            // Handler on the main looper is the cheapest honest way, and it stops with the service.
            startModeWatch(manager)
        }
    }

    private var modeWatch: Runnable? = null
    @Volatile private var lastMode = -1

    private fun startModeWatch(manager: AudioManager) {
        val task = object : Runnable {
            override fun run() {
                if (!registered) return
                val mode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                if (mode != lastMode) {
                    val previous = lastMode
                    lastMode = mode
                    evaluateModeChange(
                        previousMode = previous,
                        newMode = mode,
                        ownsCommunication = ownsCommunication(),
                        hasAudioFocus = hasAudioFocus(),
                    )?.let(::emit)
                }
                handler.postDelayed(this, MODE_POLL_MS)
            }
        }
        modeWatch = task
        lastMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        handler.postDelayed(task, MODE_POLL_MS)
    }

    override fun unregister() {
        val held = synchronized(lock) {
            val had = listener
            listener = null
            had
        }
        if (held == null) return
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        devices?.let { callback -> runCatching { audioManager?.unregisterAudioDeviceCallback(callback) } }
        devices = null
        modeWatch?.let { handler.removeCallbacks(it) }
        modeWatch = null
        lastMode = -1
        lastRoute = null
    }

    private fun emit(event: MicEvent) {
        // The listener is read under the lock: an unregister that already ran means this is a late
        // callback, and a late callback must not move a stopped service.
        val current = synchronized(lock) { listener }
        if (current == null) {
            Log.d(TAG, "dropping ${event::class.simpleName}: not registered")
            return
        }
        current(event)
    }

    /** The route a set of devices implies, or null when the change is not a route change to us. */
    private fun routeOf(devices: Array<out AudioDeviceInfo>?): Route? {
        if (devices.isNullOrEmpty()) return null
        return routeOfDeviceTypes(devices.map { it.type })
    }

    internal companion object {
        const val TAG = "SystemSignals"

        /**
         * Audio mode has no callback, so it is polled. 500 ms is far below the time a user needs to
         * notice a paused microphone, and the check is one integer read.
         */
        const val MODE_POLL_MS = 500L

        /**
         * Distinguishes our own `MODE_IN_COMMUNICATION` (hardware AEC) from a real external carrier
         * call (`MODE_IN_CALL`) or an external VoIP app preempting communication mode / audio focus.
         */
        fun evaluateModeChange(
            previousMode: Int,
            newMode: Int,
            ownsCommunication: Boolean,
            hasAudioFocus: Boolean,
        ): MicEvent? = when {
            newMode == AudioManager.MODE_IN_CALL -> MicEvent.PhoneCall
            newMode == AudioManager.MODE_IN_COMMUNICATION -> {
                if (ownsCommunication && hasAudioFocus) null else MicEvent.PhoneCall
            }
            previousMode == AudioManager.MODE_IN_CALL -> MicEvent.ScreenUnlocked
            previousMode == AudioManager.MODE_IN_COMMUNICATION && !ownsCommunication -> MicEvent.ScreenUnlocked
            else -> null
        }

        /** Maps an `AudioFocusRequest` focus change to [MicEvent.PhoneCall] when preempted externally. */
        fun evaluateFocusChange(focusChange: Int, abandoningFocus: Boolean): MicEvent? {
            if (abandoningFocus) return null
            return if (CallAudioRouter.isFocusLoss(focusChange)) MicEvent.PhoneCall else null
        }

        /** True for wired, USB, BLE, A2DP, or Bluetooth SCO headsets. */
        fun isHeadsetDeviceType(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_BLE_HEADSET

        fun routeOfDeviceTypes(types: Collection<Int>): Route? {
            if (types.isEmpty()) return null
            return if (types.any(::isHeadsetDeviceType)) Route.Headset else Route.Speaker
        }
    }
}
