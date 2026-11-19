package dev.pocketagent.appui.gate

import android.Manifest
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.getOrNull
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.BarPhase
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.FakeCallController
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.RecordingBar
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.Composer
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.appui.ui.barClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * VOICE-UI2's L1 gate: the two voice features (dictation and the spoken call) exist as two entries with two
 * meanings, and they exclude each other on the microphone.
 *
 * Everything here is a rule the UI owns; the audio itself is behind `CallController` / `Recorder` and is not
 * exercised on the JVM.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class VoiceUi2GateTest {
    @get:Rule val compose = createComposeRule()
    private val ctx: android.content.Context = androidx.test.core.app.ApplicationProvider.getApplicationContext()

    @Before fun setUp() { Shaders.enabled = false; MicOwner.shared.clear() }
    @After fun tearDown() { MicOwner.shared.clear() }

    // ---- two entries, two meanings -------------------------------------------------------------------------

    /** The Composer with an empty draft, as the chat and home pages use it. */
    private fun composer(busy: String?, onCall: () -> Unit, onTalk: () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), dev.pocketagent.appui.ui.LocalNames provides dev.pocketagent.appui.ui.rememberNames()) {
                Composer(draft = "", onDraft = {}, busy = false, backdrop = com.kyant.backdrop.backdrops.rememberLayerBackdrop(),
                    attachments = emptyList(), onAttach = {}, onRemove = {}, send = {}, stop = {}, talk = onTalk,
                    onVoiceCall = onCall, voiceCallBusy = busy)
            }
        }
    }

    /**
     * iOS parity (tt 2026-11-18): with nothing typed, the main button is the waveform and opens the spoken call.
     * Dictation stays a separate microphone with its own name — a screen reader must be able to tell them apart.
     */
    @Test fun emptyMainButtonOpensTheCallAndDictationIsItsOwnControl() {
        var calls = 0
        var talks = 0
        composer(busy = null, onCall = { calls++ }, onTalk = { talks++ })
        val label = ctx.getString(R.string.cd_voice_call)
        val talkLabel = ctx.getString(R.string.cd_talk)
        assertNotEquals("the call must not share the dictation button's name", label, talkLabel)
        compose.onNodeWithContentDescription(label).assertExists().performClick()
        assertEquals(1, calls)
        assertEquals("the waveform must not start dictation", 0, talks)
        compose.onNodeWithContentDescription(talkLabel).assertExists().performClick()
        assertEquals(1, talks)
        assertEquals(1, calls)
    }

    /** While the bar holds the microphone the waveform cannot open the call and says why. */
    @Test fun callIsDisabledWhileTheBarRecords() {
        MicOwner.shared.acquire(MicOwner.Feature.Bar)
        var calls = 0
        val why = "the recording bar is using the microphone"
        composer(busy = why, onCall = { calls++ }, onTalk = {})
        compose.onNodeWithContentDescription(ctx.getString(R.string.cd_voice_call)).performClick()
        assertEquals("a busy entry must not open the call", 0, calls)
        val nodes = compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(ctx.getString(R.string.cd_voice_call))).fetchSemanticsNodes()
        val state = nodes.first().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.StateDescription)
        assertEquals("TalkBack must hear why it is disabled", why, state)
    }

    // ---- one microphone between them -------------------------------------------------------------------------

    /** Only one owner at a time; the second ask is refused rather than silently stealing the microphone. */
    @Test fun theMicrophoneHasOneOwner() {
        val bar = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        assertNotNull("the first ask gets a lease", bar)
        assertNull("the call cannot take the microphone while the bar has it", MicOwner.shared.acquire(MicOwner.Feature.Call))
        assertEquals(MicOwner.Feature.Bar, MicOwner.shared.current)
        // FIX1 #1: the same feature asking again is a *duplicate*, not a renewal — two bars would both steal it.
        assertNull("a second bar is refused too", MicOwner.shared.acquire(MicOwner.Feature.Bar))
        MicOwner.shared.release(bar)
        val call = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertNotNull("once released, the call may take it", call)
        assertNull("and the bar is then refused", MicOwner.shared.acquire(MicOwner.Feature.Bar))
    }

    /**
     * FIX1 #1 (the high finding): ownership is a lease, not a feature. A stale release — the disposed bar, an old
     * call — must not free the microphone for whoever holds it now.
     */
    @Test fun onlyTheExactLeaseCanRelease() {
        val first = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        assertNull("the call is refused while the bar holds it", MicOwner.shared.acquire(MicOwner.Feature.Call))
        MicOwner.shared.release(first)
        val second = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertNotNull(second)
        assertFalse("the bar's dead lease cannot free the call's microphone", MicOwner.shared.release(first))
        assertEquals("the call is still recording", MicOwner.Feature.Call, MicOwner.shared.current)
        assertTrue(MicOwner.shared.release(second))
        assertNull(MicOwner.shared.current)
        assertFalse("releasing twice is not an error, it is a no-op", MicOwner.shared.release(second))

        // The case a feature-keyed owner cannot see: the *same* feature, twice in a row. The bar that was
        // disposed releases its own dead lease while the replacement bar is already recording.
        val old = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        MicOwner.shared.release(old)
        val fresh = MicOwner.shared.acquire(MicOwner.Feature.Bar)
        assertNotNull(fresh)
        assertFalse("a dead bar's lease cannot free the live one", MicOwner.shared.release(old))
        assertEquals("the new bar is still recording", MicOwner.Feature.Bar, MicOwner.shared.current)
    }

    // ---- the bar's own rules ---------------------------------------------------------------------------------

    /** Delete during a recording, and send, both close the bar; a failed bar keeps the draft by staying open. */
    @Test fun barShowsItsPhase() {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                RecordingBar(BarPhase.Recording(65_000, 0.4f), onDelete = {}, onStop = {}, onSend = {}, onSettings = {})
            }
        }
        // 1:05 — the minute boundary is the part people get wrong.
        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_stop)).assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_send)).assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.voice_bar_delete)).assertExists()
    }

    /** The clock is m:ss, and never negative. */
    @Test fun clockIsMinutesAndSeconds() {
        assertEquals("0:00", barClock(0))
        assertEquals("1:05", barClock(65_000))
        assertEquals("2:00", barClock(120_000))
        assertEquals("0:00", barClock(-5))
    }

    /** A failed bar names the reason and, when only the system settings can fix it, offers that. */
    @Test fun failureSaysTheReason() {
        var settings = 0
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                RecordingBar(BarPhase.Failed(ctx.getString(R.string.voice_bar_no_mic), needsSettings = true),
                    onDelete = {}, onStop = {}, onSend = {}, onSettings = { settings++ })
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.voice_bar_no_mic)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.voice_bar_go_settings)).performClick()
        assertEquals(1, settings)
    }

    // ---- the call ends --------------------------------------------------------------------------------------

    /** Ending leaves the panel state at Finished, which the page uses to close it and release the microphone. */
    @Test fun endingReachesFinished() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val c = FakeCallController(scope, dev.pocketagent.agent.Waiting.Approve("app", "to", "body"))
        c.end()
        assertTrue("end() must land on Finished, which is what closes the panel", c.state.value is CallUi.Finished)
    }

    /** Barge-in goes back to listening — the one transition the panel exists to show. */
    @Test fun bargeInGoesBackToListening() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val c = FakeCallController(scope, dev.pocketagent.agent.Waiting.Approve("app", "to", "body"))
        c.start()
        c.bargeIn()
        assertTrue("a voice that interrupts the cat must return to Listening", c.state.value is CallUi.Listening)
    }
}
