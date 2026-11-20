package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * The line protocol over an open adb shell stream, as the helper uses it.
 *
 * Every case here is something a device run got wrong at least once, and each is invisible in a test
 * that only ever sees whole lines arrive one per read:
 *
 *  - a child that prints **without a trailing newline** and exits. Its line arrived and was thrown
 *    away at end of stream, which looked exactly like a helper that printed nothing (`e2e.jsonl`
 *    recorded `helper-reply=null` for a helper that had in fact created its display).
 *  - the stream returning **0 bytes** because nothing arrived inside the read's own window. Treating
 *    that as end-of-stream killed a live helper the first time it stayed quiet.
 *  - a line arriving in **pieces**, or two lines in one read: consuming a byte at a time lost the tail
 *    (seen as `line=h` for `hi-from-stream`).
 */
class ShellStreamLineTest {

    /** A live stream that hands out the test's chunks and records what was written. */
    private class ChunkedLive(private val chunks: ArrayDeque<Any>) : AdbShell.LiveShell {
        val written = mutableListOf<String>()
        var closed = false

        override fun write(data: ByteArray, length: Int) {
            written += String(data, 0, length)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunks.isEmpty()) return 0
            val item = chunks.removeFirst()
            return when (item) {
                // 0 means "nothing yet", not end of stream.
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

        override fun close() {
            closed = true
        }
    }

    private fun session(vararg chunks: Any): Pair<ShellSession, ChunkedLive> {
        val live = ChunkedLive(ArrayDeque(chunks.toList()))
        return AdbShellSession(live) to live
    }

    @Test
    fun aLineWithoutATrailingNewlineIsReturnedWhenTheStreamEnds() {
        val (session, _) = session("OK display=12 size=1080x2400", -1)
        assertEquals(
            "a child that printed and exited must still be read",
            "OK display=12 size=1080x2400",
            session.readLine(2_000),
        )
        assertNull("and then the stream is over", session.readLine(200))
        assertFalse(session.isAlive())
    }

    @Test
    fun anEmptyReadIsNotTheEndOfTheStream() {
        val (session, _) = session(0, 0, "hello\n")
        assertEquals("a quiet stream must not kill a live child", "hello", session.readLine(2_000))
        assertTrue("the session is still usable", session.isAlive())
    }

    @Test
    fun twoLinesInOneReadAreBothDelivered() {
        val (session, _) = session("first\nsecond\n")
        assertEquals("first", session.readLine(1_000))
        assertEquals("second", session.readLine(1_000))
    }

    @Test
    fun aLineSplitAcrossReadsKeepsItsTail() {
        val (session, _) = session("hi-fro", "m-stream\n")
        assertEquals("hi-from-stream", session.readLine(2_000))
    }

    @Test
    fun aPartialLineThatNeverEndsIsNotReportedAsALine() {
        val (session, _) = session("half a li", 0, 0)
        assertNull("a line without a newline is not a line while the stream is open", session.readLine(300))
        val (session2, _) = session("half a li", 0, "ne\n")
        assertEquals("but the next chunk completes it", "half a line", session2.readLine(2_000))
    }

    @Test
    fun sendingAppendsTheNewlineTheProtocolExpects() {
        val (session, live) = session()
        session.sendLine("frame /data/local/tmp/x.png")
        assertEquals(listOf("frame /data/local/tmp/x.png\n"), live.written)
    }

    @Test
    fun closingClosesTheStreamOnceAndEndsTheSession() {
        val (session, live) = session()
        session.close()
        session.close()
        assertTrue(live.closed)
        assertFalse(session.isAlive())
    }
}
