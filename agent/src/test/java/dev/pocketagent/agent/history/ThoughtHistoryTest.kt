package dev.pocketagent.agent.history

import dev.pocketagent.agent.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** THINK clause 6: a thought survives the history file, and a live one is history on the way back. */
class ThoughtHistoryTest {

    @Test
    fun aThoughtRoundTripsWithItsEndTime() {
        val rows = listOf(
            Row.User(1, "给妈妈发消息"),
            Row.Thought(2, "先打开微信，再找到妈妈。", 1_000L, endedAt = 4_000L),
            Row.Assistant(3, "好的。"),
        )
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(9, "t", 5, rows)))).single()
        assertEquals(rows, decoded.rows)
    }

    @Test
    fun aThoughtWithNoReasoningStillRoundTrips() {
        // deepseek-chat sends no reasoning: the row is there with empty text and only a duration.
        val rows = listOf(Row.Thought(4, "", 1_000L, endedAt = 3_000L))
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(9, "t", 5, rows)))).single()
        val thought = decoded.rows.single() as Row.Thought
        assertEquals("", thought.text)
        assertEquals(1_000L, thought.startedAt)
        assertEquals(3_000L, thought.endedAt)
    }

    @Test
    fun aSavedLiveThoughtComesBackEnded() {
        // The app died while the model was thinking: on the way back it is history, not a live spinner.
        val live = Row.Thought(5, "想到一半", 7_000L, endedAt = null)
        assertNull(live.endedAt)
        val decoded = ChatCodec.decode(ChatCodec.encode(listOf(StoredChat(1, "t", 1, listOf(live))))).single()
        val thought = decoded.rows.single() as Row.Thought
        assertNotNull("a restored thought is always ended", thought.endedAt)
        assertEquals("it ends when it started", 7_000L, thought.endedAt)
        assertEquals("想到一半", thought.text)
    }
}
