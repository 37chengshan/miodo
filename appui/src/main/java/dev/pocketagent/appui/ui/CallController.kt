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

    /** A slow breathing level, so the waveform moves without a microphone. */
    override fun level(): Float = ((System.nanoTime() % 1_400_000_000L) / 1_400_000_000f)

    fun start() {
        run(CallUi.Listening()) {
            delay(phaseMs)
            _state.value = CallUi.Thinking
            delay(phaseMs)
            _state.value = CallUi.Speaking("好的，我打开微信，把这条消息发给「妈妈」。")
            delay(phaseMs)
            _state.value = CallUi.Confirm(approve, windowOpen = false)
            delay(phaseMs)
            _state.value = CallUi.Confirm(approve, windowOpen = true)
        }
    }

    private fun run(from: CallUi, block: suspend () -> Unit) {
        job?.cancel()
        _state.value = from
        job = scope.launch { block() }
    }

    override fun mute() {
        if (_state.value is CallUi.Speaking) job?.cancel()
        _state.value = CallUi.Listening()
    }

    override fun end() {
        job?.cancel()
        _state.value = CallUi.Finished("对话已结束。")
    }

    override fun allow() {
        job?.cancel()
        _state.value = CallUi.Verifying
        job = scope.launch {
            delay(phaseMs)
            _state.value = CallUi.Finished("已经发给妈妈了。")
        }
    }

    override fun deny() {
        job?.cancel()
        _state.value = CallUi.Finished("好，这条消息没有发出去。")
    }

    override fun retry() { start() }

    override fun bargeIn() {
        job?.cancel()
        _state.value = CallUi.Listening()
    }
}
