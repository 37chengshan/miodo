package dev.pocketagent.m0c.display

/**
 * The line protocol between the app and the helper process.
 *
 * The helper is a separate `app_process` started by the app over its own adb shell: the app writes
 * one command per line to its stdin and reads one reply per line from its stdout. Keeping the
 * parsing here (pure, no I/O) means the framing rules are testable without a device, and both the
 * device implementation and its fakes agree on what a valid reply is.
 *
 * Replies are deliberately small lines; the only unbounded thing on the channel is a PNG path, so
 * every field is length-checked before it is used.
 */
object HelperProtocol {

    /** Largest control reply line we accept, in characters. A longer line is a broken helper, not data. */
    const val MAX_LINE_CHARS: Int = 512

    /** Largest Base64 data chunk line emitted by `frameb64`, in characters. */
    const val FRAME_B64_CHUNK_CHARS: Int = 4096

    /** Largest inline PNG payload we accept over the shell channel (bounded memory). */
    const val MAX_INLINE_PNG_BYTES: Int = 4 * 1024 * 1024

    /** Largest encoded frame we accept from the stream, in bytes (a key frame is ~a few hundred KB). */
    const val MAX_FRAME_BYTES: Int = 8 * 1024 * 1024

    /** Per-frame header: 1 byte flags, 4 bytes length, 8 bytes pts. */
    const val FRAME_HEADER_BYTES: Int = 13

    const val FRAME_FLAG_CONFIG: Int = 1
    const val FRAME_FLAG_KEY: Int = 2

    sealed interface Reply {
        /** `OK display=<id> size=<w>x<h>` — the display exists. */
        data class Ready(val displayId: Int) : Reply

        /** `STREAMING <port> fps=<n>` — the H.264 encoder is listening on loopback. */
        data class Streaming(val port: Int, val fps: Int) : Reply

        /** `FRAME <path> <w>x<h>` — a PNG still was written. */
        data class Frame(val path: String, val width: Int, val height: Int) : Reply

        /**
         * `FRAMEB64_BEGIN <bytes> <w>x<h> at=<wallMs> seq=<n>` — start of an inline Base64 PNG transfer.
         *
         * `at`/`seq` were added after vivo froze on one picture for 15 s: a static page and a stopped
         * capture pipeline produced the same bytes. The helper records when it last accepted a new image,
         * so a caller can tell "this is the newest frame, it is old" from "the capture path is stalled".
         * Older helpers omit both fields, and [capturedAtMs]/[seq] stay null.
         */
        data class FrameB64Begin(
            val byteCount: Int,
            val width: Int,
            val height: Int,
            val capturedAtMs: Long? = null,
            val seq: Int? = null,
        ) : Reply

        /** `FRAMEB64_DATA <chunk>` — one Base64 slice of an inline PNG transfer. */
        data class FrameB64Data(val chunk: String) : Reply

        /** `FRAMEB64_END` — end of an inline Base64 PNG transfer. */
        data object FrameB64End : Reply

        /** `FPS <n>` — the encoder accepted a new frame-rate ceiling. */
        data class FpsChanged(val fps: Int) : Reply

        /** `KEYFRAME` — the encoder accepted a request for an immediate I frame. */
        data object KeyFrame : Reply

        /** `RELEASED` / `STREAMSTOPPED` — the helper acknowledged a shutdown. */
        data class Stopped(val kind: String) : Reply

        /** `NOFRAME` — no picture has arrived yet. Not an error. */
        data object NoFrame : Reply

        /**
         * `HB <displayId>` — the helper's once-a-second sign of life.
         *
         * It exists so a dead app is detectable with no command in flight: the helper only learns its
         * stdout is gone by writing to it. A reply reader must skip these rather than treat one as the
         * answer it was waiting for.
         */
        data class Heartbeat(val displayId: Int) : Reply

        /**
         * `NOTE <text>` — a diagnostic line the helper emits while starting up.
         *
         * The helper reports what it decided (which flags, whether a fallback is in use) on stdout
         * before the display exists. Those lines are not answers: a reader that returned the first
         * line it saw would report "the helper is unsupported" for a helper that is working perfectly.
         */
        data class Note(val text: String) : Reply

        /** `ERROR …` / `STREAM_FAILED …` / `LAUNCH_FAILED …` — a refusal with the helper's words. */
        data class Failed(val detail: String) : Reply

        /** `MOVETASK_OK <taskId> <displayId>` — binder `moveRootTaskToDisplay` succeeded. */
        data class MoveTaskOk(val taskId: Int, val displayId: Int) : Reply

        /** `MOVETASK_ERR <reason>` — binder `moveRootTaskToDisplay` refused or threw. */
        data class MoveTaskErr(val detail: String) : Reply

        /** `TASK id=<n> display=<d> user=<u> pkg=<pkg>` — one root task from `list-tasks`. */
        data class ListedTask(val id: Int, val displayId: Int, val userId: Int, val pkg: String?) : Reply

        /** `LISTTASKS_END` — end of `list-tasks` output. */
        data object ListTasksEnd : Reply

        /** Anything else: unknown to this version, so callers must treat it as a failure. */
        data class Unexpected(val line: String) : Reply
    }

