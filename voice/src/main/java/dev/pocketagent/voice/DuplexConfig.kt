package dev.pocketagent.voice

/**
 * Every knob of the full-duplex audio path in one place, so a device session can tune it without
 * touching logic. Defaults are the values VOICE-CHAT §3 proposes for the first real-phone pass; they
 * are *starting points*, not measurements — the acoustic defaults are what P0 exists to replace.
 *
 * Times are milliseconds and frames are counted from [frameMs], so a config is consistent by
 * construction: change [frameMs] and every derived count follows.
 */
data class DuplexConfig(
    /** 16 kHz mono PCM16, the rate both speech engines and the services want. */
    val sampleRate: Int = 16_000,

    /** 10–20 ms per frame: short enough for a 130 ms barge-in decision, long enough to stay cheap. */
    val frameMs: Int = 20,

    /** Continuous near-end speech before an utterance starts. */
    val startMs: Int = 120,

    /** Continuous silence before an utterance ends — a natural sentence pause, not a word gap. */
    val endSilenceMs: Int = 550,

    /** Audio kept from *before* the start trigger, so the first syllable is never clipped. */
    val preRollMs: Int = 280,

    /** Continuous near-end speech before a playing sentence is interrupted. */
    val bargeMs: Int = 130,

    /** After playback ends, how long the stricter "residual echo" threshold applies. */
    val tailMs: Int = 200,

    /**
     * Absolute speech floor, linear RMS (0..1 full scale). Below this nothing is speech, no matter
     * what the speaker is doing. 0.015 is roughly a quiet room's noise floor on a phone mic.
     */
    val energyFloor: Float = 0.015f,

    /**
     * How much of the speaker's own level can come back as echo, as a multiple of the measured
     * playback level. 1.0 means "assume the worst: everything we play returns at full level"; the
     * default is slightly above 1 because AEC residual plus room gain can exceed the far-end level.
     */
    val echoFactor: Float = 1.5f,

    /** Extra safety on [echoFactor] for [tailMs] after playback stops, while the room settles. */
    val tailBoost: Float = 2.0f,

    /** A single utterance is cut here; the service limit is 120 s, so this is the same bound. */
    val maxUtteranceMs: Int = AsrLimits.MAX_SECONDS * 1000,
) {

    init {
        require(frameMs in 5..40) { "frameMs must be 5..40" }
        require(sampleRate * frameMs % 1000 == 0) { "frameMs must divide a whole number of samples" }
        require(startMs > 0 && endSilenceMs > 0 && preRollMs >= 0) { "durations must be positive" }
        require(bargeMs > 0 && tailMs >= 0) { "barge/tail durations must be positive" }
        require(energyFloor >= 0f && echoFactor >= 0f && tailBoost >= 1f) { "levels must be sane" }
        require(maxUtteranceMs in 1..AsrLimits.MAX_SECONDS * 1000) { "max utterance over the service limit" }
    }

    val frameSamples: Int get() = sampleRate * frameMs / 1000

    val startFrames: Int get() = frames(startMs)
    val endSilenceFrames: Int get() = frames(endSilenceMs)
    val preRollFrames: Int get() = frames(preRollMs)
    val bargeFrames: Int get() = frames(bargeMs)
    val tailFrames: Int get() = frames(tailMs)
    val preRollSamples: Int get() = preRollFrames * frameSamples
    val maxUtteranceSamples: Int get() = maxUtteranceMs * sampleRate / 1000

    /** Frames needed to cover [ms]; rounding up, because a 130 ms rule must not fire at 120 ms. */
    fun frames(ms: Int): Int = if (ms <= 0) 0 else (ms + frameMs - 1) / frameMs

    companion object {
        /** What the voice panel uses unless a device session says otherwise. */
        val DEFAULT = DuplexConfig()
    }
}

/**
 * Two level scales, and the conversion between them.
 *
 * - **linear**: root-mean-square over full scale, 0..1. This is what the echo gate compares, because
 *   subtraction only means something on a linear scale.
 * - **display**: the curve [RecordingCap.level] produces (√rms × 1.4, clamped). Both waveforms in
 *   the panel use it, so listening and speaking bars look like one product.
 *
 * A level that has arrived at 1.0 on the display scale was clamped, so its true rms is anywhere from
 * 0.51 up. Converting back therefore returns that minimum: over-estimating echo is the safe direction
 * for a gate (it delays a real barge-in by a few frames) while under-estimating makes the cat
 * interrupt itself.
 */
object FrameLevels {

    /** Linear RMS of the first [count] samples; 0 for an empty or all-zero frame. */
    fun linear(pcm: ShortArray, count: Int = pcm.size): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (index in 0 until count) {
            val value = pcm[index].toDouble()
            sum += value * value
        }
        return (kotlin.math.sqrt(sum / count) / 32_768.0).toFloat().coerceIn(0f, 1f)
    }

    /**
     * The display curve, identical to what the recorder feeds the listening waveform: √rms × 1.4,
     * clamped. Computed over the first [count] samples in place — the audio path never copies a frame
     * just to measure it.
     */
    fun display(pcm: ShortArray, count: Int = pcm.size): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (index in 0 until count) {
            val value = pcm[index].toDouble()
            sum += value * value
        }
        val rms = kotlin.math.sqrt(sum / count) / 32_768.0
        return (kotlin.math.sqrt(rms) * CURVE_GAIN).coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * A [Playback.level] (display scale) as linear RMS. Exact below the clamp; at the clamp it
     * returns the smallest rms that could have produced it.
     */
    fun linearFromPlayback(level: Float): Float {
        val curved = level.coerceIn(0f, 1f) / CURVE_GAIN
        return (curved * curved).coerceIn(0f, 1f)
    }

    /** The inverse of [linearFromPlayback], for tests and for anyone holding a linear value. */
    fun displayFromLinear(linear: Float): Float =
        (kotlin.math.sqrt(linear.coerceIn(0f, 1f)) * CURVE_GAIN).coerceIn(0f, 1f)

    /** [RecordingCap.level]'s 1.4 curve; named so the inversion above cannot drift from it. */
    private const val CURVE_GAIN = 1.4f
}
