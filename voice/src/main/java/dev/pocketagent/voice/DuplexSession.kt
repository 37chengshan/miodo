package dev.pocketagent.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One mic-in / speaker-out turn, as a state machine over frames.
 *
 * ```
 *   Listening ──startMs speech──▶ Collecting ──endSilenceMs silence──▶ emit utterance
 *       ▲                              │
 *       │                              └── maxUtteranceMs ──▶ emit (truncated)
 *       │
 *   Speaking ──bargeFrames over echo allowance──▶ StopPlayback ──▶ Listening (+ pre-roll kept)
 * ```
 *
 * What it deliberately does **not** own: the microphone, the recognizer, the network. [onFrame]
 * takes a frame and returns what to do; [attach] takes the playback that is currently speaking. That
 * keeps every rule testable with synthetic PCM and no device, which is the whole point of the task.
 *
 * The barge-in path and the listening path share one [UtteranceSegmenter], because they are the same
 * sentence: the pre-roll that started the barge-in *is* the beginning of the user's utterance.
 */
class DuplexSession(
    val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val vad: Vad = EnergyVad(),
    private val gate: BargeInGate = BargeInGate(config, vad),
    private val detector: BargeInDetector = BargeInDetector(config, gate),
) {

    /** What the caller must do after a frame. */
    sealed interface Event {
        /** Keep feeding frames. */
        data object None : Event

        /** A sentence finished: hand it to the recognizer. */
        data class UtteranceReady(val pcm: ShortArray, val truncated: Boolean) : Event

        /**
         * Stop the playback now (the user is talking over the cat). The frames already kept for the
         * barge-in pre-roll continue into the user's utterance, so no first syllable is lost.
         */
        data class BargeIn(val playback: Playback) : Event

        /** Both happened on one frame: stop, and the sentence the user just finished is ready. */
        data class BargeInAndUtterance(
            val playback: Playback,
            val pcm: ShortArray,
            val truncated: Boolean,
        ) : Event
    }

    private val segmenter = UtteranceSegmenter(config)
    private val tailHangover = EchoHangover(config.frames(BargeInDetector.DEFAULT_HANGOVER_MS))
    private val effectState = MutableStateFlow(EffectStates(EffectState.Unavailable, EffectState.Unavailable))
    private val playingState = MutableStateFlow(false)

    /** The platform's honest answer about AEC/NS; [AudioRecordFrames.effects] feeds this. */
    val effects: StateFlow<EffectStates> = effectState.asStateFlow()

    /** True between [attach] and the playback reaching a terminal state. */
    val speaking: StateFlow<Boolean> = playingState.asStateFlow()

    private var playback: Playback? = null
    private var tailFramesLeft = 0

    /** Copies the source's effect report in, so a panel only has to read one flow. */
    fun observeEffects(source: FrameSource) {
        effectState.value = source.effects
    }

    /**
     * Makes [playback] the sentence being spoken. Its [Playback.level] is the far-end reference from
     * this frame on, and a barge-in is allowed to stop it.
     */
    fun attach(playback: Playback) {
        this.playback = playback
        playingState.value = true
        tailFramesLeft = 0
        tailHangover.reset()
        detector.reset()
    }

    /** The playback ended on its own (Done/Stopped/Failed): open the residual-echo tail window. */
    fun released() {
        playback = null
        playingState.value = false
        detector.reset()
        tailFramesLeft = config.tailFrames
    }

    /**
     * One frame. [pcm] holds [count] samples; the rest is undefined.
     *
     * Returns [Event.BargeIn] exactly once per attached playback: after that the caller stops the
     * playback and calls [released], and the frames that follow belong to the user's sentence.
     */
    fun onFrame(pcm: ShortArray, count: Int = pcm.size): Event {
        val playback = playback
        val settled = if (tailFramesLeft > 0) BargeInGate.TailState.Settling else BargeInGate.TailState.None
        if (tailFramesLeft > 0) tailFramesLeft--

        if (playback == null) {
            val tailLevel = if (settled == BargeInGate.TailState.Settling) tailHangover.update(0f) else {
                tailHangover.reset()
                0f
            }
            val segmenterSpeech = isSegmenterSpeech(pcm, count, tailLevel, settled)
            segmenter.accept(pcm, count, segmenterSpeech)?.let { finished ->
                return Event.UtteranceReady(finished.pcm, finished.truncated)
            }
            return Event.None
        }

        val level = playback.level.value
        if (level <= 0f && playback.state.value.terminal()) {
            // The sentence finished between frames; nothing to barge into.
            released()
            val afterEndSettled = if (tailFramesLeft > 0) BargeInGate.TailState.Settling else BargeInGate.TailState.None
            if (tailFramesLeft > 0) tailFramesLeft--
            val tailLevel = if (afterEndSettled == BargeInGate.TailState.Settling) tailHangover.update(0f) else 0f
            val segmenterSpeech = isSegmenterSpeech(pcm, count, tailLevel, afterEndSettled)
            segmenter.accept(pcm, count, segmenterSpeech)?.let { finished ->
                return Event.UtteranceReady(finished.pcm, finished.truncated)
            }
            return Event.None
        }

        tailHangover.update(level)

        // The ring always ends at this frame, so a barge-in that fires here has the user's first
        // syllable in it — including the frames that played before the threshold was reached.
        segmenter.accept(pcm, count, speech = false)

        val action = detector.observe(
            pcm = pcm,
            count = count,
            playbackLevel = level,
            preRoll = segmenter.preRoll(),
            tail = settled,
        )
        if (action is BargeInDetector.Action.StopPlayback) {
            // The kept pre-roll becomes the head of the user's sentence; this frame is already in it.
            segmenter.beginFromPreRoll()
            return Event.BargeIn(playback)
        }
        return Event.None
    }

    /** The segmenter's own VAD answer: echo-aware, so the cat's voice is not collected as speech. */
    private fun isSegmenterSpeech(
        pcm: ShortArray,
        count: Int,
        playbackLevel: Float,
        tail: BargeInGate.TailState,
    ): Boolean = gate.decide(
        pcm = pcm,
        count = count,
        playbackLevel = playbackLevel,
        tail = tail,
    ).isSpeech

    /** Ends the session: no utterance is emitted, everything is dropped. */
    fun reset() {
        discardCapture()
        tailHangover.reset()
        playback = null
        playingState.value = false
        tailFramesLeft = 0
    }

    /** Discards the current utterance and pre-roll while leaving any playback attached. */
    fun discardCapture() {
        segmenter.reset()
        detector.reset()
    }

    /** The current sentence so far, for a live "we hear you" bar. Null when nothing is collecting. */
    fun liveSamples(): Int = segmenter.collectedSamples

    /** Non-destructive PCM snapshot of the utterance currently being spoken, for live streaming captions. */
    fun liveSnapshot(maxSamples: Int = Int.MAX_VALUE): ShortArray = segmenter.snapshot(maxSamples)
}
