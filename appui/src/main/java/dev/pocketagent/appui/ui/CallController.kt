package dev.pocketagent.appui.ui

import dev.pocketagent.agent.Waiting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * What the voice conversation drives (VOICE-CHAT §3). The panel draws [state] and reads [level]; everything the
 * microphone or the speaker owns lives behind this interface, so the UI never touches audio.
 *
 * The real controller (W3's :voice duplex + TTS) plugs in here; until it lands, [FakeCallController] plays a
 * whole round so the panel can be built and reviewed.
 */
interface CallController {
    val state: StateFlow<CallUi>

    /** 0..1 sound level for the waveform: the microphone while it listens, the playback while it speaks. */
    fun level(): Float

    /** Stops listening and speaking; the microphone is released. */
    fun mute()

    /** Ends the conversation and releases everything (the panel closes). */
    fun end()

    /** The owner agreed to the send on screen. */
    fun allow()

    /** The owner refused it. */
    fun deny()

    /** A failure the owner asked to retry (only offered when [CallUi.Problem.retry]). */
    fun retry()

    /**
     * Local voice-activity hit while the cat is speaking: stop the audio, drop the queue, go back to listening
     * with bargeIn's opening kept. Tasks are only cancelled by an explicit spoken command, never by this.
     */
    fun bargeIn()
}

/**
 * A whole round on a timer, with no audio at all: 听 → 想 → 说 → 确认 → 验证 → 完成, and [bargeIn] cuts the
 * speaking straight back to listening. It exists so the panel and the wiring can be reviewed before the real
 * controller exists; it is built into the release app on purpose, as the "panel not wired yet" preview.
 */
class FakeCallController(
    private val scope: CoroutineScope,
    private val approve: Waiting.Approve,
    /** How long each phase lasts; the gate tests shorten it. */
    private val phaseMs: Long = 2_200,
) : CallController {

    private val _state = MutableStateFlow<CallUi>(CallUi.Listening())
    override val state: StateFlow<CallUi> = _state.asStateFlow()
    private var job: Job? = null
    /** Muted is a state of its own, so the panel can draw it and TalkBack can announce it (OCR medium). */
    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()
    /** Where the script had reached when it was muted, so unmute resumes instead of restarting. */
    private var resumeAt: Int = 0
    private var phase = -1

    /** A slow breathing level, so the waveform moves without a microphone. */
    override fun level(): Float = ((System.nanoTime() % 1_400_000_000L) / 1_400_000_000f)

    fun start() {
        resumeAt = 0
        runFrom(0)
    }

    /** The scripted round, from step [from]; mute pauses it, unmute continues from where it stopped. */
    private fun runFrom(from: Int) {
        job?.cancel()
        _muted.value = false
        job = scope.launch {
            var step = from
            while (step < 5) {
                phase = step
                when (step) {
                    0 -> _state.value = CallUi.Listening()
                    1 -> _state.value = CallUi.Thinking
                    2 -> _state.value = CallUi.Speaking("好的，我打开微信，把这条消息发给「妈妈」。")
                    3 -> _state.value = CallUi.Confirm(approve, windowOpen = false)
                    4 -> _state.value = CallUi.Confirm(approve, windowOpen = true)
                }
                delay(phaseMs) // clock: call phase timing
                // Muting stops the clock rather than the sound: resume where this step left off.
                while (_muted.value) { resumeAt = step; delay(50) } // clock: mute poll
                resumeAt = step + 1
                step++
            }
            job = null
        }
    }

    private fun run(from: CallUi, block: suspend () -> Unit) {
        job?.cancel()
        _state.value = from
        job = scope.launch { block() }
    }

    /** Mute/unmute. Both sides work in every phase: the timer pauses and resumes, the panel reads [muted]. */
    override fun mute() {
        val next = !_muted.value
        _muted.value = next
        if (next) { job?.cancel(); job = null } else if (job == null && _state.value !is CallUi.Finished) runFrom(resumeAt)
    }

    override fun end() {
        job?.cancel(); job = null
        ended = true
        _state.value = CallUi.Finished("对话已结束。")
    }

    /** After End, a late tap (a queued Allow, a stale callback) must not overwrite the outcome. */
    private var ended = false

    override fun allow() {
        // Only a confirmation can be answered, and only once: a second queued tap must not restart the timer.
        if (ended || _state.value !is CallUi.Confirm) return
        job?.cancel()
        _state.value = CallUi.Verifying
        job = scope.launch {
            delay(phaseMs) // clock: call phase timing
            _state.value = CallUi.Finished("已经发给妈妈了。")
        }
    }

    override fun deny() {
        if (ended || _state.value !is CallUi.Confirm) return
        job?.cancel()
        _state.value = CallUi.Finished("好，这条消息没有发出去。")
    }

    override fun retry() { ended = false; start() }

    override fun bargeIn() {
        // Only speech can be interrupted. Anywhere else (Confirm, Verifying) it is not a command, and cancelling
        // the only job there would leave the panel "listening" forever.
        if (_state.value !is CallUi.Speaking) return
        // The owner spoke over the cat: stop this turn and start the next one, rather than sitting in Listening.
        runFrom(0)
    }
}
