package dev.pocketagent.appui.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * User-selectable and OS-observable audio routes during a voice call.
 *
 * Exposed to M6 UI (`VoiceCall.kt`) via [CallSession.audioRoute], [CallSession.availableAudioRoutes],
 * and [CallSession.setAudioRoute].
 */
enum class CallAudioRoute {
    /** 听筒（或已连接的有线/USB 近耳耳机通路） */
    Earpiece,

    /** 免提扬声器 */
    Speaker,

    /** 蓝牙 SCO / BLE 语音耳机 */
    BluetoothSco,
}

/** Pure device-type classification helpers for JVM testing and [CallAudioRouter]. */
internal object CallAudioRouting {

    fun isBluetoothCommDeviceType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET

    fun isWiredHeadsetDeviceType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

    fun callRouteFromDeviceType(type: Int): CallAudioRoute? = when {
        isBluetoothCommDeviceType(type) -> CallAudioRoute.BluetoothSco
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioRoute.Speaker
        type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || isWiredHeadsetDeviceType(type) -> CallAudioRoute.Earpiece
        else -> null
    }

    fun availableRoutesFromDeviceTypes(types: Collection<Int>): Set<CallAudioRoute> {
        val routes = linkedSetOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker)
        if (types.any(::isBluetoothCommDeviceType)) {
            routes += CallAudioRoute.BluetoothSco
        }
        return routes
    }

    /** Picks the best device id from `(id, type)` pairs for [target]. */
    fun selectDeviceIdForRoute(target: CallAudioRoute, devices: List<Pair<Int, Int>>): Int? = when (target) {
        CallAudioRoute.BluetoothSco ->
            devices.firstOrNull { it.second == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.first
                ?: devices.firstOrNull { it.second == AudioDeviceInfo.TYPE_BLE_HEADSET }?.first
        CallAudioRoute.Speaker ->
            devices.firstOrNull { it.second == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.first
        CallAudioRoute.Earpiece ->
            devices.firstOrNull { isWiredHeadsetDeviceType(it.second) }?.first
                ?: devices.firstOrNull { it.second == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }?.first
    }
}

/**
 * Owns the call's [AudioFocusRequest], `AudioManager.MODE_IN_COMMUNICATION` (hardware AEC), and
 * [CallAudioRoute] switching (earpiece / speaker / Bluetooth SCO).
 *
 * Separating focus + communication-mode ownership here is what prevents [AndroidSystemSignals] from
 * mistaking our own `MODE_IN_COMMUNICATION` for an external VoIP/carrier call.
 */
class CallAudioRouter(
    context: Context,
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java),
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val focusGainType: Int = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
    private val onFocusPreempted: () -> Unit = {},
    private val onRouteChanged: (CallAudioRoute, Set<CallAudioRoute>) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val abandoningFocus = AtomicBoolean(false)
    private val focusGranted = AtomicBoolean(false)

    private var focusRequest: AudioFocusRequest? = null
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var commListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private val _route = MutableStateFlow(CallAudioRoute.Speaker)
    val route: StateFlow<CallAudioRoute> = _route.asStateFlow()

    private val _availableRoutes = MutableStateFlow(setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker))
    val availableRoutes: StateFlow<Set<CallAudioRoute>> = _availableRoutes.asStateFlow()

    /** True only while this router holds `MODE_IN_COMMUNICATION` for our active voice call. */
    val ownsCommunicationMode: Boolean get() = active.get()

    /** True while our [AudioFocusRequest] is held and has not been preempted by another app. */
    val hasAudioFocus: Boolean get() = focusGranted.get()

    /**
     * Activates hardware AEC (`MODE_IN_COMMUNICATION`), requests transient exclusive audio focus,
     * and applies the initial route (`BluetoothSco` if connected, otherwise `Speaker`).
     */
    fun start(): Boolean {
        synchronized(lock) {
            if (active.get()) return true
            abandoningFocus.set(false)
            val manager = audioManager
            if (manager == null) {
                active.set(true)
                focusGranted.set(true)
                return true
            }
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val requested = AudioFocusRequest.Builder(focusGainType)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener({ change ->
                    if (!abandoningFocus.get() && isFocusLoss(change)) {
                        focusGranted.set(false)
                        onFocusPreempted()
                    } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                        focusGranted.set(true)
                    }
                }, handler)
                .build()
            val result = runCatching { manager.requestAudioFocus(requested) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                focusGranted.set(false)
                return false
            }
            focusRequest = requested
            focusGranted.set(true)
            previousMode = runCatching { manager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
            active.set(true)

            registerCommListener(manager)
            val available = refreshAvailableRoutesLocked(manager)
            val initial = if (CallAudioRoute.BluetoothSco in available) {
                CallAudioRoute.BluetoothSco
            } else {
                CallAudioRoute.Speaker
            }
            applyRouteLocked(manager, initial)
            return true
        }
    }

    /** Switches the call audio route to [target] (Earpiece / Speaker / BluetoothSco). */
    fun setRoute(target: CallAudioRoute): Boolean = synchronized(lock) {
        val manager = audioManager
        if (manager == null) {
            _route.value = target
            onRouteChanged(target, _availableRoutes.value)
            return true
        }
        val available = refreshAvailableRoutesLocked(manager)
        if (target == CallAudioRoute.BluetoothSco && CallAudioRoute.BluetoothSco !in available) {
            return false
        }
        applyRouteLocked(manager, target)
    }

    /** Refreshes the set of currently available call audio routes (including Bluetooth SCO). */
    fun refreshAvailableRoutes(): Set<CallAudioRoute> = synchronized(lock) {
        val manager = audioManager ?: return@synchronized _availableRoutes.value
        refreshAvailableRoutesLocked(manager)
    }

    fun stop() {
        val manager: AudioManager?
        val request: AudioFocusRequest?
        val prevMode: Int
        val listener: AudioManager.OnCommunicationDeviceChangedListener?
        synchronized(lock) {
            if (!active.getAndSet(false) && focusRequest == null) return
            abandoningFocus.set(true)
            focusGranted.set(false)
            manager = audioManager
            request = focusRequest
            focusRequest = null
            prevMode = previousMode
            previousMode = AudioManager.MODE_NORMAL
            listener = commListener
            commListener = null
        }
        if (manager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                listener?.let { runCatching { manager.removeOnCommunicationDeviceChangedListener(it) } }
                runCatching { manager.clearCommunicationDevice() }
            }
            @Suppress("DEPRECATION")
            runCatching { manager.isSpeakerphoneOn = false }
            runCatching { manager.mode = prevMode }
            request?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
        }
    }

    private fun refreshAvailableRoutesLocked(manager: AudioManager): Set<CallAudioRoute> {
        val types = collectDeviceTypes(manager)
        val routes = CallAudioRouting.availableRoutesFromDeviceTypes(types)
        _availableRoutes.value = routes
        return routes
    }

    private fun applyRouteLocked(manager: AudioManager, target: CallAudioRoute): Boolean {
        var applied = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = runCatching { manager.availableCommunicationDevices }.getOrDefault(emptyList())
            val pickedId = CallAudioRouting.selectDeviceIdForRoute(
                target,
                commDevices.map { it.id to it.type },
            )
            val picked = pickedId?.let { id -> commDevices.firstOrNull { it.id == id } }
            if (picked != null) {
                applied = runCatching { manager.setCommunicationDevice(picked) }.getOrDefault(false)
            }
        }
        if (!applied && target != CallAudioRoute.BluetoothSco) {
            @Suppress("DEPRECATION")
            runCatching {
                manager.isSpeakerphoneOn = (target == CallAudioRoute.Speaker)
                applied = true
            }
        }
        if (applied || audioManager == null) {
            _route.value = target
            onRouteChanged(target, _availableRoutes.value)
        }
        return applied
    }

    private fun registerCommListener(manager: AudioManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || commListener != null) return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            val mapped = device?.let { CallAudioRouting.callRouteFromDeviceType(it.type) } ?: return@OnCommunicationDeviceChangedListener
            val available = synchronized(lock) { refreshAvailableRoutesLocked(manager) }
            if (_route.value != mapped) {
                _route.value = mapped
            }
            onRouteChanged(mapped, available)
        }
        commListener = listener
        runCatching {
            manager.addOnCommunicationDeviceChangedListener(Executor { handler.post(it) }, listener)
        }
    }

    private fun collectDeviceTypes(manager: AudioManager): List<Int> {
        val commTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { manager.availableCommunicationDevices.map { it.type } }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (commTypes.isNotEmpty()) return commTypes
        return runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        }.getOrDefault(emptyList())
    }

    companion object {
        internal fun isFocusLoss(change: Int): Boolean =
            change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
    }
}
