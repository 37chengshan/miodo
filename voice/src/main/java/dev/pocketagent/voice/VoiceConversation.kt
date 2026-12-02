package dev.pocketagent.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * The confirmation gate: phrases the user may say to accept or refuse an action the cat just read out.
 *
 * Exact-phrase matching, deliberately. A confirm window is the one place where a near-miss costs more
 * than a retry: "确认发送吧等一下" must not send, and a substring rule ("contains 确认") sends on the
 * tail of a sentence the user was still thinking about. The lists are configurable because the demo's
 * wording will move; the *shape* (exact match against a short whitelist, negatives checked first) is
 * the part that must not.
 */
data class ConfirmPhrases(
    val affirmatives: List<String> = DEFAULT_AFFIRMATIVES,
    val negatives: List<String> = DEFAULT_NEGATIVES,
) {
    init {
        require(affirmatives.isNotEmpty()) { "a confirm window with nothing to accept is not usable" }
        require(negatives.isNotEmpty()) { "the negative list may not be empty: 'no' must always win" }
        // A phrase in both lists would make the outcome depend on check order rather than on the user.
        val overlap = affirmatives.map { normalize(it) }.toSet().intersect(negatives.map { normalize(it) }.toSet())
        require(overlap.isEmpty()) { "a phrase cannot be both an accept and a refusal: $overlap" }
    }

    /** What [heard] means, or null when it is neither. Negatives are checked first, by construction. */
    fun classify(heard: String): ConfirmAnswer? {
        val text = normalize(heard)
        if (text.isEmpty()) return null
        if (negatives.any { normalize(it) == text }) return ConfirmAnswer.DENIED
        if (affirmatives.any { normalize(it) == text }) return ConfirmAnswer.CONFIRMED
        return null
    }

    /**
     * Case, surrounding punctuation and whitespace are noise from a recognizer; the words are not.
     * Chinese punctuation is stripped the same way so 「确认发送。」 matches 「确认发送」.
     */
    private fun normalize(raw: String): String =
        raw.trim().lowercase().trim { it.isWhitespace() || it in TRIMMED_PUNCTUATION }

    private companion object {
        const val TRIMMED_PUNCTUATION = "。．.！!？?，,、；;：: \"'「」『』"

        val DEFAULT_AFFIRMATIVES = listOf(
            "确认发送",
            "确认",
            "发送",
            "好的发吧",
            "好发送",
            "发吧",
            "yes",
            "send",
            "confirm",
        )

        val DEFAULT_NEGATIVES = listOf(
            "不要发送",
            "别发送",
            "不发送",
            "取消",
            "取消发送",
            "算了",
            "不用了",
            "no",
            "cancel",
            "stop",
        )
    }
}

/** The three ways a confirmation window closes. */
enum class ConfirmAnswer {
    CONFIRMED,
    DENIED,

    /** Nobody said a usable phrase in time. Never treated as consent. */
    TIMEOUT,
}

/**
 * The conversation state machine the panel mirrors. One sealed type, so "which of these can a UI
 * possibly be in" is answerable from the type alone.
 */
sealed interface ConvState {
    /** Listening, with whatever the user has said so far (empty before they start). */
    data class Listening(val heard: Int = 0) : ConvState

    /** A finished sentence is being transcribed. */
    data object Recognizing : ConvState

    /** Waiting for [onUserSaid] to decide what to answer ("thinking"). */
    data object Thinking : ConvState

    /** The cat is talking. [text] is what it is saying, for the caption. */
    data class Speaking(val line: String) : ConvState

    /**
     * A confirm window is open: the prompt finished and only short phrases are accepted.
     *
     * [id] is what makes the window a *window* rather than a mode. An utterance captured while this
     * one was open carries its id, and a result can only answer the window it was captured in — a
     * phrase spoken before it opened, or after it closed, approves nothing.
     */
    data class AwaitingConfirm(val prompt: String, val id: Long = 0L) : ConvState

    /** The user ended the conversation. Terminal; nothing arrives after it. */
    data object Ended : ConvState
}

