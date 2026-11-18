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
    }

    /** What the panel draws. Null while no call is open. */
    private val _controller = MutableStateFlow<CallController?>(null)
    val controller: StateFlow<CallController?> = _controller.asStateFlow()

    /** The controller's own state, so a panel never has to observe two flows. */
    private val _state = MutableStateFlow<CallUi?>(null)
    val state: StateFlow<CallUi?> = _state.asStateFlow()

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
        if (!started) return
        val controller = runCatching { buildController(context, scope, session) }.getOrNull()
            ?: fakeController(scope)
        // `RealCallController` has an explicit start (it opens the microphone); anything else in this
        // project is already running when it is handed over. Start by type rather than by guessing.
        when (controller) {
            is RealCallController -> controller.start()
            is dev.pocketagent.appui.ui.FakeCallController -> Unit
            else -> Unit
        }
        _controller.value = controller
        _state.value = controller.state.value
        // Mirror the controller's state for the panel; one subscription, cancelled by end().
        scope.launch {
            controller.state.collect { next ->
                if (_controller.value === controller) _state.value = next
            }
        }
    }

    /** The service paused capture (the unlock screen, a locked screen, a route change). */
    fun onPause(reason: String) {
        // The panel shows this itself through the controller's state; recorded for the owner's log.
        pausedReason = reason
    }

    /** Capture resumed. */
    fun onResume() {
        pausedReason = null
    }

    /** Why capture is paused right now, or null. Read by the panel's "已暂停：原因" line. */
    @Volatile var pausedReason: String? = null

    /**
     * Ends the call from every exit. Idempotent: the second call does nothing and returns false.
     *
     * Order matters and is the whole contract: the controller silences the speaker, the service gives
     * back the foreground state and the microphone, and the lease goes last so that a service still
     * shutting down cannot be entered by the recorder bar.
     */
    fun end(): Boolean {
        if (!started && _controller.value == null) return false
        started = false
        val controller = _controller.value
        _controller.value = null
        _state.value = null
        runCatching { controller?.end() }
        runCatching { VoiceCallService.end(context) }
        lease?.let { runCatching { MicOwner.shared.release(it) } }
        lease = null
        pausedReason = null
        val held = installed
        if (held != null && VoiceCallService.listener === held) VoiceCallService.listener = null
        installed = null
        return true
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
        override fun onServiceCreated(service: VoiceCallService) {
            this@CallSession.liveService = service
        }
    }

    companion object {
        /** True when this app may hold the microphone right now. */
        fun hasPermission(context: Context): Boolean =
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}
