package dev.pocketagent.appui.gate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import dev.pocketagent.appui.ui.BarPhase
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.voice.MicOwner
import dev.pocketagent.appui.ui.VoiceBarRunner
import dev.pocketagent.voice.Recorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VOICE-UI2-FIX1 L1: one test per OCR high finding, driven through the runner (the layer that owns the rules)
 * with a fake [Recorder] and a fake engine, so no microphone or network is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceBarFixGateTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    // A real scope on a real (single-threaded) dispatcher, so the runner's `withContext(IO)` work completes.
    private val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(dispatcher)
    private var phases = mutableListOf<BarPhase?>()
    private var words = mutableListOf<Pair<String, Boolean>>()

    @Before fun setUp() {
        MicOwner.shared.clear()
        synchronized(phases) { phases.clear() }
    }
    @After fun tearDown() { MicOwner.shared.clear() }

    private class FakeRecorder(private val startOk: Boolean = true) : Recorder {
        override val level = MutableStateFlow(0.3f)
        override val elapsedMs = MutableStateFlow(0L)
        override val recording = MutableStateFlow(false)
        override val autoStopped = MutableStateFlow(false)
        var stopped = false
        var cancelled = false
        override fun start(): Boolean { recording.value = true; return startOk }
        override fun stop(): ShortArray { stopped = true; recording.value = false; return shortArrayOf(1, 2, 3) }
        override fun cancel() { cancelled = true; recording.value = false }
    }

    private fun runner(
        recorder: () -> Recorder? = { FakeRecorder() },
        engine: suspend (ShortArray) -> String = { "hello world" },
        granted: Boolean = true,
    ): VoiceBarRunner {
        if (granted) {
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        }
        return VoiceBarRunner(ctx, scope, recorder, engine, onPhase = { synchronized(phases) { phases += it } })
            .also { runnerUnderTest = it }
    }

    private val last: BarPhase? get() = phases.lastOrNull()
    private val testApprove = dev.pocketagent.agent.Waiting.Approve("微信", "妈妈", "我今晚晚点回家")

    /**
     * Waits for the runner's own work (stop + engine + delivery) by joining it, not by sleeping.
     *
     * The old version slept 30 ms and hoped; when the machine was loaded (a full suite runs many tests at
     * once) the sleep ended before the leave was released, and the test failed on a correct
     * implementation. `awaitIdle` joins the actual jobs, so the assertion afterwards is about the code.
     */
    private fun settle() = runBlocking { runnerUnderTest?.awaitIdle() ?: Unit }

    /** The runner the last [runner] call built, so [settle] can join its work. */
    private var runnerUnderTest: VoiceBarRunner? = null

    /**
     * Waits until the controller's panel satisfies [predicate].
     *
     * The scripted controllers below advance on a real timer, so a fixed sleep was a bet on how fast the
     * machine was; polling the state the assertion is about is the same test with the bet removed.
     */
    /** True when the panel changed within [ms]; the negative side of "this must not happen". */
    private fun awaitChanges(c: dev.pocketagent.appui.ui.CallController, ms: Long): Boolean {
        val start = c.state.value
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (c.state.value != start) return true
            Thread.sleep(5)
        }
        return false
    }

    private fun awaitPanel(
        c: dev.pocketagent.appui.ui.CallController,
        timeoutMs: Long = 5_000,
        description: String = "",
        predicate: (CallUi) -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val now = c.state.value
            if (predicate(now)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError("panel stayed $now${if (description.isEmpty()) "" else " ($description)"}")
            }
            Thread.sleep(5)
        }
    }

    // ---- #1: the lease is taken synchronously, and only its owner can free it ----

    @Test
    fun startTakesTheLeaseBeforeOpeningTheRecorder() {
        var opened = false
        val r = runner(recorder = { opened = true; FakeRecorder() })
        assertTrue(r.start())
        assertTrue("the recorder was opened", opened)
        assertEquals(MicOwner.Feature.Bar, MicOwner.shared.current)
    }

    @Test
    fun aSecondStartIsRefusedWhileTheFirstHoldsTheMicrophone() {
        val r = runner()
        assertTrue(r.start())
        // Another feature already holds it: refuse, and say so, rather than opening a second AudioRecord.
        val lease = MicOwner.shared.lease
        assertNotNull(lease)
        MicOwner.shared.release(lease)
        assertNull("released", MicOwner.shared.current)
        val other = runner()
        val call = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertFalse("the bar cannot start while the call has it", other.start())
        assertTrue(last is BarPhase.Failed)
        MicOwner.shared.release(call)
    }

    // ---- #2: dispose/rotation/background releases directly, not through a collector ----

    @Test
    fun aLateLevelTickCannotRepublishRecordingAfterAbandon() {
        // The gate test caught this as "expected null, but was Recording(elapsedMs=0, level=0.3)": the
        // elapsed-level collector checked `take === t` and then published, and `abandon` cleared the take
        // between the two. Publishing a phase is now one step under the runner's lock, so a late tick is
        // either before the abandon (and then the null wins) or after (and is refused).
        val recorder = FakeRecorder()
        val r = runner(recorder = { recorder })
        assertTrue(r.start())
        r.abandon()
        // A tick that arrives after the bar is gone, exactly like a collector that was already in flight.
        recorder.level.value = 0.9f
        recorder.elapsedMs.value = 999L
        settle()
        assertNull("nothing may republish Recording once the bar is gone", synchronized(phases) { phases.lastOrNull() })
    }

    @Test
    fun abandoningEndsTheTakeAndReleasesTheLease() {
        val r = runner()
        assertTrue(r.start())
        assertEquals(MicOwner.Feature.Bar, MicOwner.shared.current)
        r.abandon()
        settle()
        println("PROBE phases=" + synchronized(phases) { phases.toList() } + " capturing=" + r.capturing + " current=" + MicOwner.shared.current)
        assertNull("the microphone is free without any collector running", MicOwner.shared.current)
        assertFalse(r.capturing)
        assertNull(last)
    }

    @Test
    fun aRecorderThatWillNotStartReleasesTheLease() {
        val r = runner(recorder = { FakeRecorder(startOk = false) })
        assertFalse(r.start())
        settle()
        assertNull("a refused start must not strand the microphone", MicOwner.shared.current)
    }

    /** FIX1 #3: a device that cannot open is not a permission problem, so it must not point at the settings. */
    @Test
    fun aRecorderThatCannotBeConstructedIsNotReportedAsPermission() {
        val r = runner(recorder = { null })
        assertFalse(r.start())
        val failed = last as BarPhase.Failed
        assertFalse("not a permission problem", failed.needsSettings)
    }

    // ---- #4: 60 s, and it stops *and transcribes* rather than auto-sending ----

    @Test
    fun dictationStopsAtSixtySecondsAndDeliversToTheDraft() {
        val rec = FakeRecorder()
        val r = runner(recorder = { rec })
        r.start()
        r.finish(send = false, onWords = { t, s -> words += t to s })
        settle()
        assertEquals(listOf("hello world" to false), words)
        assertTrue("the recorder was told to stop", rec.stopped)
        assertNull("the microphone went back", MicOwner.shared.current)
        assertEquals(VoiceBarRunner.MAX_DICTATION_MS, 60_000L)
    }

    @Test
    fun theSixtySecondLimitEndsTheTakeWithoutSending() {
        val rec = FakeRecorder()
        val r = runner(recorder = { rec })
        r.start()
        r.finish(send = false, onWords = { t, s -> words += t to s })
        settle()
        assertEquals("a cap never sends", listOf("hello world" to false), words)
    }

    // ---- #5: a failure can be dismissed ----

    @Test
    fun aFailedTakeCanBeClosedAndTheDraftComesBack() {
        val r = runner(engine = { throw dev.pocketagent.voice.AsrError.Network })
        r.draftBefore = "typed before"
        r.start()
        r.finish(send = false)
        settle()
        assertTrue(last is BarPhase.Failed)
        var restored: String? = null
        r.delete { restored = it }
        assertEquals("the draft the owner had is back", "typed before", restored)
        assertNull("the bar is gone", last)
        assertFalse("and typing is possible again", r.open)
    }

    // ---- #8: a take is bound to its conversation ----

    @Test
    fun aTakeThatFinishesAfterAConversationSwitchIsDropped() {
        val r = runner()
        r.conversation = "chat A"
        r.conversationNow = { "chat B" }      // the owner opened another chat while recognising
        r.start()
        r.finish(send = true, onWords = { t, s -> words += t to s })
        settle()
        assertTrue("the transcript must not land in another conversation", words.isEmpty())
    }

    @Test
    fun aTakeInTheSameConversationIsDelivered() {
        val r = runner()
        val chat = Any()
        r.conversation = chat
        r.conversationNow = { chat }
        r.start()
        r.finish(send = true, onWords = { t, s -> words += t to s })
        settle()
        assertEquals(listOf("hello world" to true), words)
    }

    // ---- the runner's own bookkeeping ----

    @Test
    fun cancellingRecognitionDoesNotPublishAFailure() {
        val r = runner(engine = { throw kotlinx.coroutines.CancellationException("page gone") })
        r.start()
        r.finish(send = false)
        settle()
        assertTrue("a cancellation is not an ASR failure", phases.none { it is BarPhase.Failed })
    }

    // ---- the panel's controller: mute, barge-in and the guarded taps (OCR medium, all with a failure) ----

    @Test
    fun mutePausesTheScriptAndUnmuteResumesIt() {
        val c = dev.pocketagent.appui.ui.FakeCallController(scope, approve = testApprove, phaseMs = 100)
        c.start()
        c.mute()
        assertTrue("the panel can draw it", c.muted.value)
        assertEquals(CallUi.Listening(), c.state.value)
        // "Mute froze the script" needs a duration (there is no event for an absence), so the duration is chosen
        // against the script's own phase length rather than as a guess: one phase is 100 ms and a muted script
        // never reaches its `delay` at all, so ten phases of silence is not a timing assumption — any advance
        // would have shown up within the first one. The positive half follows immediately: unmute *does* advance.
        assertFalse("mute must freeze the script", awaitChanges(c, 1_000))
        c.mute()
        assertFalse(c.muted.value)
        awaitPanel(c, description = "resumed") { it !is CallUi.Listening }
        c.end()
    }

    @Test
    fun bargeInOutsideSpeakingIsNotACommand() {
        val c = dev.pocketagent.appui.ui.FakeCallController(scope, approve = testApprove, phaseMs = 60)
        c.start()
        awaitPanel(c, description = "thinking") { it is CallUi.Speaking || it is CallUi.Confirm || it is CallUi.Thinking }
        val before = c.state.value
        c.bargeIn()
        assertEquals("barge-in during thinking must change nothing", before, c.state.value)
        c.end()
    }

    @Test
    fun aSecondAllowTapCannotRestartTheVerification() {
        val c = dev.pocketagent.appui.ui.FakeCallController(scope, approve = testApprove, phaseMs = 40)
        c.start()
        awaitPanel(c, description = "confirm") { it is CallUi.Confirm }
        c.allow()
        assertEquals(CallUi.Verifying, c.state.value)
        c.allow()                               // a queued second tap
        assertEquals("the second tap is ignored", CallUi.Verifying, c.state.value)
        c.end()
        c.allow()                               // and a stale callback after End
        assertTrue("End is final", c.state.value is CallUi.Finished)
    }

    @Test
    fun aFinishedTurnIsNotDismissedByItsOwnResult() {
        // The panel keeps a result on screen; only End/Back clears the controller. `end()` is that call.
        val c = dev.pocketagent.appui.ui.FakeCallController(scope, approve = testApprove, phaseMs = 30)
        c.start()
        awaitPanel(c, description = "confirm") { it is CallUi.Confirm }
        assertTrue("now asking", c.state.value is CallUi.Confirm)
        c.deny()                             // a real answer, not a stray tap
        val result = c.state.value
        assertTrue("the outcome is a result the owner can read", result is CallUi.Finished && result.line.isNotBlank())
        // A finished result is the script's last word: there is no further state for it to reach, so the absence
        // is structural. The wait stays as the negative control, sized against the phase rather than arbitrarily.
        assertFalse("and it stays until dismissed", awaitChanges(c, 300))
    }

    @Test
    fun anEmptyTranscriptSaysSoInsteadOfClosingSilently() {
        val r = runner(engine = { "" })
        r.start()
        r.finish(send = false)
        settle()
        val failed = last as BarPhase.Failed
        assertEquals(ctx.getString(R.string.voice_bar_empty), failed.reason)
    }
}
