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
import dev.pocketagent.voice.StreamingTranscriber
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
    /** Optional incremental live transcriber feeding `CallUi.Listening(heard)` while the user speaks. */
    private val streamingTranscriber: StreamingTranscriber? = null,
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

    @Volatile private var liveHeard: String = ""
    @Volatile private var dismissedTaskId: Long = 0L

    /**
     * Bumped by every teardown or mute. A recognition that returns with an older generation belongs to
     * a call (or an unmuted stretch) that no longer exists, so its text is dropped rather than acted on.
     */
    private val generation = java.util.concurrent.atomic.AtomicLong(0)

    /** True while the source is open, so a resume that never paused (or a second resume) is a no-op. */
    @Volatile private var framesRunning = false

    /**
     * True while the platform holds capture paused (a locked screen, a route change settling).
     *
     * Deliberately separate from the owner's [mutedNow]: the service's pause is not consent to reopen the
     * microphone, and lifting it must never overwrite a mute the owner chose.
     */
    @Volatile private var policyPaused = false

    /** The approval the open window belongs to, so a button tap can end it exactly once. */
    @Volatile private var pending: Waiting.Approve? = null

    @Volatile private var windowOpen = false

    /** True between a spoken/tapped allow and the task moving on: the panel shows the unlock. */
    @Volatile private var verifying = false

    /**
     * Guards the decision *and* the write in [publish].
     */
    private val publishLock = Any()

    private var pump: Job? = null
    private var watcher: Job? = null
    private var convWatcher: Job? = null
    private var confirmRound: Job? = null
    private var partialWatcher: Job? = null

    /**
     * Builds the panel state from the two machines.
     */
    private fun publish(conv: ConvState = conversation.state.value, window: Boolean = windowOpen) = synchronized(publishLock) {
        if (ended) return
        if (verifying) return
        if (confirmRound?.isActive == true && currentConfirm != null) {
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
            liveHeard = liveHeard,
            dismissedTaskId = dismissedTaskId,
        )
    }

    /** The card the open round belongs to, so an unrelated emission cannot replace it. */
    @Volatile private var currentConfirm: Waiting.Approve? = null

    /**
     * Opens the microphone and starts the two loops. Idempotent, and serialised against [end].
     */
    fun start() {
        if (ended || pump != null) return
        // A conversation restored before the call starts is history: its lines must not be read aloud.
        spoken.adopt(session.rows)
        // Adopt any already-terminal task from history so a fresh call opens in Listening rather than Finished.
        val existingTask = session.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (existingTask != null && CallMapping.terminalLine(existingTask) != null) {
            dismissedTaskId = existingTask.id
        }
        beginCapture()
        watcher = scope.launch { watchSession() }
        // Owned by this call, so [end] cancels it: a bare launch here left one collector alive per call
        // until the process died (P2-V6).
        convWatcher = scope.launch {
            conversation.state.collect { st ->
                if (st !is ConvState.Listening) {
                    liveHeard = ""
                }
                publish()
            }
        }
        streamingTranscriber?.let { streamer ->
            streamer.start(
                totalSamplesHint = { conversation.heardSampleCount() },
                snapshot = { max -> conversation.liveSnapshot(max) },
            )
            partialWatcher = scope.launch {
                streamer.partial.collect { partial ->
                    if (!ended && !mutedNow && !policyPaused && conversation.state.value is ConvState.Listening) {
                        liveHeard = partial
                        publish()
                    }
                }
            }
        }
        pump = scope.launch { pumpFrames() }
        publish()
    }

    private fun beginCapture() {
        val atStart = generation.get()
        val opened = conversation.start() && frames.start()
        framesRunning = opened
        if (generation.get() != atStart || ended) {
            frames.stop()
            framesRunning = false
            conversation.end(ConvEndReason.UserRequested)
            return
        }
        if (!opened) {
            publish()
        }
    }

    override fun level(): Float = if (mutedNow || policyPaused) 0f else conversation.level()

    override fun mute() {
        if (ended) return
        mutedNow = !mutedNow
        _muted.value = mutedNow
        generation.incrementAndGet()
        liveHeard = ""
        if (mutedNow) {
            closeCapture()
            conversation.mute()
            // An in-flight recognition belongs to audio captured before the mute; it is dropped, so the
            // state must not stay Recognizing and hide the captions when the owner unmutes.
            conversation.discardRecognition()
            conversation.closeConfirmWindow()
        } else {
            conversation.unmute()
            // An unmute is the owner asking for the microphone back, but a platform pause still owns it:
            // resumeFromPolicy is the only thing that may reopen it while a pause is on.
            if (!policyPaused) openCapture()
        }
        publish()
    }

    override fun pauseForPolicy(reason: String) {
        if (ended) return
        policyPaused = true
        // Everything already in flight belongs to a stretch the platform closed: a recognition that returns
        // after this is stale, and a partial caption is not a sentence.
        generation.incrementAndGet()
        liveHeard = ""
        closeCapture()
        conversation.discardRecognition()
        publish()
    }

    override fun resumeFromPolicy() {
        if (ended) return
        policyPaused = false
        if (!mutedNow) openCapture()
        publish()
    }

    /** Opens the microphone and the live captions, when no user mute or platform pause forbids it. */
    private fun openCapture(): Boolean {
        if (ended || mutedNow || policyPaused) return false
        if (framesRunning) return true
        val opened = frames.start()
        framesRunning = opened
        if (opened) {
            streamingTranscriber?.start(
                totalSamplesHint = { conversation.heardSampleCount() },
                snapshot = { max -> conversation.liveSnapshot(max) },
            )
        }
        return opened
    }

    /** Stops frame delivery and live partials; the conversation itself stays alive. */
    private fun closeCapture() {
        streamingTranscriber?.stop()
        frames.stop()
        framesRunning = false
    }

    override fun end() {
        if (ended) return
        ended = true
        generation.incrementAndGet()
        windowOpen = false
        pending = null
        liveHeard = ""
        streamingTranscriber?.stop()
        partialWatcher?.cancel()
        pump?.cancel()
        watcher?.cancel()
        convWatcher?.cancel()
        convWatcher = null
        confirmRound?.cancel()
        frames.stop()
        framesRunning = false
        conversation.end(ConvEndReason.UserRequested)
        // The task keeps running: it is the stop button's business, not the conversation's.
        _state.value = CallUi.Finished("对话已结束。")
    }

    override fun allow() = answer(pending ?: currentConfirm, ConfirmAnswer.CONFIRMED)

    override fun deny() = answer(pending ?: currentConfirm, ConfirmAnswer.DENIED)

    /** Acknowledges any completed/failed task card and returns the conversation to active listening. */
    fun resumeNextTurn() {
        if (ended) return
        val lastTask = session.state.value.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (lastTask != null && CallMapping.terminalLine(lastTask) != null) {
            dismissedTaskId = maxOf(dismissedTaskId, lastTask.id)
        }
        liveHeard = ""
        gate.reset()
        publish(ConvState.Listening())
    }

    override fun retry() {
        resumeNextTurn()
    }

    override fun bargeIn() {
        if (ended) return
        val lastTask = session.state.value.rows.lastOrNull { it is Row.Task } as? Row.Task
        if (lastTask != null && CallMapping.terminalLine(lastTask) != null) {
            dismissedTaskId = maxOf(dismissedTaskId, lastTask.id)
        }
        liveHeard = ""
        gate.reset()
        // Engine-level interrupt: stop the player and return the conversation to Listening. Clearing the
        // caption alone left the cat talking through the owner's interruption (P1-V3).
        conversation.interrupt()
        publish(ConvState.Listening())
    }

    // ---- consent ------------------------------------------------------------------------------

    private fun answer(approval: Waiting.Approve?, answer: ConfirmAnswer) {
        if (ended) return
        val target = approval ?: pending ?: return
        val stillPending = session.state.value.waiting as? Waiting.Approve
        if (stillPending?.requestId != target.requestId) return
        if (!gate.consume(target, answer)) return
        windowOpen = false
        pending = null
        conversation.closeConfirmWindow()
        when (answer) {
            ConfirmAnswer.CONFIRMED -> synchronized(publishLock) {
                verifying = true
                publish(ConvState.Thinking)
                _state.value = CallUi.Verifying
                session.allow()
            }
            ConfirmAnswer.DENIED -> {
                session.deny()
                publish(ConvState.Listening())
            }
            ConfirmAnswer.TIMEOUT -> {
                windowOpen = false
                publish(ConvState.Listening())
            }
        }
    }

    // ---- the session watcher ------------------------------------------------------------------

    private suspend fun watchSession() {
        session.state.collect { agent ->
            if (ended) return@collect
            if (verifying && agent.waiting !is Waiting.Approve) {
                synchronized(publishLock) { verifying = false }
                gate.reset()
            }
            if (agent.waiting !is Waiting.Approve && confirmRound?.isActive != true) {
                pending = null
                currentConfirm = null
                windowOpen = false
            }
            publish()
            speakNewLine(agent)
            maybeAsk()
            publishTerminal(agent)
        }
    }

    private suspend fun speakNewLine(agent: AgentUiState) {
        val line = spoken.next(agent.rows) ?: return
        conversation.speakOnly(line)
    }

    private fun maybeAsk() {
        val waiting = session.state.value.waiting as? Waiting.Approve ?: run {
            if (confirmRound == null) {
                pending = null
                windowOpen = false
            }
            return
        }
        val roundRunning = confirmRound?.isActive == true && currentConfirm == pending
        if (pending == waiting || gate.sealedFor(waiting) || roundRunning) return
        pending = waiting
        val askRound = scope.launch { ask(waiting) }
        confirmRound = askRound
    }

    private suspend fun ask(waiting: Waiting.Approve) {
        currentConfirm = waiting
        windowOpen = false
        val prompt = CallMapping.approvePrompt(waiting)
        scope.launch { publish() }
        val answer = conversation.speakAndAwaitConfirm(prompt)
        windowOpen = false
        if (answer == ConfirmAnswer.CONFIRMED || answer == ConfirmAnswer.DENIED) {
            pending = null
        }
        currentConfirm = null
        answer(waiting, answer)
        confirmRound = null
        publish()
        maybeAsk()
    }

    private fun publishTerminal(agent: AgentUiState) {
        val task = agent.rows.lastOrNull { it is Row.Task } as? Row.Task ?: return
        CallMapping.terminalLine(task) ?: return
        if (task.state == TaskState.Running) return
        if (verifying && agent.waiting is Waiting.Approve) return
        synchronized(publishLock) {
            verifying = false
            publish()
        }
    }

    // ---- the frame pump -----------------------------------------------------------------------

    private suspend fun pumpFrames() {
        val buffer = ShortArray(conversation.config.frameSamples)
        while (!ended) {
            val ui = _state.value
            if (policyPaused || !CallMapping.listens(ui, mutedNow)) {
                kotlinx.coroutines.delay(FILTER_POLL_MS) // clock: filter poll
                continue
            }
            val read = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { frames.read(buffer) }
            if (read <= 0) {
                // A read that was already in flight when a pause or mute closed the source reports "exhausted"
                // against the *stopped* source; that is not the source ending, and treating it as terminal
                // would kill the pump permanently (the capture could never resume).
                if (frames.exhausted && !policyPaused && !mutedNow) break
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

    private suspend fun recognizeStep(step: VoiceConversation.Step.Recognize) {
        if (policyPaused) return
        val atCapture = generation.get()
        val window = conversation.confirmWindow()
        liveHeard = ""
        val text = try {
            asr.transcribe(step.pcm).text
        } catch (e: Exception) {
            return
        }
        // A pause or mute that landed while the recognizer ran owns the result: it was captured in a
        // stretch the owner or the platform closed, so it is dropped rather than sent (P1-V2).
        if (generation.get() != atCapture || ended || mutedNow || policyPaused) return
        if (text.isBlank()) return
        // Show the final recognized sentence immediately before switching to Thinking
        liveHeard = text
        publish(ConvState.Listening())
        if (window != 0L && conversation.onConfirmHeard(text, window) != null) {
            liveHeard = ""
            return
        }
        liveHeard = ""
        if (policyPaused) return
        conversation.onHeard(text, step.truncated)
    }

    private companion object {
        /** How often a closed-microphone panel re-checks; the device is not being read meanwhile. */
        const val FILTER_POLL_MS = 20L
    }
}

class ConfirmGate {

    private val lock = Any()

    private var sealedApproval: Waiting.Approve? = null
    private var sealedAnswer: ConfirmAnswer? = null

    fun sealedFor(approval: Waiting.Approve): Boolean = synchronized(lock) { sealedApproval == approval }

    fun answerFor(approval: Waiting.Approve): ConfirmAnswer? = synchronized(lock) {
        if (sealedApproval == approval) sealedAnswer else null
    }

    fun consume(approval: Waiting.Approve, answer: ConfirmAnswer): Boolean {
        if (answer == ConfirmAnswer.TIMEOUT) return false
        return synchronized(lock) {
            if (sealedApproval == approval) return false
            sealedApproval = approval
            sealedAnswer = answer
            true
        }
    }

    val open: Waiting.Approve? get() = synchronized(lock) { sealedApproval }

    fun reset() = synchronized(lock) {
        sealedApproval = null
        sealedAnswer = null
        Unit
    }
}

interface FrameSourceDriver {
    fun start(): Boolean = true
    val exhausted: Boolean
    fun read(pcm: ShortArray): Int
    fun stop()
}
