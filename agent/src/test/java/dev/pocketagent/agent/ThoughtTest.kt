package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** THINK: the thought row's cap, its live/ended rules and its storage form. */
class ThoughtTest {

    @Test fun progressSnapshotsReplaceInsteadOfConcatenatingAndStillObeyStopAndThrottle() {
        val buffer = ThoughtBuffer(nanoTime = { 0L })
        assertEquals("Read", buffer.replace("Read"))
        assertNull(buffer.replace("Read Wi-Fi"))
        assertEquals("Read Wi-Fi", buffer.text())
        assertEquals("Read Wi-Fi", buffer.flush())
        buffer.close()
        assertNull(buffer.replace("late metadata"))
        assertEquals("Read Wi-Fi", buffer.text())
    }

    @Test
    fun theRowEndsOnceAndKeepsItsFirstEndTime() {
        var rows = ThoughtRows.start(emptyList(), id = 7, startedAt = 1_000)
        assertTrue(ThoughtRows.isLive(rows.single() as Row.Thought))
        rows = ThoughtRows.withText(rows, 7, "先看任务")
        rows = ThoughtRows.end(rows, 7, endedAt = 2_000)
        val ended = rows.single() as Row.Thought
        assertEquals("先看任务", ended.text)
        assertEquals(2_000L, ended.endedAt)

        // A second end (late duplicate) must not stretch the duration.
        val again = ThoughtRows.end(rows, 7, endedAt = 9_000, text = "late").single() as Row.Thought
        assertEquals(2_000L, again.endedAt)
        assertEquals("先看任务", again.text)
    }

    @Test
    fun anEndedRowIsNeverRewritten() {
        // The callback already in flight when Stop runs still reaches the session; the row it would
        // grow is closed, so the update is dropped (the token check is the other half).
        val ended = ThoughtRows.end(listOf(Row.Thought(1, "done", 0, endedAt = 5)), 1, 5).single() as Row.Thought
        val after = ThoughtRows.withText(listOf(ended), 1, "late text").single() as Row.Thought
        assertEquals("done", after.text)
        assertEquals(5L, after.endedAt)
    }

    @Test
    fun stopEndsEveryLiveThought() {
        val rows = listOf(
            Row.Thought(1, "a", 0, endedAt = 5),
            Row.Thought(2, "b", 6, endedAt = null),
            Row.User(3, "hi"),
        )
        val ended = ThoughtRows.endAllLive(rows, endedAt = 99)
        assertEquals(5L, (ended[0] as Row.Thought).endedAt)
        assertEquals(99L, (ended[1] as Row.Thought).endedAt)
        assertTrue("other rows are untouched", ended[2] is Row.User)
    }

    @Test
    fun theBufferStopsAtEightKilobytesAndSaysSo() {
        val buffer = ThoughtBuffer()
        repeat(300) { buffer.append("0123456789".repeat(10)) } // 300 KB of pieces
        val text = buffer.text()
        // The budget is UTF-8 bytes (THINK-FIX1 item 7): the kept part plus the ellipsis fits in 8 KB.
        assertTrue("kept to the cap: ${ThoughtText.utf8Length(text)}", ThoughtText.utf8Length(text) <= Row.Thought.MAX_THOUGHT)
        assertTrue("ends with the ellipsis", text.endsWith(Row.Thought.ELLIPSIS))
    }

    @Test
    fun chineseAndEmojiCountAsTheirUtf8Bytes() {
        // 3 bytes per Chinese character; a naive 8192-character cap would allow 24 KB of history.
        val buffer = ThoughtBuffer()
        repeat(4_000) { buffer.append("中") }
        val text = buffer.text()
        assertTrue("bytes: ${ThoughtText.utf8Length(text)}", ThoughtText.utf8Length(text) <= Row.Thought.MAX_THOUGHT)
        assertTrue("kept a lot less than 4000 characters", text.length < 3_000)
        assertTrue("no half character at the end", text.removeSuffix(Row.Thought.ELLIPSIS).all { it == '中' })

        // An emoji is a surrogate pair in Kotlin: the cut must not split it.
        val emoji = ThoughtBuffer()
        repeat(4_000) { emoji.append("😀") }
        val cut = emoji.text().removeSuffix(Row.Thought.ELLIPSIS)
        assertTrue("no lone surrogate: ${cut.takeLast(2)}", Character.isLowSurrogate(cut.last()))
    }

    @Test
    fun stoppingTheBufferNeverAddsAnEllipsis() {
        // Stop closes the buffer; the row keeps what was shown, and a closed buffer is not a cut thought.
        val buffer = ThoughtBuffer()
        buffer.append("先看")
        buffer.append("任务")
        buffer.close()
        assertEquals("先看任务", buffer.text())
        assertFalse("no cut, so no ellipsis", buffer.text().endsWith(Row.Thought.ELLIPSIS))
    }

