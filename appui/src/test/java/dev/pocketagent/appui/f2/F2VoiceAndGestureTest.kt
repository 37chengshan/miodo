package dev.pocketagent.appui.f2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.appui.LiveOverlay
import dev.pocketagent.appui.livePictures
import dev.pocketagent.appui.ui.VoiceHoldController
import dev.pocketagent.appui.ui.VoiceHoldOverlay
import dev.pocketagent.appui.ui.VoicePrefs
import dev.pocketagent.appui.ui.VoiceSwipeOutcome
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.voice.AsrFlavor
import dev.pocketagent.voice.AsrProviders
import dev.pocketagent.voice.Recorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class F2VoiceAndGestureTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private class StubRecorder : Recorder {
        override val level = MutableStateFlow(0.4f)
        override val elapsedMs = MutableStateFlow(600L)
        override val recording = MutableStateFlow(false)
        override val autoStopped = MutableStateFlow(false)
        var cancelled = false
        override fun start(): Boolean {
            recording.value = true
            return true
        }
        override fun stop(): ShortArray {
            recording.value = false
            return shortArrayOf(120, -120, 300)
        }
        override fun cancel() {
            cancelled = true
            recording.value = false
        }
    }

    @Before
    fun setUp() {
        MicOwner.shared.clear()
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
    }

    @After
    fun tearDown() {
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        MicOwner.shared.clear()
    }

    @Test
    fun resolveOutcomeDetectsSwipeSectorsAccurately() {
        assertEquals(VoiceSwipeOutcome.CancelLeft, VoiceHoldOverlay.resolveOutcome(dxDp = -80f, dyDp = 0f))
        assertEquals(VoiceSwipeOutcome.SendRight, VoiceHoldOverlay.resolveOutcome(dxDp = 90f, dyDp = 0f))
        assertEquals(VoiceSwipeOutcome.SendRight, VoiceHoldOverlay.resolveOutcome(dxDp = 0f, dyDp = -70f))
        // Swiping up while noticeably left must not accidentally trigger send
        assertEquals(VoiceSwipeOutcome.KeepToInput, VoiceHoldOverlay.resolveOutcome(dxDp = -45f, dyDp = -70f))
        assertEquals(VoiceSwipeOutcome.KeepToInput, VoiceHoldOverlay.resolveOutcome(dxDp = 12f, dyDp = -10f))
    }

    @Test
    fun resolveReleaseIgnoresTooShortAndCancel() {
        var sent = 0
        var kept = 0
        VoiceHoldOverlay.resolveRelease(100L, VoiceSwipeOutcome.SendRight, "hello", { sent++ }, { kept++ })
        VoiceHoldOverlay.resolveRelease(500L, VoiceSwipeOutcome.CancelLeft, "hello", { sent++ }, { kept++ })
        assertEquals(0, sent)
        assertEquals(0, kept)

        var lastSent = ""
        VoiceHoldOverlay.resolveRelease(500L, VoiceSwipeOutcome.SendRight, "  run now  ", { lastSent = it }, { kept++ })
        assertEquals("run now", lastSent)
        assertEquals(0, kept)
    }

    @Test
    fun controllerRespectsMicOwnerCallLock() {
        val callLease = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertTrue(callLease != null)
        val controller = VoiceHoldController(
            context = ctx,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            recorderFactory = { StubRecorder() },
        )
        assertFalse(controller.canStart())
        assertFalse(controller.start())
        assertFalse(controller.active)
        MicOwner.shared.release(callLease)
        assertTrue(controller.canStart())
    }

    @Test
    fun cancelZoneOverrideDiscardsRecordingWithoutSending() {
        var now = 1000L
        val rec = StubRecorder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val holdRecorder = dev.pocketagent.appui.voice.VoiceHoldRecorder(
            context = ctx.applicationContext,
            scope = scope,
            micOwner = MicOwner.shared,
            recorderFactory = { rec },
            transcribe = { "" },
            blockingDispatcher = Dispatchers.Unconfined,
        )
        val controller = VoiceHoldController(
            context = ctx,
            scope = scope,
            recorderFactory = { rec },
            clock = { now },
            holdRecorder = holdRecorder,
        )
        assertTrue(controller.start())
        assertTrue(controller.active)
        now = 2000L
        var sent = 0
        var kept = 0
        controller.finish(
            onSend = { sent++ },
            onKeep = { kept++ },
            overrideOutcome = VoiceSwipeOutcome.CancelLeft,
        )
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(0, sent)
        assertEquals(0, kept)
        assertFalse(controller.active)
        assertTrue(rec.cancelled)
        assertNull(MicOwner.shared.current)
    }

    /**
     * P1-V1: a partial transcript is a preview, not consent.
     *
     * The bug: `ifBlank { preview }` made the preview the final text, so a right/up Send swipe sent half
     * a sentence — including a missed negation — as an Agent instruction whenever the final ASR failed or
     * came back empty. Both forms (a thrown error and an empty transcript) must land in the draft, never
     * in `onSend`, even though the swipe said Send.
     */
    @Test
    fun aFailedOrEmptyFinalTranscriptKeepsThePreviewInTheDraftAndNeverSends() {
        fun expectDraftOnly(transcribe: suspend (ShortArray) -> String) {
            var now = 1000L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val rec = StubRecorder()
            val holdRecorder = dev.pocketagent.appui.voice.VoiceHoldRecorder(
                context = ctx.applicationContext,
                scope = scope,
                micOwner = MicOwner.shared,
                recorderFactory = { rec },
                transcribe = transcribe,
                blockingDispatcher = Dispatchers.Unconfined,
            )
            val controller = VoiceHoldController(
                context = ctx,
                scope = scope,
                recorderFactory = { rec },
                clock = { now },
                holdRecorder = holdRecorder,
                streamerFactory = { null },
            )
            assertTrue(controller.start())
            controller.updatePreviewTranscript("帮我打开相册，不")
            now = 2000L
            var sent: String? = null
            var kept: String? = null
            controller.finish(
                onSend = { sent = it },
                onKeep = { kept = it },
                overrideOutcome = VoiceSwipeOutcome.SendRight,
            )
            assertNull("the partial is not a sendable transcript", sent)
            assertEquals("but the owner keeps the words to confirm", "帮我打开相册，不", kept)
            assertFalse(controller.active)
            assertNull(MicOwner.shared.current)
        }

        // Final recognition reports an error, and final recognition succeeds with an empty text.
        expectDraftOnly { throw IllegalStateException("asr failed") }
        expectDraftOnly { "" }
    }

    @Test
    fun capsulePreferenceToggleAndLivePicturesFilterMainDisplay() {
        LiveOverlay.setEnabled(ctx, false)
        assertFalse(LiveOverlay.enabled(ctx))
        LiveOverlay.setEnabled(ctx, true)
        assertTrue(LiveOverlay.enabled(ctx))

        val frame = LiveFrame(
            image = android.graphics.Bitmap.createBitmap(100, 100, android.graphics.Bitmap.Config.ARGB_8888),
            seq = 1L,
            displayId = 2,
        )
        assertEquals(null to null, livePictures(frame, null, ScreenActual.Main))
        assertEquals(frame to null, livePictures(frame, null, ScreenActual.Virtual))
    }

    @Test
    fun voicePrefsDetectsDeepSeekLegacyChatKeyWithoutCrashing() {
        val dsSpec = AsrProviders.all.firstOrNull { it.flavor == AsrFlavor.DeepSeek }
            ?: return
        val prefs = VoicePrefs(ctx)
        assertFalse(prefs.sharesChatKey(dsSpec))
    }
}