/** Why the conversation ended, so the UI can say something true about the last turn. */
enum class ConvEndReason {
    /** The user asked to stop. */
    UserRequested,

    /** The microphone could not be opened. */
    NoMicrophone,

    /** The recognizer or the speaker reported an unrecoverable failure. */
    Failed,
}

/**
 * The voice conversation, as an engine: frames in, states out, no UI, no Android view, no network.
 *
 * ```
 *   Listening ──utterance──▶ Recognizing ──text──▶ Thinking ──line──▶ Speaking
 *        ▲                                                            │
 *        │                       ┌──────────── barge-in ──────────────┤
 *        └───────────────────────┘ (pre-roll becomes the new sentence)│
 *        └────────────────── spoken sentence finished ────────────────┘
 * ```
 *
 * The rules that make it a conversation rather than a pipeline:
 * - **A barge-in keeps the first syllable.** The [DuplexSession] pre-roll becomes the head of the
 *   user's next utterance, and the player is stopped before the next frame is read.
 * - **Mute stops delivery, not the microphone.** A half-said sentence stays collected; unmuting
 *   resumes it. Releasing the source would end the turn and lose the words already spoken.
 * - **End is final and idempotent.** Everything is released, in-flight recognition is cancelled, and
 *   no callback arriving afterwards can move the state off [ConvState.Ended].
 * - **A confirm window opens only after the prompt finished playing.** An interrupted prompt re-opens
 *   nothing: the user must hear the whole sentence before a phrase can send anything.
 */