    @Test
    fun nothingIsKeptAfterClose() {
        // A callback already in flight when Stop runs must not grow the closed row (THINK-FIX1 item 2).
        val buffer = ThoughtBuffer(nanoTime = { 0L })
        assertEquals("a", buffer.append("a"))
        buffer.close()
        assertNull("no publish after close", buffer.append("late"))
        assertEquals("a", buffer.text())
    }

    @Test
    fun piecesFromTheWorkerAndTheSessionAreNotLost() {
        // append() runs on the client's response worker while flush()/text() run on the session's
        // dispatcher: one lock, so no piece is dropped and the builder never corrupts.
        val buffer = ThoughtBuffer(everyMs = 0, nanoTime = { 0L })
        val writers = 8
        // 4 x 500 ASCII bytes + 4 x 500 Chinese (3 bytes each) = 8000, just inside the 8192 cap.
        val perWriter = 500
        val threads = (0 until writers).map { writer ->
            Thread {
                repeat(perWriter) { buffer.append(if (writer % 2 == 0) "a" else "中") }
            }
        }
        val readers = (0 until 2).map {
            Thread {
                repeat(2_000) {
                    buffer.text()
                    buffer.flush()
                }
            }
        }
        (threads + readers).forEach { it.start() }
        (threads + readers).forEach { it.join() }
        val text = buffer.text().removeSuffix(Row.Thought.ELLIPSIS)
        assertEquals("every piece is kept", 8_000, ThoughtText.utf8Length(text))
    }

    @Test
    fun anExactFitIsNotCut() {
        // 8192 bytes exactly: no ellipsis, nothing dropped.
        val piece = "a".repeat(Row.Thought.MAX_THOUGHT)
        val buffer = ThoughtBuffer()
        buffer.append(piece)
        assertEquals(piece, buffer.text())
        assertFalse(buffer.text().endsWith(Row.Thought.ELLIPSIS))
    }

    @Test
    fun theCapKeepsTheBeginning() {
        val long = "A".repeat(9_000) + "TAIL"
        val capped = Row.Thought.capped(long)
        assertTrue(capped.startsWith("AAAA"))
        assertFalse(capped.contains("TAIL"))
        // Measured in UTF-8 bytes (the ellipsis itself is three), not UTF-16 units.
        assertEquals(Row.Thought.MAX_THOUGHT, ThoughtText.utf8Length(capped))
        assertTrue(capped.endsWith(Row.Thought.ELLIPSIS))
        assertTrue("under the cap is untouched", Row.Thought.capped("short") == "short")
    }

    @Test
    fun theThrottleOnlyReadsTheMonotonicClock() {
        // A wall clock that goes back ten minutes mid-request must not suppress the live row for the
        // rest of the call, and a forward jump must not publish early: the buffer has no wall clock.
        var monotonic = 0L
        val buffer = ThoughtBuffer(everyMs = 250, nanoTime = { monotonic })
        assertEquals("a", buffer.append("a"))
        monotonic = 300_000_000L // 300 ms later on the monotonic clock, whatever the wall clock does
        assertEquals("ab", buffer.append("b"))
    }

    @Test
    fun aThrottledPieceGetsItsOwnFlushDeadline() {
        var monotonic = 0L
        val buffer = ThoughtBuffer(everyMs = 250, nanoTime = { monotonic })
        assertEquals("a", buffer.append("a"))
        assertNull("nothing pending right after a publish", buffer.millisUntilNextFlush())
        monotonic = 100_000_000L
        assertNull("b is kept back", buffer.append("b"))
        assertEquals("150 ms to the next boundary", 150L, buffer.millisUntilNextFlush())
        assertEquals("ab", buffer.flush())
        assertNull("the flush cleared it", buffer.millisUntilNextFlush())
    }

    @Test
    fun updatesAreThrottledToFourPerSecond() {
        // The throttle runs on the monotonic clock (THINK-FIX1: a wall-clock jump must not stall it).
        var now = 0L
        val buffer = ThoughtBuffer(everyMs = 250, nanoTime = { now })
        assertTrue("the first piece publishes at once", buffer.append("a") != null)
        now = 100_000_000L
        assertNull("100 ms later is too soon", buffer.append("b"))
        now = 249_000_000L
        assertNull(buffer.append("c"))
        now = 250_000_000L
        assertEquals("every piece so far publishes together", "abcd", buffer.append("d"))
        // Nothing was lost while throttled: the text always holds every piece received.
        assertEquals("abcd", buffer.text())
    }
}
