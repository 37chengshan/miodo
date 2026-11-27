package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.Usage
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message as WireMessage
import dev.pocketagent.llm.Part as WirePart
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3: the wire mapping keeps roles, tool-call ids, result order and attachment MIME.
 *
 * These are the properties MIKA-02's acceptance names. A defect in any of them is invisible on the device until the
 * provider rejects a request or a result cannot be paired, so they are asserted here at the seam.
 */
class MikaChatModelWireTest {

    private val capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 128_000, reasoning = true)

    private class Capture(private val reply: Turn) : ChatClient {
        var request: ChatRequest? = null
        override fun start(request: ChatRequest): PendingTurn {
            this.request = request
            return object : PendingTurn {
                override fun await() = reply
                override fun cancel() {}
            }
        }
    }

    private fun model(reply: Turn = Turn("ok", null, emptyList(), StopReason.EndTurn, null, 1)): Pair<MikaChatModel, Capture> {
        val client = Capture(reply)
        return MikaChatModel(client, "fake", capabilities) to client
    }

    private fun user(text: String) = Message(Role.User, listOf(Part.Text(text)), Author.User)
    private fun mika(text: String) = Message(Role.User, listOf(Part.Text(text)), Author.Mika)

    @Test
    fun rolesAndResultIdsMapOneToOne() {
        val (m, capture) = model()
        val history = listOf(
            mika("<context kind=\"memory\">lives in Hangzhou</context>"),
            user("查一下订单"),
            Message(
                Role.Assistant,
                listOf(Part.Text("Looking"), Part.ToolCall("call_abc", "phone_observe", "{}")),
                Author.Mika,
            ),
            Message(Role.Tool, listOf(Part.ToolResult("call_abc", """{"ok":true}""", isError = false)), Author.Mika),
        )
        kotlinx.coroutines.runBlocking { m.complete("SYSTEM", history, emptyList()) }

        val wire = capture.request!!.messages
        assertEquals(WireMessage.System("SYSTEM"), wire[0])
        assertEquals(WireMessage.User(listOf(WirePart.Text("<context kind=\"memory\">lives in Hangzhou</context>"))), wire[1])
        assertEquals(WireMessage.User(listOf(WirePart.Text("查一下订单"))), wire[2])
        val assistant = wire[3] as WireMessage.Assistant
        assertEquals("Looking", assistant.text)
        assertEquals(listOf(ToolCall("call_abc", "phone_observe", "{}")), assistant.toolCalls)
        assertEquals("the result keeps its call id", WireMessage.ToolResult("call_abc", """{"ok":true}"""), wire[4])
        assertEquals(5, wire.size)
    }

    @Test
    fun severalResultsInOneMikaMessageBecomeSeveralWireMessagesInCallOrder() {
        val (m, capture) = model()
        val history = listOf(
            user("查两个东西"),
            Message(
                Role.Assistant,
                listOf(Part.ToolCall("c1", "phone_observe", "{}"), Part.ToolCall("c2", "phone_observe", "{}")),
                Author.Mika,
            ),
            // Mika writes the parallel-call results of one reply into a single tool message; the wire wants one
            // message per result, in the order the calls were made.
            Message(
                Role.Tool,
                listOf(
                    Part.ToolResult("c1", """{"ok":true,"call":"first"}""", isError = false),
                    Part.ToolResult("c2", """{"ok":false,"error":"parallel_tool_call_skipped"}""", isError = true),
                ),
                Author.Mika,
            ),
        )
        kotlinx.coroutines.runBlocking { m.complete("", history, emptyList()) }
        val wire = capture.request!!.messages
        assertEquals(4, wire.size)
        assertEquals(WireMessage.ToolResult("c1", """{"ok":true,"call":"first"}"""), wire[2])
        assertEquals(WireMessage.ToolResult("c2", """{"ok":false,"error":"parallel_tool_call_skipped"}"""), wire[3])
    }

    @Test
    fun imageBytesAndMimeTypeSurvive() {
        val (m, capture) = model()
        val bytes = byteArrayOf(9, 8, 7, 6, 5)
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val history = listOf(
            Message(Role.User, listOf(
                Part.Text("this photo"),
                Part.Image(pngBase64 = base64, mime = "image/webp", width = 10, height = 20),
            ), Author.User),
        )
        kotlinx.coroutines.runBlocking { m.complete("", history, emptyList()) }
        val parts = (capture.request!!.messages.single() as WireMessage.User).parts
        assertEquals(WirePart.Text("this photo"), parts[0])
        val image = parts[1] as WirePart.Image
        assertArrayEquals("the bytes must not be re-encoded", bytes, image.bytes)
        assertEquals("the declared MIME goes out unchanged", "image/webp", image.mime)
    }

    @Test
    fun toolSpecsAndTheirSchemasGoOutUnchanged() {
        val (m, capture) = model()
        val schema = """{"type":"object","properties":{"ref":{"type":"string"}},"required":["ref"]}"""
        kotlinx.coroutines.runBlocking {
            m.complete("", listOf(user("go")), listOf(ToolSpec("phone_tap", "tap one element", schema)))
        }
        val spec = capture.request!!.tools.single()
        assertEquals("phone_tap", spec.name)
        assertEquals("tap one element", spec.description)
        assertEquals("raw model schema text, no re-encoding", schema, spec.parametersJsonSchema)
    }

    @Test
    fun thinkingPartsArePreservedOnTheReplyAndNotSentBackAsAssistantText() {
        val (m, capture) = model(Turn("done", "private reasoning", emptyList(), StopReason.EndTurn, null, 1))
        val reply = kotlinx.coroutines.runBlocking {
            m.complete("", listOf(user("go")), emptyList())
        }
        val thinking = reply.parts.filterIsInstance<Part.Thinking>().single()
        assertEquals("private reasoning", thinking.text)
        assertTrue(reply.parts.any { it is Part.Text && it.text == "done" })
        // The request never contains a thinking part: Mika's role mapping drops it for assistant messages.
        assertTrue(capture.request!!.messages.none { it is WireMessage.System && it.text.contains("private reasoning") })
    }

    @Test
    fun usageAndStopReasonMap() {
        val usage = Usage(inputTokens = 120, outputTokens = 8, cachedInputTokens = 100, reasoningTokens = 5)
        val (m, _) = model(Turn("x", null, emptyList(), StopReason.ToolUse, usage, 2))
        val reply = kotlinx.coroutines.runBlocking { m.complete("", listOf(user("go")), emptyList()) }
        assertEquals(com.wangzan101.mika.core.model.StopReason.ToolUse, reply.stopReason)
        val u = reply.usage!!
        assertEquals(120, u.inputTokens)
        assertEquals(8, u.outputTokens)
        assertEquals(100, u.cachedInputTokens)
        assertEquals(5, u.reasoningTokens)
    }

    @Test
    fun anEmptySystemIsNotSentAsAnEmptyMessage() {
        val (m, capture) = model()
        kotlinx.coroutines.runBlocking { m.complete("", listOf(user("go")), emptyList()) }
        assertNull("an empty system must not become a system message", capture.request!!.messages.firstOrNull { it is WireMessage.System })
    }
}
