package dev.pocketagent.m0c.display

import java.io.IOException
import java.io.InputStream

/**
 * M01b: reads the helper's H.264 stream off its loopback socket.
 *
 * Wire format per frame, as `Main.java`'s encoder writes it:
 *
 * ```
 * [1 byte flags][4 byte payload length][8 byte pts us][payload]   all big endian
 * ```
 *
 * `flags` bit 0 marks a codec-config access unit (SPS/PPS — not a picture) and bit 1 a key frame. The reader
 * treats the two differently: config goes to [onConfig] so the decoder can be primed, pictures go to [onFrame] with
 * their flags intact.
 *
 * Three rules, because this is the one place a broken stream could turn into unbounded memory or a ghost picture:
 *
 *  - **partial reads are normal**: a socket read can end anywhere, so a header and a payload are each read to their
 *    declared length rather than trusting one `read`;
 *  - **a bad length closes the stream**: zero, negative (the high bit set) or larger than [MAX_FRAME_BYTES] is a
 *    broken helper, and nothing is allocated for it;
 *  - **stop is final**: [stop] closes the input, and no callback is invoked after it. A reader belonging to a lease
 *    that ended must not paint a late frame into the next task's window.
 *
 * The reader does not know which run it belongs to; the adapter that owns it binds the callbacks to a run id and
 * checks liveness. This class is pure JVM so the framing rules are testable without a socket or a codec.
 */
class LiveStreamReader(
    private val input: InputStream,
    /** A codec-config frame (SPS/PPS). Never followed by [onFrame] for the same access unit. */
    private val onConfig: (ByteArray) -> Unit = {},
    /** One picture. [Frame.keyFrame] is already decoded from the flags. */
    private val onFrame: (Frame) -> Unit = {},
) {

    /** One access unit off the stream. */
    data class Frame(val flags: Int, val ptsUs: Long, val bytes: ByteArray) {
        val keyFrame: Boolean get() = HelperProtocol.isKeyFrame(flags)
    }

    /** How the read ended. `Error` carries a wire word, never a user-facing sentence. */
    sealed interface End {
        /** The peer closed cleanly at a frame boundary. */
        data object Eof : End

        /** [stop] was called (a closed socket unblocks the read). */
        data object Stopped : End

        /** The stream was malformed or truncated: [reason] is for the log. */
        data class Error(val reason: String) : End
    }

    @Volatile
    private var stopped = false

    /**
     * Stops the reader and unblocks a thread inside `read` by closing the input.
     *
     * Safe to call more than once and from any thread. No [onFrame]/[onConfig] callback runs after it returns.
     */
    fun stop() {
        stopped = true
        runCatching { input.close() }
    }

    /**
     * Reads until the stream ends. Blocking; call it on its own thread.
     *
     * Closes the input on every exit, so a helper socket is not left open when the read fails.
     */
    fun run(): End {
        try {
            while (!stopped) {
                val header = try {
                    readExact(HelperProtocol.FRAME_HEADER_BYTES)
                } catch (e: EndOfStream) {
                    return when {
                        stopped -> End.Stopped
                        e.partial == 0 -> End.Eof
                        else -> End.Error("truncated_header")
                    }
                }
                if (stopped) return End.Stopped
                val parsed = HelperProtocol.readHeader(header) ?: return End.Error("bad_frame_header")
                if (parsed.payloadLength > MAX_FRAME_BYTES) return End.Error("oversize_frame")

                val payload = try {
                    readExact(parsed.payloadLength)
                } catch (e: EndOfStream) {
                    return if (stopped) End.Stopped else End.Error("truncated_frame")
                }
                if (stopped) return End.Stopped

                if (HelperProtocol.isConfigFrame(parsed.flags)) {
                    onConfig(payload)
                } else {
                    onFrame(Frame(parsed.flags, parsed.ptsUs, payload))
                }
            }
            return End.Stopped
        } finally {
            runCatching { input.close() }
        }
    }

    /** An EOF or a failed read, with how many bytes of the current read had arrived. */
    private class EndOfStream(val partial: Int) : Exception()

    private fun readExact(size: Int): ByteArray {
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            if (stopped) throw EndOfStream(at)
            val read = try {
                input.read(out, at, size - at)
            } catch (t: IOException) {
                throw EndOfStream(at)
            }
            if (read <= 0) throw EndOfStream(at)
            at += read
        }
        return out
    }

    companion object {
        /**
         * 4 MiB: a 1080p key frame at the helper's 12 Mbit/s ceiling is well under a megabyte, and a frame larger
         * than this is a broken stream, not a picture worth allocating for.
         */
        const val MAX_FRAME_BYTES: Int = 4 * 1024 * 1024
    }
}