    /**
     * Parses one reply line.
     *
     * Unknown or malformed lines become [Reply.Unexpected] rather than being ignored: a helper that
     * answers something we do not understand has not proved the thing we asked for.
     */
    fun parse(line: String): Reply {
        val text = line.trim()
        if (text.isEmpty()) return Reply.Unexpected("")
        if (text.startsWith("FRAMEB64_DATA ")) {
            if (text.length > FRAME_B64_CHUNK_CHARS + 64) return Reply.Failed("reply_too_long")
            val chunk = text.removePrefix("FRAMEB64_DATA ")
            return if (chunk.isEmpty()) Reply.Failed("bad_frameb64_data") else Reply.FrameB64Data(chunk)
        }
        if (text.length > MAX_LINE_CHARS) return Reply.Failed("reply_too_long")
        if (text == "NOFRAME") return Reply.NoFrame
        if (text == "KEYFRAME") return Reply.KeyFrame
        if (text == "FRAMEB64_END") return Reply.FrameB64End
        if (text == "LISTTASKS_END") return Reply.ListTasksEnd
        if (text.startsWith("MOVETASK_OK ")) {
            val parts = text.removePrefix("MOVETASK_OK ").trim().split(Regex("""\s+"""))
            val taskId = parts.getOrNull(0)?.toIntOrNull()
            val dispId = parts.getOrNull(1)?.toIntOrNull()
            return if (taskId != null && dispId != null) Reply.MoveTaskOk(taskId, dispId) else Reply.Failed("bad_movetask_ok")
        }
        if (text.startsWith("MOVETASK_ERR ")) {
            return Reply.MoveTaskErr(text.removePrefix("MOVETASK_ERR ").trim())
        }
        if (text.startsWith("TASK ")) {
            val id = Regex("""\bid=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            val disp = Regex("""\bdisplay=(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            val user = Regex("""\buser=(-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val pkg = Regex("""\bpkg=(\S+)""").find(text)?.groupValues?.get(1)?.takeIf { it != "-" }
            return if (id != null && disp != null) Reply.ListedTask(id, disp, user, pkg) else Reply.Failed("bad_task_line")
        }
        if (text.startsWith("FRAMEB64_BEGIN ")) {
            val parts = text.split(' ')
            val byteCount = parts.getOrNull(1)?.toIntOrNull()
            val size = parts.getOrNull(2).orEmpty().split('x')
            val w = size.getOrNull(0)?.toIntOrNull()
            val h = size.getOrNull(1)?.toIntOrNull()
            var capturedAtMs: Long? = null
            var seq: Int? = null
            for (extra in parts.drop(3)) {
                when {
                    extra.startsWith("at=") -> {
                        capturedAtMs = extra.removePrefix("at=").toLongOrNull()
                        if (capturedAtMs == null || capturedAtMs < 0) return Reply.Failed("bad_frameb64_begin")
                    }
                    extra.startsWith("seq=") -> {
                        seq = extra.removePrefix("seq=").toIntOrNull()
                        if (seq == null || seq < 0) return Reply.Failed("bad_frameb64_begin")
                    }
                    // New helper fields must not break an older parser; unknown extras are ignored.
                    else -> Unit
                }
            }
            return if (byteCount == null || byteCount !in 1..MAX_INLINE_PNG_BYTES || w == null || h == null || w <= 0 || h <= 0) {
                Reply.Failed("bad_frameb64_begin")
            } else {
                Reply.FrameB64Begin(byteCount, w, h, capturedAtMs, seq)
            }
        }
        if (text.startsWith("NOTE ")) return Reply.Note(text.removePrefix("NOTE "))
        if (text == "HB" || text.startsWith("HB ")) {
            // A heartbeat that cannot name its display is a broken helper, not an answer: reporting it
            // as unknown would let a reader treat it as an unexpected (passthrough) reply.
            val id = text.removePrefix("HB").trim().toIntOrNull()
            return if (id == null || id <= 0) Reply.Failed("bad_heartbeat") else Reply.Heartbeat(id)
        }
        if (text == "RELEASED" || text == "STREAMSTOPPED") return Reply.Stopped(text)
        if (text.startsWith("OK display=")) {
            val id = text.removePrefix("OK display=").substringBefore(' ').toIntOrNull()
            return if (id == null || id <= 0) Reply.Failed("bad_display_id") else Reply.Ready(id)
        }
        if (text.startsWith("STREAMING ")) {
            val port = text.removePrefix("STREAMING ").substringBefore(' ').toIntOrNull()
            val fps = Regex("""fps=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            return if (port == null || port !in 1..65535) {
                Reply.Failed("bad_stream_port")
            } else {
                Reply.Streaming(port, fps ?: 0)
            }
        }
        if (text.startsWith("FRAME ")) {
            val parts = text.split(' ')
            val path = parts.getOrNull(1).orEmpty()
            val size = parts.getOrNull(2).orEmpty().split('x')
            val w = size.getOrNull(0)?.toIntOrNull()
            val h = size.getOrNull(1)?.toIntOrNull()
            return if (path.isEmpty() || w == null || h == null) {
                Reply.Failed("bad_frame_reply")
            } else {
                Reply.Frame(path, w, h)
            }
        }
        if (text.startsWith("FPS ")) {
            val fps = text.removePrefix("FPS ").toIntOrNull()
            return if (fps == null) Reply.Failed("bad_fps_reply") else Reply.FpsChanged(fps)
        }
        if (text.startsWith("ERROR") || text.startsWith("STREAM_FAILED") || text.startsWith("LAUNCH_FAILED")) {
            return Reply.Failed(text)
        }
        return Reply.Unexpected(text)
    }

    /**
     * Age of the inline frame at [nowMs], or null when the helper did not send `at=`.
     *
     * Production uses the wall clock on both sides. A future timestamp is clamped to zero rather than surfaced
     * as a negative age, which would make every log line look stalled.
     */
    fun frameAgeMs(capturedAtMs: Long?, nowMs: Long): Long? {
        if (capturedAtMs == null || capturedAtMs <= 0L || nowMs <= 0L) return null
        return (nowMs - capturedAtMs).coerceAtLeast(0L)
    }

    /** The commands the app may send. Anything else must be refused before it leaves the app. */
    fun frameCommand(path: String): String = "frame $path"

    /** `frameb64` — return the latest PNG inline as chunked Base64 over stdout (no `/data/local/tmp` file). */
    const val FRAME_B64_COMMAND: String = "frameb64"

    /** Request a timestamped frame, waking an idle display if its last buffer predates the cutoff. */
    fun freshFrameCommand(
        minCapturedAtMs: Long,
        requestId: Long,
        staticFloorAtMs: Long? = null,
    ): String = if (staticFloorAtMs != null && staticFloorAtMs > 0L) {
        "$FRAME_B64_COMMAND fresh $minCapturedAtMs $staticFloorAtMs $requestId"
    } else {
        "$FRAME_B64_COMMAND fresh $minCapturedAtMs $requestId"
    }

    /**
     * `recapture <path>` — write the newest picture this helper already holds, without waiting for the display.
     *
     * The fallback's second attempt after a still never appeared. A helper whose ImageReader has produced nothing
     * yet answers `NOFRAME`; one that has a picture answers without touching the display, so it cannot queue behind
     * the encoder's upload.
     */
    fun recaptureCommand(path: String): String = "recapture $path"

    fun streamCommand(port: Int = 0): String = if (port > 0) "stream $port" else "stream"

    fun fpsCommand(fps: Int): String = "fps $fps"

    /** M01b: ask the encoder for an immediate I frame (a new decoder surface has no reference frames). */
    fun keyframeCommand(): String = "keyframe"

    const val STOP_COMMAND: String = "stop"
    const val STREAM_STOP_COMMAND: String = "streamstop"
    const val LIST_TASKS_COMMAND: String = "list-tasks"

    fun moveTaskCommand(taskId: Int, displayId: Int): String = "movetask $taskId $displayId"

    /**
     * A frame header read off the stream, or null when the bytes cannot be trusted.
     *
     * [payloadLength] is validated against [MAX_FRAME_BYTES] before the caller allocates anything.
     */
    data class FrameHeader(val flags: Int, val payloadLength: Int, val ptsUs: Long)

    fun readHeader(bytes: ByteArray, offset: Int = 0): FrameHeader? {
        if (bytes.size - offset < FRAME_HEADER_BYTES) return null
        val flags = bytes[offset].toInt() and 0xFF
        val length = ((bytes[offset + 1].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 8) or
            (bytes[offset + 4].toInt() and 0xFF)
        var pts = 0L
        for (i in 0 until 8) {
            pts = (pts shl 8) or (bytes[offset + 5 + i].toLong() and 0xFF)
        }
        if (length <= 0 || length > MAX_FRAME_BYTES) return null
        return FrameHeader(flags, length, pts)
    }

    fun isKeyFrame(flags: Int): Boolean = (flags and FRAME_FLAG_KEY) != 0

    fun isConfigFrame(flags: Int): Boolean = (flags and FRAME_FLAG_CONFIG) != 0

    /**
     * The frame rate the encoder should really use.
     *
     * The owner picks 30/60/90/120; the display panel and the encoder can be slower. The result is
     * the smallest of the three, and never below 15 (below that a "live" window is a slideshow).
     */
    fun effectiveFps(requested: Int, panelRefreshRate: Float, encoderMax: Int?): Int {
        val panel = Math.round(panelRefreshRate).takeIf { it > 0 } ?: 60
        val candidates = listOf(requested, panel) + listOfNotNull(encoderMax?.takeIf { it > 0 })
        return candidates.min().coerceIn(1, 240).coerceAtLeast(15)
    }

    /** A stream is only "smooth" when it actually delivered frames; this decides the verdict. */
    fun smoothEnough(framesInWindow: Int, windowMillis: Long, expectedFps: Int): Boolean {
        if (windowMillis <= 0) return false
        val observed = framesInWindow * 1000.0 / windowMillis
        // A frame budget is not a hard guarantee: allow a small margin under the asked rate.
        return observed >= expectedFps * 0.83
    }
}
