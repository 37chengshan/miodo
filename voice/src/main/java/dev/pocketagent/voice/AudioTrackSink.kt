package dev.pocketagent.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The real output: a streaming [AudioTrack] at the rate the server reported.
 *
 * Sized for latency, not throughput: the buffer is a few times the minimum (≈150 ms at 24 kHz), so a
 * stop is heard as immediate silence rather than a queue draining. The track is created on [play];
 * every method is safe after [release], and safe to call while another thread is inside [write].
 *
 * ## The write/stop contract
 *
 * `AudioTrack.write` is a blocking-ish native call. Holding a lock across it is what made an earlier
 * version unable to stop a full track; instead this class uses one atomic [dead] flag and relies on
 * two documented facts: `pause()`+`flush()` are safe while a write is in flight, and a write that
 * loses the race simply delivers samples nobody hears.
 *
 * So [pauseAndFlush] does three things in order — stop accepting writes, pause, flush — and every
 * [write] first checks whether writes are still accepted. A frame that slips out between the check
 * and the flush is in the buffer the flush discards, which is why "no old frame is *heard*" holds
 * even though "no old frame is *written*" cannot be guaranteed against a callback already in native
 * code. The invariant the engine relies on is the former.
 */
class AudioTrackSink(
    override val sampleRate: Int,
    usage: Int = AudioAttributes.USAGE_ASSISTANT,
    bufferMultiplier: Int = DEFAULT_BUFFER_MULTIPLIER,
    val forCall: Boolean = false,
) : AudioSink {

    /** Effective [AudioAttributes] usage: voice-call mode forces `USAGE_VOICE_COMMUNICATION` for hardware AEC. */
    internal val effectiveUsage: Int =
        if (forCall && usage == AudioAttributes.USAGE_ASSISTANT) AudioAttributes.USAGE_VOICE_COMMUNICATION else usage

    internal val effectiveBufferMultiplier: Int =
        if (forCall && bufferMultiplier == DEFAULT_BUFFER_MULTIPLIER) CALL_BUFFER_MULTIPLIER else bufferMultiplier

    /**
     * True once silence was requested or the track was released: from then on [write] returns 0 and
     * [play] does nothing, which is what makes "stop" a promise rather than a request.
     */
    private val dead = AtomicBoolean(false)

    private val head = HeadCounter()
    private val lock = Any()
    private var track: AudioTrack? = null
    private var framesWritten = 0L

    override fun play() {
        if (dead.get()) return
        synchronized(lock) {
            if (dead.get() || track != null) return
            val created = open() ?: run {
                dead.set(true)
                return
            }
            // A streaming track's default start threshold is its whole buffer, so a sentence shorter
            // than the buffer would never start playing: it would sit queued until release.
            runCatching { created.setStartThresholdInFrames(1) }
            track = created
            runCatching { created.play() }.onFailure { dead.set(true) }
        }
    }

    private fun open(): AudioTrack? {
        val minBytes = try {
            AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (e: Exception) {
            -1
        }
        if (minBytes <= 0) return null
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(effectiveUsage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBytes * effectiveBufferMultiplier)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            return null
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { created.release() }
            return null
        }
        return created
    }

    /**
     * One non-blocking write of [count] frames from [pcm].
     *
     * Returns the frames accepted (0 when the track is full for now), or a negative value when the
     * track is gone. **Never blocks**: the engine's writer owns the retry loop and its deadline,
     * because a blocking call here is a thread that cannot be stopped.
     */
    override fun write(pcm: ShortArray, count: Int): Int {
        if (dead.get() || count <= 0) return 0
        val current = synchronized(lock) { track } ?: return -1
        return runCatching {
            current.write(pcm, 0, count, AudioTrack.WRITE_NON_BLOCKING)
        }.getOrElse { -1 }
            .also { accepted -> if (accepted > 0) synchronized(lock) { framesWritten += accepted } }
    }

    override fun framesWritten(): Long = synchronized(lock) { framesWritten }

    /**
     * The rendered position, monotonic across the track's 32-bit wrap.
     *
     * A failure to read it returns the last known value rather than 0: a transient error must not
     * look like "nothing has played", which would turn a working sentence into a fallback.
     */
    override fun playbackHeadFrames(): Long = synchronized(lock) {
        val current = track ?: return head.frames
        val raw = runCatching { current.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrNull()
            ?: return head.frames
        head.advance(raw)
    }

    /**
     * The immediate silence of invariant 3: refuse further writes first, then pause and flush.
     *
     * Safe from any thread, including while [write] is inside native code; safe to call twice. After
     * it returns, nothing this sink is asked to write can be heard.
     */
    override fun pauseAndFlush() {
        dead.set(true)
        val current = synchronized(lock) {
            head.reset()
            track
        } ?: return
        // Pause before flush: a frame released between the two would otherwise be audible.
        runCatching { current.pause() }
        runCatching { current.flush() }
    }

    override fun release() {
        dead.set(true)
        val current = synchronized(lock) {
            val held = track
            track = null
            held
        } ?: return
        runCatching { current.pause() }
        runCatching { current.flush() }
        runCatching { current.release() }
    }

    companion object {
        const val DEFAULT_BUFFER_MULTIPLIER = 4
        const val CALL_BUFFER_MULTIPLIER = 2

        /** Resolves the [AudioAttributes] usage for call vs plain read-aloud playback. */
        fun usageFor(forCall: Boolean): Int =
            if (forCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT

        /** Resolves the buffer multiplier (tighter in call mode for faster barge-in silence). */
        fun bufferMultiplierFor(forCall: Boolean): Int =
            if (forCall) CALL_BUFFER_MULTIPLIER else DEFAULT_BUFFER_MULTIPLIER

        /**
         * The one entry point the engines use. [usage] is the configurable part: `USAGE_ASSISTANT` for
         * plain read-aloud, `USAGE_VOICE_COMMUNICATION` with a smaller multiplier when [forCall] is true
         * so hardware AEC receives the far-end reference and stops are heard inside one small buffer.
         */
        fun factory(
            usage: Int = AudioAttributes.USAGE_ASSISTANT,
            bufferMultiplier: Int = DEFAULT_BUFFER_MULTIPLIER,
            forCall: Boolean = false,
        ): AudioSinkFactory = AudioSinkFactory { rate -> AudioTrackSink(rate, usage, bufferMultiplier, forCall) }
    }
}