class VoiceConversation(
    /** The frame geometry and thresholds; exposed because the caller builds the frame buffer. */
    val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val source: FrameSource,
    private val asr: AsrEngine,
    private val tts: TtsEngine,
    private val vad: Vad = EnergyVad(),
    private val phrases: ConfirmPhrases = ConfirmPhrases(),
    /** Answers the user's sentence: the line to speak, or null to stay quiet. */
    private val onUserSaid: suspend (String) -> String?,
    /** How long a confirm window stays open. Zero means "until the next utterance". */
    private val confirmTimeoutMs: Long = DEFAULT_CONFIRM_MS,
    /** Injected so a test can expire a window without sleeping for real. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** A playback that never finishes must not hold the conversation forever. */
    private val speakTimeoutMs: Long = DEFAULT_SPEAK_MS,
) {

    /** One consumer, filled by [onConfirmHeard]; a window is opened only after its prompt finished. */
    private val answers = java.util.concurrent.LinkedBlockingQueue<ConfirmAnswer>()

    /** The identity of the window currently able to accept a phrase; 0 means none. */
    @Volatile private var openWindowId = 0L
    private val windowIds = java.util.concurrent.atomic.AtomicLong(0)

    private val _state = MutableStateFlow<ConvState>(ConvState.Listening())
    val state: StateFlow<ConvState> = _state.asStateFlow()

    private val _ended = MutableStateFlow<ConvEndReason?>(null)

    /** Non-null once the conversation is over, and then forever. */
    val ended: StateFlow<ConvEndReason?> = _ended.asStateFlow()

    private val session = DuplexSession(config, vad)
    private val utterances = Utterances(asr, config)

    private val lock = Any()
    private var muted = false
    private var speaking: Playback? = null
    private var listeningLevel = 0f

    /** One reply in flight: [done] completes once that reply's player and session state are released. */
    private class ReplyAttempt(val done: CompletableDeferred<Unit>)

    /**
     * Replies that have not finished cleaning up yet — the one speaking, plus any newer reply still waiting.
     *
     * Mika 291cdda9: a reply that has been interrupted is still cleaning up (silencing its player and handing
     * the session's echo tail back) when the next line is already ready. Without this barrier the two play over
     * each other, and the older reply's tail detaches the playback the newer one has just attached. So a reply
     * first stops the one on the speaker, then waits for every earlier attempt's cleanup, and only then speaks.
     * A waiter that dies while waiting keeps its marker until its own `finally`, so the attempt behind it still
     * waits for the attempt in front.
     */
    private val replyLock = Any()
    private val replies = LinkedHashSet<ReplyAttempt>()

    /**
     * Bumped by every engine-level [interrupt]. A [speakNow] that started before the interrupt belongs to a
     * sentence the owner already stopped: it must not attach its player, and a player that appears after the
     * interrupt is stopped immediately rather than allowed to talk over the listening state.
     */
    private val interruptGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Samples collected in the sentence being listened to, for a live "we hear you" bar. */
    fun heardSampleCount(): Int = session.liveSamples()

    /** Non-destructive PCM snapshot of the active utterance for live streaming partial recognition. */
    fun liveSnapshot(maxSamples: Int = Int.MAX_VALUE): ShortArray = synchronized(lock) {
        if (_ended.value != null || muted) ShortArray(0) else session.liveSnapshot(maxSamples)
    }

    /**
     * Makes [playback] the sentence being spoken without going through a turn.
     *
     * The panel needs this when it resumes a conversation whose sentence was already playing, and a
     * test needs it to drive barge-in against a specific level. It is not a shortcut around the turn
     * loop: the state is left to the caller.
     */
    fun attachForTest(playback: Playback) {
        synchronized(lock) { speaking = playback }
        session.attach(playback)
        _state.value = ConvState.Speaking("")
    }

    /** The level the panel should draw right now: the microphone while listening, the player while speaking. */
    fun level(): Float = when (val current = _state.value) {
        is ConvState.Speaking -> speaking?.level?.value ?: 0f
        else -> listeningLevel
    }

    fun isMuted(): Boolean = synchronized(lock) { muted }

    /** Starts capturing. False when the microphone could not be opened (state becomes Ended). */
    fun start(): Boolean {
        if (_ended.value != null) return false
        if (!source.start()) {
            finish(ConvEndReason.NoMicrophone)
            return false
        }
        session.observeEffects(source)
        return true
    }

    /**
     * Handles one microphone frame; returns at most one thing the caller must do. The frame is dropped
     * while muted, which is the whole point of mute: the microphone stays open, delivery stops.
     */
    fun onFrame(pcm: ShortArray, count: Int = pcm.size): Step {
        if (_ended.value != null) return Step.None
        if (isMuted()) return Step.None
        listeningLevel = FrameLevels.display(pcm, count)

        val event = session.onFrame(pcm, count)
        return when (event) {
            is DuplexSession.Event.BargeIn -> bargeIn(event.playback)
            is DuplexSession.Event.UtteranceReady -> recognize(event)
            is DuplexSession.Event.BargeInAndUtterance -> {
                // Both on one frame: the sentence is finished *and* the cat is still talking.
                bargeIn(event.playback)
                recognize(event.pcm, event.truncated)
            }
            DuplexSession.Event.None -> Step.None
        }
    }

    /** What the caller has to do because of one frame. */
    sealed interface Step {
        data object None : Step

        /** Transcribe [pcm] with [asr] and feed the text back through [onHeard]. */
        data class Recognize(val pcm: ShortArray, val truncated: Boolean) : Step

    }

    // ---- the turn loop ------------------------------------------------------------------------

    /**
     * The user's recognized sentence. Runs the turn: answer, speak it, then listen again.
     *
     * [hearing] is the raw utterance (for tests and for a caller that recognized it itself).
     */
    suspend fun onHeard(heard: String, truncated: Boolean = false): Turn {
        if (_ended.value != null) return Turn.Ended
        // A sentence arriving while a window is open is an answer to it, not a new request: the user
        // is replying to the cat, and treating it as a fresh turn would re-speak the prompt forever.
        if (_state.value is ConvState.AwaitingConfirm) {
            onConfirmHeard(heard)?.let { return if (it == ConfirmAnswer.CONFIRMED) Turn.Spoken else Turn.Silent }
        }

        _state.value = ConvState.Thinking
        val line = try {
            onUserSaid(heard.trim())
        } catch (e: Exception) {
            // A callback that throws is a bug in the caller, not a reason to lose the conversation.
            null
        }
        if (_ended.value != null) return Turn.Ended
        if (line.isNullOrBlank()) {
            backToListening()
            return Turn.Silent
        }
        return speak(line)
    }

    /**
     * Confirms [prompt] with the user: speak the whole sentence, then accept only the phrase lists.
     *
     * The order is the safety property. An interrupted prompt opens **no** window — the user did not
     * hear what they were agreeing to — and the caller is expected to speak it again; that is why this
     * returns `TIMEOUT` rather than `DENIED` when the playback was cut.
     */
    suspend fun speakAndAwaitConfirm(prompt: String): ConfirmAnswer {
        if (_ended.value != null) return ConfirmAnswer.TIMEOUT
        val spoken = speak(prompt)
        if (spoken != Turn.Spoken) return ConfirmAnswer.TIMEOUT
        if (_ended.value != null) return ConfirmAnswer.TIMEOUT
        answers.clear()
        // The id is published before the state: a phrase that arrives between the two must still be
        // attributable to this window rather than to the previous one.
        val id = windowIds.incrementAndGet()
        openWindowId = id
        _state.value = ConvState.AwaitingConfirm(prompt, id)
        return awaitConfirm()
    }

    /** Waits for a phrase or the timeout; a timeout is not consent and closes the window. */
    private suspend fun awaitConfirm(): ConfirmAnswer {
        val deadline = clock() + confirmTimeoutMs
        while (true) {
            if (_ended.value != null) return ConfirmAnswer.TIMEOUT
            val answer = answers.poll(POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (answer != null) return answer
            if (confirmTimeoutMs > 0 && clock() >= deadline) {
                synchronized(lock) {
                    if (_state.value is ConvState.AwaitingConfirm) _state.value = ConvState.Listening()
                    openWindowId = 0L
                }
                return ConfirmAnswer.TIMEOUT
            }
        }
    }

    /** What a turn produced, distinct from the state (which a UI watches). */
    enum class Turn { Spoken, Silent, Ended }

    /**
     * Speaks [line] without running a turn.
     *
     * A line the *session* produced (an assistant row, a task result) is not an answer to something
     * the user just said, so routing it through [onHeard] would ask `onUserSaid` to respond to the
     * cat's own words. This is the one entry point for "say this now": it speaks, then returns to
     * listening, and it is a no-op once the conversation ended.
     */
    suspend fun speakOnly(line: String): Turn {
        if (_ended.value != null) return Turn.Ended
        if (line.isBlank()) return Turn.Silent
        return speak(line)
    }

    // ---- confirm window -----------------------------------------------------------------------

    /**
     * What the user said while a confirm window was open. Returns the answer when it was one of the
     * configured phrases, null when the window is closed or the sentence was neither — an
     * unrecognized sentence never closes a window, because "再说一遍" is a normal thing to say.
     */
    fun onConfirmHeard(heard: String): ConfirmAnswer? = onConfirmHeard(heard, openWindowId)

    /**
     * A recognized phrase, attributed to the window it was *captured* in.
     *
     * [windowId] is the id the frame pipeline saw when the audio was recorded — not necessarily the
     * one open now. That is the whole point: a sentence spoken before the window opened must not
     * approve what the cat said afterwards, and a sentence captured inside it must still count even
     * though recognizing it moved the state to [ConvState.Recognizing].
     */
    fun onConfirmHeard(heard: String, windowId: Long): ConfirmAnswer? {
        // The window is a fact about *this* field, not about the state: recognizing a phrase sets
        // Recognizing, and reading the state here would silently drop every in-window answer.
        if (windowId == 0L || windowId != openWindowId) return null
        val answer = phrases.classify(heard) ?: return null
        synchronized(lock) {
            if (windowId != openWindowId) return null
            openWindowId = 0L
            _state.value = ConvState.Listening()
        }
        answers.offer(answer)
        return answer
    }

    /** The id of the window open right now, for the frame pipeline to stamp onto its audio. */
    fun confirmWindow(): Long = openWindowId

    /**
     * Closes an open window without an answer.
     *
     * Mute calls this: the panel would otherwise keep asking the user to say a phrase into a
     * microphone that is off. The waiter sees [ConfirmAnswer.TIMEOUT], which is already the documented
     * "not answered" outcome, so no caller has to learn a new case.
     */
    fun closeConfirmWindow() {
        synchronized(lock) {
            if (openWindowId == 0L) return
            openWindowId = 0L
            if (_state.value is ConvState.AwaitingConfirm) _state.value = ConvState.Listening()
        }
        answers.offer(ConfirmAnswer.TIMEOUT)
    }

    /**
     * The caller will not deliver the recognition it is waiting on (capture was paused or muted between
     * the request and the answer): return to listening instead of leaving the panel thinking forever.
     *
     * Only [ConvState.Recognizing] is replaced — a turn already thinking or speaking belongs to work that
     * has not been cancelled, and an ended conversation keeps its terminal state.
     */
    fun discardRecognition() {
        synchronized(lock) {
            if (_state.value is ConvState.Recognizing) _state.value = ConvState.Listening(0)
        }
    }

    // ---- speaking -----------------------------------------------------------------------------

    /**
     * Speaks [line] once every earlier reply has finished cleaning up, interrupting the one still playing.
     *
     * The ordering is the port of Mika 291cdda9: the registration and the snapshot of earlier attempts happen
     * under one lock (so two starters can never wait on each other), the playing sentence is stopped so the
     * reply it replaces can unwind, and this attempt speaks only after all of those markers complete.
     */
    private suspend fun speak(line: String): Turn {
        // Captured before the attempt is registered: a reply already on its way when the owner hits
        // interrupt must not speak after every older reply has cleaned up.
        val generationAtStart = interruptGeneration.get()
        val (me, earlier) = synchronized(replyLock) {
            val before = replies.toList()
            val attempt = ReplyAttempt(CompletableDeferred())
            replies += attempt
            attempt to before
        }
        interruptSpeaking()
        try {
            earlier.forEach { it.done.await() }
            if (_ended.value != null) return Turn.Ended
            if (generationAtStart != interruptGeneration.get()) return Turn.Silent
            return speakNow(line)
        } finally {
            synchronized(replyLock) { replies -= me }
            me.done.complete(Unit)
        }
    }

    /**
     * Stops the sentence playing now, at the engine, and hands the conversation back to listening.
     *
     * The panel's barge-in used to clear the caption only; the speaker kept reading the line the owner had
     * just interrupted. This is the one entry point that really stops it:
     * - the current [Playback] is stopped exactly once, and its awaiting [speak] unwinds through the normal
     *   reply barrier before anything newer may speak;
     * - [interruptGeneration] makes a TTS handle that is still being created fail its acceptance check, so
     *   an old sentence cannot attach after the owner has moved on;
     * - the state returns to [ConvState.Listening], which is what the panel draws.
     *
     * Returns true when a playback was stopped (false when nothing was playing).
     */
    fun interrupt(): Boolean {
        val current = synchronized(lock) {
            val playing = speaking
            speaking = null
            playing
        }
        interruptGeneration.incrementAndGet()
        synchronized(lock) {
            if (_state.value is ConvState.Speaking) _state.value = ConvState.Listening(0)
        }
        current?.let { runCatching { it.stop() } }
        session.released()
        return current != null
    }

    /** Stops the sentence playing now: the reply replacing it must not be heard under the new one. */
    private fun interruptSpeaking() {
        val current = synchronized(lock) { speaking }
        current?.let { runCatching { it.stop() } }
    }

    private suspend fun speakNow(line: String): Turn {
        val generationAtStart = interruptGeneration.get()
        _state.value = ConvState.Speaking(line)
        // An interrupt that landed between the caller's decision and this write owns the state: it set
        // Listening, and this attempt must not speak over it.
        if (_ended.value != null) return Turn.Ended
        if (generationAtStart != interruptGeneration.get()) return Turn.Silent
        val playback = try {
            tts.speak(line, null)
        } catch (e: Exception) {
            backToListening()
            return Turn.Silent
        }
        // Group-5: registering the handle and checking teardown are one step. A handle published after
        // `end()` won would otherwise keep talking into a closed panel. An interrupt owns the same
        // window: a TTS call that was already in flight belongs to the sentence the owner stopped.
        val accepted = synchronized(lock) {
            if (_ended.value != null || generationAtStart != interruptGeneration.get()) {
                false
            } else {
                speaking = playback
                true
            }
        }
        if (!accepted) {
            runCatching { playback.stop() }
            return if (_ended.value != null) Turn.Ended else Turn.Silent
        }
        if (_ended.value != null) {
            runCatching { playback.stop() }
            synchronized(lock) { if (speaking === playback) speaking = null }
            return Turn.Ended
        }
        session.attach(playback)
        // A cancelled wait (the scope died) must also release the handle, not leave it playing.
        val end = try {
            awaitTerminal(playback)
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { playback.stop() }
            synchronized(lock) { if (speaking === playback) speaking = null }
            session.released()
            throw e
        }
        // A deadline is not evidence the line was heard. Silence the handle before releasing it.
        if (end == null) runCatching { playback.stop() }
        synchronized(lock) { if (speaking === playback) speaking = null }
        session.released()
        if (_ended.value != null) return Turn.Ended
        // A barge-in already moved the state (the user is talking); do not overwrite it.
        if (end is PlaybackState.Stopped) return Turn.Ended.takeIf { _ended.value != null } ?: Turn.Silent
        if (_state.value is ConvState.Speaking) backToListening()
        return if (end == PlaybackState.Done) Turn.Spoken else Turn.Silent
    }

    /**
     * Waits for the first terminal state.
     *
     * `first { }` rather than a `collect` with an early return: a control-flow exception inside a
     * collector would be indistinguishable from a real cancellation to the caller, and swallowing it
     * as "the playback ended" is how a wedged player would look like a finished sentence.
     */
    private suspend fun awaitTerminal(playback: Playback): PlaybackState? {
        playback.state.value.takeIf { it.terminal() }?.let { return it }
        return kotlinx.coroutines.withTimeoutOrNull(speakTimeoutMs) {
            playback.state.first { it.terminal() }
        }
    }

    private fun backToListening() {
        _state.value = ConvState.Listening(0)
    }

    private fun bargeIn(playback: Playback): Step {
        // Stop first: the next frame must not be read while the previous sentence is still playing.
        runCatching { playback.stop() }
        synchronized(lock) { if (speaking === playback) speaking = null }
        session.released()
        _state.value = ConvState.Listening(0)
        return Step.None
    }

    private fun recognize(event: DuplexSession.Event.UtteranceReady): Step =
        recognize(event.pcm, event.truncated)

    private fun recognize(pcm: ShortArray, truncated: Boolean): Step {
        _state.value = ConvState.Recognizing
        return Step.Recognize(pcm, truncated)
    }

    // ---- mute / end ---------------------------------------------------------------------------

    /** Stops delivering frames without releasing the microphone; collected audio is kept. */
    fun mute() = synchronized(lock) {
        muted = true
        Unit
    }

    fun unmute() = synchronized(lock) {
        muted = false
        Unit
    }

    /**
     * Ends the conversation: releases the source and the player, cancels in-flight work, and refuses
     * every later callback. Idempotent — the second call changes nothing and returns false.
     */
    fun end(reason: ConvEndReason = ConvEndReason.UserRequested): Boolean {
        if (_ended.value != null) return false
        finish(reason)
        return true
    }

    private fun finish(reason: ConvEndReason) {
        _ended.value = reason
        _state.value = ConvState.Ended
        // Stop the player first: it is the only thing that can still make noise.
        synchronized(lock) { speaking }?.let { runCatching { it.stop() } }
        synchronized(lock) { speaking = null }
        session.reset()
        runCatching { source.stop() }
        answers.offer(ConfirmAnswer.TIMEOUT)
        openWindowId = 0L
        listeningLevel = 0f
    }

    private companion object {
        /** Long enough to think, short enough that a forgotten window cannot drift forever. */
        const val DEFAULT_CONFIRM_MS = 8_000L

        /** How often the waiting window re-checks the timeout; 50 ms is invisible to a user. */
        private const val POLL_MS = 50L

        /** Longer than any single spoken line: past this the player is wedged, not slow. */
        const val DEFAULT_SPEAK_MS = 60_000L
    }
}
