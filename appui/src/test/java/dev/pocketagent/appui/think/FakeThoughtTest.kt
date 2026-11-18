package dev.pocketagent.appui.think

import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.proto.FakeSession
import dev.pocketagent.appui.proto.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * THINK: `--ez fake true` (the gallery and every screenshot) shows a real thought row, written in
 * the script's language, that ends when the plan arrives.
 */
class FakeThoughtTest {

    @Test
    fun theChineseScriptThinksInChinese() {
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("用微信告诉妈妈我今晚晚点回家")

        val live = session.rows.filterIsInstance<Row.Thought>().single()
        assertNull("still planning", live.endedAt)
        assertTrue("the gallery shows a thinking state", session.state.value.thinking)
        assertEquals(Mood.Thinking, session.state.value.mood)

        session.next()
        val ended = session.rows.filterIsInstance<Row.Thought>().single()
        assertNotNull(ended.endedAt)
        assertTrue("reasoning is Chinese: ${ended.text}", ended.text.any { it.code in 0x4E00..0x9FFF })
        assertTrue(ended.text.contains("微信"))
    }

    @Test
    fun theEnglishScriptThinksInEnglish() {
        val session = FakeSession(Script.en, clock = { 1_000L })
        session.send("Tell Mom on WeChat I'll be home late tonight")
        session.next()

        val ended = session.rows.filterIsInstance<Row.Thought>().single()
        assertTrue("reasoning is English: ${ended.text}", ended.text.contains("WeChat"))
        assertTrue(ended.text.none { it.code in 0x4E00..0x9FFF })
    }

    @Test
    fun stoppingBeforeThePlanEndsTheThought() {
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("x")
        session.stop()
        assertNotNull(session.rows.filterIsInstance<Row.Thought>().single().endedAt)
    }

    @Test
    fun aResetClearsTheThoughtWithTheRest() {
        val session = FakeSession(Script.zh, clock = { 1_000L })
        session.send("x")
        session.reset()
        assertTrue("a new conversation starts empty", session.rows.isEmpty())
    }
}
