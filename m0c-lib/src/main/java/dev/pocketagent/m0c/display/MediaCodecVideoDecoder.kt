package dev.pocketagent.m0c.display

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer

/**
 * M01b: the platform H.264 decoder behind [LiveVideoChannel].
 *
 * The channel decides *whether* a frame may be decoded; this class does the decoding, and it is deliberately the
 * only Android-dependent part of the video path so the decisions stay host-testable. It is a thin adapter:
 *
 *  - **configure** builds `video/avc` and, when the latest SPS/PPS is known (the channel gets it from the stream's
 *    config frame), sets it as `csd-0`. If the config only arrives after configure, it is queued as a
 *    `BUFFER_FLAG_CODEC_CONFIG` input buffer instead;
 *  - **feed** is non-blocking: when the codec has no free input buffer it returns false, and the channel keeps only
 *    the newest frame rather than growing a queue;
 *  - **drain** is its own daemon thread: dequeue output, render it (`releaseOutputBuffer(index, true)`), repeat;
 *  - **release** is idempotent and joins the drain thread before stopping the codec, so a reconfigured surface
 *    cannot share a codec with the previous one.
 *
 * Not unit-testable on the host (MediaCodec is platform-only); the channel's tests use a fake decoder and the
 * device leg (main control, 5560) is what proves rendering.
 */
class MediaCodecVideoDecoder : LiveVideoChannel.VideoDecoder {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var drain: Thread? = null

    @Volatile
    private var running = false

    /** The latest SPS/PPS from the stream; may arrive before or after [configure]. */
    @Volatile
    private var config: ByteArray? = null

    /**
     * Remembers the codec config. Called before [configure] it becomes `csd-0`; called after, it is queued as a
     * codec-config input buffer so the running decoder can pick up a new parameter set.
     */
    override fun config(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        config = bytes
        val active = synchronized(lock) { codec } ?: return
        if (running) queueConfig(active, bytes)
    }

    override fun configure(surface: Surface, width: Int, height: Int) {
        // A new surface needs its own codec instance: the previous output belongs to the previous window.
        release()
        val format = MediaFormat.createVideoFormat(MIME, width, height)
        config?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
        val created = MediaCodec.createDecoderByType(MIME)
        try {
            created.configure(format, surface, null, 0)
            created.start()
        } catch (refused: RuntimeException) {
            // A codec that never started still holds a hardware instance; give it back before reporting.
            runCatching { created.release() }
            throw refused
        }
        synchronized(lock) {
            codec = created
            running = true
            drain = Thread({ drainLoop(created) }, "pa-live-decode").apply { isDaemon = true }
        }
        synchronized(lock) { drain?.start() }
    }

    override fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean {
        val active = synchronized(lock) { codec } ?: return false
        if (!running || bytes.isEmpty()) return false
        val index = runCatching { active.dequeueInputBuffer(0) }.getOrNull() ?: return false
        if (index < 0) return false
        val buffer = runCatching { active.getInputBuffer(index) }.getOrNull()
        if (buffer == null || buffer.capacity() < bytes.size) {
            // Give the dequeued slot back rather than leaking it; the channel will retry with a newer frame.
            runCatching { active.queueInputBuffer(index, 0, 0, 0, 0) }
            return false
        }
        buffer.clear()
        buffer.put(bytes)
        return runCatching {
            active.queueInputBuffer(
                index,
                0,
                bytes.size,
                presentationTimeUs,
                if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            true
        }.getOrDefault(false)
    }

    override fun release() {
        running = false
        val active = synchronized(lock) { codec.also { codec = null } }
        val thread = synchronized(lock) { drain.also { drain = null } }
        thread?.interrupt()
        runCatching { thread?.join(250) }
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
    }

    /** Renders every decoded frame on the configured surface until [release] stops the loop. */
    private fun drainLoop(active: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                active.dequeueOutputBuffer(info, 10_000)
            } catch (t: Throwable) {
                return
            }
            if (index >= 0) {
                // true renders it on the surface; the buffer is the codec's to recycle afterwards.
                runCatching { active.releaseOutputBuffer(index, true) }
            }
            // INFO_TRY_AGAIN_LATER / INFO_OUTPUT_FORMAT_CHANGED / INFO_OUTPUT_BUFFERS_CHANGED: nothing to render.
        }
    }

    private fun queueConfig(active: MediaCodec, bytes: ByteArray) {
        val index = runCatching { active.dequeueInputBuffer(0) }.getOrNull() ?: return
        if (index < 0) return
        val buffer = runCatching { active.getInputBuffer(index) }.getOrNull()
        if (buffer == null || buffer.capacity() < bytes.size) {
            runCatching { active.queueInputBuffer(index, 0, 0, 0, 0) }
            return
        }
        buffer.clear()
        buffer.put(bytes)
        runCatching {
            active.queueInputBuffer(index, 0, bytes.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
    }

    companion object {
        /** The only codec this app's helper produces. */
        const val MIME = "video/avc"
    }
}
