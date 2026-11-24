package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * A reply that belongs to an earlier command must not answer the current one.
 *
 * Measured on 5560 (2026-11-24, scrv3/scrv4): the single-app run's live stream was refused 12 ms after the codec
 * started, with `port=null`. The timeline was:
 *
 *  1. `captureTaskFrameAny` asks the helper for a first picture; the helper has not drawn yet and answers `NOFRAME`.
 *     That path waits on the PNG *file* and never reads its reply, so the line stays in the shell buffer.
 *  2. `startStream` sends `fps` and reads. It received the stale `NOFRAME`, and `readReply` returned it as the answer.
 *  3. `startStream` sends `stream`; the reply that arrives is the earlier `FPS n`, not `STREAMING`, so it answers
 *     `null` immediately.
 *
 * The same interleaving happens on a device where a still capture is slow and the stream starts meanwhile. `NOFRAME`
 * is never an answer to `fps` or `stream`, so the reader skips it like a heartbeat.
 */
class ReadReplyStaleAnswerTest {

    private class ChunkedLive(private val chunks: ArrayDeque<Any>) : AdbShell.LiveShell {
        override fun write(data: ByteArray, length: Int) = Unit
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunks.isEmpty()) return 0
            val item = chunks.removeFirst()
            return when (item) {
                is Int -> item
                is String -> {
                    val bytes = item.toByteArray()
                    val n = minOf(bytes.size, length)
                    bytes.copyInto(buffer, offset, 0, n)
                    if (n < bytes.size) chunks.addFirst(String(bytes, n, bytes.size - n))
                    n
                }
                else -> error("unexpected chunk $item")
            }
        }
        override fun close() = Unit
    }

    private fun session(vararg chunks: String): ShellSession {
        val live = ChunkedLive(ArrayDeque(chunks.toList<Any>()))
        // AdbShellSession is the production reader for an open `shell:` stream.
        return dev.pocketagent.m0c.display.AdbShellSession(live)
    }

    private fun device(): LeaseVirtualDisplayDevice = LeaseVirtualDisplayDevice(
        transport = object : ShellTransport {
            override fun exec(command: String, timeoutMs: Int): String = ""
            override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int): Unit = Unit
            override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
            override fun open(command: String, timeoutMs: Int): ShellSession = error("not used")
        },
        helperJarPath = "/data/local/tmp/pa-helper.jar",
        helperJarProvider = { ByteArray(0) },
        displaySpec = DisplaySpec(1080, 1920, 420),
        clock = { 0L },
    )

    @Test
    fun aStaleNoFrameDoesNotAnswerAFpsCommand() {
        // The exact buffer the device had: the leftover NOFRAME, then the answer to `fps`.
        val reply = device().readReply(session("NOFRAME\n", "FPS 5\n"), timeoutMs = 1_000)
        assertEquals("the answer to the command in flight", HelperProtocol.Reply.FpsChanged(5), reply)
    }

    @Test
    fun aStaleNoFrameDoesNotAnswerAStreamCommand() {
        // The next command sees its real answer rather than "there is no picture".
        val reply = device().readReply(session("NOFRAME\n", "STREAMING 41751 fps=15\n"), timeoutMs = 1_000)
        assertEquals(HelperProtocol.Reply.Streaming(41751, 15), reply)
    }

    @Test
    fun theSecondCommandIsNotAnsweredByTheFirstCommandsLateReply() {
        // steps 2 and 3 of the measured sequence, in one buffer: the stale NOFRAME, the FPS the reader should take
        // for the `fps` command, then the STREAMING that belongs to `stream`.
        val first = device().readReply(session("NOFRAME\n", "FPS 5\n", "STREAMING 41751 fps=15\n"), timeoutMs = 1_000)
        assertEquals(HelperProtocol.Reply.FpsChanged(5), first)
    }

    @Test
    fun aHeartbeatStillDoesNotAnswerAnything() {
        assertEquals(
            HelperProtocol.Reply.FpsChanged(5),
            device().readReply(session("HB 4\n", "FPS 5\n"), timeoutMs = 1_000),
        )
    }

    @Test
    fun aRealFailureIsStillAnAnswer() {
        // Skipping a "nothing yet" must not swallow a refusal: that is the one line the caller has to see.
        val reply = device().readReply(session("STREAM_FAILED java.io.IOException\n"), timeoutMs = 1_000)
        assertEquals(HelperProtocol.Reply.Failed("STREAM_FAILED java.io.IOException"), reply)
    }

    @Test
    fun theMeasuredDeviceBufferYieldsThePort() {
        // The lines a real helper produced on emulator-5554 in the single-app order (frame -> fps -> stream):
        // NOFRAME, then FPS 5, then STREAMING 45325 fps=15. Two commands read them in order from ONE session — which
        // is what startStream does — and the stream still gets its port.
        val subject = device()
        val one = session("NOFRAME\n", "FPS 5\n", "STREAMING 45325 fps=15\n")
        assertEquals(HelperProtocol.Reply.FpsChanged(5), subject.readReply(one, timeoutMs = 1_000))
        assertEquals(HelperProtocol.Reply.Streaming(45325, 15), subject.readReply(one, timeoutMs = 1_000))
    }

    @Test
    fun theLastStreamsStopDoesNotAnswerTheNextStart() {
        val subject = device()
        val one = session("STREAM_ERROR java.io.IOException: Broken pipe\n", "STREAMSTOPPED\n", "FPS 15\n", "STREAMING 45325 fps=15\n")
        assertEquals(HelperProtocol.Reply.FpsChanged(15), subject.readReply(one, timeoutMs = 1_000))
        assertEquals(HelperProtocol.Reply.Streaming(45325, 15), subject.readReply(one, timeoutMs = 1_000))
    }

    // ---- VD-1124 a15 (2): a "no picture yet" reply ends the wait instead of spending the deadline ----

    @Test
    fun aNoFrameForThisCommandEndsTheWait() {
        // The helper says it has nothing for the still that was just asked for. The file will not appear, so the
        // remaining deadline (2 s for a first frame, 5 s for OCR) is time the run does not have to lose.
        assertTrue(device().helperSaidNoFrame(session("NOFRAME\n")))
    }

    @Test
    fun aHeartbeatOrNoteBeforeItDoesNotHideTheNoFrame() {
        // Heartbeats arrive every second and notes at start-up; both are skipped, and the NOFRAME still ends the wait.
        assertTrue(device().helperSaidNoFrame(session("HB 4\n", "NOTE display-flags flags=97737\n", "NOFRAME\n")))
    }

    @Test
    fun aFrameReplyIsNotMistakenForNoFrame() {
        // A picture did arrive (from the previous command): that is not "this display has not drawn", and the caller
        // must keep waiting for *its* file rather than end early.
        assertFalse(device().helperSaidNoFrame(session("FRAME /data/local/tmp/old.png 1080x1920\n")))
    }

    @Test
    fun nothingBufferedIsNotANoFrame() {
        assertFalse(device().helperSaidNoFrame(session()))
    }
}
