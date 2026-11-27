package dev.pocketagent.appui.voice

import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallController
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.voice.ConfirmAnswer
import dev.pocketagent.voice.ConvEndReason
import dev.pocketagent.voice.ConvState
import dev.pocketagent.voice.VoiceConversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The real controller: a voice conversation over the agent session.
 *
 * Three jobs, and nothing else:
 * 1. **Articulation** — what the session produces becomes speech. Only *new* assistant lines are read;
 *    a restored conversation and a switched session are silent by construction ([SpokenLines]).
 * 2. **Consent** — a send waits for either a spoken phrase or a button, and whichever comes first is
 *    the only one that counts ([ConfirmGate]).
 * 3. **Publication** — [CallMapping.ui] turns the two independent machines into the one [CallUi] the
 *    panel draws.
 *
 * What it deliberately does not do: run the task. `session.send()` starts work that outlives this
 * controller, so [end] closes the microphone and the speaker without touching it — the stop button on
 * the task owns that.
 */
class RealCallController(
    private val scope: CoroutineScope,
    private val session: AgentSession,
    private val conversation: VoiceConversation,
    /** The microphone, as the conversation's frame source loop needs it. */
    private val frames: FrameSourceDriver,
    /** The recognizer for frames the conversation says finished. */
    private val asr: dev.pocketagent.voice.AsrEngine,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) : CallController {

    private val _state = MutableStateFlow<CallUi>(CallUi.Listening())
    override val state: StateFlow<CallUi> = _state.asStateFlow()

    /**
     * Mirrors [mutedNow] for the panel.
     *
     * Not on `CallController` any more (the panel's contract is W2's): a controller that mutes for its
     * own reasons still has to be able to say so, and the panel reads this by type when it has one.
     */
    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val spoken = SpokenLines()
    private val gate = ConfirmGate()
    @Volatile private var mutedNow = false
    private var ended = false

    /**
     * Bumped by every teardown or mute. A recognition that returns with an older generation belongs to
     * a call (or an unmuted stretch) that no longer exists, so its text is dropped rather than acted on.
     */
    private val generation = java.util.concurrent.atomic.AtomicLong(0)

    /** True when mute or end closed the source, so `unmute` must reopen it. */
    @Volatile private var framesStopped = false

    /** The approval the open window belongs to, so a button tap can end it exactly once. */
    @Volatile private var pending: Waiting.Approve? = null

    @Volatile private var windowOpen = false

    /** True between a spoken/tapped allow and the task moving on: the panel shows the unlock. */
    @Volatile private var verifying = false

    /**
     * Guards the decision *and* the write in [publish].
     *
     * `publish` reads [verifying] at the top and writes the panel at the bottom; [answer] raises that latch and
     * publishes the unlock. Without one lock around both, a collector `publish` can read "not verifying", be
     * overtaken by `answer` writing `Verifying`, and then write its stale panel *last* — and because the latch
     * is up by then, every later publish returns at the top and the panel keeps showing the card after the
     * message has gone out. One lock makes the decision and its write indivisible with respect to the unlock.
     */
    private val publishLock = Any()

    private var pump: Job? = null
    private var watcher: Job? = null
    private var confirmRound: Job? = null

    /**
     * Builds the panel state from the two machines.
     *
     * While a confirm round is running, its own answers win: re-deriving from the session would flap
     * the card back to "closed" on every unrelated emission, and the card must not flicker between
     * "reading" and "you may speak" while the prompt is still playing.
     */
    private fun publish(conv: ConvState = conversation.state.value, window: Boolean = windowOpen) = synchronized(publishLock) {
        if (ended) return
        // The unlock is up: the card is behind it, and nothing re-derives it while a human confirms.
        // Read under [publishLock]: [answer] raises it inside the same lock, so a publish can no longer decide
        // "not verifying" and be overtaken by the unlock before it writes.
        if (verifying) return
        if (confirmRound?.isActive == true && currentConfirm != null) {
            // The card is derived from the *conversation's* state, and only while the conversation is in
            // this round: `Speaking` means the prompt is being read, `AwaitingConfirm` means the window is
            // open. Any other state means the round has not started speaking yet (or has moved on), and a
            // card published then would be a question the owner has not been asked.
            // The card appears when the conversation says the window is open — i.e. after the prompt has been
            // spoken, which is the moment `speakAndAwaitConfirm` set `AwaitingConfirm`. While the prompt is still
            // being read the panel shows `Speaking`, not a card: a card that appears first is a question the
            // owner has not been asked yet, and it made the "the prompt is spoken before the card" assertion
            // fail once in a few runs.
            if (conv is ConvState.AwaitingConfirm) {
                _state.value = CallUi.Confirm(currentConfirm!!, windowOpen = true)
            }
            return
        }
        _state.value = CallMapping.ui(
            conv = conv,
            agent = session.state.value,
            windowOpen = window,
            muted = mutedNow,
        )
    }

    /** The card the open round belongs to, so an unrelated emission cannot replace it. */
    @Volatile private var currentConfirm: Waiting.Approve? = null

    /**
     * Opens the microphone and starts the two loops. Idempotent, and serialised against [end].
     *
     * Group-4: `conversation.start()` opens `AudioRecord` and takes time. If `end()` runs in that
     * window it stops an unopened source, the start then finishes, and the microphone stays open with
     * nobody reading from it — the panel is closed and Android still shows the indicator. The
     * generation check in [beginCapture] closes that recorder the moment it appears.
     */
    fun start() {
        if (ended || pump != null) return
        // A conversation restored before the call starts is history: its lines must not be read aloud.
        spoken.adopt(session.rows)
        beginCapture()
        watcher = scope.launch { watchSession() }
        scope.launch { conversation.state.collect { publish() } }
        pump = scope.launch { pumpFrames() }
        publish()
    }

    /**
     * Opens capture and keeps it only if nobody tore the call down while it was opening.
     *
     * `conversation.start()` is the slow part; the generation is read before it and compared after,
     * and a generation that lost the race closes the microphone immediately rather than leaking it.
     */
    private fun beginCapture() {
        val atStart = generation.get()
        val opened = conversation.start() && frames.start()
        if (generation.get() != atStart || ended) {
            // End (or mute) won while the device was opening: give it straight back.
            frames.stop()
            framesStopped = true
            conversation.end(ConvEndReason.UserRequested)
            return
        }
        if (!opened) {
            // No microphone: the conversation already reported NoMicrophone, so the panel can say so.
            publish()
        }
    }

    override fun level(): Float = if (mutedNow) 0f else conversation.level()

    /**
     * Mute is a promise about the microphone, not a filter on frames.
     *
     * A frame filter would leave `AudioRecord` open — Android's microphone indicator stays lit, the
     * device keeps waking the process, and an owner who pressed mute has been told something untrue.
     * So muting stops the source, bumps the call generation (any transcription already running is
     * discarded when it returns), and closes the spoken confirmation window, because asking someone to
     * say a phrase into a microphone that is off is a trap.
     *
     * What mute deliberately does *not* do: stop the cat mid-sentence. The speaker is a separate
     * device and the user asked to be unheard, not to be cut off — that is the stop button.
     */
    override fun mute() {
        if (ended) return
        mutedNow = !mutedNow
        _muted.value = mutedNow
        generation.incrementAndGet()
        if (mutedNow) {
            conversation.mute()
            conversation.closeConfirmWindow()
            frames.stop()
            framesStopped = true
        } else {
            conversation.unmute()
            if (frames.start()) framesStopped = false
        }
        publish()
    }

    override fun end() {
        if (ended) return
        ended = true
        generation.incrementAndGet()
        windowOpen = false
        pending = null
        pump?.cancel()
        watcher?.cancel()
        confirmRound?.cancel()
        frames.stop()
        conversation.end(ConvEndReason.UserRequested)
        // The task keeps running: it is the stop button's business, not the conversation's.
        _state.value = CallUi.Finished("对话已结束。")
    }

    /**
     * The owner pressed a button on the card showing [requestId].
     *
     * Group-1: the command must reach the request *that card displayed*. If the engine replaced it
     * while the tap was in flight, this returns false and sends nothing — the alternative is approving
     * a send the owner never saw.
     */
    override fun allow() = answer(pending ?: currentConfirm, ConfirmAnswer.CONFIRMED)

    override fun deny() = answer(pending ?: currentConfirm, ConfirmAnswer.DENIED)

    override fun retry() {
        if (ended) return
        // A retry re-runs the last thing the owner asked for; the session owns what that was.
        gate.reset()
        publish(ConvState.Listening())
    }

    override fun bargeIn() {
        if (ended) return
        // The frames already do this when the user talks; the button is the same request by hand.
        gate.reset()
        publish(ConvState.Listening())
    }

    // ---- consent ------------------------------------------------------------------------------

    /**
     * The one place a confirmation is consumed.
     *
     * A button and a spoken phrase can arrive in the same turn of the loop, and both reach here. The
     * [ConfirmGate] makes the first one win: the second returns false and does nothing. That is the
     * race the spec calls out — two `allow()` calls would send twice.
     */
    private fun answer(approval: Waiting.Approve?, answer: ConfirmAnswer) {
        if (ended) return
        val target = approval ?: pending ?: return
        // The card that was on screen must still be the pending one. A replacement (a new request with
        // its own id) makes this tap stale, and a stale approval is exactly what must not be sent.
        val stillPending = session.state.value.waiting as? Waiting.Approve
        if (stillPending?.requestId != target.requestId) return
        if (!gate.consume(target, answer)) return
        windowOpen = false
        pending = null
        // CI-DEFLAKE: a button ends the question. The conversation's own window was opened by the prompt and is
        // closed by a *phrase* or by its budget; a tap never told it, so the round coroutine sat in `awaitConfirm`
        // for the remaining 3 s and every button press froze the panel on the card until then (on CI, long enough
        // for `aDenyButtonAlsoDeniesExactlyOnce` to time out). Closing it here makes the tap end the round the same
        // way the phrase does.
        conversation.closeConfirmWindow()
        when (answer) {
            ConfirmAnswer.CONFIRMED -> synchronized(publishLock) {
                // The latch is raised **before** this block publishes, and the publication happens in the same
                // lock, so the invariant holds: once `verifying` is true, no publish can overwrite `Verifying`
                // with a value derived from an earlier state. Raising it after `publish(Thinking)` left a gap in
                // which a collector publish wrote a card-derived panel and then never corrected it.
                verifying = true
                publish(ConvState.Thinking)
                // The system unlock comes up now (M0-C's ApprovalActivity); the panel says so and the
                // microphone is closed by CallMapping.listens() while it is on screen.
                _state.value = CallUi.Verifying
                session.allow()
            }
            ConfirmAnswer.DENIED -> {
                session.deny()
                publish(ConvState.Listening())
            }
            ConfirmAnswer.TIMEOUT -> {
                // Nothing was decided: keep the card up so the buttons still work.
                windowOpen = false
                publish(ConvState.Listening())
            }
        }
    }

    // ---- the session watcher ------------------------------------------------------------------

    /**
     * Mirrors the agent into speech and the panel.
     *
     * `collect` on a [StateFlow] gives the current value first, which is exactly why [SpokenLines]
     * exists: the first emission of a restored conversation must be adopted, not read aloud.
     */
    private suspend fun watchSession() {
        session.state.collect { agent ->
            if (ended) return@collect
            // The unlock is over as soon as the *approval* stops being pending — not merely when the
            // task row says something else. A `NeedsYou` row arrives while the system prompt is still
            // up, and treating it as "the engine moved on" would clear the latch and reopen the
            // microphone while a human is confirming on screen (group-7).
            if (verifying && agent.waiting !is Waiting.Approve) {
                synchronized(publishLock) { verifying = false }
                gate.reset()
            }
            if (agent.waiting !is Waiting.Approve && confirmRound?.isActive != true) {
                // No card and no round: nothing is being confirmed, so nothing may be left over from
                // the last one — otherwise the next card inherits a stale slot and never opens.
                pending = null
                currentConfirm = null
                windowOpen = false
            }
            publish()
            speakNewLine(agent)
            // Speaking the approval prompt and waiting for an answer takes as long as the user takes:
            // it must not hold the collector, or the panel would freeze on the old card.
            maybeAsk()
            publishTerminal(agent)
        }
    }

    private suspend fun speakNewLine(agent: AgentUiState) {
        val line = spoken.next(agent.rows) ?: return
        // `onHeard` is the turn loop's single entry point: it decides what to answer *and* speaks the
        // answer. A line the session already produced is not a user sentence, so it must not go
        // through it a second time — the row is spoken directly through the conversation's speaker.
        conversation.speakOnly(line)
    }

    /**
     * A waiting approval becomes the spoken question, once, on its own job.
     *
     * The round is a coroutine of its own because it spans "speak the prompt" and "wait for a phrase",
     * and both are unbounded. Awaiting it inside the collector would stop the panel from hearing the
     * session (a task finishing during an open window would never be shown).
     */
    private fun maybeAsk() {
        val waiting = session.state.value.waiting as? Waiting.Approve ?: run {
            if (confirmRound == null) {
                pending = null
                windowOpen = false
            }
            return
        }
        // A round that has already answered is finished even if its coroutine is still unwinding.
        val roundRunning = confirmRound?.isActive == true && currentConfirm == pending
        if (pending == waiting || gate.sealedFor(waiting) || roundRunning) return
        pending = waiting
        // `currentConfirm` is published by [ask], not here: until the coroutine runs, no prompt has been
        // spoken, and a card that appears before the question is read out is a card the owner reads in
        // silence ("the panel says confirm" while the speaker has not said anything yet).
        val askRound = scope.launch { ask(waiting) }
        confirmRound = askRound
    }

    private suspend fun ask(waiting: Waiting.Approve) {
        // The card belongs to this round from the moment the round actually starts: `publish` keys on
        // [currentConfirm], and setting it here (rather than where the coroutine is launched) is what makes
        // "the panel shows the card" and "the prompt is being spoken" the same instant.
        currentConfirm = waiting
        windowOpen = false
        // No card is published here. `speakAndAwaitConfirm` publishes the conversation's own `Speaking`
        // (then `AwaitingConfirm`) on the same flow the controller already collects, and [publish] derives
        // the card from it — so a card can only appear once the prompt has actually been handed to the
        // speaker. Publishing it here first is what made the panel show a silent card for a few
        // milliseconds: invisible alone, a failing `tts.lines.single()` under a loaded suite.
        val prompt = CallMapping.approvePrompt(waiting)
        // Deriving the card from the flow is right, but relying on the flow's *only* emission to draw it is not:
        // `currentConfirm` is assigned on this coroutine, so a collector `publish()` that ran just before this
        // line found it null and returned without a card, and if `AwaitingConfirm` was then published before
        // that assignment became visible, no later emission re-drew the card. The panel then sat on
        // `Confirm(windowOpen = false)` for good. Re-deriving once *after* the round owns its slot closes that
        // ordering hole without publishing a card early: by here the prompt is the round's own, and `publish`
        // still only shows a card for `AwaitingConfirm`.
        scope.launch { publish() }
        val answer = conversation.speakAndAwaitConfirm(prompt)
        // The conversation returns only once the window closed (answered or timed out).
        windowOpen = false
        if (answer == ConfirmAnswer.CONFIRMED || answer == ConfirmAnswer.DENIED) {
            pending = null
        }
        currentConfirm = null
        answer(waiting, answer)
        // The round is over: the slot must be free for the next card, and the panel re-derived. The
        // gate keeps the decision for this approval so a late callback is still refused, but it must
        // not stop the *next* approval from being asked.
        confirmRound = null
        publish()
        // The engine can replace the request while this prompt is being read or its window is open. `answer()`
        // then refuses (the tap named a request that is not the one on screen — correct), but the new card was
        // left with no round of its own: `publish` drew it, its buttons did nothing, and no prompt ever asked.
        // Asking again here is what gives the replacement its prompt; `maybeAsk` is idempotent for the same
        // request, so the ordinary case (one card, answered or timed out) returns immediately.
        maybeAsk()
    }

    private fun publishTerminal(agent: AgentUiState) {
        val task = agent.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return
        CallMapping.terminalLine(task) ?: return
        if (task.state == TaskState.Running) return
        // `NeedsYou` is the row that arrives *while* the send is pending: it is not the end of the
        // unlock. Only a real terminal state releases the latch, or the Panel resumes capturing during
        // a system confirmation.
        if (verifying && agent.waiting is Waiting.Approve) return
        // The task is over: whatever the unlock was doing, this is the news now. Released under [publishLock] for
        // the same reason it is raised under it: the latch and the panel it guards change together or not at all.
        synchronized(publishLock) {
            verifying = false
            publish()
        }
    }

    // ---- the frame pump -----------------------------------------------------------------------

    /**
     * Reads frames and feeds them to the conversation.
     *
     * One loop, one thread's worth of work: a frame is only read when the panel says the microphone
     * should be open, so a `Verifying` or `Finished` panel stops capturing without closing the device
     * — the next state resumes instantly.
     */
    private suspend fun pumpFrames() {
        val buffer = ShortArray(conversation.config.frameSamples)
        while (!ended) {
            val ui = _state.value
            if (!CallMapping.listens(ui, mutedNow)) {
                kotlinx.coroutines.delay(FILTER_POLL_MS) // clock: filter poll
                continue
            }
            // AudioRecord.read blocks until a frame is filled. On the main dispatcher (CallHolder's scope) a microphone
            // that keeps delivering never let this loop suspend, and the app stopped answering input (ANR on 5560,
            // 2026-11-21 19:34). Only the read moves off the main thread; the conversation state stays where it was.
            val read = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { frames.read(buffer) }
            if (read <= 0) {
                if (frames.exhausted) break
                kotlinx.coroutines.delay(FILTER_POLL_MS) // clock: filter poll
                continue
            }
            val step = conversation.onFrame(buffer, read)
            when (step) {
                is VoiceConversation.Step.Recognize -> recognizeStep(step)
                VoiceConversation.Step.None -> Unit
            }
            publish()
        }
    }

    /**
     * A finished sentence: recognize it, then route the text.
     *
     * An open confirm window takes the text first — a phrase said into the window is an answer, not a
     * new request — and only a sentence that is neither phrase becomes a new turn. This is the same
     * order [VoiceConversation.onHeard] uses, applied at the moment the text exists.
     */
    /**
     * Recognize a finished sentence and route the text.
     *
     * Two guards here are the group-3 and group-2 fixes:
     * - the confirmation window is stamped at *capture* time, so a phrase can only answer the window it
     *   was recorded in;
     * - the call generation is compared after the recognizer returns, so a recognition that was in
     *   flight when the user muted (or ended) cannot reach `onHeard` afterwards.
     */
    private suspend fun recognizeStep(step: VoiceConversation.Step.Recognize) {
        val atCapture = generation.get()
        val window = conversation.confirmWindow()
        val text = try {
            asr.transcribe(step.pcm).text
        } catch (e: Exception) {
            return
        }
        if (generation.get() != atCapture || ended || mutedNow) return
        if (text.isBlank()) return
        // A phrase spoken into a window answers it, even though recognizing it moved the conversation
        // to Recognizing; a phrase spoken outside any window is ordinary input.
        if (window != 0L && conversation.onConfirmHeard(text, window) != null) return
        conversation.onHeard(text, step.truncated)
    }

    private companion object {
        /** How often a closed-microphone panel re-checks; the device is not being read meanwhile. */
        const val FILTER_POLL_MS = 20L
    }
}

