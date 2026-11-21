package dev.pocketagent.appui.voice

import android.content.Context
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The three system callbacks, wired into the service.
 *
 * Each test pushes through the [SystemSignals] seam rather than faking an Android broadcast: what the
 * platform delivers is Google's code, what this service does with it is ours. The seam is also what
 * makes "a callback that arrives after the service is gone" testable at all — on a device that
 * interleaving is a race, here it is a method call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class VoiceCallSignalsTest {

    private lateinit var context: Context
    private lateinit var signals: FakeSignals
    private lateinit var listener: RecordingListener
    private lateinit var permissions: StubPermissions

    /** Pushes events into whatever the service registered, and records the pairing. */
    private class FakeSignals : SystemSignals {
        private var listener: ((MicEvent) -> Unit)? = null
        var registers = 0
            private set
        var unregisters = 0
            private set

        override val registered: Boolean get() = listener != null

        override fun register(listener: (MicEvent) -> Unit) {
            registers++
            this.listener = listener
        }

        override fun unregister() {
            if (listener == null) return
            unregisters++
            listener = null
        }

        /** What the phone would deliver. Returns false when nothing is registered — a late callback. */
        fun deliver(event: MicEvent): Boolean {
            val current = listener ?: return false
            current(event)
            return true
        }
    }

    private class RecordingListener : VoiceCallService.Listener {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        var ready = 0
        var stops = 0
        var endRequested = 0

        override fun onReady() {
            ready++
            events.add("ready")
        }

        override fun onPause(reason: String) {
            events.add("pause:$reason")
        }

        override fun onResume() {
            events.add("resume")
        }

        override fun onEndRequested() {
            endRequested++
            events.add("endRequested")
        }

        override fun onStopped() {
            stops++
            events.add("stopped")
        }
    }

    private class StubPermissions(@Volatile var granted: Boolean) : VoiceCallService.CallPermissions {
        override fun hasMicrophone(context: Context): Boolean = granted
    }

    @Before
    fun setUp() {
        context = androidx.test.core.app.ApplicationProvider.getApplicationContext()
        signals = FakeSignals()
        listener = RecordingListener()
        permissions = StubPermissions(granted = true)
        VoiceCallService.listener = listener
        MicOwner.shared.clear()
    }

    @After
    fun tearDown() {
        VoiceCallService.listener = null
        MicOwner.shared.clear()
    }

    /** A service that actually started: foreground, microphone ours, signals registered. */
    private fun running(): VoiceCallService {
        val controller = Robolectric.buildService(VoiceCallService::class.java).create()
        val service = controller.get()
        service.install(signals, permissions)
        controller.startCommand(0, 0)
        return service
    }

    // ---- registration pairing ----------------------------------------------------------------

    @Test
    fun signalsAreRegisteredOnlyOnceTheMicrophoneIsOursAndReleasedOnTeardown() {
        val controller = Robolectric.buildService(VoiceCallService::class.java).create()
        val service = controller.get()
        service.install(signals, permissions)
        assertEquals("nothing is watched before start", 0, signals.registers)
        controller.startCommand(0, 0)
        assertEquals("registered once the call is live", 1, signals.registers)
        assertTrue(signals.registered)

        service.onDestroy()
        assertEquals("and released with the service", 1, signals.unregisters)
        assertFalse("nothing stays subscribed", signals.registered)
    }

    @Test
    fun aCallbackAfterTeardownIsIgnored() {
        val service = running()
        service.onEvent(MicEvent.ScreenLocked)
        assertEquals(VoiceCallService.Phase.Paused, service.phase())

        service.onDestroy()
        assertEquals("the service ended", VoiceCallService.Phase.Ended, service.phase())

        // The platform delivers one more broadcast after the service is gone: it must not move it.
        assertFalse("the seam refuses the late event", signals.deliver(MicEvent.ScreenUnlocked))
        assertEquals("a finished service stays finished", VoiceCallService.Phase.Ended, service.phase())
        assertEquals("and its microphone stays free", null, MicOwner.shared.current)
    }

    @Test
    fun endingByPolicyUnregistersToo() {
        val service = running()
        assertTrue(signals.registered)
        signals.deliver(MicEvent.PhoneCall)
        assertEquals(VoiceCallService.Phase.Ended, service.phase())
        assertFalse("the phone call stopped the service, and the watching with it", signals.registered)
        assertNull(MicOwner.shared.current)
    }

    // ---- 1. a call owns the microphone ------------------------------------------------------

    @Test
    fun anIncomingCallEndsTheVoiceCall() {
        val service = running()
        assertTrue(signals.deliver(MicEvent.PhoneCall))
        assertEquals(VoiceCallService.Phase.Ended, service.phase())
        assertNull("the microphone went back to the phone", MicOwner.shared.current)
        assertTrue("the owner was told", listener.stops >= 1)
    }

    // ---- 2. screen lock and unlock ----------------------------------------------------------

    @Test
    fun theScreenLockingPausesAndUnlockingResumes() {
        val service = running()
        assertTrue(signals.deliver(MicEvent.ScreenLocked))
        assertEquals(VoiceCallService.Phase.Paused, service.phase())
        assertEquals("a locked screen is not a reason to hang up", 0, listener.stops)

        assertTrue(signals.deliver(MicEvent.ScreenUnlocked))
        assertEquals(VoiceCallService.Phase.Listening, service.phase())
    }

    // ---- 3. route changes -------------------------------------------------------------------

    @Test
    fun aHeadsetArrivingPausesAndTheNewRouteResumes() {
        val service = running()
        assertTrue(signals.deliver(MicEvent.RouteChanged(Route.Headset)))
        assertEquals(VoiceCallService.Phase.Paused, service.phase())

        org.robolectric.shadows.ShadowLooper.idleMainLooper(
            MicPolicy.ROUTE_SETTLE_MS + 100,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        assertEquals("capture resumes once the new route settles", VoiceCallService.Phase.Listening, service.phase())
    }

    // ---- 4. a revoked permission ------------------------------------------------------------

    @Test
    fun aPermissionRevokedWhileRunningEndsTheCallOnTheNextResume() {
        val service = running()
        signals.deliver(MicEvent.ScreenLocked)
        assertEquals(VoiceCallService.Phase.Paused, service.phase())

        // The owner turns the microphone off in Settings while the call is paused.
        permissions.granted = false
        signals.deliver(MicEvent.ScreenUnlocked)

        assertEquals("resuming into a revoked microphone ends the call", VoiceCallService.Phase.Ended, service.phase())
        assertNull(MicOwner.shared.current)
    }

    @Test
    fun aStillGrantedPermissionResumesNormally() {
        val service = running()
        signals.deliver(MicEvent.ScreenLocked)
        signals.deliver(MicEvent.ScreenUnlocked)
        assertEquals(VoiceCallService.Phase.Listening, service.phase())
        assertEquals("the microphone never left us", MicOwner.Feature.Call, MicOwner.shared.current)
    }

    // ---- the adapter's own rules -------------------------------------------------------------

    @Test
    fun aLateAdapterCallbackIsDroppedInsteadOfCrashing() {
        // The adapter's one promise: a callback that arrives after unregister reaches nobody. Driven
        // through a real broadcast so the *adapter's* guard is what refuses it, not a fake in front.
        val adapter = AndroidSystemSignals(context)
        // The frame pump delivers these from its own coroutine while the test reads them. `synchronizedList`
        // (the convention this file already uses at the top) rather than a plain ArrayList.
        val received = java.util.Collections.synchronizedList(ArrayList<MicEvent>())
        adapter.register { received.add(it) }
        assertTrue(adapter.registered)

        // A real screen-off broadcast while registered is delivered.
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("a registered adapter hears the phone", 1, received.size)

        adapter.unregister()
        assertFalse(adapter.registered)
        // The same broadcast again: the receiver was unregistered, and the adapter's own guard would
        // drop it even if Android had not.
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("nothing arrives after unregister", 1, received.size)

        // A second unregister is harmless: the pair is symmetric.
        adapter.unregister()
        assertEquals(1, received.size)
    }

    @Test
    fun theAdapterTurnsAScreenBroadcastIntoThePolicyEvent() {
        // The adapter's actual job: one Android broadcast becomes one MicEvent, on the main thread.
        val adapter = AndroidSystemSignals(context)
        // The frame pump delivers these from its own coroutine while the test reads them. `synchronizedList`
        // (the convention this file already uses at the top) rather than a plain ArrayList.
        val received = java.util.Collections.synchronizedList(ArrayList<MicEvent>())
        adapter.register { received.add(it) }

        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_PRESENT))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        assertEquals(
            "the two screen broadcasts became the two policy events",
            listOf(MicEvent.ScreenLocked, MicEvent.ScreenUnlocked),
            received,
        )
        adapter.unregister()
    }

    @Test
    fun theAdaptersGuardIsTheSecondLineOfDefenceAndStillHolds() {
        // `unregisterReceiver` is what actually stops delivery; the adapter's "is anyone listening"
        // check is what stops a callback that was already queued on the main looper when teardown
        // began. A test cannot make Android queue one, so this asserts the ordering the service relies
        // on instead: a listener that was never registered receives nothing.
        val adapter = AndroidSystemSignals(context)
        // The frame pump delivers these from its own coroutine while the test reads them. `synchronizedList`
        // (the convention this file already uses at the top) rather than a plain ArrayList.
        val received = java.util.Collections.synchronizedList(ArrayList<MicEvent>())
        context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("no listener, no delivery", 0, received.size)

        // And the mode watcher is a polling loop: it must stop, not keep re-posting itself forever.
        adapter.register { received.add(it) }
        adapter.unregister()
        org.robolectric.shadows.ShadowLooper.idleMainLooper(2_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("the watcher stopped with the adapter", 0, received.size)
    }
}
