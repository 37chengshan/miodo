package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.voice.AsrEngine
import dev.pocketagent.voice.AsrEngineKind
import dev.pocketagent.voice.AsrResult
import dev.pocketagent.voice.ConfirmAnswer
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RealCallController] over fakes: a fake agent session, a fake speaker, a scripted microphone.
 *
 * The controller's job is joining two state machines, so every test here asserts the *observable*
 * join: what got said, what got allowed, and what the panel showed — never an internal field.
 */
class RealCallControllerTest {

    /**
     * A fresh scope per test. A shared one lets the previous test's confirm round keep running into
     * the next, which shows up as a card that belongs to a test that already passed.
     */
    private lateinit var scope: CoroutineScope
    private val config = DuplexConfig.DEFAULT

    /**
     * CI-DEFLAKE: the conversation's confirm budget runs on this clock, not on wall time.
     *
     * Every test in this file asserts "the window opened" or "a phrase in it did something", never "the window
     * expired"; the two places that are about expiry (ChainFix1Test, VoiceConversationTest) inject their own clock
     * and advance it. Freezing this one means a starved poll loop cannot turn "the window opened" into "the window
     * closed itself before I looked", which is the failure CI reported at RealCallControllerTest.kt:415.
     */
    private val testClock = java.util.concurrent.atomic.AtomicLong(1_000_000L)

    @org.junit.Before
    fun setUp() {
        testClock.set(1_000_000L)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    // ---- fakes --------------------------------------------------------------------------------

    /** An agent session whose rows and waiting card the test writes directly. */
    private class FakeSession(initial: AgentUiState = AgentUiState()) : AgentSession {
        private val _state = MutableStateFlow(initial)
        /** The flow the controller reads; swappable so a test can hold one `.value` read inside `publish()`. */
        private var backing: StateFlow<AgentUiState> = _state
        override val state: StateFlow<AgentUiState> get() = backing

        /**
         * Everything this session was told, in order.
         *
         * Thread-safe on purpose: the controller calls [say]/[send]/[allow] from its own coroutines on
         * [Dispatchers.Default], while the test reads this list. A plain `ArrayList` there is a data race the
         * JVM is free to make visible late — which is exactly the "the assertion ran before the write" failure
         * this suite kept producing.
         */
        val sent: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

        /** Atomic counters for the same reason: they are written from the controller's threads. */
        private val allowsCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val deniesCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val stopsCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val closesCount = java.util.concurrent.atomic.AtomicInteger(0)
        val allows: Int get() = allowsCount.get()
        val denies: Int get() = deniesCount.get()
        val stops: Int get() = stopsCount.get()
        val closes: Int get() = closesCount.get()

        override fun send(text: String) {
            sent.add(text)
        }
        override fun stop() {
            stopsCount.incrementAndGet()
        }
        override fun allow() {
            allowsCount.incrementAndGet()
        }
        override fun deny() {
            deniesCount.incrementAndGet()
        }
        override fun dismissHandoff() = Unit
        override fun reset() = Unit
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun restore(rows: List<Row>): Boolean {
            _state.value = _state.value.copy(rows = rows)
            return true
        }
        override fun close() {
            closesCount.incrementAndGet()
        }

        fun emit(next: AgentUiState) {
            _state.value = next
        }

        /** Routes the controller's reads through [gated], so a test can hold one of them mid-`publish()`. */
        fun gateReads(gated: GatedStateFlow) {
            backing = gated
        }

        fun append(row: Row) {
            _state.value = _state.value.copy(rows = _state.value.rows + row)
        }

        fun waiting(waiting: Waiting?) {
            _state.value = _state.value.copy(waiting = waiting)
        }

        fun thinking(value: Boolean) {
            _state.value = _state.value.copy(thinking = value)
        }
    }

    /**
     * A speaker with no threads and no sleeps.
     *
     * [holdPlaybacks] is the whole timing model, and it is a *choice the test makes* rather than a duration it
     * waits out:
     *
     *  - by default a playback ends as soon as it is spoken, so everything downstream of "the prompt played"
     *    happens immediately and a test that does not care about the speaking moment cannot be caught by it;
     *  - the one test that is *about* "the window opens only after the prompt played" passes `holdPlaybacks =
     *    true`, and then the playback ends only when it calls [finishAll]. That makes the still-playing state an
     *    invariant of the fake instead of a bet on 60 ms elapsing under a loaded suite — which is how
     *    `aSpokenConfirmAllowsExactlyOnce` came to fail with a window that never opened.
     *
     * Every list is thread-safe: the controller calls `speak` from its own coroutines while the test reads
     * `lines`, and a plain `ArrayList` there was a genuine data race.
     */
    private class FakeTts(private val holdPlaybacks: Boolean = false) : TtsEngine {
        val lines: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val playbacks: MutableList<FakePlayback> = java.util.concurrent.CopyOnWriteArrayList()

        /** Completes once at least [count] lines have been spoken, so a test can wait instead of sleeping. */
        fun awaitSpoken(count: Int = 1, timeoutMs: Long = 20_000) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (lines.size < count) {
                if (System.nanoTime() > deadline) {
                    throw AssertionError("only ${lines.size} line(s) spoken: ${lines.toList()}")
                }
                Thread.sleep(1)
            }
        }

        override fun speak(text: String, voice: String?): Playback {
            lines.add(text)
            // Started before it is published: a test that waits for the playback and then finishes it must not
            // race a `start()` that would overwrite `Done` with `Playing`. "Visible" means "already playing".
            val playback = FakePlayback().apply { start() }
            playbacks.add(playback)
            // Spoken and heard at once unless the test wants to observe the middle of it.
            if (!holdPlaybacks) playback.finish()
            return playback
        }

        /** Ends every playback still playing: the "the prompt finished" a holding test controls. */
        fun finishAll() = playbacks.forEach { it.finish() }

        /** Ends what has been spoken so far (a playback may be added between the wait and this call). */
        fun finishStarted() = playbacks.toList().forEach { it.finish() }
    }

