package dev.pocketagent.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * The real output: a streaming [AudioTrack] at the rate the server reported.
 *
 * Sized for latency, not throughput: the buffer is 4× the minimum (≈150 ms at 24 kHz, ~60 ms at
 * 8 kHz), so a stop is heard as immediate silence rather than a queue draining. [AudioTrack] is
 * created lazily on [play]; every method is safe to call after [release] (a playback may be stopped
 * mid-write from the UI thread), where writes report 0 instead of throwing.
 *
 * The usage is a constructor argument because the right answer depends on the route: the voice-chat
 * demo wants the communication path (`VOICE_COMMUNICATION` + `MODE_IN_COMMUNICATION`, AEC-friendly),
 * while a plain read-aloud wants the assistant path. The controller picks it; this class only obeys.
 */
class AudioTrackSink(
    override val sampleRate: Int,
    private val usage: Int = AudioAttributes.USAGE_ASSISTANT,
    private val bufferMultiplier: Int = 4,
) : AudioSink {

    private val lock = Any()
    private val head = HeadCounter()
    private var track: AudioTrack? = null
    private var framesWritten = 0L
    private var bufferFrames = 0
    private var dead = false

    override fun play(): Unit = synchronized(lock) {
        if (dead || track != null) return
        val minBytes = try {
            AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (e: Exception) {
            -1
        }
        if (minBytes <= 0) {
            dead = true
            return
        }
        val bytes = minBytes * bufferMultiplier
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes(usage))
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            dead = true
            return
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { created.release() }
            dead = true
            return
        }
        bufferFrames = created.bufferSizeInFrames
        track = created
        runCatching { created.play() }.onFailure { dead = true }
        Unit
    }

    /**
     * Back-pressure, bounded. `WRITE_BLOCKING` would be the natural call, but on a route that never
     * consumes (a device that refused to start the track, a headset pulled out mid-sentence) it
     * blocks the writer forever: no `Done`, no `Failed`, and `stop()` cannot report silence because
     * the audio thread is wedged. So this writes non-blocking and waits, and gives up after
     * [STALL_MS] of no progress — reported as 0 accepted frames, which the playback treats as "the
     * output stopped taking audio" rather than as a finished sentence.
     */
    override fun write(pcm: ShortArray, count: Int): Int {
        var written = 0
        var idleMs = 0L
        while (written < count) {
            val current = synchronized(lock) { if (dead) null else track } ?: break
            val accepted = runCatching {
                current.write(pcm, written, count - written, AudioTrack.WRITE_NON_BLOCKING)
            }.getOrElse { -1 }
            if (accepted < 0) break
            if (accepted > 0) {
                written += accepted
                idleMs = 0
                synchronized(lock) { framesWritten += accepted }
                continue
            }
            if (idleMs >= STALL_MS) break
            try {
                Thread.sleep(5)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            idleMs += 5
        }
        return written
    }

    override fun framesWritten(): Long = synchronized(lock) { framesWritten }

    override fun playbackHeadFrames(): Long = synchronized(lock) {
        val current = track ?: return 0
        val raw = runCatching { current.playbackHeadPosition.toLong() }.getOrDefault(0L)
        head.advance(raw, bufferFrames)
    }

    override fun pauseAndFlush() {
        val current = synchronized(lock) {
            dead = true
            track
        } ?: return
        // Order matters: pause first so no frame slips out between flush and the stop flag.
        runCatching { current.pause() }
        runCatching { current.flush() }
    }

    override fun release() {
        val current = synchronized(lock) {
            dead = true
            val held = track
            track = null
            held
        } ?: return
        runCatching { current.pause() }
        runCatching { current.flush() }
        runCatching { current.release() }
    }

    companion object {

        /**
         * The one entry point the engines use. [usage] is the configurable part the spec asks for:
         * `USAGE_ASSISTANT` for plain read-aloud (media volume), `USAGE_VOICE_COMMUNICATION` with
         * [bufferMultiplier] 3 for the voice-chat path, where the route must match AEC and a stop
         * must be heard within one small buffer.
         */
        fun factory(
            usage: Int = AudioAttributes.USAGE_ASSISTANT,
            bufferMultiplier: Int = 4,
        ): AudioSinkFactory = AudioSinkFactory { rate -> AudioTrackSink(rate, usage, bufferMultiplier) }

        /** How long a track may accept nothing before the writer gives up on it. */
        private const val STALL_MS = 1_000L

        private fun attributes(usage: Int): AudioAttributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
