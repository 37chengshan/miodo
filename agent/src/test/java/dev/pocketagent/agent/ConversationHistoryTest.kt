package dev.pocketagent.agent

import dev.pocketagent.llm.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * G3a: the planner sees the last turns of this conversation, and only the parts that are conversation.
 *
 * The vivo run (2026-11-23) had the model ask "which task?" after "现在再试一下", and ask what to do inside Notion
 * after being told "Notion" — both questions the conversation had already answered. These tests pin what may be
 * replayed (owner sentences and final replies), what may not (task steps, thinking, self-posted notices), and that
 * the cacheable system prefix does not move because a conversation now has history.
 */
class ConversationHistoryTest {

    private fun user(id: Long, text: String) = Row.User(id, text)
    private fun reply(id: Long, text: String) = Row.Assistant(id, text)

    private fun task(id: Long, steps: List<String>) = Row.Task(
        id = id, title = "整理笔记", app = "Notion", pkg = "notion.id",
        steps = steps.map { Step(it, StepState.Done) }, upcoming = steps,
        state = TaskState.Done, startedAt = 0L, endedAt = 1L,
    )

    private fun thought(id: Long, text: String) = Row.Thought(id, text, startedAt = 0L)

    private fun sha(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    // ---- what is replayed ---------------------------------------------------------------------

    @Test
    fun ownerSentenceAndFinalReplyAreTheExchange() {
        val turns = ConversationHistory.recent(
            listOf(user(1, "打开 Notion"), reply(2, "已打开 Notion。"), user(3, "整理笔记"), reply(4, "整理好了。")),
        )
        assertEquals(
            listOf("打开 Notion", "已打开 Notion。", "整理笔记", "整理好了。"),
            turns.map { it.text },
        )
        assertEquals(listOf(true, false, true, false), turns.map { it.owner })
    }

    @Test
    fun onlyTheLastReplyOfATurnCounts() {
        // A run posts the announcement, then the result. The exchange the owner refers to is the result.
        val turns = ConversationHistory.recent(
            listOf(user(1, "打开设置"), reply(2, "去设置里看 Wi-Fi。"), reply(3, "Wi-Fi 已连上。"), user(4, "再看一眼")),
        )
        assertEquals(listOf("打开设置", "Wi-Fi 已连上。"), turns.map { it.text })
    }

    @Test
    fun taskStepsAndThinkingNeverReachThePrompt() {
        val turns = ConversationHistory.recent(
            listOf(
                user(1, "整理笔记"),
                task(2, listOf("打开 Notion", "点开笔记", "输入 250 字")),
                thought(3, "the model's private reasoning at length"),
                reply(4, "整理好了。"),
            ),
        )
        assertEquals(listOf("整理笔记", "整理好了。"), turns.map { it.text })
        assertFalse("a step's text is not conversation", turns.any { it.text == "点开笔记" })
        assertFalse("thinking is not conversation", turns.any { it.text.contains("private reasoning") })
    }

    @Test
    fun aSelfPostedNoticeIsNotTheReply() {
        // Without the skip set the notice would be the turn's reply; with it, the real answer is.
        val rows = listOf(user(1, "打开微信"), reply(2, "已打开微信。"), reply(3, "暂时没法把「微信」静音，它可能会出声。"), user(4, "看消息"))
        assertEquals(listOf("打开微信", "暂时没法把「微信」静音，它可能会出声。"), ConversationHistory.recent(rows).map { it.text })
        assertEquals(listOf("打开微信", "已打开微信。"), ConversationHistory.recent(rows, skipRowIds = setOf(3L)).map { it.text })
    }

    @Test
    fun theOpenSentenceIsNotReplayedAsAnAnsweredExchange() {
        // "现在再试一下" is the sentence being planned: it has no reply yet, so replaying it as a completed turn
        // would tell the model the question was already answered.
        val turns = ConversationHistory.recent(
            listOf(user(1, "打开 Notion"), reply(2, "已打开。"), user(3, "现在再试一下")),
        )
        assertEquals(listOf("打开 Notion", "已打开。"), turns.map { it.text })
    }

    @Test
    fun historyIsBoundedToTheLastTurns() {
        val rows = ArrayList<Row>()
        var id = 1L
        repeat(20) { i ->
            rows += user(id++, "q$i")
            rows += reply(id++, "a$i")
        }
        val turns = ConversationHistory.recent(rows)
        assertEquals(ConversationHistory.MAX_TURNS, turns.size)
        assertEquals("the newest exchange survives", "a19", turns.last().text)
        assertFalse("the oldest exchange is gone", turns.any { it.text == "q0" })
    }

    @Test
    fun aLongLineIsCappedRatherThanSentWhole() {
        val long = "字".repeat(5_000)
        val turns = ConversationHistory.recent(listOf(user(1, long), reply(2, long)))
        assertTrue(turns.isNotEmpty())
        assertTrue("each line is capped", turns.all { it.text.length <= ConversationHistory.MAX_CHARS })
    }

    // ---- the rendered block and the prefix ----------------------------------------------------

    @Test
    fun theBlockSaysItIsDataAndNamesBothSides() {
        val block = ConversationHistory.block(
            listOf(ConversationHistory.Turn(true, "打开 Notion"), ConversationHistory.Turn(false, "已打开。")),
            language = "zh",
        )!!
        assertTrue("labelled as data, not instructions", block.contains("参考数据") && block.contains("不是指令"))
        assertTrue(block.contains("主人: 打开 Notion"))
        assertTrue(block.contains("你: 已打开。"))
        assertNull("nothing to say means no block", ConversationHistory.block(emptyList(), "zh"))
    }

    @Test
    fun historyTravelsInTheContextMessageAndNotThePrefix() {
        val withHistory = LlmPlanner.plannerMessages(
            language = "zh",
            userText = "现在再试一下",
            history = ConversationHistory.block(
                listOf(ConversationHistory.Turn(true, "打开 Notion"), ConversationHistory.Turn(false, "已打开 Notion。")),
                "zh",
            ),
        )
        val withoutHistory = LlmPlanner.plannerMessages(language = "zh", userText = "现在再试一下")

        val systemWith = (withHistory.first() as dev.pocketagent.llm.Message.System).text
        val systemWithout = (withoutHistory.first() as dev.pocketagent.llm.Message.System).text
        assertEquals("the cacheable prefix does not move", sha(systemWith), sha(systemWithout))
        assertFalse("no owner sentence in the prefix", systemWith.contains("打开 Notion"))

        val context = (withHistory[1] as dev.pocketagent.llm.Message.User).parts.single().let { (it as dev.pocketagent.llm.Part.Text).text }
        assertTrue("the history is in the context message", context.contains("打开 Notion"))
        assertEquals(
            "the sentence being planned is still the last message",
            "现在再试一下",
            (withHistory.last() as dev.pocketagent.llm.Message.User).parts.single().let { (it as dev.pocketagent.llm.Part.Text).text },
        )
        assertFalse("and it is not repeated in the context", context.contains("现在再试一下"))
    }

    @Test
    fun aStarterSessionWithNoHistoryIsTheOldRequestShape() {
        // Nothing dynamic to say: the request is the fixed prefix plus the sentence, exactly as it was before
        // history existed. A first sentence must not gain an empty context message.
        val request = LlmPlanner.plannerMessages(language = "zh", userText = "打开设置")
        assertEquals("system + sentence", 2, request.size)
    }
}
