package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** THINK: the thought row's cap, its live/ended rules and its storage form. */
class ThoughtTest {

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
        val buffer = ThoughtBuffer(clock = { 0L })
        repeat(300) { buffer.append("0123456789".repeat(10)) } // 300 KB of pieces
        val text = buffer.text()
        assertTrue("kept to the cap: ${text.length}", text.length <= Row.Thought.MAX_THOUGHT)
        assertTrue("ends with the ellipsis", text.endsWith(Row.Thought.ELLIPSIS))
        assertEquals(Row.Thought.MAX_THOUGHT, text.length)
    }

    @Test
    fun theCapKeepsTheBeginning() {
        val long = "A".repeat(9_000) + "TAIL"
        val capped = Row.Thought.capped(long)
        assertTrue(capped.startsWith("AAAA"))
        assertFalse(capped.contains("TAIL"))
        assertEquals(Row.Thought.MAX_THOUGHT, capped.length)
        assertTrue(capped.endsWith(Row.Thought.ELLIPSIS))
        assertTrue("under the cap is untouched", Row.Thought.capped("short") == "short")
    }

    @Test
    fun updatesAreThrottledToFourPerSecond() {
        var now = 0L
        val buffer = ThoughtBuffer(clock = { now }, everyMs = 250)
        assertTrue("the first piece publishes at once", buffer.append("a") != null)
        now = 100
        assertNull("100 ms later is too soon", buffer.append("b"))
        now = 249
        assertNull(buffer.append("c"))
        now = 250
        assertEquals("every piece so far publishes together", "abcd", buffer.append("d"))
        // Nothing was lost while throttled: the text always holds every piece received.
        assertEquals("abcd", buffer.text())
    }
}
