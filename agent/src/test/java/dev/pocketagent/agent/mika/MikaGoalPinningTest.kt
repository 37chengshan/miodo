package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.ContextCompressor
import com.wangzan101.mika.core.agent.ContextKind
import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.agent.HistoryPruner
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.tool.ToolIndex
import com.wangzan101.mika.core.agent.ContextBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3, root cause 1: the resolved goal is in the loop's history and survives compaction.
 *
 * The device trace's screen turns all begin with `m6mini` and nothing else — the title, the App and the plan's
 * steps were dropped before the loop ever saw them. These tests pin the goal's contents, the message it travels in,
 * and the one compression path that could remove it.
 */
class MikaGoalPinningTest {

    private val jd = MikaGoalPinning.Goal(
        title = "京东查询 m6mini 价格",
        app = "京东",
        pkg = "com.jingdong.app.mall",
        steps = listOf("打开京东", "搜索 m6mini", "查看商品价格"),
        owner = "m6mini",
        answered = listOf("你要查哪个商品的价格？" to "m6mini"),
    )

    @Test
    fun goalCarriesTitleAppStepsOwnerAndTheAnswerThatResolvedIt() {
        val text = MikaGoalPinning.render(jd)
        for (word in listOf("京东查询 m6mini 价格", "京东", "com.jingdong.app.mall", "打开京东", "搜索 m6mini",
            "查看商品价格", "m6mini", "你要查哪个商品的价格？")) {
            assertTrue("goal is missing «$word»:\n$text", text.contains(word))
        }
        // The owner's own words come last, so a model reading top-down ends on the instruction.
        assertTrue(text.trimEnd().endsWith("Owner: m6mini"))
    }

    @Test
    fun goalIsAnOwnerMessageSoCompactionCannotFoldIt() {
        val message = MikaGoalPinning.message(jd)
        assertEquals(Role.User, message.role)
        assertEquals(Author.User, message.author)
        // The task message is not an envelope, so ContextBuilder.kindOf says "not context" and the pruner's
        // user-said rule applies to it.
        assertEquals(null, ContextBuilder.kindOf(message))
        assertTrue((message.parts.single() as Part.Text).text.contains("m6mini"))
    }

    @Test
    fun compactionKeepsTheGoalVerbatim() {
        // A history that has already used several tool round-trips, with a tiny budget so compression must happen.
        val history = mutableListOf(MikaGoalPinning.message(jd))
        repeat(30) { i ->
            history += Message(Role.Assistant, listOf(Part.Text("step $i"), Part.ToolCall("c$i", "phone_observe", """{"reason":"step $i"}""")), Author.Mika)
            history += Message(
                Role.Tool,
                listOf(Part.ToolResult(
                    "c$i",
                    """{"ok":true,"elements":[{"ref":"@e1","name":"item $i","detail":"${"x".repeat(400)}"}]}""",
                    isError = false,
                )),
                Author.Mika,
            )
        }
        val compressor = ContextCompressor(ToolIndex(emptyList()), keepRecent = 2)
        val compressed = compressor.compress(history, contextTokens = 2_000, aggressive = false)
        assertTrue("compression must have happened for this test to mean anything", compressed.rewritten)
        assertTrue(
            "the goal must survive compression:\n" + compressed.messages.filter { it.author == Author.User }
                .joinToString("\n") { (it.parts.first() as Part.Text).text },
            MikaGoalPinning.stillPinned(compressed.messages, jd),
        )
        // Stronger: the full goal text is byte-identical in the first user message.
        val first = compressed.messages.first { it.role == Role.User && it.author == Author.User }
        assertEquals(MikaGoalPinning.render(jd), (first.parts.single() as Part.Text).text)
    }

    @Test
    fun aggressiveCompactionKeepsTheGoalToo() {
        val history = mutableListOf(MikaGoalPinning.message(jd))
        repeat(40) { i ->
            history += Message(Role.Assistant, listOf(Part.ToolCall("c$i", "phone_observe", "{}")), Author.Mika)
            history += Message(Role.Tool, listOf(Part.ToolResult("c$i", """{"ok":true,"text":"${"x".repeat(500)}"}""", isError = false)), Author.Mika)
        }
        val compressor = ContextCompressor(ToolIndex(emptyList()), keepRecent = 1)
        val compressed = compressor.compress(history, contextTokens = 2_000, aggressive = true)
        assertTrue(compressed.rewritten)
        assertTrue(
            "aggressive compaction dropped the goal",
            MikaGoalPinning.stillPinned(compressed.messages, jd),
        )
    }

    @Test
    fun theOwnerSentenceInTheGoalIsWhatThePlanCameFrom() {
        // What the device sent: only the owner's last sentence. This is the value whose absence was the bug.
        val defect = MikaGoalPinning.Goal(
            title = "", app = "", pkg = "", steps = emptyList(), owner = "m6mini",
        )
        assertFalse("a goal built from the owner's words alone cannot name the app", defect.mentions("京东"))
        assertTrue("the real goal does name it", jd.mentions("京东"))
        assertTrue(jd.mentions("搜索"))
    }
}