/**
 * Makes "the first answer wins" a property of the data, not of the caller's timing.
 *
 * A confirm window is sealed by the first answer — whichever arrives, from a spoken phrase or a
 * button. [sealedFor] also binds the decision to *which* approval it was: a phrase spoken for the
 * previous card must not approve the next one, which is how a demo sends the wrong message.
 */
class ConfirmGate {

    /** One lock for every read and write: see [consume]. */
    private val lock = Any()

    private var sealedApproval: Waiting.Approve? = null
    private var sealedAnswer: ConfirmAnswer? = null

    /** True when [approval] has already been decided (either way). */
    fun sealedFor(approval: Waiting.Approve): Boolean = synchronized(lock) { sealedApproval == approval }

    /** The answer that was consumed for [approval], for a caller reconciling a late callback. */
    fun answerFor(approval: Waiting.Approve): ConfirmAnswer? = synchronized(lock) {
        if (sealedApproval == approval) sealedAnswer else null
    }

    /**
     * Consumes one answer **for [approval]**. The first answer for a given approval wins; every later
     * one returns false and must do nothing, which is what makes a button tap and a spoken phrase in
     * the same turn send exactly once.
     *
     * A timeout never seals: it means "not answered yet", so the buttons keep working and the phrase
     * can still be said. A different approval starts a fresh decision — an answer given for the last
     * card must not approve the next one.
     */
    fun consume(approval: Waiting.Approve, answer: ConfirmAnswer): Boolean {
        if (answer == ConfirmAnswer.TIMEOUT) return false
        // Group-6: compare-and-set, not check-then-write. A spoken yes and a tapped no can arrive on
        // two threads (the frame pump and the UI), and a torn check would let both dispatch.
        return synchronized(lock) {
            if (sealedApproval == approval) return false
            sealedApproval = approval
            sealedAnswer = answer
            true
        }
    }

    /** The approval currently awaiting an answer, if any. */
    val open: Waiting.Approve? get() = synchronized(lock) { sealedApproval }

    /** Starts a fresh window: the next answer decides again. */
    fun reset() = synchronized(lock) {
        sealedApproval = null
        sealedAnswer = null
        Unit
    }
}

/**
 * Where microphone frames come from, reduced to what the pump needs.
 *
 * A separate type from `FrameSource` because the pump's question is different: `FrameSource.read`
 * blocks on a device, and a controller needs to know whether "nothing came back" means "wait" or
 * "there will never be more" ([exhausted]) — a distinction a blocking device call cannot express.
 */
interface FrameSourceDriver {
    /**
     * Opens (or reopens) the source. False when there is no microphone to open.
     *
     * Reopening is a first-class operation because mute genuinely stops capture: the device must close
     * and come back, and "start" has to be idempotent for the unmute path to be safe.
     */
    fun start(): Boolean = true

    /** True once the source can never produce another frame (closed, or a fixture's end). */
    val exhausted: Boolean

    /** Fills [pcm]; returns the sample count, or 0 when there is momentarily nothing. */
    fun read(pcm: ShortArray): Int

    fun stop()
}
