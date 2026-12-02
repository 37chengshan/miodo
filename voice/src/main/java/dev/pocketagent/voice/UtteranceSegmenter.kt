package dev.pocketagent.voice

/**
 * Turns a frame stream into utterances: one continuous sentence, with [DuplexConfig.preRollMs] of
 * audio kept from before the trigger so the first syllable survives.
 *
 * Not thread-safe by design — the audio thread owns one instance, and [accept] is the only entry
 * point. Everything here is allocation-free per frame except the utterance being grown: a ring
 * buffer holds the pre-roll (fixed, allocated once) and the utterance grows by doubling.
 *
 * ```
 * frames:  · · ▓ ▓ ▓ ▓ ░ ░ ░ ▓ ▓ ░ ░ ░ ░ ░ · ·
 *          └pre┘└ startFrames ┘     └ endSilenceFrames ┘
 * utterance: [ pre-roll ][ speech ][ pause ][ speech ][ pause ] → emitted
 * ```
 */
class UtteranceSegmenter(private val config: DuplexConfig = DuplexConfig.DEFAULT) {

    /** A finished sentence and why it ended. */
    class Utterance(
        val pcm: ShortArray,
        /** True when [DuplexConfig.maxUtteranceMs] cut it, so the UI can say "too long". */
        val truncated: Boolean,
    ) {
        val ms: Long get() = pcm.size * 1000L / 16_000
    }

    private val ring = ShortArray(config.preRollSamples)
    private var ringAt = 0
    private var ringFilled = 0

    private var utterance = ShortArray(config.sampleRate * 2)
    private var utteranceSize = 0

    private var speechRun = 0
    private var silenceRun = 0
    private var collecting = false
    /** Samples appended since the last speech frame: the trailing pause to trim on finish. */
    private var silenceSamples = 0

    /** True while an utterance is being collected (the UI may show a live bar). */
    val active: Boolean get() = collecting

    /** Samples collected so far in the current utterance. */
    val collectedSamples: Int get() = utteranceSize

    /** Non-destructive copy of the active utterance collected so far (at most the latest [maxSamples]). */
    fun snapshot(maxSamples: Int = Int.MAX_VALUE): ShortArray {
        val current = utterance
        val size = utteranceSize
        if (!collecting || size <= 0 || maxSamples <= 0) return ShortArray(0)
        val safeEnd = minOf(size, current.size)
        val take = minOf(safeEnd, maxSamples)
        val from = (safeEnd - take).coerceAtLeast(0)
        return current.copyOfRange(from, from + take)
    }

    /**
     * Feeds one frame. Returns the finished utterance when this frame ended it, else null.
     *
     * [speech] is the VAD's answer for this frame; [echoThreshold] only affects the caller's VAD.
     *
     * The triggering frame is written to the ring before the decision, so [preRoll] already contains
     * it. When an utterance starts here, the pre-roll *is* the beginning of the sentence and this
     * frame is not appended again — one frame must never be able to appear twice in the PCM.
     */
    fun accept(pcm: ShortArray, count: Int, speech: Boolean): Utterance? {
        if (count <= 0) return null
        remember(pcm, count)

        if (!collecting) {
            speechRun = if (speech) speechRun + 1 else 0
            if (speechRun < config.startFrames) return null
            // Pre-roll ends at this frame, so it carries the first startFrames of speech with it.
            begin()
        } else {
            append(pcm, count)
        }

        if (speech) {
            silenceRun = 0
            silenceSamples = 0
        } else {
            silenceRun++
            silenceSamples += count
            if (silenceRun >= config.endSilenceFrames) {
                // The sentence ended where the trailing pause began; the pause itself is not part of
                // it, and shipping it to the recognizer only adds a tail of pure noise.
                utteranceSize = maxOf(0, utteranceSize - silenceSamples)
                return finish(truncated = false)
            }
        }

        if (utteranceSize >= config.maxUtteranceSamples) return finish(truncated = true)
        return null
    }

    /**
     * Starts an utterance from the pre-roll right now, without waiting for `startMs` of speech.
     *
     * This is the barge-in entry point: the detector has already required `bargeMs` of continuous
     * near-end speech, so the hysteresis the normal path applies has happened there. The ring already
     * ends at the current frame, so the pre-roll *is* the beginning of this sentence and the caller
     * must not append that frame again.
     */
    fun beginFromPreRoll() {
        if (collecting) return
        begin()
    }

    /** Ends whatever is collecting (a barge-in, a stop, a session end) and returns it, if any. */
    fun flush(): Utterance? = if (collecting && utteranceSize > 0) finish(truncated = false) else null

    /** Drops the current utterance and the pre-roll: the caller wants nothing from this stretch. */
    fun reset() {
        collecting = false
        utteranceSize = 0
        speechRun = 0
        silenceRun = 0
        silenceSamples = 0
        ringAt = 0
        ringFilled = 0
    }

    /** Audio from before the trigger: the segmenter's own pre-roll, oldest sample first. */
    fun preRoll(): ShortArray {
        if (ringFilled < ring.size) {
            val head = ShortArray(ringFilled)
            ring.copyInto(head, 0, 0, ringFilled)
            return head
        }
        val ordered = ShortArray(ring.size)
        val tail = ring.size - ringAt
        ring.copyInto(ordered, 0, ringAt, ring.size)
        ring.copyInto(ordered, tail, 0, ringAt)
        return ordered
    }

    private fun begin() {
        collecting = true
        utteranceSize = 0
        speechRun = 0
        silenceRun = 0
        silenceSamples = 0
        val preRoll = preRoll()
        append(preRoll, preRoll.size)
    }

    private fun finish(truncated: Boolean): Utterance {
        val out = utterance.copyOf(utteranceSize)
        collecting = false
        utteranceSize = 0
        speechRun = 0
        silenceRun = 0
        silenceSamples = 0
        return Utterance(out, truncated)
    }

    private fun remember(pcm: ShortArray, count: Int) {
        if (ring.isEmpty()) return
        var index = 0
        while (index < count) {
            val take = minOf(count - index, ring.size - ringAt)
            pcm.copyInto(ring, ringAt, index, index + take)
            ringAt = (ringAt + take) % ring.size
            ringFilled = minOf(ring.size, ringFilled + take)
            index += take
        }
    }

    private fun append(pcm: ShortArray, count: Int) {
        val needed = utteranceSize + count
        if (needed > utterance.size) {
            val grown = minOf(
                maxOf(needed, utterance.size * 2),
                config.maxUtteranceSamples + config.frameSamples,
            )
            utterance = utterance.copyOf(grown)
        }
        val take = minOf(count, utterance.size - utteranceSize)
        if (take <= 0) return
        pcm.copyInto(utterance, utteranceSize, 0, take)
        utteranceSize += take
    }
}