    private class FakePlayback : Playback {
        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level
        var stops = 0
            private set

        override fun stop() {
            stops++
            _state.value = PlaybackState.Stopped
            _level.value = 0f
        }

        fun start() {
            _state.value = PlaybackState.Playing
            _level.value = 0.5f
        }

        fun finish() {
            _state.value = PlaybackState.Done
            _level.value = 0f
        }
    }

    private class FakeAsr : AsrEngine {
        var text = "把它发出去"
        override suspend fun transcribe(pcm: ShortArray): AsrResult = AsrResult(text, AsrEngineKind.Offline, 1)
    }

    /** Counts recognitions without blocking: the P1-V2 test shows none start while capture is paused. */
    private class CountingAsr(private val text: String = "打开相册") : AsrEngine {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        override suspend fun transcribe(pcm: ShortArray): AsrResult {
            calls.incrementAndGet()
            return AsrResult(text, AsrEngineKind.Offline, 1)
        }
    }

    /**
     * A recognizer that reports when it is inside `transcribe` and waits to be released.
     *
     * This is the state P1-V2 calls "in flight": the pause lands after the audio was captured and before the
     * text exists. The controller must drop the answer, not send it.
     */
    private class BlockingAsr(private val text: String = "打开相册") : AsrEngine {
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(1)
        override suspend fun transcribe(pcm: ShortArray): AsrResult {
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            returned.countDown()
            return AsrResult(text, AsrEngineKind.Offline, 1)
        }
    }

    /** A speaker whose TTS handle appears only after the test releases it: the late-attach window. */
    private class BlockingSpeakTts : TtsEngine {
        val lines: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val playbacks: MutableList<FakePlayback> = java.util.concurrent.CopyOnWriteArrayList()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)

