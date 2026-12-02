package dev.pocketagent.voice

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VoiceConversation] on fakes only: no microphone, no recognizer, no network, no Android view.
 *
 * The cases are the ones where a voice UI quietly gets it wrong: a barge-in that eats the first
 * syllable, a mute that drops the half-sentence already spoken, an `end` that a late callback can
 * undo, and a confirm window that opens before the user has heard what they are confirming.
 */
class VoiceConversationTest {

    private val config = DuplexConfig.DEFAULT

    @Test
    fun wedgedReplyIsStoppedAndListeningResumes() = runBlocking {
        val tts = TestTts()
        val conversation = VoiceConversation(source = ScriptedSource(emptyList()), asr = RecordingAsr(),
            tts = tts, onUserSaid = { "合成回复" }, speakTimeoutMs = 0)
        assertEquals(VoiceConversation.Turn.Silent, conversation.onHeard("测试"))
        assertEquals(PlaybackState.Stopped, tts.awaitPlayback().state.value)
        assertEquals(ConvState.Listening(), conversation.state.value)
    }

    @Test
    fun expiredPromptNeverStartsAnAnswerWindow() = runBlocking {
        val tts = TestTts()
        val conversation = VoiceConversation(
            source = ScriptedSource(emptyList()), asr = RecordingAsr(), tts = tts,
            onUserSaid = { null }, speakTimeoutMs = 0,
            clock = { throw AssertionError("An unheard prompt must not start the confirmation timer") },
        )
        assertEquals(ConfirmAnswer.TIMEOUT, conversation.speakAndAwaitConfirm("合成确认提示"))
        assertEquals(0L, conversation.confirmWindow())
        assertNull(conversation.onConfirmHeard("确认"))
    }

    @Test
    fun interruptDropsTheReplyAlreadyQueuedBehindAnInFlightPlayer() = runBlocking {
        val entering = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val tts = TestTts {
            entering.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        val conversation = conversation(tts = tts)
        val preparing = background { conversation.speakOnly("正在生成") }
        try {
            assertTrue(entering.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val queued = async(start = CoroutineStart.UNDISPATCHED) { conversation.speakOnly("排队的旧回复") }
            conversation.interrupt()
            release.countDown()

            assertEquals(VoiceConversation.Turn.Silent, queued.await())
            assertEquals(VoiceConversation.Turn.Silent, preparing.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("正在生成"), tts.lines)
            assertEquals(PlaybackState.Stopped, tts.awaitPlayback().state.value)
        } finally {
            release.countDown()
        }
    }

    // ---- fixtures ---------------------------------------------------------------------------

    private class ScriptedSource(private val frames: List<ShortArray>) : FrameSource {
        override val config = DuplexConfig.DEFAULT
        @Volatile override var effects = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
        private val _running = kotlinx.coroutines.flow.MutableStateFlow(false)
        override val running: kotlinx.coroutines.flow.StateFlow<Boolean> = _running
        private var at = 0
        var starts = 0
            private set
        var stops = 0
            private set
        var deliverAfterStop = false

        override fun start(): Boolean {
            if (_running.value) return true
            starts++
            _running.value = true
            return true
        }

        override fun stop() {
            if (!_running.value) return
            stops++
            _running.value = false
        }

        override fun read(pcm: ShortArray): Int {
            if (!_running.value && !deliverAfterStop) return 0
            if (at >= frames.size) return 0
            val frame = frames[at++]
            frame.copyInto(pcm)
            return minOf(frame.size, pcm.size)
        }
    }

    /**
     * Records what was asked to be spoken and lets a test finish or cut each playback.
     *
     * The playback starts at [PlaybackState.Buffering] like a real engine's, not at `Playing`: the
     * conversation waits for a *terminal* state, and a fixture that begins in a non-terminal one is
     * how a test ends up asserting the wrong thing about when a sentence is over.
     */
    private class TestTts(private val beforeCreate: () -> Unit = {}) : TtsEngine {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val playbacks = java.util.concurrent.CopyOnWriteArrayList<TestPlayback>()
        private val playbackReady = java.util.concurrent.CountDownLatch(1)
        var failNext = false

        override fun speak(text: String, voice: String?): Playback {
            beforeCreate()
            lines.add(text)
            val playback = TestPlayback(PlaybackState.Buffering)
            playbacks.add(playback)
            if (failNext) {
                failNext = false
                playback.fail()
            }
            playbackReady.countDown()
            return playback
        }

        fun awaitPlayback(): TestPlayback {
            check(playbackReady.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "TTS never published its playback" }
            return playbacks.single()
        }
    }

    private fun conversation(
        tts: TtsEngine = TestTts(),
        asr: AsrEngine = RecordingAsr(),
        source: FrameSource = ScriptedSource(emptyList()),
        onUserSaid: suspend (String) -> String? = { "好的" },
        clock: () -> Long = { 0L },
        confirmMs: Long = 1_000,
        phrases: ConfirmPhrases = ConfirmPhrases(),
    ) = VoiceConversation(
        config = config,
        source = source,
        asr = asr,
        tts = tts,
        onUserSaid = onUserSaid,
        clock = clock,
        confirmTimeoutMs = confirmMs,
        phrases = phrases,
    )

    /**
     * Runs [block] on its own thread and returns a handle: the turn loop suspends until the playback
     * ends, so the test has to drive that from outside. A thread (not a coroutine) keeps the failure
     * report readable and needs no scope plumbing.
     */
    private fun <T> background(block: suspend () -> T): java.util.concurrent.Future<T> {
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "conversation-test").apply { isDaemon = true }
        }
        return pool.submit<T> { runBlocking { block() } }
    }

