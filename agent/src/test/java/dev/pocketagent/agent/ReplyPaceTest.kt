package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyPaceTest {
    @Test
    fun `the line holds lengths and the longest quiet, never the words`() {
        var now = 1_000L
        val pace = ReplyPace { now }
        now += 200; pace.thought("secret")
        now += 9_000; pace.wrote("ok")
        now += 300
        assertEquals("ms=9500 thought=6 wrote=2 quiet=9000 at=200 end=300", pace.line())
    }
}
