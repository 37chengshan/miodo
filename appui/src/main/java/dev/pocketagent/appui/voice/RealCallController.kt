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

    private val spoken = SpokenLines()
    private val gate = ConfirmGate()
    private var muted = false
    private var ended = false

    /** The approval the open window belongs to, so a button tap can end it exactly once. */
    @Volatile private var pending: Waiting.Approve? = null

    @Volatile private var windowOpen = false

    /** True between a spoken/tapped allow and the task moving on: the panel shows the unlock. */
    @Volatile private var verifying = false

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
    private fun publish(conv: ConvState = conversation.state.value, window: Boolean = windowOpen) {
        if (ended) return
        // The unlock is up: the card is behind it, and nothing re-derives it while a human confirms.
        if (verifying) return
        if (confirmRound?.isActive == true && currentConfirm != null) {
            // `windowOpen` is a fact about the *conversation's* speaker, so the round's own state is
            // the source: the card is closed while the prompt plays and open once it finished.
            val open = conv is ConvState.AwaitingConfirm
            _state.value = CallUi.Confirm(currentConfirm!!, windowOpen = open)
            return
        }
        _state.value = CallMapping.ui(
            conv = conv,
            agent = session.state.value,
            windowOpen = window,
            muted = muted,
        )
    }

    /** The card the open round belongs to, so an unrelated emission cannot replace it. */
    @Volatile private var currentConfirm: Waiting.Approve? = null

    /** Opens the microphone and starts the two loops. Idempotent. */
    fun start() {
        if (ended || pump != null) return
        // A conversation restored before the call starts is history: its lines must not be read aloud.
        spoken.adopt(session.rows)
        conversation.start()
        watcher = scope.launch { watchSession() }
        scope.launch { conversation.state.collect { publish() } }
        pump = scope.launch { pumpFrames() }
        publish()
    }

    override fun level(): Float = if (muted) 0f else conversation.level()

    override fun mute() {
        if (ended) return
        muted = !muted
        if (muted) {
            conversation.mute()
            // The speaker keeps going: mute is about the microphone, not about silencing the cat mid-word.
        } else {
            conversation.unmute()
        }
        publish()
    }

    override fun end() {
        if (ended) return
        ended = true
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
        if (!gate.consume(target, answer)) return
        windowOpen = false
        pending = null
        when (answer) {
            ConfirmAnswer.CONFIRMED -> {
                publish(ConvState.Thinking)
                // The system unlock comes up now (M0-C's ApprovalActivity); the panel says so and the
                // microphone is closed by CallMapping.listens() while it is on screen.
                verifying = true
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
            // The unlock is over as soon as the engine stops asking: whatever the human did (allow or
            // deny) has been applied and the session has moved on. Without this, a denied send would
            // leave the panel pinned on Verifying forever, because no task row ever appears.
            if (verifying && agent.waiting !is Waiting.Approve) {
                verifying = false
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
        currentConfirm = waiting
        confirmRound = scope.launch { ask(waiting) }
    }

    private suspend fun ask(waiting: Waiting.Approve) {
        // Publish the card *closed* before speaking: `speakAndAwaitConfirm` only opens the window
        // after the whole prompt played, and this state must never say otherwise for a moment.
        windowOpen = false
        publish(ConvState.Speaking(CallMapping.approvePrompt(waiting)))
        val answer = conversation.speakAndAwaitConfirm(CallMapping.approvePrompt(waiting))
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
    }

    private fun publishTerminal(agent: AgentUiState) {
        val task = agent.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return
        CallMapping.terminalLine(task) ?: return
        if (task.state == TaskState.Running) return
        // The task is over: whatever the unlock was doing, this is the news now.
        verifying = false
        publish()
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
            if (!CallMapping.listens(ui, muted)) {
                kotlinx.coroutines.delay(FILTER_POLL_MS)
                continue
            }
            val read = frames.read(buffer)
            if (read <= 0) {
                if (frames.exhausted) break
                kotlinx.coroutines.delay(FILTER_POLL_MS)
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
    private suspend fun recognizeStep(step: VoiceConversation.Step.Recognize) {
        val text = try {
            asr.transcribe(step.pcm).text
        } catch (e: Exception) {
            return
        }
        if (text.isBlank()) return
        if (conversation.onConfirmHeard(text) != null) return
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

    private var sealedApproval: Waiting.Approve? = null
    private var sealedAnswer: ConfirmAnswer? = null

    /** True when [approval] has already been decided (either way). */
    fun sealedFor(approval: Waiting.Approve): Boolean = sealedApproval == approval

    /** The answer that was consumed for [approval], for a caller reconciling a late callback. */
    fun answerFor(approval: Waiting.Approve): ConfirmAnswer? =
        if (sealedApproval == approval) sealedAnswer else null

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
        if (sealedApproval == approval) return false
        sealedApproval = approval
        sealedAnswer = answer
        return true
    }

    /** The approval currently awaiting an answer, if any. */
    val open: Waiting.Approve? get() = sealedApproval

    /** Starts a fresh window: the next answer decides again. */
    fun reset() {
        sealedApproval = null
        sealedAnswer = null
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
    /** True once the source can never produce another frame (closed, or a fixture's end). */
    val exhausted: Boolean

    /** Fills [pcm]; returns the sample count, or 0 when there is momentarily nothing. */
    fun read(pcm: ShortArray): Int

    fun stop()
}
