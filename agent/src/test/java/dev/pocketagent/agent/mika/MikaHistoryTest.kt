package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import dev.pocketagent.agent.ConversationHistory
import dev.pocketagent.agent.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3 / HIST01: the turn the planner resolved is the turn the loop is given, and the earlier exchange travels with it.
 *
 * The device run had the right plan and the wrong input: the planner had already resolved "which item?" to `m6mini`
 * and the screen loop was handed `m6mini` alone. HIST01 also says a reply must land in the run it belongs to; the
 * mechanism that makes that true across the planner→loop handoff is that the *question and answer* are part of the
 * goal rather than replayed as separate turns, so there is no second place a "which item" answer could be lost.
 */
class MikaHistoryTest {

    private val jd = MikaGoalPinning.Goal(
        title = "京东查询 m6mini 价格",
        app = "京东",
        pkg = "com.jingdong.app.mall",
        steps = listOf("打开京东", "搜索 m6mini", "查看商品价格"),
        owner = "m6mini",
        answered = listOf("你要查哪个商品的价格？" to "m6mini"),
    )

    @Test
    fun theAnswerThatResolvedTheTaskIsInsideTheGoalNotNextToIt() {
        val message = MikaGoalPinning.message(jd)
        val text = (message.parts.single() as Part.Text).text
        assertTrue("the question must be in the same message as the task", text.contains("你要查哪个商品的价格？"))
        assertTrue("and the answer too", text.contains("A: m6mini"))
        // One message means one place: nothing can reorder the pair relative to the goal.
        assertEquals(1, message.parts.size)
        assertEquals(Author.User, message.author)
    }

    @Test
    fun conversationHistoryStillReplaysTheExchangeForThePlanner() {
        // The planner side is unchanged by F3; this pins that its contract still produces the pair the goal folds in.
        val rows = listOf(Row.User(1, "在京东查一下价格："), Row.Assistant(2, "你要查哪个商品的价格？"), Row.User(3, "m6mini"))
        val turns = ConversationHistory.recent(rows)
        assertTrue(
            "the planner must still see the question it asked",
            turns.any { it.owner && it.text.contains("在京东查一下价格") },
        )
        assertTrue("and its own answer", turns.any { !it.owner && it.text.contains("你要查哪个商品的价格？") })
        // The open sentence is not a completed exchange; the caller passes it as the current message.
        assertFalse("the unresolved last sentence is not replayed as a finished turn", turns.any { it.text == "m6mini" })
    }

    @Test
    fun theGoalCarriesTheExchangeEvenWhenThePlannerHadNoHistoryToReplay() {
        // A goal with no answered pair is still valid (a direct "打开京东查 m6mini 价格"), and it must not invent one.
        val direct = jd.copy(owner = "打开京东查 m6mini 价格", answered = emptyList())
        val text = MikaGoalPinning.render(direct)
        assertFalse("no fabricated exchange", text.contains("Q: "))
        assertTrue(text.contains("打开京东查 m6mini 价格"))
        assertTrue(MikaGoalPinning.stillPinned(listOf(MikaGoalPinning.message(direct)), direct))
    }

    @Test
    fun aCompressedHistoryKeepsOneGoalMessageAndNoDuplicate() {
        // Compaction folds tool rounds into a notice; it must not clone or re-order the user's task.
        val history = mutableListOf(MikaGoalPinning.message(jd))
        repeat(25) { i ->
            history += Message(Role.Assistant, listOf(Part.ToolCall("c$i", "phone_observe", "{}")), Author.Mika)
            history += Message(
                Role.Tool,
                listOf(Part.ToolResult("c$i", """{"ok":true,"text":"${"y".repeat(400)}"}""", isError = false)),
                Author.Mika,
            )
        }
        val compressor = com.wangzan101.mika.core.agent.ContextCompressor(
            com.wangzan101.mika.core.tool.ToolIndex(emptyList()), keepRecent = 1,
        )
        val compressed = compressor.compress(history, contextTokens = 2_000)
        val ownerMessages = compressed.messages.filter { it.author == Author.User && it.role == Role.User }
        assertEquals("exactly one task message", 1, ownerMessages.size)
        assertEquals(
            MikaGoalPinning.render(jd),
            (ownerMessages.single().parts.single() as Part.Text).text,
        )
    }
}
