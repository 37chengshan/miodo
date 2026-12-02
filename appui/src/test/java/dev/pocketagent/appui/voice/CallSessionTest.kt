package dev.pocketagent.appui.voice

import android.content.Context
import android.os.Build
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.ui.CallController
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.FakeCallController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [CallSession] on Robolectric: the order, the four exits, and where the fake is allowed.
 *
 * This class is the one place the UI cannot get wrong if it only calls `start`/`end`, so every
 * assertion here is about something a reviewer would otherwise have to trace through composables: the
 * lease is taken before Android is asked anything, a refusal takes nothing with it, and all four exits
 * land on the same idempotent teardown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class CallSessionTest {

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = androidx.test.core.app.ApplicationProvider.getApplicationContext()
        MicOwner.shared.clear()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        MicOwner.shared.clear()
        VoiceCallService.listener = null
    }

    /** A session with everything that touches Android stubbed, so the ordering is what is tested. */
    private fun session(
        hasMic: Boolean = true,
        launches: Boolean = true,
        controller: CallController? = null,
        refusals: MutableList<CallSession.Refusal> = ArrayList(),
        onEnd: (CallController) -> Unit = {},
        agent: AgentSession = FakeAgent(),
        build: ((Context, CoroutineScope, AgentSession) -> CallController?)? = null,
        fake: ((CoroutineScope) -> CallController)? = null,
        assertMain: Boolean = false,
    ) = CallSession(
        context = context,
        scope = scope,
        session = agent,
        onRefused = { refusals.add(it) },
        hasMicrophone = { hasMic },
        launchService = { launches },
        buildController = build ?: { _, _, _ -> controller?.let { Wrapped(it, onEnd) } },
        fakeController = fake ?: { s ->
            FakeCallController(s, dev.pocketagent.agent.Waiting.Approve("M0 Inbox", "妈妈", "到家了"))
        },
        assertMainThread = assertMain,
    )

    /** An [dev.pocketagent.agent.EngineSession]-shaped session, for the cases where "real" matters. */
    private fun engineSession(
        foregroundStart: suspend () -> dev.pocketagent.agent.AgentRunService.ForegroundAwait = {
            dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready
        },
    ): AgentSession =
        dev.pocketagent.agent.EngineSession(context,
            foregroundStart = foregroundStart,
        )

    // ---- the order ---------------------------------------------------------------------------

    @Test
    fun aCallTakesTheLeaseThenTheServiceAndOnlyThenStartsCapture() {
        val order = ArrayList<String>()
        val controller = ObservingController { order.add("controller.start") }
        val session = CallSession(
            context = context,
            scope = scope,
            session = FakeAgent(),
            hasMicrophone = {
                order.add("permission")
                true
            },
            launchService = {
                order.add("service.start")
                true
            },
            buildController = { _, _, _ ->
                order.add("controller.build")
                // Clear what the constructor recorded, so the order shows only the session's own calls.
                order.removeAll { it == "controller.start" }
                controller
            },
        )

        assertTrue(session.start())
        assertEquals("the lease is taken before Android is asked anything", MicOwner.Feature.Call, MicOwner.shared.lease?.feature)
        assertEquals(
            "the lease is taken, then Android is asked, then the service starts",
            listOf("permission", "service.start"),
            order.filter { it != "controller.start" && it != "controller.build" },
        )

        // The service reports readiness, and only then does a controller exist.
        VoiceCallService.listener?.onReady()
        assertEquals(
            "lease -> permission -> service, then build on onReady",
            listOf("permission", "service.start", "controller.build"),
            order.filter { it != "controller.start" },
        )
    }

    @Test
    fun aBusyMicrophoneIsRefusedBeforeThePermissionIsAsked() {
        val order = ArrayList<String>()
        MicOwner.shared.acquire(MicOwner.Feature.Bar)
        val refusals = ArrayList<CallSession.Refusal>()
        val session = CallSession(
            context = context,
            scope = scope,
            session = FakeAgent(),
            onRefused = { refusals.add(it) },
            hasMicrophone = {
                order.add("permission")
                true
            },
            launchService = {
                order.add("service")
                true
            },
        )
        assertFalse(session.start())
        assertEquals("nothing was asked of Android for a call that cannot start", emptyList<String>(), order)
        assertEquals(listOf(CallSession.Refusal.MicrophoneBusy), refusals)
        assertEquals("and the bar still holds it", MicOwner.Feature.Bar, MicOwner.shared.current)
    }

    @Test
    fun everyRefusalLeavesTheMicrophoneFree() {
        val refusals = ArrayList<CallSession.Refusal>()
        assertFalse(session(hasMic = false, refusals = refusals).start())
        assertEquals(listOf(CallSession.Refusal.NoPermission), refusals)
        assertNull("a permission refusal takes nothing", MicOwner.shared.lease)

        refusals.clear()
        assertFalse(session(launches = false, refusals = refusals).start())
        assertEquals(listOf(CallSession.Refusal.ServiceRefused), refusals)
        assertNull("a service refusal takes nothing", MicOwner.shared.lease)
    }

    @Test
    fun aSecondTapDoesNotTakeASecondLease() {
        val refusals = ArrayList<CallSession.Refusal>()
        val session = session(refusals = refusals)
        assertTrue(session.start())
        assertFalse("a call is already running", session.start())
        assertEquals(listOf(CallSession.Refusal.AlreadyRunning), refusals)
        assertEquals(MicOwner.Feature.Call, MicOwner.shared.current)
    }

    // ---- the four exits ----------------------------------------------------------------------

    @Test
    fun theRedButtonEndsTheControllerTheServiceAndTheLease() {
        val ended = ArrayList<String>()
        val session = session(controller = ObservingController {}, onEnd = { ended.add("controller.end") })
        session.start()
        VoiceCallService.listener?.onReady()

        assertTrue(session.end())
        assertEquals("the controller was ended", listOf("controller.end"), ended)
        assertNull("the lease went back", MicOwner.shared.lease)
        assertNull("the panel has nothing to draw", session.state.value)
        assertNull("and nothing is listening", VoiceCallService.listener)
    }

    @Test
    fun endingTwiceIsHarmlessAndReportsFalse() {
        val ended = ArrayList<String>()
        val session = session(controller = ObservingController {}, onEnd = { ended.add("controller.end") })
        session.start()
        VoiceCallService.listener?.onReady()

        assertTrue(session.end())
        assertFalse("the second end changes nothing", session.end())
        assertEquals("and does not end the controller twice", 1, ended.size)
        assertNull(MicOwner.shared.lease)
    }

    @Test
    fun theServicesEndRequestAndItsStopBothLandOnTheSameExit() {
        // 「结束语音」 in the notification calls onEndRequested; a service that dies calls onStopped.
        for (exit in listOf("endRequested", "stopped")) {
            MicOwner.shared.clear()
            val session = session()
            session.start()
            val listener = VoiceCallService.listener!!
            if (exit == "endRequested") listener.onEndRequested() else listener.onStopped()
            assertNull("$exit ended the call", MicOwner.shared.lease)
            assertFalse("and a later end is a no-op", session.end())
        }
    }

    @Test
    fun leavingTheAppIsTheSameExit() {
        // The panel's ON_STOP and its dispose both call end(); nothing special happens there.
        val session = session()
        session.start()
        assertTrue(session.end())
        assertNull(MicOwner.shared.lease)
        assertEquals("the panel has nothing to draw", null, session.controller.value)
    }

    @Test
    fun aServiceThatRefusesAtTheLastMomentIsAlsoACleanExit() {
        val refusals = ArrayList<CallSession.Refusal>()
        val session = session(refusals = refusals)
        session.start()
        // The service started but found the microphone taken by the time it ran.
        VoiceCallService.listener?.onBlocked(MicOwner.Feature.Bar)
        assertEquals(listOf(CallSession.Refusal.MicrophoneBusy), refusals)
        assertNull("and the lease it took went back", MicOwner.shared.lease)
    }

    // ---- where the fake is allowed ------------------------------------------------------------

    @Test
    fun aRealSessionWithNothingToBuildFallsBackToThePreviewScript() {
        // The factory returns null only when the session has no engine. The preview is then the honest
        // thing to show: an empty panel would look broken.
        val session = session(controller = null)
        // (buildController returns null above, so the preview is what a panel gets.)
        session.start()
        VoiceCallService.listener?.onReady()
        val controller = session.controller.value ?: throw AssertionError("no controller was installed")
        assertTrue(
            "a session with nothing real to drive gets the preview script: ${controller::class.simpleName}",
            controller is FakeCallController,
        )
        // And it is a live call: end() reaches it.
        assertTrue(session.end())
    }

    @Test
    fun aRealSessionGetsTheRealController() {
        val real = ObservingController {}
        val session = session(controller = real)
        session.start()
        VoiceCallService.listener?.onReady()
        val installed = session.controller.value ?: throw AssertionError("no controller was installed")
        assertFalse(
            "the real controller is not the preview script",
            installed is FakeCallController,
        )
        assertTrue("and it was started", real.started)
    }

    // ---- the four fixes from the acceptance review -------------------------------------------

    @Test
    fun aRealSessionThatCannotBeBuiltFailsInsteadOfShowingThePreviewScript() {
        // `AudioRecord` refusing is the realistic case: everything was granted, and the device is busy.
        val refusals = ArrayList<CallSession.Refusal>()
        var fakesBuilt = 0
        val session = session(
            refusals = refusals,
            agent = engineSession(
                foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
            ),
            build = { _, _, _ -> throw IllegalStateException("AudioRecord: start failed") },
            fake = { s ->
                fakesBuilt++
                FakeCallController(s, dev.pocketagent.agent.Waiting.Approve("M0 Inbox", "妈妈", "假的"))
            },
        )

        assertTrue("the call got far enough to try", session.start())
        VoiceCallService.listener?.onReady()

        assertEquals(listOf(CallSession.Refusal.Failed), refusals)
        assertNull("the panel has no controller to draw", session.controller.value)
        assertEquals("the preview script was never built", 0, fakesBuilt)
        assertNull("and the lease went back", MicOwner.shared.lease)
        assertNull("nothing is listening", VoiceCallService.listener)
    }

    @Test
    fun aPreviewSessionStillGetsItsScript() {
        // The other half of the rule: a non-engine session is a preview on purpose, not a failure.
        val refusals = ArrayList<CallSession.Refusal>()
        val session = session(refusals = refusals, agent = FakeAgent())
        session.start()
        VoiceCallService.listener?.onReady()
        assertEquals("no refusal for a preview", emptyList<CallSession.Refusal>(), refusals)
        assertTrue("the script is installed", session.controller.value is FakeCallController)
    }

    @Test
    fun endingCancelsTheStateMirror() {
        val real = ObservingController {}
        val session = session(controller = real, agent = engineSession(
            foregroundStart = { dev.pocketagent.agent.AgentRunService.ForegroundAwait.Ready },
        ))
        session.start()
        VoiceCallService.listener?.onReady()
        val mirror = session.mirrorForTest() ?: throw AssertionError("no mirror was installed")
        assertFalse("running while the call is", mirror.isCancelled)
        assertTrue(session.end())
        assertTrue("and cancelled with it", mirror.isCancelled)
    }

    @Test
    fun aPauseIsObservable() {
        val session = session()
        session.start()
        assertEquals("a call does not start out paused", null, session.paused.value)
        VoiceCallService.listener?.onPause("屏幕已锁定")
        assertEquals("屏幕已锁定", session.paused.value)
        VoiceCallService.listener?.onResume()
        assertEquals("resuming clears it", null, session.paused.value)
        VoiceCallService.listener?.onPause("屏幕已锁定")
        session.end()
        assertEquals("and ending clears it too", null, session.paused.value)
    }

    @Test
    fun aPauseReachesTheControllerInsteadOfOnlyTheNotification() {
        // P1-V2: before this, a locked screen updated the notification and `paused`, and the controller
        // kept reading frames and transcribing. The policy pause must land on the controller.
        val real = ObservingController {}
        val session = session(controller = real)
        session.start()
        VoiceCallService.listener?.onReady()

        VoiceCallService.listener?.onPause("屏幕已锁定")
        assertEquals(listOf("屏幕已锁定"), real.policyPauses)
        VoiceCallService.listener?.onResume()
        assertEquals("resume reaches it too", 1, real.policyResumes)
    }

    @Test
    fun aPauseThatArrivesBeforeTheControllerIsAppliedWhenOneAppears() {
        // The service can pause before `onReady` builds the controller (a call started on a locked device).
        val real = ObservingController {}
        val session = session(controller = real)
        session.start()
        VoiceCallService.listener?.onPause("屏幕已锁定")
        assertEquals("nothing to apply yet", emptyList<String>(), real.policyPauses)

        VoiceCallService.listener?.onReady()
        assertEquals("the controller opens already paused", listOf("屏幕已锁定"), real.policyPauses)
        assertEquals("and the panel can say why", "屏幕已锁定", session.paused.value)
    }

    // ---- fixtures ----------------------------------------------------------------------------

    /** A controller that records what it was asked, so the order is observable. */
    private class ObservingController(private val onStart: () -> Unit = {}) : CallController {
        private val _state = MutableStateFlow<CallUi>(CallUi.Listening())
        override val state: StateFlow<CallUi> = _state
        var started = false
            private set
        var ended = 0
            private set
        val policyPauses = ArrayList<String>()
        var policyResumes = 0
            private set

        fun markStarted() {
            started = true
            onStart()
        }

        init {
            markStarted()
        }

        override fun level(): Float = 0f
        override fun mute() = Unit
        override fun end() {
            ended++
        }
        override fun allow() = Unit
        override fun deny() = Unit
        override fun retry() = Unit
        override fun bargeIn() = Unit
        override fun pauseForPolicy(reason: String) {
            policyPauses.add(reason)
        }
        override fun resumeFromPolicy() {
            policyResumes++
        }
    }

    /** Wraps a controller so `end()` is observable by the session test. */
    private class Wrapped(
        private val inner: CallController,
        private val onEnd: (CallController) -> Unit,
    ) : CallController {
        override val state: StateFlow<CallUi> get() = inner.state
        override fun level(): Float = inner.level()
        override fun mute() = inner.mute()
        override fun end() {
            onEnd(inner)
            inner.end()
        }
        override fun allow() = inner.allow()
        override fun deny() = inner.deny()
        override fun retry() = inner.retry()
        override fun bargeIn() = inner.bargeIn()
        override fun pauseForPolicy(reason: String) = inner.pauseForPolicy(reason)
        override fun resumeFromPolicy() = inner.resumeFromPolicy()
    }

    /** Reads the private mirror handle, so the cancellation is asserted rather than assumed. */
    private fun CallSession.mirrorForTest(): kotlinx.coroutines.Job? {
        val f = CallSession::class.java.getDeclaredField("mirror")
        f.isAccessible = true
        return f.get(this) as kotlinx.coroutines.Job?
    }

    private class FakeAgent : AgentSession {
        private val _state = MutableStateFlow(AgentUiState())
        override val state: StateFlow<AgentUiState> = _state
        override fun send(text: String) = Unit
        override fun stop() = Unit
        override fun allow() = Unit
        override fun deny() = Unit
        override fun dismissHandoff() = Unit
        override fun reset() = Unit
        override fun restore(rows: List<Row>) = true
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun close() = Unit
    }
}
