package dev.pocketagent.agent.history

import dev.pocketagent.agent.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun anOversizedRowIsCappedInTheFileAndOnTheWayBack() {
        // An in-memory restore can carry a row no decoder ever capped; the file must still be 8 KB.
        // Chinese: 3 bytes per character, so a UTF-16-based cap would write 24 KB.
        val big = "中".repeat(6_000)
        val text = ChatCodec.encode(listOf(StoredChat(9, "t", 5, listOf(Row.Thought(2, big, 1, endedAt = 2)))))
        assertTrue("bytes in the file: ${text.length}", text.length < 12_000)
        val thought = ChatCodec.decode(text).single().rows.single() as Row.Thought
        assertTrue(ThoughtTextBytes(thought.text) <= Row.Thought.MAX_THOUGHT)
        assertTrue(thought.text.endsWith(Row.Thought.ELLIPSIS))
    }

    /** Measured the same way the cap is: UTF-8 bytes. */
    private fun ThoughtTextBytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    @Test
    fun aHandEditedFileIsCappedOnTheWayBackIn() {
        // Encode caps, but the file can also be written by an older build or edited by hand: the
        // decoder is the second door into the same row.
        val big = "中".repeat(4_000)
        val text = "{\"version\":1,\"chats\":[{\"id\":3,\"title\":\"t\",\"at\":5,\"rows\":[" +
            "{\"k\":\"thought\",\"id\":1,\"text\":\"$big\",\"startedAt\":1,\"endedAt\":2}]}]}"
        val thought = ChatCodec.decode(text).single().rows.single() as Row.Thought
        assertTrue(ThoughtTextBytes(thought.text) <= Row.Thought.MAX_THOUGHT)
        assertTrue(thought.text.endsWith(Row.Thought.ELLIPSIS))
    }

    @Test
    fun theBudgetIsMeasuredInBytesNotUtf16Units() {
        // Chinese reasoning is three bytes per character: a document that "fits" by character count
        // would still be three times the budget on disk.
        val big = "中".repeat(Row.Thought.MAX_THOUGHT / 3)
        val chats = (1..60).map { StoredChat(it.toLong(), "聊$it", it.toLong(), listOf(Row.Thought(1, big, 1, endedAt = 2))) }
        val text = ChatCodec.encode(chats)
        assertTrue("bytes on disk: ${text.toByteArray(Charsets.UTF_8).size}", text.toByteArray(Charsets.UTF_8).size <= ChatCodec.MAX_BYTES)
        assertTrue("the newest chat survives", ChatCodec.decode(text).first().title == "聊1")
    }

    @Test
    fun theWholeDocumentStaysWithinItsBudget() {
        // 50 chats x 8 KB thoughts is 400 KB; the budget must also hold when every chat is maximal.
        val big = "a".repeat(Row.Thought.MAX_THOUGHT)
        val chats = (1..60).map { StoredChat(it.toLong(), "t$it", it.toLong(), listOf(Row.Thought(1, big, 1, endedAt = 2))) }
        val text = ChatCodec.encode(chats)
        assertTrue("document bytes: ${text.length}", text.length <= ChatCodec.MAX_BYTES)
        val decoded = ChatCodec.decode(text)
        assertTrue("the newest chats are kept", decoded.first().title == "t1")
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