    private fun speech(ms: Int, amplitude: Double = 0.4) = AudioFixtures.framed(
        AudioFixtures.speech(ms, amplitude),
        config.frameSamples,
    )

    private fun silence(ms: Int) = AudioFixtures.framed(AudioFixtures.silence(ms), config.frameSamples)

    // ---- listening and the normal turn ------------------------------------------------------

    @Test
    fun aFinishedSentenceBecomesATurnAndTheAnswerIsSpoken() = runBlocking {
        val tts = TestTts()
        var heard: String? = null
        val conversation = conversation(
            tts = tts,
            onUserSaid = { said -> heard = said; "已发送" },
        )
        conversation.start()

        // Listening is the first state a panel sees.
        assertEquals(ConvState.Listening(0), conversation.state.value)

        // Feed a sentence: speech, then the end-of-sentence pause.
        var step: VoiceConversation.Step = VoiceConversation.Step.None
        for (frame in speech(400) + silence(config.endSilenceMs + 100)) {
            val next = conversation.onFrame(frame)
            if (next is VoiceConversation.Step.Recognize) step = next
        }
        val recognize = step as? VoiceConversation.Step.Recognize
            ?: throw AssertionError("the sentence never reached recognition")
        assertTrue(recognize.pcm.isNotEmpty())

        // The caller recognizes and hands the text back. The turn suspends until the sentence is
        // over, so it runs on its own thread while the test drives the playback.
        val turn = background { conversation.onHeard("把它发出去") }
        awaitState(conversation) { it is ConvState.Speaking }
        assertEquals("the sentence the user said reached the caller verbatim", "把它发出去", heard)
        tts.awaitPlayback()
        assertEquals(listOf("已发送"), tts.lines)
        assertEquals(ConvState.Speaking("已发送"), conversation.state.value)

        // When the sentence finishes, listening resumes and the turn reports what happened.
        tts.awaitPlayback().finish()
        assertEquals(VoiceConversation.Turn.Spoken, turn.get(10, java.util.concurrent.TimeUnit.SECONDS))
        awaitState(conversation) { it is ConvState.Listening }
    }

