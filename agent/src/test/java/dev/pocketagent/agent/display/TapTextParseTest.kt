package dev.pocketagent.agent.display

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W1e: how a model's `tap_text` becomes the two ways to tap on a page with no tree.
 *
 * `index` is a line the model was shown; `text` is something the list does not have (an icon, a switch, words OCR
 * missed). Index wins when both arrive: it is the already-validated point, and the sight route costs a picture and
 * two model calls. Nothing else in the tool's shape changed, so every existing caller keeps its behaviour.
 */
class TapTextParseTest {

    private class Scripted(private vararg val turns: Turn) : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        private var index = 0

        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val turn = turns.getOrElse(index++) { turns.last() }
            return object : PendingTurn {
                override fun await(): Turn = turn
                override fun cancel() {}
            }
        }
    }

    private fun call(args: String) = Turn(
        null, null, listOf(ToolCall("c1", "tap_text", args)), StopReason.ToolUse, Usage(1, 1, 0, 0), 1,
    )

    private fun toolOf(args: String): DisplayTool = runBlocking {
        val client = Scripted(call(args))
        ModelDisplayPlanner(client = client, model = "m", language = "en").nextFromText(
            userText = "do it",
            lines = listOf(OcrLineView("Internet", 10, 20)),
            quality = null,
            done = emptyList(),
        )
    }

    @Test
    fun `an index stays the cheap line route`() {
        assertEquals(DisplayTool.TapText(2, 0, 0), toolOf("""{"index":2}"""))
    }

    @Test
    fun `text without an index asks the picture route`() {
        assertEquals(DisplayTool.TapBySight("蓝色开关", null), toolOf("""{"text":"蓝色开关"}"""))
    }

    @Test
    fun `a label travels with the sight request`() {
        assertEquals(DisplayTool.TapBySight("wifi 开关", "Wi-Fi"), toolOf("""{"text":"wifi 开关","label":"Wi-Fi"}"""))
    }

    @Test
    fun `an index wins when both are present`() {
        assertEquals(DisplayTool.TapText(1, 0, 0), toolOf("""{"index":1,"text":"别的"}"""))
    }

    @Test
    fun `an empty call is a wait, not a guess`() {
        assertEquals(DisplayTool.Wait, toolOf("""{}"""))
        assertEquals(DisplayTool.Wait, toolOf("""{"text":"   "}"""))
    }

    @Test
    fun `a negative index is not a line`() {
        assertEquals(DisplayTool.TapBySight("发送", null), toolOf("""{"index":-1,"text":"发送"}"""))
    }
}
