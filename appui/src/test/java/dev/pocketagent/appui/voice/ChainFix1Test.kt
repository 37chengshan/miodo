package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.voice.AsrEngine
import dev.pocketagent.voice.AsrEngineKind
import dev.pocketagent.voice.AsrResult
import dev.pocketagent.voice.ConfirmAnswer
import dev.pocketagent.voice.ConvEndReason
import dev.pocketagent.voice.ConvState
import dev.pocketagent.voice.DuplexConfig
import dev.pocketagent.voice.EffectState
import dev.pocketagent.voice.EffectStates
import dev.pocketagent.voice.FrameSource
import dev.pocketagent.voice.Playback
import dev.pocketagent.voice.PlaybackState
import dev.pocketagent.voice.TtsEngine
import dev.pocketagent.voice.VoiceConversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The seven high findings of the voice-chain OCR, one deterministic test each.
 *
 * Every race here is forced with a latch or a controllable fake — never with a sleep. A test that wins
 * a race by being fast is a test that fails on a loaded machine.
 */
class ChainFix1Test {

    private val config = DuplexConfig.DEFAULT
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    // ---- fixtures ----------------------------------------------------------------------------

    private class FakeSession(initial: AgentUiState = AgentUiState()) : AgentSession {
        private val _state = MutableStateFlow(initial)
        override val state: StateFlow<AgentUiState> = _state
        // Written by the controller's own coroutines and polled from the test thread. A plain `var Int` here is a
        // data race twice over: `++` is not atomic, and nothing makes the write visible to the poller — which is
        // how `aTapOnTheStillPendingRequestSends` failed once in ten with a panel that had allowed but a test that
        // kept reading 0. Atomic gives both properties and keeps the call sites reading as `Int`.
        private val allowsCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val deniesCount = java.util.concurrent.atomic.AtomicInteger(0)
        val allows: Int get() = allowsCount.get()
        val denies: Int get() = deniesCount.get()

        override fun say(text: String) = Unit
        override fun answer(text: String, reply: String) = Unit
        override fun send(text: String) = Unit
        override fun stop() = Unit
        override fun allow() {
            allowsCount.incrementAndGet()
        }
        override fun deny() {
            deniesCount.incrementAndGet()
        }
        override fun dismissHandoff() = Unit
        override fun reset() = Unit
        override fun restore(rows: List<Row>) = true
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun close() = Unit

        fun emit(next: AgentUiState) {
            _state.value = next
        }
    }

    /**
     * A speaker that records what was said and finishes playbacks synchronously.
     *
     * Two changes from the original, both about determinism rather than about what is tested. The lists are
     * thread-safe because `speak` runs on the controller's threads while the test reads `lines`. And the playback
     * is finished **inside** `speak` instead of 20 ms later on a helper thread: `autoFinish = false` is how a test
     * that wants to observe the playing state holds it, which is the same choice-not-duration model the other
     * voice tests use. A thread that sleeps 20 ms made "still speaking" a race against the machine.
     */
    private class FakeTts(private val autoFinish: Boolean = true) : TtsEngine {
        val lines: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val playbacks: MutableList<ManualPlayback> = java.util.concurrent.CopyOnWriteArrayList()

        /** Blocks `speak` until released: the window the OCR calls out. Zero count = never blocks. */
        var blockSpeak = java.util.concurrent.CountDownLatch(0)

        /** True while the engine is inside `speak()`: the window the OCR calls out. */
        @Volatile var speaking = false

        /** Completes once the engine is inside `speak()`, so a test can wait on the event, not poll for it. */
        val entered = java.util.concurrent.CountDownLatch(1)

