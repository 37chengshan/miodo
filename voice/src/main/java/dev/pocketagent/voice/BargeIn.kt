package dev.pocketagent.voice

/**
 * Decides whether a frame is the user speaking *over* the cat, as opposed to the cat's own voice
 * coming back through the microphone.
 *
 * The gate is a comparison on a linear scale, because that is the only scale where subtraction is
 * meaningful:
 *
 * ```
 * local        = this frame's linear rms
 * farEnd       = playback level, display scale → linear (FrameLevels.linearFromPlayback)
 * allowedEcho  = farEnd × echoFactor   (× tailBoost while a sentence has just ended)
 * speech       = local > energyFloor  ∧  local > allowedEcho
 * ```
 *
 * **The honest limitation, stated where the decision is made:** with the speakerphone this can never
 * be exact. AEC reports nothing back, the room's gain is unknown, and a loud user plus a loud cat can
 * land on the same numbers as a quiet user alone. That is why the rule is two-sided — an absolute
 * floor *and* an echo allowance — and why the tail window (right after playback stops) only raises
 * the bar instead of dropping frames: the user's first syllable after a sentence must not be eaten.
 *
 * [TailState] is the whole story of the last sentence's echo, so the caller does not have to track
 * time itself.
 */
class BargeInGate(
    private val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val vad: Vad = EnergyVad(),
) {

    /** Where the last playback stands, as the caller observed it. */
    enum class TailState {
        /** No recent playback: normal thresholds. */
        None,

        /** A sentence just ended: the room is still settling, so the threshold is boosted. */
        Settling,
    }

    /** What the gate saw in one frame, so a caller can log or draw it without recomputing. */
    data class Decision(
        val isSpeech: Boolean,
        /** The near-end level used, linear. */
        val local: Float,
        /** The echo allowance that had to be exceeded, linear (floor included). */
        val threshold: Float,
    )

    /**
     * One frame's decision.
     *
     * @param playbackLevel the live [Playback.level] (display scale) or 0 when nothing plays
     * @param tail how long ago the last sentence ended; [TailState.Settling] inside `tailMs`
     */
    fun decide(
        pcm: ShortArray,
        count: Int = pcm.size,
        playbackLevel: Float = 0f,
        tail: TailState = TailState.None,
    ): Decision {
        val local = FrameLevels.linear(pcm, count)
        val farEnd = FrameLevels.linearFromPlayback(playbackLevel)
        // The tail boost multiplies *the echo allowance*, never the absolute floor: with silence
        // playing there is no echo to be generous about, and boosting the floor would eat the user's
        // first word after every sentence — the exact failure the tail window exists to prevent.
        val boost = if (tail == TailState.Settling) config.tailBoost else 1f
        val allowedEcho = farEnd * config.echoFactor * boost
        // With nothing playing the allowance is 0, so the room still gets the absolute floor.
        val threshold = if (allowedEcho > 0f) maxOf(config.energyFloor, allowedEcho) else config.energyFloor
        return Decision(
            isSpeech = vad.isSpeech(pcm, local, threshold),
            local = local,
            threshold = threshold,
        )
    }
}

/**
 * Holds the peak far-end playback level across a short reverberation hangover window ([hangoverFrames],
 * default 200 ms) so brief pauses between TTS words or the room reverberation tail after a sentence ends
 * do not immediately drop the far-end reference to 0 and trigger self-barge-in.
 */
internal class EchoHangover(private val hangoverFrames: Int) {

    private var heldLevel: Float = 0f
    private var framesLeft: Int = 0

    val activeFrames: Int get() = framesLeft
    val currentHeldLevel: Float get() = heldLevel

    fun update(playbackLevel: Float): Float {
        if (hangoverFrames <= 0) {
            heldLevel = playbackLevel.coerceAtLeast(0f)
            framesLeft = 0
            return heldLevel
        }
        val level = playbackLevel.coerceAtLeast(0f)
        if (level > 0f) {
            if (level >= heldLevel || framesLeft == 0) {
                heldLevel = level
                framesLeft = hangoverFrames
                return level
            }
            framesLeft--
            return maxOf(level, heldLevel)
        }
        if (framesLeft > 0) {
            framesLeft--
            val kept = heldLevel
            if (framesLeft == 0) heldLevel = 0f
            return kept
        }
        heldLevel = 0f
        return 0f
    }

    fun reset() {
        heldLevel = 0f
        framesLeft = 0
    }
}

/**
 * The barge-in state machine: counts consecutive gated speech frames and fires once when they reach
 * `bargeMs`, then stays quiet until [reset] — a barge-in is one event, not a stream of them.
 *
 * Includes a 200 ms far-end reverberation hangover window ([hangoverMs]) to prevent TTS tail echo
 * from self-triggering a barge-in during brief syllable pauses or right as playback drops.
 *
 * The detector owns no playback and no microphone: [observe] in, [Action.StopPlayback] out, so the
 * caller decides what stopping means and the pre-roll handoff stays in one place.
 */
class BargeInDetector(
    private val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val gate: BargeInGate = BargeInGate(config),
    private val hangoverMs: Int = DEFAULT_HANGOVER_MS,
) {

    /** What the caller must do after a frame. */
    sealed interface Action {
        /** Nothing yet. */
        data object Ignore : Action

        /**
         * The user is talking over the cat: stop the playback, then hand [preRoll] (the audio from
         * *before* the trigger) to the utterance segmenter. Dropping the pre-roll is what makes a
         * barge-in lose its first syllable.
         */
        data class StopPlayback(val preRoll: ShortArray, val triggerLevel: Float) : Action
    }

    private val echoHangover = EchoHangover(config.frames(hangoverMs))
    private var speakingFrames = 0
    private var fired = false

    /** True once a barge-in was reported and until [reset]: further frames are not re-reported. */
    val triggered: Boolean get() = fired

    /**
     * Feeds one frame while playback is running.
     *
     * @param preRoll audio ending at this frame, oldest first — the segmenter's ring buffer
     */
    fun observe(
        pcm: ShortArray,
        count: Int,
        playbackLevel: Float,
        preRoll: ShortArray,
        tail: BargeInGate.TailState = BargeInGate.TailState.None,
    ): Action {
        if (fired) return Action.Ignore
        val effectivePlayback = echoHangover.update(playbackLevel)
        val effectiveTail = if (playbackLevel <= 0f && effectivePlayback > 0f) {
            BargeInGate.TailState.Settling
        } else {
            tail
        }
        val decision = gate.decide(pcm, count, effectivePlayback, effectiveTail)
        speakingFrames = if (decision.isSpeech) speakingFrames + 1 else 0
        if (speakingFrames < config.bargeFrames) return Action.Ignore
        fired = true
        return Action.StopPlayback(preRoll.copyOf(), decision.local)
    }

    /** After a stop, a sentence end, or a new turn: the next barge-in counts from zero. */
    fun reset() {
        speakingFrames = 0
        fired = false
        echoHangover.reset()
    }

    /** Speech frames seen since the last reset, for the UI's "is the user talking" hint. */
    val progress: Int get() = speakingFrames

    companion object {
        /** 200 ms room reverberation hangover window to prevent TTS tail echo from triggering barge-in. */
        const val DEFAULT_HANGOVER_MS = 200
    }
}
