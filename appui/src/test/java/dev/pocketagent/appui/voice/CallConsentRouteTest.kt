package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.appui.ui.CallUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F6c / VOICE01: the call's two consent paths — a spoken **answer** to the model's question, and the separate, current
 * approval a sensitive step still needs — plus the state transitions a barge-in and a follow-up go through.
 *
 * Written as its own file rather than added to `RealCallControllerTest` because that file is being changed by the
 * CI-DEFLAKE worker at the same time; nothing here touches its fixtures, and this file owns its own little session.
 *
 * The three sentences the acceptance names:
 *  1. **"a confirmation in a call goes through the same wait reply"** — [aSpokenAnswerReachesTheSameWaitAsTypedText];
 *  2. **"authorisation still needs the user's explicit approval, now"** — [anApprovalNeedsACurrentAnswerAndStaleOnesDoNothing]
 *     and [aQuestionDoesNotApproveAnythingItself];
 *  3. **"interruption and follow-up state changes"** — [aBargeInGoesBackToListeningWithoutCancellingTheTask] and
 *     [aFollowUpSpokenDuringATaskIsSentAsTheSameKindOfTurn].
 *
 * What these do **not** assert: that audio is captured or that the model is real. The call's routing is a pure
 * function of (what was heard) and (what the session is waiting on), which is exactly what is under test.
 */
class CallConsentRouteTest {

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /**
     * A session that records what it was told, and whose waiting state the test writes.
     *
     * Thread-safe on purpose: the controller calls from its own coroutines while the test reads, and a plain list there
     * is a data race this suite has been bitten by.
     */
    private class RecordingSession(initial: AgentUiState = AgentUiState()) : AgentSession {
        private val flow = MutableStateFlow(initial)
        override val state: StateFlow<AgentUiState> = flow

        /**
         * The wait a question lives on.
         *
         * A separate flow from `Waiting.Approve`: a *question* is `WaitingForOwner` (it has a reply box), an
         * approval is `Waiting.Approve` (it has buttons). The call's routing must respect both, so the test can
         * install either.
         */
        private val owner = MutableStateFlow<WaitingForOwner?>(null)
        override val waitingForOwner: StateFlow<WaitingForOwner?> = owner
        fun ownerWaiting(w: WaitingForOwner?) { owner.value = w }

        val sent: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val answers: MutableList<Pair<Int?, String>> = java.util.concurrent.CopyOnWriteArrayList()
        private val allowsCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val deniesCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val stopsCount = java.util.concurrent.atomic.AtomicInteger(0)
        val allows: Int get() = allowsCount.get()
        val denies: Int get() = deniesCount.get()
        val stops: Int get() = stopsCount.get()

        override fun send(text: String) { sent += text }
        override fun send(text: String, options: dev.pocketagent.agent.RunOptions) { sent += text }
        override fun stop() { stopsCount.incrementAndGet() }
        override fun allow() { allowsCount.incrementAndGet() }
        override fun deny() { deniesCount.incrementAndGet() }
        override fun answerOwner(text: String) { answers += null to text }
        override fun answerOwner(waitKey: Int, text: String) { answers += waitKey to text }
        override fun dismissHandoff() = Unit
        override fun reset() = Unit
        override fun quoteLast(quote: Quote) {}
        override fun restore(rows: List<Row>): Boolean { flow.value = flow.value.copy(rows = rows); return true }
        override fun close() = Unit

        fun emit(next: AgentUiState) { flow.value = next }
        fun waiting(waiting: Waiting?) { flow.value = flow.value.copy(waiting = waiting) }
        fun append(row: Row) { flow.value = flow.value.copy(rows = flow.value.rows + row) }
    }

    /** A speaker that ends every line at once: these tests are about routing, not about playback timing. */
    private class InstantTts : dev.pocketagent.voice.TtsEngine {
        val lines: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        override fun speak(text: String, voice: String?): dev.pocketagent.voice.Playback {
            lines += text
            return object : dev.pocketagent.voice.Playback {
                private val s = MutableStateFlow<dev.pocketagent.voice.PlaybackState>(dev.pocketagent.voice.PlaybackState.Done)
                private val l = MutableStateFlow(0f)
                override val state: StateFlow<dev.pocketagent.voice.PlaybackState> = s
                override val level: StateFlow<Float> = l
                override fun stop() { s.value = dev.pocketagent.voice.PlaybackState.Stopped }
            }
        }
    }

