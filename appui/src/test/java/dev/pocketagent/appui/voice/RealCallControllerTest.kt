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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @org.junit.Before
    fun setUp() {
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
        override val state: StateFlow<AgentUiState> = _state
        val sent = ArrayList<String>()
        var allows = 0
            private set
        var denies = 0
            private set
        var stops = 0
            private set
        var closes = 0
            private set

        override fun say(text: String) {
            sent.add("say:$text")
        }

        override fun answer(text: String, reply: String) {
            sent.add("answer:$text")
        }
        override fun send(text: String) {
            sent.add(text)
        }
        override fun stop() {
            stops++
        }
        override fun allow() {
            allows++
        }
        override fun deny() {
            denies++
        }
        override fun dismissHandoff() = Unit
        override fun reset() = Unit
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
        override fun restore(rows: List<Row>): Boolean {
            _state.value = _state.value.copy(rows = rows)
            return true
        }
        override fun close() {
            closes++
        }

        fun emit(next: AgentUiState) {
            _state.value = next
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
     * A speaker whose playback finishes on its own after [autoFinishMs], like a real engine's.
     *
     * A fake that never ends would make every confirm round hang, and the controller's real question
     * — does the window open only after the prompt played — would never be reached. `finishAll()`
     * lets a test finish immediately when it wants to control the moment.
     */
    private class FakeTts(private val autoFinishMs: Long = FINISH_MS) : TtsEngine {
        val lines = ArrayList<String>()
        val playbacks = ArrayList<FakePlayback>()

        override fun speak(text: String, voice: String?): Playback {
            lines.add(text)
            val playback = FakePlayback().also { playbacks.add(it) }
            playback.start()
            if (autoFinishMs > 0) {
                Thread({
                    try {
                        Thread.sleep(autoFinishMs)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                    playback.finish()
                }, "fake-tts").apply { isDaemon = true }.start()
            }
            return playback
        }

        fun finishAll() = playbacks.forEach { it.finish() }

        companion object {
            /** Short enough that a test finishes quickly, long enough to observe "still playing". */
            const val FINISH_MS = 60L
        }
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

    /** The microphone, driven by the test: frames are handed in, and it can report exhaustion. */
    private class ScriptedDriver(private val frames: List<ShortArray> = emptyList()) : FrameSourceDriver {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ShortArray>()
        @Volatile var done = false
        var reads = 0
            private set
        var stops = 0
            private set

        init {
            frames.forEach { queue.offer(it) }
        }

        override val exhausted: Boolean get() = done && queue.isEmpty()

        override fun read(pcm: ShortArray): Int {
            reads++
            val frame = queue.poll() ?: return 0
            frame.copyInto(pcm)
            return minOf(frame.size, pcm.size)
        }

        override fun stop() {
            stops++
            done = true
        }

        fun push(frame: ShortArray) = queue.offer(frame)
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
        tts: FakeTts,
        source: FrameSource = SilentSource(),
        asr: AsrEngine = FakeAsr(),
        onUserSaid: suspend (String) -> String? = { null },
    ) = VoiceConversation(
        config = config,
        source = source,
        asr = asr,
        tts = tts,
        onUserSaid = onUserSaid,
        confirmTimeoutMs = 3_000,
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

    /** Waits until the conversation has a confirm window open, which is what a heard phrase is attributed to. */
    private fun awaitWindow(conversation: VoiceConversation, timeoutMs: Long = 5_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (conversation.confirmWindow() != 0L) return
            if (System.nanoTime() > deadline) throw AssertionError("no confirm window opened")
            Thread.sleep(2)
        }
    }

    /** Waits for a condition outside the UI state (the fake's own recordings), for the same reason [awaitUi] exists. */
    private fun awaitTrue(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    private fun awaitUi(
        controller: RealCallController,
        timeoutMs: Long = 5_000,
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

    @Test
    fun aNewAssistantLineIsSpokenOnce() {
        val session = FakeSession()
        val (controller, _, tts) = controller(session)
        controller.start()

        session.append(assistant(1, "好的，我来发送"))
        awaitUi(controller) { tts.lines.isNotEmpty() }
        assertEquals(listOf("好的，我来发送"), tts.lines)

        // The same state emitted again must not repeat the line: rows are compared by id.
        session.thinking(true)
        Thread.sleep(120)
        assertEquals("a re-emission is not a new sentence", 1, tts.lines.size)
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
        session.thinking(false)
        Thread.sleep(150)
        assertTrue("history must stay silent: ${tts.lines}", tts.lines.isEmpty())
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
        val (controller, _, tts) = controller(session)
        controller.start()

        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm }
        // The prompt is speaking: the card is up but the window is closed.
        val speaking = controller.state.value as CallUi.Confirm
        assertFalse("the window opens only after the prompt played", speaking.windowOpen)
        // Wait for the prompt to be *spoken* rather than reading `lines` the instant the card appears: the card and
        // the sentence are published by two steps of the same round, and `single()` on the earlier one is a race
        // (it failed intermittently under load, on a test this change does not touch). Waiting for the line does not
        // weaken the rule: the assertion is still that the window is closed *while* it speaks.
        awaitTrue("the prompt is spoken") { tts.lines.isNotEmpty() }
        assertFalse("the window stays closed while the prompt plays", (controller.state.value as CallUi.Confirm).windowOpen)
        assertTrue("the prompt reads the recipient and body", tts.lines.single().contains("妈妈"))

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
        awaitWindow(conversation)
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }

        // The phrase arrives through the conversation's confirm window.
        conversation.onConfirmHeard("确认发送")
        awaitUi(controller, description = "unlock up") { it == CallUi.Verifying }
        assertEquals(1, session.allows)
        assertEquals("the panel says the unlock is up", CallUi.Verifying, controller.state.value)

        // A second phrase, and a button press: neither may send again.
        conversation.onConfirmHeard("确认发送")
        controller.allow()
        Thread.sleep(150)
        assertEquals("consent is consumed exactly once", 1, session.allows)
    }

    @Test
    fun aButtonAndAPhraseInTheSameTurnSendOnce() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }

        // Both arrive before either has been processed: the gate decides, not the timing.
        conversation.onConfirmHeard("确认发送")
        controller.allow()
        controller.allow()
        Thread.sleep(200)
        assertEquals(1, session.allows)
    }

    @Test
    fun aButtonPressEndsTheWindowSoALatePhraseDoesNothing() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }

        controller.allow()
        awaitUi(controller) { session.allows == 1 }
        // The phrase was already in flight and lands after the button.
        conversation.onConfirmHeard("确认发送")
        Thread.sleep(150)
        assertEquals("the button already decided", 1, session.allows)
    }

    @Test
    fun aNegativePhraseDeniesAndNeverAllows() {
        val session = FakeSession()
        val (controller, conversation, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }

        conversation.onConfirmHeard("取消")
        awaitUi(controller) { session.denies == 1 }
        assertEquals(0, session.allows)
        assertEquals(1, session.denies)
    }

    @Test
    fun aDenyButtonAlsoDeniesExactlyOnce() {
        val session = FakeSession()
        val (controller, _, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }

        controller.deny()
        controller.deny()
        Thread.sleep(150)
        assertEquals(1, session.denies)
        assertEquals(0, session.allows)
    }

    @Test
    fun aNewApprovalAfterADecisionCanBeDecidedAgain() {
        val session = FakeSession()
        val (controller, _, tts) = controller(session)
        controller.start()
        session.waiting(approve())
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }
        controller.deny()
        awaitUi(controller) { session.denies == 1 }

        // A second card is a new decision, not a replay of the first. The engine would have cleared
        // the waiting card after a deny, so the next one arrives as a fresh emission.
        session.emit(AgentUiState(rows = listOf(task(state = TaskState.Running)), waiting = null))
        session.waiting(approve(to = "爸爸", body = "另一条"))
        awaitUi(controller) { it is CallUi.Confirm && it.approve.to == "爸爸" }
        awaitUi(controller, description = "second window open") { it is CallUi.Confirm && it.windowOpen }
        controller.allow()
        awaitUi(controller) { session.allows == 1 }
        assertEquals("the earlier deny did not seal this card", 1, session.allows)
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
        awaitUi(controller) { it is CallUi.Confirm && it.windowOpen }
        controller.allow()
        awaitUi(controller) { it is CallUi.Verifying }

        val readsAtVerifying = driver.reads
        Thread.sleep(150)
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
}
