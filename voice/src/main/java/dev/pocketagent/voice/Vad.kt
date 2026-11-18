package dev.pocketagent.voice

/**
 * Speech activity for one frame. A VAD only ever answers "does this frame look like speech", so the
 * hysteresis that turns frames into sentences lives in [UtteranceSegmenter], not here.
 *
 * Implementations must be cheap and allocation-free: called once per 20 ms frame, on the audio thread.
 */
fun interface Vad {
    /**
     * @param pcm the frame's samples
     * @param linearLevel that frame's linear RMS (0..1), already computed by the caller
     * @param echoThreshold the level above which this frame cannot be explained by the speaker's own
     *   output; equal to the config floor when nothing is playing. A VAD that ignores barge-in may
     *   use the plain floor instead.
     */
    fun isSpeech(pcm: ShortArray, linearLevel: Float, echoThreshold: Float): Boolean
}

/**
 * The first VAD: energy only. It is deliberately stupid — the interesting decisions (hysteresis,
 * pre-roll, echo gating) are in the segmenter and the barge detector, where they are visible and
 * testable. Swapping in Silero later means implementing this interface, nothing else.
 *
 * [floorFactor] exists for the tail window and for tests that want the same fixture to read as
 * speech or silence without touching the frame data.
 */
class EnergyVad(
    private val floorFactor: Float = 1.0f,
) : Vad {

    override fun isSpeech(pcm: ShortArray, linearLevel: Float, echoThreshold: Float): Boolean {
        if (pcm.isEmpty()) return false
        val threshold = maxOf(echoThreshold, MIN_SPEECH_FLOOR) * floorFactor
        return linearLevel > threshold
    }

    private companion object {
        /**
         * An absolute floor, so a silent room never reads as speech even when the configured echo
         * threshold is 0 (nothing playing, floor 0). −60 dBFS: below any phone microphone's noise.
         */
        const val MIN_SPEECH_FLOOR = 0.001f
    }
}