        override fun speak(text: String, voice: String?): Playback {
            speaking = true
            entered.countDown()
            blockSpeak.await(5, java.util.concurrent.TimeUnit.SECONDS)
            lines.add(text)
            // Started *before* it is published: a test that sees the playback may finish it at once, and a late
            // `start()` would overwrite that `Done` with `Playing` — the sentence then never ends (under load the
            // test thread can be scheduled inside this window). Publishing after `start()` makes "visible" mean
            // "already playing", which is the invariant every `finish()` below assumes.
            val playback = ManualPlayback().apply { start() }
            playbacks.add(playback)
            // Finished before returning, and `awaitTerminal` handles an already-terminal handle explicitly (its
            // first line is `state.value.takeIf { it.terminal() }`), so the conversation sees `Done` at once and
            // the confirm window opens. A helper thread would reintroduce exactly the timing this task removes.
            if (autoFinish) playback.finish()
            speaking = false
            return playback
        }

        /** Ends every playback still playing, for a test that constructed this with `autoFinish = false`. */
        fun finishAll() = playbacks.forEach { it.finish() }
    }

    private class ManualPlayback : Playback {
        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level
        var stops = 0
            private set

        fun start() {
            _state.value = PlaybackState.Playing
            _level.value = 0.4f
        }

        fun finish() {
            _state.value = PlaybackState.Done
            _level.value = 0f
        }

        override fun stop() {
            stops++
            _state.value = PlaybackState.Stopped
            _level.value = 0f
        }
    }

    private class SilentSource : FrameSource {
        override val config = DuplexConfig.DEFAULT
        @Volatile override var effects = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
        private val _running = MutableStateFlow(false)
        override val running: StateFlow<Boolean> = _running
        var starts = 0
            private set
        var stops = 0
            private set

        override fun start(): Boolean {
            starts++
            _running.value = true
            return true
        }

        override fun stop() {
            stops++
            _running.value = false
        }

        override fun read(pcm: ShortArray): Int = 0
    }

    /** A driver the controller can stop and start, which is what mute now does. */
    private class RestartableDriver : FrameSourceDriver {
        var starts = 0
            private set
        var stops = 0
            private set
        @Volatile var open = false

        override fun start(): Boolean {
            starts++
            open = true
            return true
        }

        override val exhausted: Boolean get() = false
        override fun read(pcm: ShortArray): Int = 0
        override fun stop() {
            stops++
            open = false
        }
    }

    private class FixedAsr(private var text: String = "把它发出去") : AsrEngine {
        override suspend fun transcribe(pcm: ShortArray): AsrResult = AsrResult(text, AsrEngineKind.Offline, 1)
    }

    /**
     * The clock the confirm window is measured with. Frozen by default, so a window stays open for as long as the
     * test needs it rather than for three seconds of real time.
     *
     * The default was the wall clock, and that is what made `awaitState { Confirm && windowOpen }` flaky: under
     * load the window could open and expire again before the poll saw it, leaving the panel on
     * `Confirm(windowOpen=false)` — the same symptom as the staging failure, from a different cause. A window
     * nobody waits to expire only needs to outlast the poll. The one test that *does* assert expiry
     * (`aStaleWindowIdCannotAnswerTheNextWindow`) passes [wallClock] explicitly.
     */
    private val confirmClock = java.util.concurrent.atomic.AtomicLong(0)
    private val wallClock: () -> Long = { System.nanoTime() / 1_000_000L }

    private fun conversation(
        tts: FakeTts = FakeTts(),
        source: FrameSource = SilentSource(),
        asr: AsrEngine = FixedAsr(),
        onUserSaid: suspend (String) -> String? = { null },
        confirmMs: Long = 3_000,
        clock: () -> Long = { confirmClock.get() },
    ) = VoiceConversation(
        config = config,
        source = source,
        asr = asr,
        tts = tts,
        onUserSaid = onUserSaid,
        confirmTimeoutMs = confirmMs,
        clock = clock,
    )

    private fun controller(
        session: FakeSession,
        conversation: VoiceConversation,
        driver: FrameSourceDriver = RestartableDriver(),
        asr: AsrEngine = FixedAsr(),
    ) = RealCallController(scope, session, conversation, driver, asr)