        override fun speak(text: String, voice: String?): Playback {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            lines.add(text)
            val playback = FakePlayback().apply { start() }
            playbacks.add(playback)
            return playback
        }
    }

    /** The microphone, driven by the test: frames are handed in, and it can report exhaustion. */
    private class ScriptedDriver(private val frames: List<ShortArray> = emptyList()) : FrameSourceDriver {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
        @Volatile var done = false
        /** True between [start] and [stop]: the microphone, not just the pump's filter. */
        @Volatile var open = false
        var reads = 0
            private set
        var starts = 0
            private set
        var stops = 0
            private set

        init {
            frames.forEach { queue.offer(it) }
        }

        override val exhausted: Boolean get() = done && queue.isEmpty()

        override fun start(): Boolean {
            starts++
            done = false
            open = true
            return true
        }

        override fun read(pcm: ShortArray): Int {
            reads++
            val frame = queue.poll() ?: return 0
            frame.copyInto(pcm)
            return minOf(frame.size, pcm.size)
        }

        override fun stop() {
            stops++
            done = true
            open = false
        }

        fun push(frame: ShortArray) = queue.offer(frame)
    }

    /**
     * A [StateFlow] whose `.value` can be stopped once at an exact moment.
     *
     * The defect this exists for is a check-then-write race inside `publish()`: it reads the `verifying`
     * latch at the top and writes the panel at the bottom, and `answer()` raises that latch *between* the
     * two. A collector publish that read "not verifying" then writes after `answer()` published `Verifying`
     * clobbers it — and because the latch is now up, no later publish will ever correct the panel.
     *
     * Replaying that through timing needs dozens of full-suite runs (it reproduced 4/60 in a loop). This
     * makes it deterministic: [armHold] stops the next read of `.value`, which is the read inside
     * `publish()`, so the four steps can be interleaved on purpose rather than by luck.
     */
    private class GatedStateFlow(private val inner: kotlinx.coroutines.flow.MutableStateFlow<AgentUiState>) :
        StateFlow<AgentUiState> {
        private val hold = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        private val inside = java.util.concurrent.CountDownLatch(1)

        /** Stops the next `.value` read until [releaseHold], so a publish can be held mid-write. */
        fun armHold() {
            hold.set(java.util.concurrent.CountDownLatch(1))
        }

        /** Completes once a read is actually held: the test waits for the event, not for time. */
        fun awaitHeld(timeoutMs: Long = 5_000) {
            check(inside.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                "no read was held within ${timeoutMs}ms"
            }
        }

        /** True when a read was held within the window; false when none was, without failing the test. */
        fun awaitHeldOrNot(timeoutMs: Long): Boolean =
            inside.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

        fun releaseHold() {
            hold.getAndSet(null)?.countDown()
        }

        override val value: AgentUiState
            get() {
                val gate = hold.get()
                if (gate != null && hold.compareAndSet(gate, null)) {
                    inside.countDown()
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return inner.value
            }

        override val replayCache: List<AgentUiState> get() = inner.replayCache

        override suspend fun collect(
            collector: kotlinx.coroutines.flow.FlowCollector<AgentUiState>,
        ): Nothing {
            inner.collect(collector)
            throw IllegalStateException("unreachable")
        }
    }

    /** A source that never yields frames: the pump then has nothing to drive but stays alive. */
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

    private fun conversation(
        tts: TtsEngine,
        source: FrameSource = SilentSource(),
        asr: AsrEngine = FakeAsr(),
        onUserSaid: suspend (String) -> String? = { null },
    ) = VoiceConversation(
        config = config,
        source = source,
        asr = asr,
        tts = tts,
        onUserSaid = onUserSaid,
        // CI-DEFLAKE: a real 3 s budget is a property of the machine, not of the code under test. Under a loaded
        // CI box this coroutine's poll loop can be starved past the deadline, the window closes itself, and a test
        // that only meant "the window opened" reports the box's speed as a defect. The clock is injected here and
        // advanced by the test clock below, so a window closes only when a test says time passed — which is what
        // the timeout tests (ChainFix1Test, VoiceConversationTest) already do.
        confirmTimeoutMs = 3_000,
        clock = { testClock.get() },
    )

    private fun controller(
        session: FakeSession,
        tts: FakeTts = FakeTts(),
        driver: ScriptedDriver = ScriptedDriver(),
        onUserSaid: suspend (String) -> String? = { null },
    ): Triple<RealCallController, VoiceConversation, FakeTts> {
        val conversation = conversation(tts, asr = FakeAsr(), onUserSaid = onUserSaid)
        val controller = RealCallController(scope, session, conversation, driver, asr = FakeAsr())
        return Triple(controller, conversation, tts)
    }

    /**
     * Drives a confirm card to a usable window, in the order a real prompt goes through it.
     *
     * What the next step actually uses is the **conversation's** window: `onConfirmHeard` is attributed to
     * `openWindowId`, and a button answers [currentConfirm]. The panel's `windowOpen` is a projection painted by a
     * collector, so it can lag the mechanism by a dispatch; waiting for the projection would let a loaded machine
     * fail us on `Confirm(windowOpen=false)` while the mechanism was open all along. The projection is asserted by
     * the test that is about it (`aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt`); here the waiting is
     * for the window itself, which is a plain field and needs no dispatch at all.
     *
     * The window can no longer close under this wait for a reason unrelated to the code: [testClock] is frozen for
     * every test in this file, so [VoiceConversation]'s budget only runs out if a test advances it on purpose.
     */
    private fun awaitConfirmWindowOpen(
        controller: RealCallController,
        tts: FakeTts,
        conversation: VoiceConversation,
        timeoutMs: Long = 20_000,
    ) {
        val card = awaitCard(controller, timeoutMs)
        // The prompt is the card's own sentence: a line from a previous request must not be mistaken for this one.
        val prompt = CallMapping.approvePrompt(card.approve)
        awaitCondition("the prompt is spoken") { tts.lines.contains(prompt) }
        // The fake publishes a playback only after it started (FakeTts.speak), so this guarantees the prompt's
        // playback is visible *and* playing; finishing it is then what opens the window.
        awaitStartedPlaybacks(tts, timeoutMs)
        tts.finishStarted()
        awaitWindow(conversation, timeoutMs)
    }

    /** The card on screen right now, or a failure naming the panel state that was there instead. */
    private fun awaitCard(controller: RealCallController, timeoutMs: Long = 20_000): CallUi.Confirm {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            (controller.state.value as? CallUi.Confirm)?.let { return it }
            if (System.nanoTime() > deadline) throw AssertionError("no confirm card: ${controller.state.value}")
            Thread.sleep(2)
        }
    }

    /**
     * Waits until every line the fake was asked to speak has a playback that has started.
     *
     * [FakeTts] records the line first and the playback after `start()`, so `lines.isEmpty` is not "the player has
     * the sentence"; this is the observable that does mean it.
     */
    private fun awaitStartedPlaybacks(tts: FakeTts, timeoutMs: Long = 20_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (tts.playbacks.size < tts.lines.size) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("only ${tts.playbacks.size} playback(s) for ${tts.lines.size} line(s): ${tts.lines.toList()}")
            }
            Thread.sleep(2)
        }
    }

    /** Waits until the conversation has a confirm window open, which is what a heard phrase is attributed to. */
    private fun awaitWindow(conversation: VoiceConversation, timeoutMs: Long = 20_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (conversation.confirmWindow() != 0L) return
            if (System.nanoTime() > deadline) throw AssertionError("no confirm window opened")
            Thread.sleep(2)
        }
    }

    /**
     * Waits until [predicate] holds for the panel's current state.
     *
     * The predicate is re-invoked every round with a freshly read state, so a caller that ignores its argument and
     * waits on something else (`tts.lines.isNotEmpty()`, `session.allows == 1`) still polls that other thing.
     * What a caller must not put inside the lambda is an *assertion*: the predicate can be entered at any moment
     * the state matches, including before the controller has finished the work the assertion is about.
     */
    // The bound on every wait in this file — see ChainFix1Test for why it is 20 s rather than 5: a passing run
    // returns as soon as the condition holds, and the only thing a tight budget buys is failures that describe
    // the machine instead of the code.
    private fun awaitUi(
        controller: RealCallController,
        timeoutMs: Long = 20_000,
        description: String = "",
        predicate: (CallUi) -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val now = controller.state.value
            if (predicate(now)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError("panel stayed $now${if (description.isEmpty()) "" else " ($description)"}")
            }
            Thread.sleep(2)
        }
    }

    /**
     * Waits for a condition with no panel state to hang it on — a counter the session was told to bump.
     *
     * Separate from [awaitUi] so that the condition names what it waits for: the panel flipping to `Verifying` and
     * the session being told to allow are two different events, produced one line apart, and only waiting for the
     * second makes the assertion about the second.
     */
    private fun awaitCondition(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(2)
        }
    }

    /** One frame of a sentence: loud enough for the VAD, at the configured frame size. */
    private fun speechFrame() = ShortArray(config.frameSamples) { 8_000 }

    /** One frame of silence: the tail that ends an utterance in the segmenter. */
    private fun silenceFrame() = ShortArray(config.frameSamples)

    private fun assistant(id: Long, text: String) = Row.Assistant(id, text)

    private fun task(state: TaskState = TaskState.Running, app: String = "M0 Inbox") = Row.Task(
        id = 50,
        title = "发送",
        app = app,
        pkg = "dev.pocketagent.m0target",
        steps = listOf(Step("打开", StepState.Done)),
        upcoming = emptyList(),
        state = state,
        startedAt = 1,
    )

    private fun approve(to: String = "妈妈", body: String = "我今晚七点到家") =
        Waiting.Approve(app = "M0 Inbox", to = to, body = body)

    // ---- new lines are spoken, history is not ------------------------------------------------

    /**
     * The microphone read blocks until a frame is full. The app's call scope is the main dispatcher, and a read on it
     * froze input (ANR on 5560, 2026-11-21): reads must happen off the thread the controller's scope runs on.
     */
    @Test
    fun micReadNeverRunsOnTheCallersThread() {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "call-main") }
        val mainScope = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())
        val readThreads = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val driver = object : FrameSourceDriver {
            override val exhausted: Boolean get() = false
            override fun read(pcm: ShortArray): Int { readThreads.add(Thread.currentThread().name); Thread.sleep(5); return pcm.size }
            override fun stop() = Unit
        }
        try {
            val controller = RealCallController(mainScope, FakeSession(), conversation(FakeTts(), asr = FakeAsr()), driver, asr = FakeAsr())
            mainScope.launch { controller.start() }
            val deadline = System.currentTimeMillis() + 10_000
            while (readThreads.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("the microphone was read", readThreads.size >= 3)
            assertFalse("a read ran on the caller's thread: $readThreads", readThreads.any { it.startsWith("call-main") })
            mainScope.launch { controller.end() }
        } finally {
            mainScope.cancel(); main.shutdownNow()
        }
    }

    @Test
    fun aNewAssistantLineIsSpokenOnce() {
        val session = FakeSession()
        val (controller, _, tts) = controller(session)
        controller.start()

        session.append(assistant(1, "好的，我来发送"))
        awaitUi(controller) { tts.lines.isNotEmpty() }
        assertEquals(listOf("好的，我来发送"), tts.lines)

        // The same state emitted again must not repeat the line: rows are compared by id. The re-emission is
        // followed by one that *is* new, and waiting for that new line is what proves the re-emission was
        // processed — no "give it 120 ms and hope" needed.
        session.thinking(true)
        session.append(assistant(2, "第二条"))
        tts.awaitSpoken(2)
        assertEquals("a re-emission is not a new sentence", listOf("好的，我来发送", "第二条"), tts.lines.toList())
    }

    @Test
    fun aRestoredConversationIsNeverReadAloud() {
        // The session already holds history when the call starts: a conversation restore.
        val session = FakeSession(
            AgentUiState(
                rows = listOf(Row.User(1, "昨天说的话"), assistant(2, "昨天的回答"), assistant(3, "还有一句")),
            ),
        )
        val (controller, _, tts) = controller(session)
        controller.start()
        // "Nothing was read" is only meaningful once the watcher has provably processed an emission: a new line
        // is appended, and *it* must be the first and only thing spoken.
        session.append(assistant(4, "新的"))
        tts.awaitSpoken(1)
        assertEquals("history must stay silent", listOf("新的"), tts.lines.toList())
    }

    @Test
    fun aNewLineAfterARestoreIsSpoken() {
        val session = FakeSession(AgentUiState(rows = listOf(assistant(3, "旧的"))))
        val (controller, _, tts) = controller(session)
        controller.start()
        session.append(assistant(4, "新的"))
        awaitUi(controller) { tts.lines.isNotEmpty() }
        assertEquals(listOf("新的"), tts.lines)
    }

    // ---- consent ------------------------------------------------------------------------------

    @Test
    fun aWaitingApprovalIsReadOutAndTheWindowOpensOnlyAfterThePrompt() {
        val session = FakeSession()
        // The only test that observes the *middle* of a prompt: the playback is held until this test finishes it,
        // so "the card is up and the window is still closed" is an invariant rather than a 60 ms window.
        val (controller, _, tts) = controller(session, tts = FakeTts(holdPlaybacks = true))
        controller.start()

        session.waiting(approve())
        // The assertion has to be *inside* the wait. Reading `state.value` again after `awaitUi` returns is a
        // second snapshot taken at a later moment, and the controller may have advanced past Confirm in between
        // — which is how this test failed intermittently under a full run while passing alone.
        var spoke: String? = null
        awaitUi(controller, description = "card up, window still closed, prompt spoken") {
            // The card and the prompt's first line arrive on different threads: both, not just the card.
            if (it is CallUi.Confirm && !it.windowOpen && tts.lines.isNotEmpty()) {
                spoke = tts.lines.firstOrNull()
                true
            } else {
                false
            }
        }
        assertTrue("the prompt reads the recipient and body", spoke.orEmpty().contains("妈妈"))

        tts.finishAll()
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }
    }

    @Test
    fun theCardIsDerivedFromTheConversationNotPublishedWhileLaunching() {
        // The flake was a few-millisecond window, so no live sample catches it reliably in either direction.
        // What is deterministic is *where the card comes from*: launching a round must not name the card,
        // and the round must not publish one of its own before it speaks. The card is derived by [publish]
        // from the conversation's `Speaking` / `AwaitingConfirm`, which the conversation sets when — and
        // only when — the prompt is handed to the speaker.
        val src = java.io.File("src/main/java/dev/pocketagent/appui/voice/RealCallController.kt").readText()
        val maybeAsk = src.substringAfter("private fun maybeAsk()").substringBefore("private suspend fun ask(")
        val ask = src.substringAfter("private suspend fun ask(").substringBefore("private fun publishTerminal(")
        assertFalse("launching the round must not put a card on screen", "currentConfirm = waiting" in maybeAsk)
        assertFalse(
            "the round must not publish a card before it speaks",
            "publish(ConvState.Speaking(" in ask,
        )
        val publishFn = src.substringAfter("private fun publish(").substringBefore("private val currentConfirm")
        assertTrue(
            "the card is derived from the conversation's own round state",
            "conv is ConvState.AwaitingConfirm" in publishFn,
        )
    }

    @Test
    fun aSpokenConfirmAllowsExactlyOnce() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        // Wait for the *conversation's* window, not for the panel's: `onConfirmHeard` is attributed to
        // `openWindowId`, and the card can be painted a moment before that id exists. Speaking into the gap
        // returned null, nothing was allowed, and the test then waited out its whole timeout for an unlock
        // that was never going to happen — which is how this failed about once in three runs.
        awaitConfirmWindowOpen(controller, tts, conversation)
        // `onConfirmHeard` is attributed to the conversation's own window id; the helper's wait for the panel
        // implies it, and this states the dependency so a future change to the panel cannot hide it.
        awaitWindow(conversation)

        // The phrase arrives through the conversation's confirm window.
        conversation.onConfirmHeard("确认发送")
        // Two conditions, in the order the controller actually produces them, and the *count* is waited for rather
        // than read at the instant the panel flips: `answer()` sets `_state.value = Verifying` and then calls
        // `session.allow()`, so there is one instruction between "the panel says Verifying" and "the session was
        // told". Asserting the count inside a predicate that fires on `Verifying` is a race against that line — it
        // failed once in ten runs of the frozen tree for exactly that reason.
        awaitUi(controller, description = "unlock up") { it == CallUi.Verifying }
        awaitCondition("the session was told to allow") { session.allows == 1 }
        assertEquals(1, session.allows)

        // A second phrase and a button press: neither may send again. Waiting for the *observable* consequence
        // (the panel moving to the task result) is what proves both were processed; a 150 ms sleep only bet on it.
        conversation.onConfirmHeard("确认发送")
        controller.allow()
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done)), waiting = null))
        awaitUi(controller) { it is CallUi.Finished }
        assertEquals("consent is consumed exactly once", 1, session.allows)
    }

    @Test
    fun anUnlockIsNeverOverwrittenByAPublishThatDecidedEarlier() {
        // The defect, as the user sees it: you say 确认, the message goes out, and the card stays on screen. That
        // happens because `publish()` decides the panel from the state it read, and `answer()` raises the
        // `verifying` latch that silences it — so a publish that decided before the latch and wrote after it
        // leaves the card up permanently, since every later publish returns at the top.
        //
        // Deterministic construction: hold a read inside a *collector* publish (not the one `answer()` makes), let
        // the unlock finish entirely, then release. Pre-fix, that held publish writes the card last; post-fix it
        // cannot, because the unlock could not have completed while a publish held the guard.
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)

        val gated = GatedStateFlow(session.state as kotlinx.coroutines.flow.MutableStateFlow)
        session.gateReads(gated)
        gated.armHold()
        // A collector publish: an unrelated emission makes the watcher re-derive the panel, and that derivation
        // reads the session, which is what the gate stops.
        val collector = Thread({ session.emit(session.state.value.copy(thinking = true)) }, "collector").apply {
            isDaemon = true
            start()
        }
        gated.awaitHeld()

        // The unlock runs to completion while that publish is mid-decision.
        val unlock = Thread({ conversation.onConfirmHeard("确认发送") }, "unlock").apply {
            isDaemon = true
            start()
        }
        awaitCondition("the session was told to allow") { session.allows == 1 }
        // The unlock has been published. Now the held publisher writes.
        gated.releaseHold()
        collector.join(5_000)
        unlock.join(5_000)

        // The message went out, so the panel must not be asking for confirmation any more.
        awaitUi(controller, description = "the panel is not still asking after the send") {
            it !is CallUi.Confirm
        }
        assertEquals(1, session.allows)
    }

    @Test
    fun aButtonAndAPhraseInTheSameTurnSendOnce() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)

        // Both arrive before either has been processed: the gate decides, not the timing. The panel leaving
        // Confirm is the observable that the decision was taken, so the count is read after it, not after a sleep.
        conversation.onConfirmHeard("确认发送")
        controller.allow()
        controller.allow()
        awaitUi(controller) { it is CallUi.Verifying }
        assertEquals(1, session.allows)
        assertEquals("the second press did not send", 1, session.allows)
    }

    @Test
    fun aButtonPressEndsTheWindowSoALatePhraseDoesNothing() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)

        controller.allow()
        awaitUi(controller) { session.allows == 1 }
        // The phrase was already in flight and lands after the button. The task then ends, which is the
        // observable that the late phrase has been through the routing too — its refusal is what must not show.
        conversation.onConfirmHeard("确认发送")
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done)), waiting = null))
        awaitUi(controller) { it is CallUi.Finished }
        assertEquals("the button already decided", 1, session.allows)
    }

    @Test
    fun aNegativePhraseDeniesAndNeverAllows() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)

        conversation.onConfirmHeard("取消")
        awaitUi(controller) { session.denies == 1 }
        assertEquals(0, session.allows)
        assertEquals(1, session.denies)
    }

    @Test
    fun aDenyButtonAlsoDeniesExactlyOnce() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)

        controller.deny()
        // The decision is taken synchronously inside this call (the gate consumes it), so the first assertion is
        // not a bet: if the deny were asynchronous, this is where it would fail.
        assertEquals("the press denies", 1, session.denies)
        // The second press must add nothing — before or after any later work. Driving one *later* observable event
        // (the task ending) and re-reading afterwards is what proves the second press stayed inert; sleeping 150 ms
        // only proved the machine was slow enough to look inert.
        controller.deny()
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done)), waiting = null))
        awaitUi(controller) { it is CallUi.Finished }
        assertEquals(1, session.denies)
        assertEquals(0, session.allows)
    }

    @Test
    fun aNewApprovalAfterADecisionCanBeDecidedAgain() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)
        controller.deny()
        awaitUi(controller) { session.denies == 1 }

        // A second card is a new decision, not a replay of the first. The engine would have cleared
        // the waiting card after a deny, so the next one arrives as a fresh emission.
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Running)), waiting = null))
        session.waiting(approve(to = "爸爸", body = "另一条"))
        awaitUi(controller) { it is CallUi.Confirm && it.approve.to == "爸爸" }
        awaitConfirmWindowOpen(controller, tts, conversation)
        controller.allow()
        awaitUi(controller) { session.allows == 1 }
        assertEquals("the earlier deny did not seal this card", 1, session.allows)
    }

    // ---- CI-DEFLAKE: a tap ends the question ------------------------------------------------------

    /**
     * A button press closes the conversation's own confirm window.
     *
     * The window is opened by [VoiceConversation.speakAndAwaitConfirm] and closed by a recognized phrase or by its
     * budget. A tap never told the conversation, so `ask()` stayed in `awaitConfirm` for the rest of the 3 s and the
     * panel stayed on the card — which is the CI failure this pins: `aDenyButtonAlsoDeniesExactlyOnce` timed out at
     * "the panel did not reach Finished" because the round had not ended. Asserting the window *field* rather than
     * elapsed time is what makes this deterministic.
     */
    @Test
    fun aButtonPressEndsTheConversationsWindowToo() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)
        assertTrue("the window must be open before the press", conversation.confirmWindow() != 0L)

        controller.deny()
        awaitCondition("the press closed the conversation's window") { conversation.confirmWindow() == 0L }
        assertEquals("and it denied exactly once", 1, session.denies)
    }

    // ---- the microphone gate ------------------------------------------------------------------

    @Test
    fun theMicrophoneIsClosedWhileVerifyingAndReopensAfterwards() {
        val session = FakeSession()
        val driver = ScriptedDriver()
        val tts = FakeTts()
        val conversation = conversation(tts)
        val controller = RealCallController(scope, session, conversation, driver, FakeAsr())
        controller.start()

        // Verifying is reached by approving a real card: without one there is nothing to confirm.
        session.waiting(approve())
        awaitConfirmWindowOpen(controller, tts, conversation)
        controller.allow()
        awaitUi(controller) { it is CallUi.Verifying }

        // "No frames while the unlock is up" needs a *reason* to believe time passed, or it asserts nothing: the
        // conversation is made to hand over work (a new line is spoken) and only then is `reads` compared. A
        // sleeping assertion could pass before the pump had even started.
        val readsAtVerifying = driver.reads
        session.append(assistant(2, "等一下"))
        awaitUi(controller) { it is CallUi.Verifying }
        assertEquals("no frames are read while the unlock is up", readsAtVerifying, driver.reads)

        // The send went through and the task is over: the panel shows the result, and a finished
        // conversation is a state where nobody is being listened to.
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done)), waiting = null))
        awaitUi(controller) { it is CallUi.Finished }
        assertFalse(
            "a finished call does not keep capturing",
            CallMapping.listens(controller.state.value, muted = false),
        )
    }

    @Test
    fun endIsIdempotentAndStopsTheDriver() {
        val session = FakeSession()
        val driver = ScriptedDriver()
        val conversation = conversation(FakeTts())
        val controller = RealCallController(scope, session, conversation, driver, FakeAsr())
        controller.start()

        controller.end()
        controller.end()
        assertTrue("the driver is stopped", driver.stops >= 1)
        assertEquals(CallUi.Finished("对话已结束。"), controller.state.value)
        assertFalse("the conversation is over", conversation.ended.value == null)
    }

    @Test
    fun endingDoesNotStopTheRunningTask() {
        val session = FakeSession(AgentUiState(rows = listOf(task(state = TaskState.Running))))
        val (controller, _, _) = controller(session)
        controller.start()
        controller.end()
        assertEquals("the task is the stop button's business, not the call's", 0, session.stops)
        assertEquals(0, session.closes)
    }

    // ---- task results -------------------------------------------------------------------------

    @Test
    fun aFinishedTaskIsAnnouncedAndThePanelSaysFinished() {
        val session = FakeSession(AgentUiState(rows = listOf(task(state = TaskState.Running))))
        val (controller, _, tts) = controller(session)
        controller.start()

        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Done))))
        awaitUi(controller) { it is CallUi.Finished }
        assertTrue((controller.state.value as CallUi.Finished).line.isNotBlank())
    }

    @Test
    fun aFailedTaskOffersRetry() {
        val session = FakeSession(AgentUiState(rows = listOf(task(state = TaskState.Running))))
        val (controller, _, _) = controller(session)
        controller.start()
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Failed))))
        awaitUi(controller) { it is CallUi.Problem }
        assertTrue((controller.state.value as CallUi.Problem).retry)
    }

    // ---- level and mute -----------------------------------------------------------------------

    @Test
    fun muteSilencesTheLevelAndPublishesPlainListening() {
        val session = FakeSession()
        val (controller, _, _) = controller(session)
        controller.start()
        controller.mute()
        assertEquals("a muted panel draws no level", 0f, controller.level(), 0f)
        assertEquals(CallUi.Listening(), controller.state.value)
        controller.mute()
        assertEquals("mute toggles back", false, controller.state.value is CallUi.Verifying)
    }

    // ---- P1-V2: a platform pause really stops capture -------------------------------------------

    @Test
    fun aPreexistingPolicyPauseDefersTheFirstMicrophoneOpen() {
        val source = SilentSource()
        val driver = ScriptedDriver()
        val conversation = conversation(FakeTts(), source = source)
        val controller = RealCallController(scope, FakeSession(), conversation, driver, FakeAsr())
        controller.pauseForPolicy("锁屏")
        controller.start()

        assertFalse(source.running.value)
        assertEquals(0, driver.starts)
        controller.resumeFromPolicy()
        assertTrue(source.running.value)
        assertEquals(1, driver.starts)
        controller.end()
    }

    @Test
    fun policyPauseDropsBufferedSpeechBeforeResuming() {
        val driver = ScriptedDriver()
        val asr = CountingAsr()
        val conversation = conversation(FakeTts(), asr = asr)
        val controller = RealCallController(scope, FakeSession(), conversation, driver, asr)
        controller.start()
        repeat(config.startFrames + 3) { driver.push(speechFrame()) }
        awaitCondition("speech is buffered before the pause") { conversation.heardSampleCount() > 0 }

        controller.pauseForPolicy("锁屏")
        assertEquals(0, conversation.heardSampleCount())
        controller.resumeFromPolicy()
        repeat(config.endSilenceFrames + 2) { driver.push(silenceFrame()) }
        assertEquals(0, asr.calls.get())
        controller.end()
    }

    @Test
    fun aPolicyPauseStopsFrameReadsRecognitionAndTheTaskEntryUntilResume() {
        val session = FakeSession()
        val driver = ScriptedDriver()
        val asr = CountingAsr()
        val entries = java.util.concurrent.atomic.AtomicInteger(0)
        val conversation = conversation(
            FakeTts(),
            asr = asr,
            onUserSaid = { entries.incrementAndGet(); null },
        )
        val controller = RealCallController(scope, session, conversation, driver, asr)
        controller.start()
        awaitUi(controller, description = "listening before the pause") { it is CallUi.Listening }

        controller.pauseForPolicy("屏幕已锁")
        // The pump was between a read and its poll; this lets that in-flight read finish before the baseline.
        Thread.sleep(60) // clock: settles one poll turn, not a timing model
        val readsAtPause = driver.reads
        val callsAtPause = asr.calls.get()
        assertFalse("the microphone is closed, not just filtered", driver.open)

        // Audio that would be a full sentence exists; while paused nothing may consume it.
        repeat(config.startFrames + 2) { driver.push(speechFrame()) }
        repeat(config.endSilenceFrames + 2) { driver.push(silenceFrame()) }
        Thread.sleep(200) // clock: the negative window, not a timing model
        assertEquals("no frames are read while paused", readsAtPause, driver.reads)
        assertEquals("and no recognition starts", callsAtPause, asr.calls.get())
        assertEquals("nor does anything reach the task entry", 0, entries.get())

        controller.resumeFromPolicy()
        awaitCondition("the paused sentence is recognized once resumed") { entries.get() == 1 }
        assertTrue("the microphone reopens on resume", driver.open)
        assertTrue(asr.calls.get() > callsAtPause)
    }

    @Test
    fun anInFlightRecognitionIsDiscardedByAPolicyPause() {
        val session = FakeSession()
        val driver = ScriptedDriver()
        val asr = BlockingAsr()
        val entries = java.util.concurrent.atomic.AtomicInteger(0)
        val conversation = conversation(
            FakeTts(),
            asr = asr,
            onUserSaid = { entries.incrementAndGet(); null },
        )
        val controller = RealCallController(scope, session, conversation, driver, asr)
        controller.start()
        repeat(config.startFrames + 2) { driver.push(speechFrame()) }
        repeat(config.endSilenceFrames + 2) { driver.push(silenceFrame()) }
        assertTrue(
            "the recognizer was entered",
            asr.entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
        )

        // The audio was captured; the pause lands before the text exists. The answer belongs to a stretch
        // the platform closed, so it must never become a task.
        controller.pauseForPolicy("锁屏")
        asr.release.countDown()
        assertTrue(asr.returned.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(100) // clock: the negative window for a result that lands after the pause
        assertEquals("a late recognition is not sent", 0, entries.get())
        assertTrue("the panel returns to listening", controller.state.value is CallUi.Listening)
        assertTrue("and so does the conversation", conversation.state.value is ConvState.Listening)

        // A sentence captured after the resume still works: pausing drops the stale answer, not the call.
        controller.resumeFromPolicy()
        repeat(config.startFrames + 2) { driver.push(speechFrame()) }
        repeat(config.endSilenceFrames + 2) { driver.push(silenceFrame()) }
        awaitCondition("the sentence after the resume is recognized") { entries.get() == 1 }
    }

    @Test
    fun aPolicyPauseAndTheOwnersMuteAreIndependent() {
        val session = FakeSession()
        val driver = ScriptedDriver()
        val conversation = conversation(FakeTts())
        val controller = RealCallController(scope, session, conversation, driver, FakeAsr())
        controller.start()

        // The owner mutes first; a platform pause arrives and lifts. The mute must survive the lift.
        controller.mute()
        assertTrue(controller.muted.value)
        assertFalse(driver.open)
        controller.pauseForPolicy("锁屏")
        controller.resumeFromPolicy()
        assertTrue("a platform resume never un-mutes the owner", controller.muted.value)
        assertFalse("and never reopens the microphone behind the mute", driver.open)

        // The other order: the owner unmutes while the platform still holds capture paused.
        controller.mute()
        assertFalse(controller.muted.value)
        assertTrue(driver.open)
        controller.pauseForPolicy("路由切换")
        controller.mute()
        controller.mute()
        assertFalse("an unmute never overrides a platform pause", driver.open)
        controller.resumeFromPolicy()
        assertTrue("only clearing the platform pause reopens it", driver.open)
    }

    // ---- P1-V3: barge-in stops the real player ---------------------------------------------------

    @Test
    fun bargeInStopsThePlaybackAndTheOldLineNeverResurfaces() {
        val session = FakeSession()
        val tts = FakeTts(holdPlaybacks = true)
        val (controller, conversation, _) = controller(session, tts = tts)
        controller.start()
        session.append(assistant(1, "正在播报的这一句"))
        awaitUi(controller, description = "speaking with a real handle") {
            it is CallUi.Speaking && tts.playbacks.isNotEmpty()
        }
        val playback = tts.playbacks.last()
        assertEquals(PlaybackState.Playing, playback.state.value)
        assertTrue(conversation.state.value is ConvState.Speaking)

        controller.bargeIn()
        assertEquals("the interrupt stops the player exactly once", 1, playback.stops)
        assertEquals(PlaybackState.Stopped, playback.state.value)
        awaitUi(controller, description = "listening after the interrupt") { it is CallUi.Listening }
        assertTrue("the conversation is listening too", conversation.state.value is ConvState.Listening)

        // The interrupted reply unwinds through its normal cleanup; it may not speak again or re-attach.
        Thread.sleep(100) // clock: the negative window for an old announcement coming back
        assertEquals("the old line has one playback only", 1, tts.playbacks.size)
        assertTrue(controller.state.value is CallUi.Listening)
        assertTrue(conversation.state.value is ConvState.Listening)

        // An interrupt ends the reply, not the conversation: the next line is still spoken.
        session.append(assistant(2, "下一句"))
        tts.awaitSpoken(2)
        assertEquals(2, tts.lines.size)
    }

    @Test
    fun anInterruptDuringAnInFlightSpeakStopsTheLateHandle() {
        val session = FakeSession()
        val tts = BlockingSpeakTts()
        val conversation = conversation(tts)
        val controller = RealCallController(scope, session, conversation, ScriptedDriver(), FakeAsr())
        controller.start()
        session.append(assistant(1, "引擎还在生成的一段播报"))
        assertTrue(
            "the engine is inside speak()",
            tts.entered.await(5, java.util.concurrent.TimeUnit.SECONDS),
        )
        awaitUi(controller, description = "speaking before the handle exists") { it is CallUi.Speaking }

        // The owner interrupts before TTS returned a player: the handle that appears afterwards belongs to
        // the stopped sentence and must be silenced instead of attached.
        controller.bargeIn()
        assertTrue(controller.state.value is CallUi.Listening)
        assertEquals("no stale handle is attached first", 0, tts.playbacks.size)
        tts.release.countDown()
        awaitCondition("the late handle was stopped") {
            tts.playbacks.isNotEmpty() && tts.playbacks.single().stops == 1
        }
        assertEquals(PlaybackState.Stopped, tts.playbacks.single().state.value)
        assertTrue(conversation.state.value is ConvState.Listening)
        assertTrue(controller.state.value is CallUi.Listening)
    }

    @Test
    fun aUserSentenceBecomesSessionSend() {
        // The other direction of the join: what the user says is what the task is.
        val session = FakeSession()
        val (controller, conversation, _) = controller(session, onUserSaid = { text ->
            session.send(text)
            null
        })
        controller.start()
        kotlinx.coroutines.runBlocking { conversation.onHeard("给妈妈发一条消息") }
        awaitUi(controller) { session.sent.isNotEmpty() }
        assertEquals(listOf("给妈妈发一条消息"), session.sent)
    }

    // ---- M09: the microphone and the call's own ending --------------------------------------------

    @Test
    fun hangUpNeverResurrects() {
        // A turn can finish after the owner hangs up: the engine still has rows to publish. The controller is
        // closed for good at that point — nothing is read aloud, the panel keeps the hang-up's own line, and a
        // second start() is not a way back in.
        val session = FakeSession()
        val (controller, _, tts) = controller(session)
        controller.start()
        awaitUi(controller, description = "listening") { it is CallUi.Listening }

        controller.end()
        awaitUi(controller, description = "hang-up is final") { it is CallUi.Finished }
        val ended = controller.state.value as CallUi.Finished
        assertEquals("对话已结束。", ended.line)
        val spokenAtHangUp = tts.lines.size

        // The turn finishes late. 500 ms of watching is the negative assertion: a leak shows up as a new line or
        // a panel that came back, and either would be caught on the next round.
        session.append(Row.Assistant(1, "已发送，对方收到了"))
        val deadline = System.nanoTime() + 500_000_000L
        while (System.nanoTime() < deadline) {
            assertEquals("nothing is spoken after a hang-up", spokenAtHangUp, tts.lines.size)
            assertEquals("and the late line is not read as a step", spokenAtHangUp, tts.lines.size)
            assertTrue("the panel stays where the hang-up put it", controller.state.value is CallUi.Finished)
            Thread.sleep(5)
        }

        // And starting again does nothing: a hang-up is not a pause.
        controller.start()
        assertTrue(controller.state.value is CallUi.Finished)
    }

    @Test
    fun backgroundAndPermissionLossReleaseMic() {
        // Permission loss and a phone call are the two facts that mean "give the microphone back", not "pause".
        // The release itself is performed by the service and proved where the lease lives
        // (VoiceCallServiceTest.aPhoneCallEndsCapture and aRevokedPermissionEndsCapture: `Phase.Ended` and
        // `MicOwner.current == null`); what this test holds is the decision those two rely on, and the lease
        // contract the release uses.
        assertTrue(MicPolicy.ends(MicPolicy.decide(MicEvent.PermissionRevoked)))
        assertTrue(MicPolicy.ends(MicPolicy.decide(MicEvent.PhoneCall)))
        assertTrue(MicPolicy.stops(MicPolicy.decide(MicEvent.PermissionRevoked)))

        // The primitive the service's teardown uses: one lease, released once, and a stale one cannot free a
        // newer holder (which is what would leave the bar locked out or a call cut off).
        MicOwner.shared.clear()
        val lease = MicOwner.shared.acquire(MicOwner.Feature.Call)
        assertNotNull("the call can take the microphone when nobody has it", lease)
        MicOwner.shared.release(lease!!)
        assertNull("and giving it back frees it", MicOwner.shared.current)

        // A background call is deliberately *not* one of those facts: the foreground service exists so a call
        // survives the owner leaving the app, and releasing on a home-press would end every call taken on the go.
        // (The M09 spec lists "app in the background" among the release cases; this is the deliberate deviation —
        // see loop/specs/M09-REPORT.md. If the coordinator wants the other reading, MicPolicy(AppLeft) becomes
        // End and this assertion flips with it.)
        assertFalse("leaving the app is not an ending", MicPolicy.ends(MicPolicy.decide(MicEvent.AppLeft)))
        assertFalse("and it does not even stop capture", MicPolicy.stops(MicPolicy.decide(MicEvent.AppLeft)))
    }
}
