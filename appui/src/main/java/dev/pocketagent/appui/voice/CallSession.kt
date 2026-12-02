package dev.pocketagent.appui.voice

import android.content.Context
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.appui.ui.CallController
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.FakeCallController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One spoken call, from the tap to the teardown: everything the UI would otherwise have to remember
 * in the right order.
 *
 * No Compose, no Activity, no `@Composable`: the panel calls [start] and [end] and draws [state]; the
 * ordering — lease, permission, service, controller — lives here, where it is testable and where a
 * reviewer can read it in one screen.
 *
 * ```
 *   start()  lease ─▶ permission ─▶ VoiceCallService.start ─▶ (onReady) RealCallController.start
 *              └─ any refusal releases the lease and returns it, so a second tap is harmless
 *
 *   end()    controller.end ─▶ service stop ─▶ lease release ─▶ close
 *              └─ idempotent; the four exits (red button, Back, notification, policy) all land here
 * ```
 *
 * The microphone lease is taken **synchronously in [start]**, before anything is asked of Android: a
 * recorder bar that took it a moment ago must refuse the call rather than let it capture nothing.
 *
 * ## Threading
 *
 * Everything here runs on the **main thread**, and that is the contract, not an accident: [start] and
 * [end] are called from the panel's click and lifecycle callbacks, and every [VoiceCallService.Listener]
 * callback arrives on the main thread because the service posts them there. So the fields below need no
 * lock, and `@Volatile` is belt-and-braces for a reader on another thread, not a substitute for one.
 * Debug builds assert it ([checkMainThread]) so a violation fails in a test rather than as a race.
 */
class CallSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: AgentSession,
    /** How the panel learns that the call it asked for could not start. */
    private val onRefused: (Refusal) -> Unit = {},
    /** Asked once, before the service: a microphone service without it is killed. */
    private val hasMicrophone: (Context) -> Boolean = { ctx ->
        ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    },
    /** Starts the service; a parameter so the ordering can be tested without Android's answer. */
    private val launchService: (Context) -> Boolean = { VoiceCallService.start(it) },
    /** Builds the real controller, or null when this session has no engine (a preview). */
    private val buildController: (Context, CoroutineScope, AgentSession) -> CallController? =
        { ctx, scope, agent -> RealCallFactory.make(ctx, scope, agent) },
    /** Assert the main-thread contract; on by default in a debug build. */
    private val assertMainThread: Boolean = (context.applicationInfo.flags and
        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
    /** The preview script, used only when [buildController] has nothing real to build. */
    private val fakeController: (CoroutineScope) -> CallController = { s ->
        FakeCallController(s, dev.pocketagent.agent.Waiting.Approve("M0 Inbox", "妈妈", "我今晚晚点回家")).also { it.start() }
    },
) {

    /** Why a call did not start, phrased for the person who tapped. */
    enum class Refusal {
        /** The recorder bar holds the microphone. */
        MicrophoneBusy,

        /** Android will not give this app the microphone. */
        NoPermission,

        /** The service refused to start (a background start, or no microphone service at all). */
        ServiceRefused,

        /** A call is already running: a second tap changes nothing. */
        AlreadyRunning,

        /**
         * The call was granted everything and could not be built: the microphone or the recognizer
         * refused. The lease is already back; there is nothing to retry from the panel's side.
         */
        Failed,
    }

    /** What the panel draws. Null while no call is open. */
    private val _controller = MutableStateFlow<CallController?>(null)
    val controller: StateFlow<CallController?> = _controller.asStateFlow()

    /** The controller's own state, so a panel never has to observe two flows. */
    private val _state = MutableStateFlow<CallUi?>(null)
    val state: StateFlow<CallUi?> = _state.asStateFlow()

    /** Active call audio route (Earpiece / Speaker / BluetoothSco) for M6 UI controls. */
    private val _audioRoute = MutableStateFlow(CallAudioRoute.Speaker)
    val audioRoute: StateFlow<CallAudioRoute> = _audioRoute.asStateFlow()

    /** Currently available call audio routes (BluetoothSco appears when SCO/BLE headset is connected). */
    private val _availableAudioRoutes = MutableStateFlow(setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker))
    val availableAudioRoutes: StateFlow<Set<CallAudioRoute>> = _availableAudioRoutes.asStateFlow()

    /** Switches the live call's audio output route (听筒 / 免提 / 蓝牙 SCO). */
    fun setAudioRoute(route: CallAudioRoute): Boolean {
        checkMainThread()
        val service = liveService ?: return false
        val switched = service.setAudioRoute(route)
        if (switched) {
            _audioRoute.value = service.audioRoute.value
            _availableAudioRoutes.value = service.availableAudioRoutes.value
        }
        return switched
    }

    // The lease this call holds. Cleared by end() and by nothing else.
    @Volatile private var lease: MicOwner.Lease? = null
    @Volatile private var started = false

    /** True between a successful start and end. */
    val running: Boolean get() = _controller.value != null || started

    /**
     * The one entry point. Returns false and reports why when the call cannot start; never throws.
     *
     * Idempotent: tapping the entry twice opens one call and the second tap reports
     * [Refusal.AlreadyRunning] rather than taking a second lease.
     */
    fun start(): Boolean {
        checkMainThread()
        if (running) {
            onRefused(Refusal.AlreadyRunning)
            return false
        }
        // 1. The microphone, synchronously. Whoever holds it refuses this call, not the service.
        val taken = MicOwner.shared.acquire(MicOwner.Feature.Call)
        if (taken == null) {
            onRefused(Refusal.MicrophoneBusy)
            return false
        }
        // 2. Android's permission. A refusal takes nothing with it.
        if (!runCatching { hasMicrophone(context) }.getOrDefault(false)) {
            MicOwner.shared.release(taken)
            onRefused(Refusal.NoPermission)
            return false
        }
        // 3. The foreground service, which is what keeps the call alive in the background.
        if (!runCatching { launchService(context) }.getOrDefault(false)) {
            MicOwner.shared.release(taken)
            onRefused(Refusal.ServiceRefused)
            return false
        }
        lease = taken
        started = true
        // The controller is built by `onServiceReady`, not here: until the service is foreground and
        // holding the microphone, a controller that started capturing would be killed mid-sentence.
        val bridge = Bridge()
        installed = bridge
        VoiceCallService.listener = bridge
        return true
    }

    /** The service is foreground and holds the microphone, so capture may begin. */
    private fun onServiceReady() {
        checkMainThread()
        if (!started) return
        // A real session gets a real controller or an honest failure — never the preview script. The
        // preview speaks a canned「妈妈 / 我今晚晚点回家」, and showing that to someone who asked for a
        // real task is worse than showing nothing: they would read a fake approval card as their own.
        val built = runCatching { buildController(context, scope, session) }
        val controller = built.getOrNull()
        if (controller == null) {
            if (session is dev.pocketagent.agent.EngineSession) {
                // Either the factory threw (AudioRecord refused) or it said there is nothing to build.
                onRefused(Refusal.Failed)
                end()
            } else {
                // Not a real engine (a preview, a demo): the script is the intended behaviour here.
                install(fakeController(scope))
            }
            return
        }
        install(controller)
    }

    /** Hand the panel a running controller and start mirroring its state. */
    private fun install(controller: CallController) {
        // `RealCallController` has an explicit start (it opens the microphone); anything else in this
        // project is already running when it is handed over. Start by type rather than by guessing.
        when (controller) {
            is RealCallController -> controller.start()
            else -> Unit
        }
        // A pause that arrived between the service becoming ready and the controller appearing must not
        // be lost: the call opens already paused rather than capturing behind a locked screen.
        policyPause?.let { controller.pauseForPolicy(it) }
        _controller.value = controller
        _state.value = controller.state.value
        // One subscription, cancelled by end(): without the handle, a finished call keeps a coroutine
        // alive until its controller's flow completes, which it never does.
        mirror = scope.launch {
            controller.state.collect { next ->
                if (_controller.value === controller) _state.value = next
            }
        }
    }

    /** The service paused capture (the unlock screen, a locked screen, a route change). */
    fun onPause(reason: String) {
        policyPause = reason
        _paused.value = reason
        // Updating the notification is not pausing the conversation: the controller owns the microphone
        // and must stop reading frames and drop in-flight recognition too (P1-V2). A controller built
        // after this fact is told by [install].
        _controller.value?.pauseForPolicy(reason)
    }

    /** Capture resumed. The controller keeps the owner's own mute, if that is on. */
    fun onResume() {
        policyPause = null
        _paused.value = null
        _controller.value?.resumeFromPolicy()
    }

    /** The platform reason currently holding capture paused, or null. Applied when a controller is installed. */
    @Volatile private var policyPause: String? = null

    /**
     * Why capture is paused right now, or null.
     *
     * A flow rather than a field: the panel draws「已暂停：<原因>」 and must be able to observe it
     * changing (a screen that locks and unlocks during one call pauses twice). Cleared by [end], so a
     * new call never starts out paused.
     */
    private val _paused = MutableStateFlow<String?>(null)
    val paused: StateFlow<String?> = _paused.asStateFlow()

    /**
     * Ends the call from every exit. Idempotent: the second call does nothing and returns false.
     *
     * Order matters and is the whole contract: the controller silences the speaker, the service gives
     * back the foreground state and the microphone, and the lease goes last so that a service still
     * shutting down cannot be entered by the recorder bar.
     */
    fun end(): Boolean {
        checkMainThread()
        if (!started && _controller.value == null) return false
        started = false
        val controller = _controller.value
        _controller.value = null
        _state.value = null
        runCatching { controller?.end() }
        runCatching { VoiceCallService.end(context) }
        lease?.let { runCatching { MicOwner.shared.release(it) } }
        lease = null
        liveService = null
        _audioRoute.value = CallAudioRoute.Speaker
        _availableAudioRoutes.value = setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker)
        policyPause = null
        _paused.value = null
        mirror?.cancel()
        mirror = null
        val held = installed
        if (held != null && VoiceCallService.listener === held) VoiceCallService.listener = null
        installed = null
        return true
    }

    /** The state mirror installed by [install]; cancelled by [end]. */
    @Volatile private var mirror: kotlinx.coroutines.Job? = null

    /**
     * Debug builds only (see the class comment): a call from another thread is a programming error, so
     * it fails where it happened rather than as a lost update later. Off on a release build, where the
     * cost of a wrong assertion is a crash in the middle of a call.
     */
    private fun checkMainThread() {
        if (!assertMainThread) return
        val looper = android.os.Looper.myLooper()
        check(looper == android.os.Looper.getMainLooper()) {
            "CallSession must run on the main thread, not ${Thread.currentThread().name}"
        }
    }

    /** The live service, once Android has created it. */
    @Volatile private var liveService: VoiceCallService? = null

    /** The listener this session installed, so [end] only clears its own. */
    @Volatile private var installed: VoiceCallService.Listener? = null

    /** The service found the microphone taken at the last moment. */
    private fun onBlockedByService() {
        onRefused(Refusal.MicrophoneBusy)
        end()
    }

    /** The one listener this session installs: a single object, so `end` can compare identity. */
    private inner class Bridge : VoiceCallService.Listener {
        override fun onReady() = onServiceReady()
        override fun onPause(reason: String) = this@CallSession.onPause(reason)
        override fun onResume() = this@CallSession.onResume()
        override fun onEndRequested() {
            end()
        }
        override fun onStopped() {
            end()
        }
        override fun onBlocked(feature: MicOwner.Feature?) = onBlockedByService()
        override fun onStateChanged(phase: VoiceCallService.Phase, reason: String?) = Unit
        override fun onAudioRouteChanged(route: CallAudioRoute, available: Set<CallAudioRoute>) {
            _audioRoute.value = route
            _availableAudioRoutes.value = available
        }
        override fun onServiceCreated(service: VoiceCallService) {
            this@CallSession.liveService = service
            _audioRoute.value = service.audioRoute.value
            _availableAudioRoutes.value = service.availableAudioRoutes.value
        }
    }

    companion object {
        /** True when this app may hold the microphone right now. */
        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}