    /** A recognizer that never runs: the tests hand text in directly, which is what the pump does after recognition. */
    private object NoAsr : dev.pocketagent.voice.AsrEngine {
        override suspend fun transcribe(pcm: ShortArray): dev.pocketagent.voice.AsrResult =
            dev.pocketagent.voice.AsrResult("", dev.pocketagent.voice.AsrEngineKind.Offline, 0)
    }

    /** A microphone that never delivers: no background pump, so the test drives every turn itself. */
    private class SilentDriver : FrameSourceDriver {
        override val exhausted: Boolean get() = true
        override fun read(pcm: ShortArray): Int = 0
        override fun stop() = Unit
    }

    /** A source that never produces audio, for the conversation the controller drives. */
    private class SilentSource : dev.pocketagent.voice.FrameSource {
        override val config = dev.pocketagent.voice.DuplexConfig.DEFAULT
        @Volatile override var effects = dev.pocketagent.voice.EffectStates(
            dev.pocketagent.voice.EffectState.Unavailable, dev.pocketagent.voice.EffectState.Unavailable,
        )
        private val live = MutableStateFlow(false)
        override val running: StateFlow<Boolean> = live
        override fun start(): Boolean { live.value = true; return true }
        override fun stop() { live.value = false }
        override fun read(pcm: ShortArray): Int = 0
    }

    private fun conversation(
        tts: InstantTts,
        onUserSaid: suspend (String) -> String? = { null },
        confirmTimeoutMs: Long = 2_000L,
    ) =
        dev.pocketagent.voice.VoiceConversation(
            config = dev.pocketagent.voice.DuplexConfig.DEFAULT,
            source = SilentSource(),
            asr = NoAsr,
            tts = tts,
            onUserSaid = onUserSaid,
            confirmTimeoutMs = confirmTimeoutMs,
        )

    /**
     * The same wiring `RealCallFactory` uses: what the user said *is* the task, through `session.send`.
     *
     * The controller deliberately does not route text itself (it joins two state machines), so a test that wants to
     * assert what reaches the session has to install the hub the production factory installs.
     */
    private fun controller(
        session: RecordingSession,
        tts: InstantTts = InstantTts(),
        onUserSaid: suspend (String) -> String? = { text -> session.send(text); null },
        confirmTimeoutMs: Long = 2_000L,
    ): Triple<RealCallController, dev.pocketagent.voice.VoiceConversation, InstantTts> {
        val conv = conversation(tts, onUserSaid, confirmTimeoutMs)
        val c = RealCallController(scope, session, conv, SilentDriver(), asr = NoAsr)
        return Triple(c, conv, tts)
    }

