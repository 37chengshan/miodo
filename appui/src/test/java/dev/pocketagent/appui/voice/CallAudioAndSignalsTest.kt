package dev.pocketagent.appui.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import dev.pocketagent.voice.Recorder
import dev.pocketagent.voice.TtsInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * F14 unit tests for:
 * - [AndroidSystemSignals] distinguishing own `MODE_IN_COMMUNICATION` from external calls/focus loss
 * - [CallAudioRouter] & [CallAudioRouting] Bluetooth SCO / Earpiece / Speaker routing
 * - [TtsInput] `forCall` audio usage
 * - [VoiceHoldRecorder] & [MicOwner] mutual exclusion
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class CallAudioAndSignalsTest {

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = androidx.test.core.app.ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        VoiceCallService.listener = null
        MicOwner.shared.clear()
    }

    @After
    fun tearDown() {
        scope.cancel()
        VoiceCallService.listener = null
        MicOwner.shared.clear()
    }

    @Test
    fun ownCommunicationModeWithAudioFocusDoesNotTriggerPhoneCallHangup() {
        val event = AndroidSystemSignals.evaluateModeChange(
            previousMode = AudioManager.MODE_NORMAL,
            newMode = AudioManager.MODE_IN_COMMUNICATION,
            ownsCommunication = true,
            hasAudioFocus = true,
        )
        assertNull("own AEC communication mode must not self-hangup", event)
    }

    @Test
    fun externalModeInCommunicationWithoutOwnershipTriggersPhoneCall() {
        val event = AndroidSystemSignals.evaluateModeChange(
            previousMode = AudioManager.MODE_NORMAL,
            newMode = AudioManager.MODE_IN_COMMUNICATION,
            ownsCommunication = false,
            hasAudioFocus = true,
        )
        assertEquals(MicEvent.PhoneCall, event)
    }

    @Test
    fun carrierModeInCallAlwaysTriggersPhoneCallEvenIfOwningCommunication() {
        val event = AndroidSystemSignals.evaluateModeChange(
            previousMode = AudioManager.MODE_IN_COMMUNICATION,
            newMode = AudioManager.MODE_IN_CALL,
            ownsCommunication = true,
            hasAudioFocus = true,
        )
        assertEquals(MicEvent.PhoneCall, event)
    }

    @Test
    fun audioFocusLossPreemptsUnlessAbandoningFocus() {
        assertEquals(
            MicEvent.PhoneCall,
            AndroidSystemSignals.evaluateFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, abandoningFocus = false),
        )
        assertEquals(
            MicEvent.PhoneCall,
            AndroidSystemSignals.evaluateFocusChange(AudioManager.AUDIOFOCUS_LOSS, abandoningFocus = false),
        )
        assertNull(
            AndroidSystemSignals.evaluateFocusChange(AudioManager.AUDIOFOCUS_LOSS, abandoningFocus = true),
        )
        assertNull(
            AndroidSystemSignals.evaluateFocusChange(AudioManager.AUDIOFOCUS_GAIN, abandoningFocus = false),
        )
    }

    @Test
    fun bluetoothScoIsClassifiedAsHeadsetAndAvailableCallAudioRoute() {
        assertTrue(AndroidSystemSignals.isHeadsetDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(
            Route.Headset,
            AndroidSystemSignals.routeOfDeviceTypes(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)),
        )
        assertEquals(
            Route.Speaker,
            AndroidSystemSignals.routeOfDeviceTypes(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)),
        )

        val routes = CallAudioRouting.availableRoutesFromDeviceTypes(
            listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        assertEquals(
            setOf(CallAudioRoute.Earpiece, CallAudioRoute.Speaker, CallAudioRoute.BluetoothSco),
            routes,
        )
        assertEquals(
            CallAudioRoute.BluetoothSco,
            CallAudioRouting.callRouteFromDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
        )
        assertEquals(
            42,
            CallAudioRouting.selectDeviceIdForRoute(
                CallAudioRoute.BluetoothSco,
                listOf(10 to AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 42 to AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            ),
        )
    }

    @Test
    fun callAudioRouterActivatesModeInCommunicationAndRestoresOnStop() {
        val manager = context.getSystemService(AudioManager::class.java)!!
        manager.mode = AudioManager.MODE_NORMAL
        val router = CallAudioRouter(context, audioManager = manager)

        assertTrue(router.start())
        assertTrue(router.ownsCommunicationMode)
        assertTrue(router.hasAudioFocus)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        assertTrue(router.setRoute(CallAudioRoute.Earpiece))
        assertEquals(CallAudioRoute.Earpiece, router.route.value)
        assertTrue(router.setRoute(CallAudioRoute.Speaker))
        assertEquals(CallAudioRoute.Speaker, router.route.value)
        assertFalse("unavailable SCO cannot be forced", router.setRoute(CallAudioRoute.BluetoothSco))

        router.stop()
        assertFalse(router.ownsCommunicationMode)
        assertFalse(router.hasAudioFocus)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    @Test
    fun ttsInputForCallCarriesVoiceCommunicationUsage() {
        assertEquals(AudioAttributes.USAGE_ASSISTANT, TtsInput(context, forCall = false).audioUsage)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, TtsInput(context, forCall = true).audioUsage)
    }

    @Test
    fun voiceHoldRecorderRespectsMicOwnerMutexAndReleasesLeaseBeforeTranscription() = runBlocking {
        val mic = MicOwner()
        val callLease = mic.acquire(MicOwner.Feature.Call)!!
        val fakeRecorder = FakeHoldRecorder()
        val blocked = VoiceHoldRecorder(
            context = context,
            scope = scope,
            micOwner = mic,
            recorderFactory = { fakeRecorder },
            transcribe = { "hello" },
            hasPermission = { true },
            blockingDispatcher = Dispatchers.Unconfined,
        )
        assertFalse(blocked.canStart())
        assertFalse(blocked.start())
        assertEquals(
            VoiceHoldRecorder.State.Failed(VoiceHoldRecorder.FailureReason.MicrophoneBusy),
            blocked.state.value,
        )
        mic.release(callLease)

        val asrEntered = CompletableDeferred<Unit>()
        val asrProceed = CompletableDeferred<Unit>()
        val micDuringAsr = AtomicInteger(-1)
        val recorder = VoiceHoldRecorder(
            context = context,
            scope = scope,
            micOwner = mic,
            recorderFactory = { fakeRecorder },
            transcribe = {
                micDuringAsr.set(if (mic.current == null) 0 else 1)
                asrEntered.complete(Unit)
                asrProceed.await()
                "  打开设置  "
            },
            hasPermission = { true },
            blockingDispatcher = Dispatchers.Default,
        )

        assertTrue(recorder.canStart())
        assertTrue(recorder.start())
        assertTrue(recorder.micHeld)
        assertEquals(MicOwner.Feature.Bar, mic.current)
        assertNull("call cannot steal mic while hold recorder owns it", mic.acquire(MicOwner.Feature.Call))

        val stopTask = CompletableDeferred<Result<String>>()
        val job = launch {
            stopTask.complete(recorder.stopAndTranscribe())
        }
        asrEntered.await()
        assertEquals("MicOwner lease must be released before slow ASR runs", 0, micDuringAsr.get())
        assertFalse(recorder.micHeld)
        asrProceed.complete(Unit)
        job.join()

        val result = stopTask.await()
        assertEquals("打开设置", result.getOrNull())
        assertTrue(recorder.state.value is VoiceHoldRecorder.State.Done)

        // Cancel flow releases MicOwner immediately once cancel finishes on the blocking dispatcher.
        val cancelRecorder = VoiceHoldRecorder(
            context = context,
            scope = scope,
            micOwner = mic,
            recorderFactory = { fakeRecorder },
            transcribe = { "unused" },
            hasPermission = { true },
            blockingDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(cancelRecorder.start())
        assertEquals(MicOwner.Feature.Bar, mic.current)
        cancelRecorder.cancel()
        assertFalse(cancelRecorder.micHeld)
        assertNull(mic.current)
        assertEquals(VoiceHoldRecorder.State.Idle, cancelRecorder.state.value)
    }

    @Test
    fun voiceCallServiceEntersCommunicationModeWithoutSelfHangup() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(AudioManager::class.java)!!
        manager.mode = AudioManager.MODE_NORMAL
        val controller = org.robolectric.Robolectric.buildService(VoiceCallService::class.java).create()
        val service = controller.get()
        controller.startCommand(0, 0)

        assertEquals(VoiceCallService.Phase.Listening, service.phase())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
        assertEquals(CallAudioRoute.Speaker, service.audioRoute.value)

        // Polling the mode while our own call holds MODE_IN_COMMUNICATION must not trigger PhoneCall hangup.
        org.robolectric.shadows.ShadowLooper.idleMainLooper(
            AndroidSystemSignals.MODE_POLL_MS * 3,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        assertEquals(VoiceCallService.Phase.Listening, service.phase())

        assertTrue(service.setAudioRoute(CallAudioRoute.Earpiece))
        assertEquals(CallAudioRoute.Earpiece, service.audioRoute.value)

        service.onDestroy()
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    private class FakeHoldRecorder : Recorder {
        private val _level = MutableStateFlow(0f)
        private val _elapsed = MutableStateFlow(0L)
        private val _recording = MutableStateFlow(false)
        private val _autoStopped = MutableStateFlow(false)

        override val level: StateFlow<Float> = _level
        override val elapsedMs: StateFlow<Long> = _elapsed
        override val recording: StateFlow<Boolean> = _recording
        override val autoStopped: StateFlow<Boolean> = _autoStopped

        override fun start(): Boolean {
            _recording.value = true
            _level.value = 0.5f
            _elapsed.value = 300L
            return true
        }

        override fun stop(): ShortArray {
            _recording.value = false
            return ShortArray(160) { 1_000 }
        }

        override fun cancel() {
            _recording.value = false
        }
    }
}
