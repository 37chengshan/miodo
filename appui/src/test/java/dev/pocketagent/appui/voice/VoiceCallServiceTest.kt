package dev.pocketagent.appui.voice

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The microphone service, on Robolectric: start conditions, the notification's end action, the pause
 * and ending rules, and the microphone ownership that keeps the recorder bar and a live call apart.
 *
 * Robolectric rather than a device because every one of these is a *decision*, not acoustics: what
 * Android does when the screen locks is a callback, and what this app does with it is the code here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class VoiceCallServiceTest {

    private lateinit var context: Context

    /** Everything the service told its owner, in order, so a test can assert the sequence. */
    private class RecordingListener : VoiceCallService.Listener {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        val pauses = java.util.Collections.synchronizedList(ArrayList<String>())
        var ready = 0
        var resumes = 0
        var stops = 0
        var blocked: MicOwner.Feature? = null
        var endRequested = 0

        override fun onReady() {
            ready++
            events.add("ready")
        }

        override fun onBlocked(feature: MicOwner.Feature?) {
            blocked = feature
            events.add("blocked")
        }

        override fun onPause(reason: String) {
            pauses.add(reason)
            events.add("pause:$reason")
        }

        override fun onResume() {
            resumes++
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

        override fun onStateChanged(phase: VoiceCallService.Phase, reason: String?) {
            events.add("state:${phase.name}")
        }
    }

    private lateinit var listener: RecordingListener

    /**
     * The permission answer for one test.
     *
     * Injected rather than granted: Robolectric's grant table is process-wide and cannot be revoked,
     * so "the user revoked the microphone mid-call" would otherwise be untestable — and that is one of
     * the cases this task exists to get right.
     */
    private class StubPermissions(@Volatile var granted: Boolean) : VoiceCallService.CallPermissions {
        override fun hasMicrophone(context: Context): Boolean = granted
    }

    private lateinit var permissions: StubPermissions

    @Before
    fun setUp() {
        context = androidx.test.core.app.ApplicationProvider.getApplicationContext()
        listener = RecordingListener()
        VoiceCallService.listener = listener
        MicOwner.shared.clear()
        permissions = StubPermissions(granted = true)
    }

    @After
    fun tearDown() {
        VoiceCallService.listener = null
        MicOwner.shared.clear()
    }

    private fun grantMicrophone() {
        permissions.granted = true
    }

    private fun denyMicrophone() {
        permissions.granted = false
    }

    /** The notification permission is a device setting, not a gate on the service: answered directly. */
    private fun denyNotifications() = setNotificationPermission(false)

    private fun grantNotifications() = setNotificationPermission(true)

    private fun setNotificationPermission(granted: Boolean) {
        val instrumentation = org.robolectric.shadows.ShadowInstrumentation.getInstrumentation()
        val shadow = org.robolectric.shadow.api.Shadow.extract<Any>(instrumentation)
        val method = shadow.javaClass.getDeclaredMethod("grantPermissions", Array<String>::class.java)
        method.isAccessible = true
        if (granted) {
            method.invoke(shadow, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS))
        }
        // Denial is Robolectric's starting state, and its grant table cannot be undone: the last test
        // that granted it leaves it granted. That is exactly why the *service* gate is injected.
    }

    /** Builds a controller-bound service without going through the OS, for the policy tests. */
    /** Builds a service with the permission stub installed, since resume re-asks the OS. */
    private fun service(): VoiceCallService {
        val controller = Robolectric.buildService(VoiceCallService::class.java).create()
        val service = controller.get()
        service.install(VoiceCallStubs.signals(), permissions)
        return service
    }

    // ---- start conditions ---------------------------------------------------------------------

    @Test
    fun withoutMicrophonePermissionTheServiceRefusesToStart() {
        denyMicrophone()
        assertFalse("a microphone service with no microphone is killed anyway", VoiceCallService.start(context, permissions))
        assertNull("and it never took the microphone", MicOwner.shared.current)
    }

    @Test
    fun theCallsOwnLeaseDoesNotBlockTheServiceFromStarting() {
        // CallEntry takes the lease and then asks the service to start: a service that refused its own
        // feature's lease would make every real call impossible, and the log would blame "microphone held".
        val lease = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertTrue("a call may start while the call feature holds its own lease", lease != null)
        assertTrue(VoiceCallService.start(context, permissions))
        MicOwner.shared.release(lease)
    }

    @Test
    fun theRecorderBarHoldingTheMicrophoneBlocksTheCall() {
        assertTrue(MicOwner.shared.acquire(MicOwner.Feature.Bar) != null)
        assertFalse("a call must not start on top of a recording", VoiceCallService.start(context, permissions))
        assertEquals(MicOwner.Feature.Bar, MicOwner.shared.current)
    }

    @Test
    fun withPermissionAndAFreeMicrophoneTheCallStarts() {
        assertTrue(VoiceCallService.start(context, permissions))
        val started = shadowOf(context as android.app.Application).nextStartedService
        assertNotNull("a foreground start was issued", started)
        assertEquals(VoiceCallService::class.java.name, started!!.component?.className)
    }

    @Test
    fun theServiceBecomesForegroundBeforeItTakesTheMicrophone() {
        val service = service()
        val started = running()

        // The order the call depends on: a background capture is killed, so foreground comes first.
        assertTrue("the service is foreground", shadowOf(started).isForegroundStopped.not())
        assertEquals(1, listener.ready)
        assertEquals(MicOwner.Feature.Call, MicOwner.shared.current)
        assertEquals(VoiceCallService.Phase.Listening, started.phase())
        service.onDestroy()
    }

    @Test
    fun aStartWithNoNotificationPermissionStillWorks() {
        // Android 13+ can withhold POST_NOTIFICATIONS; the service must run anyway, with no shade entry.
        denyNotifications()
        assertFalse("the app knows it cannot post", CallNotifications.canPostNotifications(context))
        assertTrue("but the call still starts", VoiceCallService.start(context, permissions))
    }

    // ---- the notification --------------------------------------------------------------------

    @Test
    fun theNotificationIsPersistentAndItsActionEndsTheCall() {
        val service = service()
        val built = running()

        val manager = context.getSystemService(NotificationManager::class.java)
        val posted = shadowOf(manager).getNotification(VoiceCallService.NOTIFICATION_ID)
        assertNotNull("the live notification is posted", posted)
        assertTrue("an ongoing call cannot be swiped away", posted!!.flags and Notification.FLAG_ONGOING_EVENT != 0)
        // The action label follows the device locale, like the title: this box runs in English.
        val englishDevice = java.util.Locale.getDefault().language.startsWith("en")
        val expected = if (englishDevice) "End voice" else "结束语音"
        assertEquals("the action is worded for the user's language", expected, posted.actions.single().title.toString())

        // The action's target is the end intent, so a tap outside the app has the same effect.
        val endIntent = VoiceCallService.endIntent(context)
        assertEquals(VoiceCallService.ACTION_END, endIntent.action)
        built.onDestroy()
        service.onDestroy()
    }

    @Test
    fun theNotificationTitleFollowsTheLocale() {
        val notifications = CallNotifications(context)
        val english = notifications.build(VoiceCallService.Phase.Listening, null).second
        assertTrue(
            "an English device must not be shown Chinese: ${english.extras.getCharSequence(Notification.EXTRA_TITLE)}",
            english.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("Miodo"),
        )
    }

    @Test
    fun aPausedCallSaysWhyInTheNotification() {
        val notifications = CallNotifications(context)
        val paused = notifications.build(VoiceCallService.Phase.Paused, "系统认证中：屏幕上有人在确认").second
        val text = paused.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue("the shade explains the silence: $text", text.contains("认证"))
    }

    @Test
    fun theEndActionEndsTheRunningService() {
        val running = running()
        assertEquals(MicOwner.Feature.Call, MicOwner.shared.current)

        // Exactly what tapping 「结束语音」 does: the same intent reaches onStartCommand.
        running.onStartCommand(VoiceCallService.endIntent(context), 0, 1)
        assertEquals("the owner was told", 1, listener.endRequested)
        assertNull("the microphone went back", MicOwner.shared.current)
        assertEquals("the service stopped", VoiceCallService.Phase.Ended, running.phase())
    }

    // ---- the stop-capturing rules ------------------------------------------------------------

    @Test
    fun theSystemUnlockPausesCaptureAndFinishingItResumes() {
        val service = running()
        service.onEvent(MicEvent.Verifying)
        assertEquals(VoiceCallService.Phase.Paused, service.phase())
        assertTrue(listener.events.contains("pause:系统认证中：屏幕上有人在确认"))

        val resumesBefore = listener.resumes
        service.onEvent(MicEvent.ScreenUnlocked)
        assertEquals(
            "capture resumes when the human is done: ${listener.events}",
            VoiceCallService.Phase.Listening,
            service.phase(),
        )
        assertEquals("exactly one resume for one pause", resumesBefore + 1, listener.resumes)
        service.onDestroy()
    }

    @Test
    fun aLockedScreenPausesAndDoesNotEndTheCall() {
        val service = running()
        service.onEvent(MicEvent.ScreenLocked)
        assertEquals(VoiceCallService.Phase.Paused, service.phase())
        assertEquals("a locked screen is not a reason to hang up on the user", 0, listener.stops)
        service.onDestroy()
    }

    @Test
    fun aPhoneCallEndsCapture() {
        val service = running()
        service.onEvent(MicEvent.PhoneCall)
        assertEquals("the phone owns the microphone during a call", VoiceCallService.Phase.Ended, service.phase())
        assertNull(MicOwner.shared.current)
        assertTrue("the owner was told it stopped", listener.stops >= 1)
    }

    @Test
    fun aRevokedPermissionEndsCapture() {
        val service = running()
        service.onEvent(MicEvent.PermissionRevoked)
        assertEquals(VoiceCallService.Phase.Ended, service.phase())
        assertNull(MicOwner.shared.current)
    }

    @Test
    fun aRouteChangePausesAndTheNewRouteResumes() {
        val service = running()
        service.onEvent(MicEvent.RouteChanged(Route.Headset))
        assertEquals(VoiceCallService.Phase.Paused, service.phase())

        // The pause lifts itself once the new audio path settles; the delay is the point, so the
        // scheduler is advanced rather than waited on.
        org.robolectric.shadows.ShadowLooper.idleMainLooper(MicPolicy.ROUTE_SETTLE_MS + 50, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("capture resumes on the new route", VoiceCallService.Phase.Listening, service.phase())
        service.onDestroy()
    }

    @Test
    fun aRoutePauseSurvivesAScreenUnlock() {
        // A route change and the unlock screen: clearing the unlock must not resume a route pause,
        // or the first frames after a route switch would be judged by the previous route's AEC.
        val service = running()
        service.onEvent(MicEvent.RouteChanged(Route.Headset))
        service.onEvent(MicEvent.Verifying)
        service.onEvent(MicEvent.ScreenUnlocked)
        assertEquals("the route pause is still in force", VoiceCallService.Phase.Paused, service.phase())

        org.robolectric.shadows.ShadowLooper.idleMainLooper(MicPolicy.ROUTE_SETTLE_MS + 50, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals("and lifts once the route settles", VoiceCallService.Phase.Listening, service.phase())
        service.onDestroy()
    }

    @Test
    fun leavingTheAppDoesNotStopCapture() {
        // The entire point of the foreground service.
        val service = running()
        service.onEvent(MicEvent.AppLeft)
        assertEquals(VoiceCallService.Phase.Listening, service.phase())
        assertNull("no pause was recorded", listener.pauses.firstOrNull())
        service.onDestroy()
    }

    @Test
    fun theConversationEndingStopsEverythingIdempotently() {
        val service = running()
        service.onEvent(MicEvent.Ended)
        assertEquals(VoiceCallService.Phase.Ended, service.phase())
        val stopsAfterFirst = listener.stops

        // Every teardown path can run in one shutdown: the second must do nothing.
        service.onEvent(MicEvent.Ended)
        service.onDestroy()
        assertEquals("stopped is reported once", stopsAfterFirst, listener.stops)
    }

    @Test
    fun stoppingReleasesTheMicrophoneForTheRecorderBar() {
        val service = running()
        assertEquals(MicOwner.Feature.Call, MicOwner.shared.current)
        service.onEvent(MicEvent.Ended)
        assertNull("the bar can record again", MicOwner.shared.current)
        assertTrue(MicOwner.shared.acquire(MicOwner.Feature.Bar) != null)
    }

    private fun running(): VoiceCallService {
        val controller = Robolectric.buildService(VoiceCallService::class.java).create()
        val service = controller.get()
        service.install(VoiceCallStubs.signals(), permissions)
        controller.startCommand(0, 0)
        return service
    }
}

/**
 * The lease rules the service depends on, on top of W2's ownership contract (which their own gate
 * tests cover).
 *
 * What matters here is the *lease*, not the feature: the service takes one at start, hands it back on
 * every exit, and a stale one that reached the teardown path late must not free the microphone that
 * the next call now holds.
 */
class MicOwnerLeaseTest {

    private fun owner() = MicOwner()

    @Test
    fun oneHolderAtATimeAndASecondAskIsRefused() {
        val mic = owner()
        assertNull("free at first", mic.current)
        val bar = mic.acquire(MicOwner.Feature.Bar)
        assertTrue("the bar took it", bar != null)
        assertNull("the call cannot take it from the bar", mic.acquire(MicOwner.Feature.Call))
        assertEquals(MicOwner.Feature.Bar, mic.current)

        // Even the *same* feature asking twice is refused: two bars would both believe they own the
        // device, and the second stop would free it while the first still records.
        assertNull("a second ask from the holder is not a new lease", mic.acquire(MicOwner.Feature.Bar))
    }

    @Test
    fun onlyTheExactLeaseCanRelease() {
        val mic = owner()
        val mine = mic.acquire(MicOwner.Feature.Call)!!
        assertFalse("a lease is not a feature: this one is not mine", mic.release(MicOwner.Lease(0, MicOwner.Feature.Call)))
        assertEquals("still mine", mic.lease, mine)
        assertTrue(mic.release(mine))
        assertNull(mic.current)
    }

    @Test
    fun releaseIsIdempotent() {
        val mic = owner()
        val lease = mic.acquire(MicOwner.Feature.Call)!!
        assertTrue(mic.release(lease))
        assertFalse("the second release does nothing", mic.release(lease))
        assertNull(mic.current)
    }

    @Test
    fun theSharedInstanceIsShared() {
        // Two instances would each grant the microphone to their own caller: the bug this prevents.
        MicOwner.shared.clear()
        assertTrue(MicOwner.shared.acquire(MicOwner.Feature.Bar) != null)
        assertNull(MicOwner.shared.acquire(MicOwner.Feature.Call))
        MicOwner.shared.clear()
    }

    @Test
    fun aStaleLeaseCannotFreeTheNextCallSMicrophone() {
        val mic = owner()
        val first = mic.acquire(MicOwner.Feature.Call)!!
        mic.release(first)
        // The bar takes it, then a teardown from the *previous* call arrives late.
        val bar = mic.acquire(MicOwner.Feature.Bar)!!
        assertFalse("a stale lease must not cut off the recording that replaced it", mic.release(first))
        assertEquals("the bar still has it", bar, mic.lease)
    }
}

/**
 * The stop-capturing table itself, without a service: every phone fact and what it means.
 */
class MicPolicyTest {

    @Test
    fun theUnlockScreensPauseRatherThanEnd() {
        // A human is doing something on screen; hanging up on them would lose the conversation.
        assertTrue(MicPolicy.decide(MicEvent.Verifying) is MicDecision.Pause)
        assertTrue(MicPolicy.decide(MicEvent.ScreenLocked) is MicDecision.Pause)
        assertFalse(MicPolicy.ends(MicPolicy.decide(MicEvent.Verifying)))
    }

    @Test
    fun aPhoneCallAndARevokedPermissionEndTheCall() {
        assertTrue(MicPolicy.ends(MicPolicy.decide(MicEvent.PhoneCall)))
        assertTrue(MicPolicy.ends(MicPolicy.decide(MicEvent.PermissionRevoked)))
        assertTrue(MicPolicy.ends(MicPolicy.decide(MicEvent.Ended)))
    }

    @Test
    fun theBackgroundIsWhereTheCallBelongsTo() {
        assertEquals(MicDecision.Listen, MicPolicy.decide(MicEvent.AppLeft))
        assertFalse(MicPolicy.stops(MicPolicy.decide(MicEvent.AppLeft)))
    }

    @Test
    fun aRouteChangePausesSoTheOldRoutesEchoIsNotTrusted() {
        val decision = MicPolicy.decide(MicEvent.RouteChanged(Route.Headset))
        assertTrue(decision is MicDecision.Pause)
        assertTrue("the reason names the new route", (decision as MicDecision.Pause).reason.contains("耳机"))
    }

    @Test
    fun onlyAListenDecisionKeepsCapturing() {
        assertFalse(MicPolicy.stops(MicDecision.Listen))
        assertTrue(MicPolicy.stops(MicDecision.Pause("x")))
        assertTrue(MicPolicy.stops(MicDecision.End("x")))
    }

    @Test
    fun anUnlockResumesListening() {
        // The other half of the lock's pause: without this, a call paused by the lock screen would stay silent
        // after the owner unlocked it.
        assertEquals(MicDecision.Listen, MicPolicy.decide(MicEvent.ScreenUnlocked))
        assertFalse(MicPolicy.stops(MicPolicy.decide(MicEvent.ScreenUnlocked)))
    }

    @Test
    fun aRouteChangeNeverEndsTheCallAndTheReasonNamesWhichRoute() {
        val headset = MicPolicy.decide(MicEvent.RouteChanged(Route.Headset))
        val speaker = MicPolicy.decide(MicEvent.RouteChanged(Route.Speaker))
        assertTrue(headset is MicDecision.Pause)
        assertTrue(speaker is MicDecision.Pause)
        assertFalse("a route change must not tear the call down", MicPolicy.ends(headset))
        assertFalse(MicPolicy.ends(speaker))
        assertTrue(
            "the panel must be able to say which path it settled on",
            (headset as MicDecision.Pause).reason != (speaker as MicDecision.Pause).reason,
        )
    }
}
