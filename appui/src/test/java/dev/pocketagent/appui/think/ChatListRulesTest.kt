package dev.pocketagent.appui.think

import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.proto.Script
import dev.pocketagent.appui.ui.sentUserRow
import dev.pocketagent.appui.ui.shownRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * THINK-FIX2 items 2, 3 and 4: the two list decisions the chat page makes (what it draws, which line a
 * send added) and the gallery session's thought lifecycle, which the screenshots and the fake-mode gates
 * both go through.
 */
class ChatListRulesTest {

    @Test
    fun aFinishedThoughtWithNoReasoningIsNotDrawn() {
        // deepseek-chat sends no reasoning: the row exists (and is history) but has nothing to say. Drawn, it
        // is an empty item plus the column's 10 dp, i.e. a hole between the user's line and the reply.
        val rows = listOf(
            Row.User(1, "发消息"),
            Row.Thought(2, "", startedAt = 10, endedAt = 20),
            Row.Assistant(3, "好的"),
        )
        assertEquals(listOf(1L, 3L), shownRows(rows).map { it.id })
    }

    @Test
    fun aLiveThoughtIsDrawnEvenBeforeAnyTextArrives() {
        // The live one carries "Thinking · Ns": it is the only sign the model is working, so never filter it.
        val rows = listOf(Row.User(1, "x"), Row.Thought(2, "", startedAt = 10, endedAt = null))
        assertEquals(listOf(1L, 2L), shownRows(rows).map { it.id })
    }

    @Test
    fun aFinishedThoughtWithTextIsDrawn() {
        val rows = listOf(
            Row.User(1, "x"),
            Row.Thought(2, "先看任务", startedAt = 10, endedAt = 20),
            Row.Assistant(3, "好的"),
        )
        assertEquals(3, shownRows(rows).size)
    }

    @Test
    fun theSentLineIsFoundByItsOwnRowNotByTheTail() {
        // The state a real send leaves behind: user line, then the live thought row it just added.
        val rows = listOf(Row.User(1, "hi"), Row.User(2, ""), Row.Thought(3, "", startedAt = 10, endedAt = null))
        val sent = sentUserRow(rows, before = 1)
        assertNotNull("the photo-only send must still have a line to hang its picture on", sent)
        assertEquals(2L, sent!!.id)
    }

    @Test
    fun aSendThatAddedNoUserLineHasNone() {
        // session.answer() adds a user row plus an assistant row; a plain say() adds none. Either way the
        // helper must not pick an older line (which would move someone else's photos).
        val rows = listOf(Row.User(1, "old"), Row.Assistant(2, "answer"))
        assertNull(sentUserRow(rows, before = 2))
    }

    @Test
    fun stopKeepsTheReasoningThatWasAlreadyShown() {
        // The gallery has no `later` in JVM tests, so the live row is still empty when Stop runs. The real
        // session keeps what arrived: Stop must not reveal the whole script.
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("x")
        session.stop()
        val thought = session.rows.filterIsInstance<Row.Thought>().single()
        assertNotNull(thought.endedAt)
        assertEquals("nothing was revealed by stopping", "", thought.text)
    }

    @Test
    fun aRestoredConversationIsNeverLive() {
        // Chats.startNew() keeps the still-live rows before reset(), so a chat reopened from memory carries a
        // thought with no end time. Same rule as the codec: it is history, ended when it started.
        val session = FakeSession(Script.zh, clock = { 1_000L })
        assertTrue(session.restore(listOf(Row.User(1, "x"), Row.Thought(2, "先想", startedAt = 700, endedAt = null))))
        val thought = session.rows.filterIsInstance<Row.Thought>().single()
        assertEquals(700L, thought.endedAt)
    }

    @Test
    fun aRestoredConversationCapsAnOversizedThought() {
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.restore(listOf(Row.Thought(1, "中".repeat(6_000), startedAt = 1, endedAt = 2)))
        val thought = session.rows.single() as Row.Thought
        assertTrue(thought.text.toByteArray(Charsets.UTF_8).size <= Row.Thought.MAX_THOUGHT)
        assertTrue(thought.text.endsWith(Row.Thought.ELLIPSIS))
    }

    @Test
    fun aStaleThoughtIdNeverRewritesAHistoricalRow() {
        // Row ids restart at 1 in a new conversation, so a `thoughtId` left over from an ended send would
        // finalize (and overwrite the text of) an unrelated row of the restored chat.
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("x")
        session.next() // the plan ends the thought and, with it, the live id
        session.stop() // and the task, so the conversation is no longer busy and history may open
        session.restore(listOf(Row.Thought(2, "历史里的想法", startedAt = 5, endedAt = 6)))
        session.stop() // asks to end "the live thought" ÔÇö there is none
        val restored = session.rows.filterIsInstance<Row.Thought>().single()
        assertEquals("the historical row keeps its own text", "历史里的想法", restored.text)
        assertEquals(6L, restored.endedAt)
    }

    @Test
    fun theGalleryHandoffEndsTheLiveThought() {
        // `--es step 1 --ez handoff true` launches straight into handoff: send() runs, then handoff() with no
        // next() in between. A row left live there keeps "Thinking" for as long as the card is up.
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("x")
        session.handoff()
        val thought = session.rows.filterIsInstance<Row.Thought>().single()
        assertNotNull("handoff ends the row too", thought.endedAt)
        assertEquals(Mood.Waiting, session.state.value.mood)
    }
}