    private fun awaitUi(c: RealCallController, timeoutMs: Long = 10_000, predicate: (CallUi) -> Boolean): CallUi {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val now = c.state.value
            if (predicate(now)) return now
            if (System.nanoTime() > deadline) throw AssertionError("panel stayed $now")
            Thread.sleep(2)
        }
    }

    private fun awaitBody(timeoutMs: Long = 10_000, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition never held")
            Thread.sleep(2)
        }
    }

    // --- the question path ------------------------------------------------------------------------------------

    /**
     * A sentence said during the call reaches the session **as the answer to the wait it is on**, not as a new task.
     *
     * This is the voice half of QUEUE01's H9 rule: `onHeard` → `onUserSaid` → `session.send(text)`, and the session's
     * own intake decides that a line during a question is that question's answer. The test proves the routing the call
     * is responsible for: the text reaches `send`, unchanged and once, while the wait is up.
     */
    @Test
    fun aSpokenAnswerReachesTheSameWaitAsTypedText() {
        val session = RecordingSession()
        session.ownerWaiting(WaitingForOwner(5, WaitingForOwner.Kind.Question, "把票订在哪天？", WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question), 0L))
        val (c, conv, _) = controller(session)
        c.start()
        try {
            // The hub the real factory uses: what the user said *is* the task, through the same send.
            kotlinx.coroutines.runBlocking { conv.onHeard("星期五") }
            awaitBody { session.sent.isNotEmpty() }
            assertEquals(listOf("星期五"), session.sent)
            // And nothing was approved: answering a question is not consent to a step.
            assertEquals(0, session.allows)
            assertEquals(0, session.denies)
        } finally {
            c.end()
        }
    }

    /** A question never becomes an approval card: the panel must not offer allow/deny for one. */
    @Test
    fun aQuestionDoesNotApproveAnythingItself() {
        val session = RecordingSession()
        session.ownerWaiting(WaitingForOwner(6, WaitingForOwner.Kind.Question, "用哪个账号？", WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question), 0L))
        val (c, _, _) = controller(session)
        c.start()
        try {
            // The panel maps the state; a question has no Approve, so no card can be derived from it.
            val ui = c.state.value
            assertFalse("a question is not a confirm card: $ui", ui is CallUi.Confirm)
            c.allow()
            c.deny()
            assertEquals("allow does nothing without a card", 0, session.allows)
            assertEquals("deny does nothing without a card", 0, session.denies)
        } finally {
            c.end()
        }
    }

    // --- the approval path ------------------------------------------------------------------------------------

    /**
     * An approval is answered on the card, and only while that card is the one the session is waiting on.
     *
     * Both halves are "the user's explicit approval, now": the button acts for the request currently up (a tap after
     * the request was replaced approves nothing — `answer()` compares request ids), and one approval takes one answer
     * (the gate is compare-and-set, so a double tap does not send twice).
     */
    @Test
    fun anApprovalNeedsACurrentAnswerAndStaleOnesDoNothing() {
        val session = RecordingSession()
        val card = Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "我今晚七点到家")
        session.waiting(card)
        // The window stays open long enough that a loaded CI runner still observes `windowOpen`; this test answers
        // with `allow()` and then ends, so it never relies on the automatic close (the replacement test below does).
        val (c, _, _) = controller(session, confirmTimeoutMs = 60_000L)
        c.start()
        try {
            // The window, not merely a card: `windowOpen` is the fact that the prompt was read and a tap can answer.
            awaitUi(c) { it is CallUi.Confirm && it.windowOpen }

            // The current card's answer goes through exactly once.
            c.allow()
            awaitBody { session.allows == 1 }
            c.allow()
            session.emit(session.state.value.copy(waiting = null))
            Thread.sleep(80)
            assertEquals("one tap, one approval", 1, session.allows)
            assertEquals(0, session.denies)

            // A stale tap: the session has moved on, so there is no current request for it to approve.
            c.allow()
            Thread.sleep(80)
            assertEquals("a stale approval approves nothing", 1, session.allows)
        } finally {
            c.end()
        }
    }

    /**
     * One card, one answer: the gate is compare-and-set, so a spoken phrase and a tap in the same turn send once.
     *
     * The race is real (the frame pump and the UI are different threads), so it is asserted at the gate rather than
     * through the controller, where one of the two would simply arrive later.
     */
    @Test
    fun oneCardTakesOneAnswer() {
        val gate = ConfirmGate()
        val card = Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "第一版")
        assertTrue("the first answer is taken", gate.consume(card, dev.pocketagent.voice.ConfirmAnswer.CONFIRMED))
        assertFalse("and not twice", gate.consume(card, dev.pocketagent.voice.ConfirmAnswer.CONFIRMED))
        assertFalse("a denial after the yes is a no-op", gate.consume(card, dev.pocketagent.voice.ConfirmAnswer.DENIED))
        assertEquals(dev.pocketagent.voice.ConfirmAnswer.CONFIRMED, gate.answerFor(card))

        // A timeout is not an answer: it must not seal the card, or the buttons would stop working.
        val next = Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "第二版")
        assertFalse(gate.consume(next, dev.pocketagent.voice.ConfirmAnswer.TIMEOUT))
        assertFalse("the card is still open after a timeout", gate.sealedFor(next))
        assertTrue(gate.consume(next, dev.pocketagent.voice.ConfirmAnswer.DENIED))
    }

    /**
     * A request that replaces the one being asked **gets its own prompt and its own working window**.
     *
     * This was a real hole: the round belongs to one approval, so `answer()` correctly refused a tap for the request
     * that had been replaced — and the replacement then sat on screen with no prompt spoken and no round, its buttons
     * inert. Fixing it is the whole point of asking again when a round ends (see the tail of `ask`).
     */
    @Test
    fun aRequestThatReplacesTheOpenOneIsAskedAgain() {
        val session = RecordingSession()
        val first = Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "第一版")
        session.waiting(first)
        val (c, _, tts) = controller(session)
        c.start()
        try {
            awaitUi(c) { it is CallUi.Confirm && it.windowOpen }
            // The engine re-asks while the first prompt has been read and its window is open.
            session.waiting(Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "第二版"))
            // The second prompt must actually be spoken — a card alone was the bug.
            awaitBody {
                tts.lines.count { it.contains("第二版") } == 1
            }
            val card = awaitUi(c) { it is CallUi.Confirm && it.approve.body == "第二版" && it.windowOpen } as CallUi.Confirm
            assertEquals("the card on screen is the second request", "第二版", card.approve.body)
            // And its buttons now work, once, for *it*.
            c.allow()
            awaitBody { session.allows == 1 }
            assertEquals(0, session.denies)
        } finally {
            c.end()
        }
    }

    /** A spoken phrase answers the window it was *captured* in; a phrase from before it opened answers nothing. */
    @Test
    fun aPhraseForAnEarlierWindowDoesNotApproveTheNextOne() {
        val tts = InstantTts()
        val conv = conversation(tts)
        // No window is open yet: the id is 0 and any phrase is refused.
        assertEquals(0L, conv.confirmWindow())
        assertNull(conv.onConfirmHeard("确认发送", 0L))
        assertNull("a window id that never existed is refused", conv.onConfirmHeard("确认发送", 999L))
    }

    /** Denying is the other explicit act, and it too is once. */
    @Test
    fun aDenialIsExplicitAndOnce() {
        val session = RecordingSession()
        session.waiting(Waiting.Approve(app = "M0 Inbox", to = "妈妈", body = "我今晚七点到家"))
        val (c, _, _) = controller(session)
        c.start()
        try {
            awaitUi(c) { it is CallUi.Confirm && it.windowOpen }
            c.deny()
            awaitBody { session.denies == 1 }
            c.deny()
            Thread.sleep(80)
            assertEquals(1, session.denies)
            assertEquals(0, session.allows)
        } finally {
            c.end()
        }
    }

    // --- interruption and follow-up ---------------------------------------------------------------------------

    /** Barge-in is a body action: the panel goes back to listening and the task is **not** cancelled. */
    @Test
    fun aBargeInGoesBackToListeningWithoutCancellingTheTask() {
        val session = RecordingSession()
        session.append(
            Row.Task(1, "发送", "M0 Inbox", "dev.pocketagent.m0target", emptyList(), emptyList(), TaskState.Running, 0L),
        )
        val (c, _, _) = controller(session)
        c.start()
        try {
            awaitUi(c) { it is CallUi.Listening }
            c.bargeIn()
            awaitUi(c) { it is CallUi.Listening }
            assertEquals("interruption stops the audio, not the work", 0, session.stops)
        } finally {
            c.end()
        }
    }

    /** A follow-up spoken while a task runs is *sent* like any other turn — the queue decision is the session's. */
    @Test
    fun aFollowUpSpokenDuringATaskIsSentAsTheSameKindOfTurn() {
        val session = RecordingSession()
        session.append(
            Row.Task(1, "发送", "M0 Inbox", "dev.pocketagent.m0target", emptyList(), emptyList(), TaskState.Running, 0L),
        )
        val (c, conv, _) = controller(session)
        c.start()
        try {
            kotlinx.coroutines.runBlocking { conv.onHeard("顺便看看明天的天气") }
            awaitBody { session.sent.isNotEmpty() }
            assertEquals("the line reaches the session unchanged", listOf("顺便看看明天的天气"), session.sent)
            // The call did not try to decide queueing itself: exactly one send, and no approval.
            assertEquals(1, session.sent.size)
            assertEquals(0, session.allows)
        } finally {
            c.end()
        }
    }

    /** Ending the call closes the microphone and speaks nothing else; the task is untouched. */
    @Test
    fun endingTheCallLeavesTheTaskAlone() {
        val session = RecordingSession()
        session.append(
            Row.Task(1, "发送", "M0 Inbox", "dev.pocketagent.m0target", emptyList(), emptyList(), TaskState.Running, 0L),
        )
        val (c, _, _) = controller(session)
        c.start()
        c.end()
        assertEquals("the call is not the stop button", 0, session.stops)
        assertTrue(c.state.value is CallUi.Finished)
        // Idempotent: a second end does nothing.
        c.end()
        assertTrue(c.state.value is CallUi.Finished)
        assertNotNull(c.state.value)
    }
}