    // The bound on every wait in this file. It is the budget for a *verdict*, not a timing model: nothing here
    // waits for 20 s, every passing run returns as soon as the state appears. It is generous because this suite
    // runs next to other agents' builds and has been observed on a machine with a load average of 12 on 8 cores,
    // where a 5 s verdict turned "slow" into "failed" — a failure that says nothing true about the code.
    //
    // What it is NOT: a licence to wait for a timeout. A wait whose subject is a timeout passes its own short
    // value (aStaleWindowIdCannotAnswerTheNextWindow passes 300 ms).

    /** Waits for a condition outside the panel's state (a collector's list), with the same bound as the others. */
    private fun awaitTrue(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(2)
        }
    }

    private fun awaitState(controller: RealCallController, timeoutMs: Long = 20_000, predicate: (CallUi) -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (predicate(controller.state.value)) return
            if (System.nanoTime() > deadline) throw AssertionError("panel stayed ${controller.state.value}")
            Thread.sleep(2)
        }
    }

    private fun card(requestId: Long, to: String = "妈妈", body: String = "到家了") =
        Waiting.Approve("M0 Inbox", to, body, requestId)

    private fun task(state: TaskState = TaskState.Running) = Row.Task(
        id = 7, title = "发送", app = "M0 Inbox", pkg = "p",
        steps = emptyList(), upcoming = emptyList(), state = state, startedAt = 1,
    )

    private fun awaitConversation(conversation: VoiceConversation, timeoutMs: Long = 20_000, predicate: (ConvState) -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (predicate(conversation.state.value)) return
            if (System.nanoTime() > deadline) throw AssertionError("conversation stayed ${conversation.state.value}")
            Thread.sleep(2)
        }
    }

    // ---- 1. a button acts on the request it displays -----------------------------------------

    @Test
    fun aTapOnAReplacedApprovalSendsNothing() {
        val session = FakeSession()
        val conversation = conversation()
        val controller = controller(session, conversation)
        controller.start()

        val a = card(701)
        session.emit(AgentUiState(rows = listOf(task()), waiting = a))
        awaitState(controller) { it is CallUi.Confirm && it.approve.requestId == 701L && it.windowOpen }

        // The engine replaces A with B before the owner taps: the card on screen is no longer pending.
        val b = card(702, body = "另一条")
        session.emit(AgentUiState(rows = listOf(task()), waiting = b))
        controller.allow()

        assertEquals("a tap bound to a replaced request sends nothing", 0, session.allows)
        assertEquals(0, session.denies)
    }

    @Test
    fun aTapOnTheStillPendingRequestSends() {
        val session = FakeSession()
        val conversation = conversation()
        val controller = controller(session, conversation)
        controller.start()
        session.emit(AgentUiState(rows = listOf(task()), waiting = card(703)))
        // The window `allow()` consumes, not the panel that shows it: the projection can be missed under load and
        // is not what this test asserts (it asserts that the tap still sends). See the note in the verification test.
        awaitConversation(conversation) { it is ConvState.AwaitingConfirm }
        controller.allow()
        awaitState(controller) { session.allows == 1 }
        assertEquals(1, session.allows)
    }

    // ---- 2. the window is an identity, not a state ------------------------------------------

    @Test
    fun aPhraseCapturedBeforeTheWindowOpenedApprovesNothing() {
        val conversation = conversation(confirmMs = 3_000)
        val outside = conversation.confirmWindow()
        assertEquals("no window is open", 0L, outside)

        // A phrase recognized now belongs to window 0: there is nothing for it to answer.
        assertNull(conversation.onConfirmHeard("确认发送", windowId = outside))
    }

    @Test
    fun aPhraseCapturedInTheWindowStillCountsWhileRecognizing() {
        // The whole group-2 bug: recognizing a phrase sets ConvState.Recognizing, so reading the state
        // to decide "is a window open" silently drops every in-window answer.
        val tts = FakeTts(autoFinish = false)
        val conversation = conversation(tts = tts, confirmMs = 3_000)
        conversation.start()
        val waiting = java.util.concurrent.CompletableFuture<ConfirmAnswer>()
        val round = Thread({ waiting.complete(runBlockingConfirm(conversation)) }, "confirm").apply {
            isDaemon = true
            start()
        }
        awaitPlayback(tts)
        tts.playbacks.single().finish()
        awaitConversation(conversation) { it is ConvState.AwaitingConfirm }
        val id = conversation.confirmWindow()
        assertTrue("the open window has an identity", id != 0L)

        // Move the conversation to Recognizing exactly as the frame pipeline does — this is the state
        // the OCR describes, and the reason reading `_state` here would drop every in-window answer.
        // A sentence needs startMs of speech, then endSilenceMs of silence, to be finished.
        val frame = ShortArray(config.frameSamples)
        repeat(config.startFrames + 2) {
            java.util.Arrays.fill(frame, 6_000.toShort())
            conversation.onFrame(frame, config.frameSamples)
        }
        repeat(config.endSilenceFrames + 2) {
            java.util.Arrays.fill(frame, 0)
            conversation.onFrame(frame, config.frameSamples)
        }
        assertEquals(
            "recognizing must not be mistaken for 'no window'",
            ConvState.Recognizing,
            conversation.state.value,
        )
        val answer = conversation.onConfirmHeard("确认发送", id)
        assertEquals("an in-window phrase counts", ConfirmAnswer.CONFIRMED, answer)
        assertEquals(ConfirmAnswer.CONFIRMED, waiting.get(5, java.util.concurrent.TimeUnit.SECONDS))
        round.join(2_000)
    }

    @Test
    fun aStaleWindowIdCannotAnswerTheNextWindow() {
        val tts = FakeTts(autoFinish = false)
        val conversation = conversation(tts = tts, confirmMs = 300, clock = wallClock)
        conversation.start()
        val first = Thread({ runCatching { runBlockingConfirm(conversation) } }, "confirm1").apply {
            isDaemon = true
            start()
        }
        awaitPlayback(tts)
        tts.playbacks.single().finish()
        awaitConversation(conversation) { it is ConvState.AwaitingConfirm }
        val firstId = conversation.confirmWindow()
        // It times out and closes.
        first.join(3_000)
        awaitConversation(conversation) { it !is ConvState.AwaitingConfirm }

        assertNull("a closed window accepts nothing", conversation.onConfirmHeard("确认发送", firstId))
    }

    /** Waits for the engine to have been asked to speak; the state alone is published earlier. */
    private fun awaitPlayback(tts: FakeTts, timeoutMs: Long = 20_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (synchronized(tts.playbacks) { tts.playbacks.isEmpty() }) {
            if (System.nanoTime() > deadline) throw AssertionError("the engine was never asked to speak")
            Thread.sleep(2)
        }
    }

    private fun runBlockingConfirm(conversation: VoiceConversation): ConfirmAnswer =
        kotlinx.coroutines.runBlocking { conversation.speakAndAwaitConfirm("要发送吗") }

    // ---- 3. mute really stops the microphone ------------------------------------------------

    @Test
    fun mutingStopsTheSourceAndInvalidatesInFlightRecognition() {
        val session = FakeSession()
        val driver = RestartableDriver()
        val conversation = conversation()
        val controller = controller(session, conversation, driver)
        controller.start()
        assertTrue("the source was opened", driver.open)

        controller.mute()
        assertFalse("mute closes the microphone, not just a filter", driver.open)
        assertTrue("so Android's indicator goes out", driver.stops > 0)
        assertEquals("and the panel draws no level", 0f, controller.level(), 0f)
        assertEquals("the conversation is muted too", true, conversation.isMuted())

        // Unmute reopens it.
        controller.mute()
        assertTrue(driver.open)
        assertFalse(conversation.isMuted())
    }

    @Test
    fun mutingClosesAnOpenConsultationWindow() {
        // Asking someone to say a phrase into a microphone that is off is a trap.
        val tts = FakeTts(autoFinish = false)
        val conversation = conversation(tts = tts, confirmMs = 5_000)
        val controller = controller(FakeSession(), conversation)
        controller.start()
        val round = Thread({ runCatching { runBlockingConfirm(conversation) } }, "confirm").apply {
            isDaemon = true
            start()
        }
        awaitPlayback(tts)
        tts.playbacks.single().finish()
        awaitConversation(conversation) { it is ConvState.AwaitingConfirm }

        controller.mute()
        round.join(3_000)
        assertFalse("the window closed with mute", conversation.state.value is ConvState.AwaitingConfirm)
        assertEquals("and no window is open", 0L, conversation.confirmWindow())
    }

    // ---- 4. end versus a source that is still opening ---------------------------------------

    @Test
    fun endingWhileTheSourceIsOpeningClosesItImmediately() {
        // The slow source: start() blocks until the test has ended the call, and reports when it has been entered.
        val opening = java.util.concurrent.CountDownLatch(1)
        val openingEntered = java.util.concurrent.CountDownLatch(1)
        val source = object : FrameSource {
            override val config = DuplexConfig.DEFAULT
            @Volatile override var effects = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
            private val _running = MutableStateFlow(false)
            override val running: StateFlow<Boolean> = _running
            @Volatile var opened = false
            @Volatile var closed = false

            override fun start(): Boolean {
                openingEntered.countDown()
                opening.await(5, java.util.concurrent.TimeUnit.SECONDS)
                opened = true
                return true
            }

            override fun stop() {
                closed = true
            }

            override fun read(pcm: ShortArray): Int = 0
        }
        val conversation = VoiceConversation(
            config = config, source = source, asr = FixedAsr(), tts = FakeTts(),
            onUserSaid = { null }, confirmTimeoutMs = 1_000,
        )
        val driver = RestartableDriver()
        val controller = controller(FakeSession(), conversation, driver)
        val starting = Thread({ controller.start() }, "starting").apply { isDaemon = true; start() }

        // End lands while the microphone is still opening: the event that proves it is that the opening thread
        // has *reached* `opening.await`, which the driver reports. The old 20 ms was a bet that it had got there.
        assertTrue("the microphone started opening", openingEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        controller.end()
        opening.countDown()
        starting.join(5_000)

        assertTrue("the source did open late", source.opened)
        assertTrue("and was closed the moment it appeared", source.closed)
        // The driver is what a real run would leave open: assert on it, not on a claim the controller
        // never makes.
        assertFalse("no capture session leaked", driver.open)
    }

    // ---- 5. end versus a playback handle still being created --------------------------------

    @Test
    fun aPlaybackMadeAfterEndIsStoppedImmediately() {
        // The engine blocks inside `speak()`. `end()` runs while it is blocked, so the handle is
        // created *after* teardown — the exact window the OCR describes.
        val tts = FakeTts()
        tts.blockSpeak = java.util.concurrent.CountDownLatch(1)
        var endDuringSpeak = false
        val conversation = conversation(tts = tts)
        val controller = controller(FakeSession(), conversation)
        controller.start()

        val speaking = Thread({
            runCatching { kotlinx.coroutines.runBlocking { conversation.speakOnly("一句话") } }
        }, "speak").apply { isDaemon = true; start() }
        // Wait for the *event* "the engine is inside speak()", not for a poll to happen to see it. `entered`
        // completes inside `speak`, so the end() below is guaranteed to run in the window this test is about.
        assertTrue("the engine reached speak", tts.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        controller.end()
        endDuringSpeak = true
        assertTrue("the test reached the window", endDuringSpeak)
        // Now let the engine return its handle, inside a call that is already over.
        tts.blockSpeak.countDown()
        speaking.join(5_000)

        val playback = tts.playbacks.singleOrNull()
        assertTrue("the handle was created", playback != null)
        assertTrue("a handle that appears after end must be silenced", playback!!.stops >= 1)
        assertEquals(PlaybackState.Stopped, playback.state.value)
        // And the conversation must not still believe it is speaking: a rejected handle that remained
        // `speaking` would keep the panel thinking audio is live and block the next turn.
        assertEquals("the dead handle was not kept", 0f, conversation.level(), 0f)
        assertEquals("the conversation stayed over", ConvState.Ended, conversation.state.value)
    }

    // ---- 6. one decision, atomically ------------------------------------------------------

    @Test
    fun aSpokenYesAndATappedNoProduceExactlyOneDecision() {
        // Two threads race the gate for the same card: any torn check would dispatch both.
        val gate = ConfirmGate()
        val card = card(801)
        val allowed = java.util.concurrent.atomic.AtomicInteger(0)
        val denied = java.util.concurrent.atomic.AtomicInteger(0)
        val start = java.util.concurrent.CountDownLatch(1)
        val worker = { answer: ConfirmAnswer ->
            Thread({
                start.await()
                if (gate.consume(card, answer)) {
                    if (answer == ConfirmAnswer.CONFIRMED) allowed.incrementAndGet() else denied.incrementAndGet()
                }
            }, "racer").apply { isDaemon = true; start() }
        }
        val threads = listOf(worker(ConfirmAnswer.CONFIRMED), worker(ConfirmAnswer.DENIED), worker(ConfirmAnswer.CONFIRMED))
        start.countDown()
        threads.forEach { it.join(2_000) }

        assertEquals("exactly one decision was dispatched", 1, allowed.get() + denied.get())
    }

    // ---- 7. verification stays latched ----------------------------------------------------

    @Test
    fun aNeedsYouUpdateDuringVerificationDoesNotReopenTheMicrophone() {
        val session = FakeSession(AgentUiState(rows = listOf(task())))
        val conversation = conversation()
        val controller = controller(session, conversation)
        controller.start()
        session.emit(AgentUiState(rows = listOf(task()), waiting = card(901)))
        // Wait for the **conversation's** window, which is the state `allow()` consumes. Nothing here waits for the
        // panel's `windowOpen` projection: that is painted by a collector a moment later, it can be missed entirely
        // under load, and it is not what this test is about — the claim is that a NeedsYou update must not reopen
        // the microphone, which is asserted below from the state sequence. Waiting for an incidental projection in
        // the middle only added a way to fail for a reason the test does not care about.
        awaitConversation(conversation) { it is ConvState.AwaitingConfirm }

        controller.allow()
        awaitState(controller) { it is CallUi.Verifying }
        // The tap decided the approval, but the *round* is still inside `speakAndAwaitConfirm`: its window belongs to
        // the conversation, and that window is measured with the wall clock. Without closing it here the round only
        // ever ends by expiring three seconds later, which made this test depend on a real-time timeout firing
        // mid-test — it failed twice in ten loaded runs for that reason. The end of the window is said outright.
        conversation.closeConfirmWindow()

        // The engine marks the task NeedsYou while the system prompt is still up. "The microphone stays shut" is
        // an absence, so it is proven through an event: a *terminal* emission is sent next, and the panel must reach
        // the result **directly** from Verifying. If the NeedsYou emission had reopened capture, the panel would
        // have passed through a listening state on the way.
        //
        // The transitions are **collected** from the `StateFlow`, not sampled by a polling thread: a sampler can
        // miss a state that lives for one emission, which is exactly the state this test is looking for.
        val seen = java.util.concurrent.CopyOnWriteArrayList<CallUi>()
        val watching = scope.launch { controller.state.collect { seen.add(it) } }

        session.emit(AgentUiState(rows = listOf(task(TaskState.NeedsYou)), waiting = card(901)))
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done)), waiting = null))
        awaitState(controller) { it is CallUi.Finished }
        // Give the collector the last emission before reading the list. `Finished` is the terminal state, so this
        // waits for the event the assertion is about, not for time.
        awaitTrue("the collector saw the result") { seen.any { it is CallUi.Finished } }
        watching.cancel()

        assertTrue("the panel reached the result", controller.state.value is CallUi.Finished)
        assertTrue(
            "the panel never reopened the microphone on the way: ${seen.map { it::class.simpleName }}",
            seen.none { it is CallUi.Listening },
        )
        assertFalse(
            "and listening is not what the end of a call means",
            CallMapping.listens(controller.state.value, muted = false),
        )
    }
}
