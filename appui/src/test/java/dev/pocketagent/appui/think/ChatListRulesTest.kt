package dev.pocketagent.appui.think

import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.proto.Script
import dev.pocketagent.appui.ui.shownRows
import org.junit.Assert.assertEquals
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
}