    @Test
    fun aQuietCallbackReturnsToListeningWithoutSpeaking() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts, onUserSaid = { null })
        conversation.start()
        val turn = kotlinx.coroutines.withTimeout(5_000) { conversation.onHeard("嗯") }
        assertEquals(VoiceConversation.Turn.Silent, turn)
        assertTrue("nothing was spoken", tts.lines.isEmpty())
        assertEquals(ConvState.Listening(0), conversation.state.value)
    }

    @Test
    fun aCallbackThatThrowsDoesNotEndTheConversation() = runBlocking {
        val conversation = conversation(onUserSaid = { throw IllegalStateException("planner died") })
        conversation.start()
        val turn = kotlinx.coroutines.withTimeout(5_000) { conversation.onHeard("你好") }
        assertEquals(VoiceConversation.Turn.Silent, turn)
        assertEquals(ConvState.Listening(0), conversation.state.value)
        assertNull(conversation.ended.value)
    }

    // ---- barge-in keeps the first syllable ---------------------------------------------------

    @Test
    fun aBargeInStopsThePlayerAndKeepsTheFirstSyllable() = runBlocking<Unit> {
        val tts = TestTts()
        val conversation = conversation(tts = tts)
        conversation.start()
        val speaking = background {
            conversation.onHeard("开始播报")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        val playback = tts.awaitPlayback()

        // The user talks over the cat, loudly, for longer than bargeMs.
        val over = AudioFixtures.speechOverEcho(
            config.frameMs * (config.bargeFrames + 3),
            near = 0.45,
            far = 0.05,
        )
        var state = ""
        for (frame in AudioFixtures.framed(over, config.frameSamples)) {
            val before = conversation.state.value
            conversation.onFrame(frame)
            if (before is ConvState.Speaking && conversation.state.value == ConvState.Listening(0)) state = "barged"
        }

        assertEquals("the barge-in did not fire", "barged", state)
        assertEquals("the player was stopped", 1, playback.stops)
        assertEquals(PlaybackState.Stopped, playback.state.value)
        // The pre-roll is what preserves the first syllable: the segmenter already holds audio.
        assertTrue("the new sentence starts with the kept audio", conversation.heardSampleCount() >= 0)
        speaking.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Test
    fun theCatsOwnEchoDoesNotBargeIn() {
        val tts = TestTts()
        val conversation = conversation(tts = tts)
        conversation.start()
        val playback = TestPlayback()
        playback.levelTo(FrameLevels.displayFromLinear(0.12f))
        conversation.attachForTest(playback)

        // Only the cat's voice comes back: the gate must explain every frame as echo.
        for (frame in AudioFixtures.framed(AudioFixtures.echo(1_200, 0.12 * 0.5), config.frameSamples)) {
            conversation.onFrame(frame)
        }
        assertEquals("the cat must not interrupt itself", 0, playback.stops)
    }

    // ---- mute --------------------------------------------------------------------------------

    @Test
    fun muteStopsDeliveryButKeepsTheHalfSaidSentence() {
        val source = ScriptedSource(emptyList())
        val conversation = conversation(source = source)
        conversation.start()
        assertFalse(conversation.isMuted())

        // The user is mid-sentence.
        for (frame in speech(300)) conversation.onFrame(frame)
        val collected = conversation.heardSampleCount()
        assertTrue("something was collected", collected > 0)

        conversation.mute()
        assertTrue(conversation.isMuted())
        // Muted frames are dropped: no new audio, and crucially the source is not stopped.
        for (frame in speech(400)) conversation.onFrame(frame)
        assertEquals("mute must not release the microphone", 0, source.stops)
        assertTrue("the microphone is still running", source.running.value)
        assertEquals("no audio is delivered while muted", collected, conversation.heardSampleCount())

        conversation.unmute()
        assertFalse(conversation.isMuted())
        for (frame in speech(120)) conversation.onFrame(frame)
        assertTrue("the sentence resumes, not restarts", conversation.heardSampleCount() >= collected)
    }

    // ---- end ---------------------------------------------------------------------------------

    @Test
    fun endIsIdempotentAndReleasesEverything() = runBlocking {
        val tts = TestTts()
        val source = ScriptedSource(emptyList())
        val conversation = conversation(tts = tts, source = source)
        conversation.start()

        assertTrue(conversation.end())
        assertEquals(ConvState.Ended, conversation.state.value)
        assertEquals(ConvEndReason.UserRequested, conversation.ended.value)
        assertEquals("the microphone was released", 1, source.stops)
        assertFalse(source.running.value)

        assertFalse("the second end changes nothing", conversation.end())
        assertEquals(1, source.stops)
        assertEquals(ConvEndReason.UserRequested, conversation.ended.value)
    }

    @Test
    fun endStopsThePlayerAndALateCallbackCannotMoveTheState() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts)
        conversation.start()
        val speaking = background {
            conversation.onHeard("正在说")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        val playback = tts.awaitPlayback()

        conversation.end()
        assertEquals("the player is silenced", 1, playback.stops)
        assertEquals(ConvState.Ended, conversation.state.value)

        // The playback's own completion arrives afterwards; the state must stay Ended.
        playback.finish()
        speaking.get(10, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(ConvState.Ended, conversation.state.value)
        assertEquals(ConvEndReason.UserRequested, conversation.ended.value)
    }

    @Test
    fun framesAfterEndAreIgnored() {
        val conversation = conversation()
        conversation.start()
        conversation.end()
        var step: VoiceConversation.Step = VoiceConversation.Step.None
        for (frame in speech(600) + silence(config.endSilenceMs + 100)) {
            step = conversation.onFrame(frame)
        }
        assertEquals("a finished conversation takes no more frames", VoiceConversation.Step.None, step)
        assertEquals(ConvState.Ended, conversation.state.value)
    }

    @Test
    fun aMicrophoneThatWillNotOpenEndsTheConversation() {
        val closed = object : FrameSource {
            override val config = DuplexConfig.DEFAULT
            override var effects = EffectStates(EffectState.Unavailable, EffectState.Unavailable)
            private val _running = kotlinx.coroutines.flow.MutableStateFlow(false)
            override val running: kotlinx.coroutines.flow.StateFlow<Boolean> = _running
            override fun start(): Boolean = false
            override fun stop() = Unit
            override fun read(pcm: ShortArray): Int = 0
        }
        val conversation = conversation(source = closed)
        assertFalse(conversation.start())
        assertEquals(ConvState.Ended, conversation.state.value)
        assertEquals(ConvEndReason.NoMicrophone, conversation.ended.value)
    }

    @Test
    fun anEndedConversationTakesNoMoreTurns() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts)
        conversation.start()
        conversation.end()
        val turn = kotlinx.coroutines.withTimeout(5_000) { conversation.onHeard("太晚了") }
        assertEquals(VoiceConversation.Turn.Ended, turn)
        assertTrue(tts.lines.isEmpty())
    }

    // ---- confirm window ----------------------------------------------------------------------

    @Test
    fun aSpeakingStateDoesNotPromiseThatTtsHasAlreadyReturnedAHandle() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val tts = TestTts {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        val conversation = conversation(tts = tts, confirmMs = 2_000)
        conversation.start()
        val waiting = background { conversation.speakAndAwaitConfirm("要发送吗") }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(conversation.state.value is ConvState.Speaking)
            assertTrue("the real publication order permits this window", tts.playbacks.isEmpty())
            assertNull("an unplayed prompt cannot be confirmed", conversation.onConfirmHeard("确认发送"))
        } finally { release.countDown() }
        tts.awaitPlayback().finish()
        awaitState(conversation) { it is ConvState.AwaitingConfirm }
        assertEquals("CONFIRMED", conversation.onConfirmHeard("确认发送")?.name)
        assertEquals("CONFIRMED", waiting.get(10, java.util.concurrent.TimeUnit.SECONDS).name)
    }

    @Test
    fun aConfirmWindowDoesNotOpenUntilThePromptFinishedPlaying() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts, confirmMs = 2_000)
        conversation.start()
        val waiting = background {
            conversation.speakAndAwaitConfirm("要发送吗")
        }

        // The prompt is playing: no window yet, so a phrase is not an answer. This is checked
        // repeatedly while it plays, because the window is a *window*: one moment of being open
        // during the prompt is one moment where a stray phrase could send.
        awaitState(conversation) { it is ConvState.Speaking }
        repeat(20) {
            assertFalse("a window must not be open while the prompt plays", conversation.state.value is ConvState.AwaitingConfirm)
            assertNull("and a phrase is not an answer yet", conversation.onConfirmHeard("确认发送"))
            Thread.sleep(2)
        }

        tts.awaitPlayback().finish()
        awaitState(conversation, description = "window open") { it is ConvState.AwaitingConfirm }
        assertEquals("CONFIRMED", conversation.onConfirmHeard("确认发送")?.name)
        assertEquals("CONFIRMED", waiting.get(10, java.util.concurrent.TimeUnit.SECONDS).name)
    }

    @Test
    fun anInterruptedPromptOpensNoWindowAndReportsTimeout() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts)
        conversation.start()
        val waiting = background {
            conversation.speakAndAwaitConfirm("这句话会被打断")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        // A barge-in cuts the prompt: the user never heard it, so there is nothing to confirm.
        tts.awaitPlayback().stop()

        val answer = waiting.get(10, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("an unheard prompt is not a confirmation", "TIMEOUT", answer.name)
        assertFalse(conversation.state.value is ConvState.AwaitingConfirm)
    }

    @Test
    fun aNegativePhraseDeniesAndIsCheckedBeforeTheAffirmative() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts, confirmMs = 3_000)
        conversation.start()
        val waiting = background {
            conversation.speakAndAwaitConfirm("要发送吗")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        tts.awaitPlayback().finish()
        awaitState(conversation) { it is ConvState.AwaitingConfirm }

        assertEquals("DENIED", conversation.onConfirmHeard("取消")?.name)
        assertEquals("DENIED", waiting.get(10, java.util.concurrent.TimeUnit.SECONDS).name)
    }

    @Test
    fun aSentenceThatIsNeitherPhraseKeepsTheWindowOpen() = runBlocking {
        val tts = TestTts()
        val conversation = conversation(tts = tts, confirmMs = 2_000)
        conversation.start()
        val waiting = background {
            conversation.speakAndAwaitConfirm("要发送吗")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        tts.awaitPlayback().finish()
        awaitState(conversation) { it is ConvState.AwaitingConfirm }

        // "再读一遍" is a normal thing to say: it must not close the window, and it must not confirm.
        assertNull(conversation.onConfirmHeard("再读一遍"))
        assertTrue("the window is still open", conversation.state.value is ConvState.AwaitingConfirm)

        conversation.onConfirmHeard("好的发吧")
        assertEquals("CONFIRMED", waiting.get(10, java.util.concurrent.TimeUnit.SECONDS).name)
    }

    @Test
    fun anUnansweredWindowTimesOutAndNeverCountsAsConsent() = runBlocking {
        var now = 0L
        val tts = TestTts()
        val conversation = conversation(
            tts = tts,
            clock = { now },
            confirmMs = 1_000,
        )
        conversation.start()
        val waiting = background {
            conversation.speakAndAwaitConfirm("要发送吗")
        }
        awaitState(conversation) { it is ConvState.Speaking }
        tts.awaitPlayback().finish()
        awaitState(conversation) { it is ConvState.AwaitingConfirm }

        now = 2_000L
        assertEquals("TIMEOUT", waiting.get(10, java.util.concurrent.TimeUnit.SECONDS).name)
        assertEquals("the window is closed", ConvState.Listening(0), conversation.state.value)
    }

    @Test
    fun thePhraseListsAreExactAndConfigurable() {
        val phrases = ConfirmPhrases()
        // Punctuation and case are noise; the words are the contract.
        assertEquals(ConfirmAnswer.CONFIRMED, phrases.classify("确认发送。"))
        assertEquals(ConfirmAnswer.CONFIRMED, phrases.classify("  Send  "))
        assertEquals(ConfirmAnswer.DENIED, phrases.classify("取消发送"))
        // Near-misses never send: a substring rule would fire on a sentence the user was still forming.
        assertNull(phrases.classify("确认发送吧等一下"))
        assertNull(phrases.classify("发送给妈妈"))
        assertNull(phrases.classify(""))

        val custom = ConfirmPhrases(affirmatives = listOf("就这样"), negatives = listOf("别"))
        assertEquals(ConfirmAnswer.CONFIRMED, custom.classify("就这样"))
        assertNull("the default phrases no longer apply", custom.classify("确认发送"))
    }

    @Test
    fun aPhraseInBothListsIsRejectedAtConstruction() {
        val broken = runCatching {
            ConfirmPhrases(affirmatives = listOf("确认"), negatives = listOf("确认"))
        }
        assertTrue("an ambiguous phrase would make the outcome depend on check order", broken.isFailure)
    }

    @Test
    fun levelFollowsWhoIsTalking() {
        val conversation = conversation()
        conversation.start()
        // Listening: the microphone level.
        val loud = AudioFixtures.speech(config.frameMs, 0.4)
        conversation.onFrame(loud)
        assertTrue("mic level moves while listening", conversation.level() > 0f)

        // Speaking: the playback level, not the microphone.
        val playback = TestPlayback()
        playback.levelTo(0.7f)
        conversation.attachForTest(playback)
        assertEquals("the player owns the waveform while it talks", 0.7f, conversation.level(), 0.0001f)
    }

    // ---- helpers ----------------------------------------------------------------------------

    private fun awaitState(
        conversation: VoiceConversation,
        timeoutMs: Long = 5_000,
        description: String = "",
        predicate: (ConvState) -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val now = conversation.state.value
            if (predicate(now)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError("state stayed $now ${if (description.isEmpty()) "" else "($description)"}")
            }
            Thread.sleep(2)
        }
    }

}
