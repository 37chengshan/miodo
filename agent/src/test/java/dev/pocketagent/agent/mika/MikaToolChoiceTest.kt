package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec as MikaToolSpec
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Part as WirePart
import dev.pocketagent.llm.ToolSpec as WireToolSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F5C: the Mika request must not force a tool choice, because the loop finishes on a **text reply**.
 *
 * Measured on VD01 20261128-152547 (`m1-` turn 4 onward): the model reasoned "already shows About phone page with
 * Android version 14. Done. Report." and then called a tool anyway — eleven times, "Just report" in every reasoning,
 * until the step budget ran out with `end_not_done`. The pattern is what a `tool_choice: "required"` request forces:
 * there is no legal way to answer in prose, so "report" turns into another call.
 *
 * `AgentLoop.conclude` ends a task when a reply carries text and no call, so forcing the choice removed the property
 * the loop's own ending depends on — and the prompt change that documented that hand-off cannot help if the wire
 * forbids it.
 *
 * The assertion is on the **encoded body**, which is the only thing the provider sees.
 */
class MikaToolChoiceTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = true)

    private class Capture : dev.pocketagent.llm.ChatClient {
        var request: ChatRequest? = null
        override fun start(request: ChatRequest): dev.pocketagent.llm.PendingTurn {
            this.request = request
            return object : dev.pocketagent.llm.PendingTurn {
                override fun await(): dev.pocketagent.llm.Turn =
                    dev.pocketagent.llm.Turn(null, null, emptyList(), dev.pocketagent.llm.StopReason.EndTurn, null, 1)
                override fun cancel() {}
            }
        }
    }

    private fun requestMadeBy(spokenTools: List<MikaToolSpec>): ChatRequest = kotlinx.coroutines.runBlocking {
        val client = Capture()
        val model = MikaChatModel(client = client, name = "fake", caps = capabilities, streams = true)
        model.complete(
            "sys",
            listOf(Message(Role.User, listOf(Part.Text("go")), Author.User)),
            spokenTools,
        )
        client.request!!
    }

    private val oneTool = listOf(MikaToolSpec("phone_tap", "tap", "{}"))

    @Test
    fun aRequestWithToolsDoesNotRequireAToolCall() {
        val request = requestMadeBy(oneTool)
        assertEquals("the loop's ending is a reply, so nothing may force a call", false, request.requireToolUse)
        val body = JSONObject(dev.pocketagent.llm.okhttp.RequestJson.encode(request))
        assertEquals("the provider sees auto, not required", "auto", body.getString("tool_choice"))
    }

    @Test
    fun theToolsThemselvesAreStillOffered() {
        // Dropping `required` must not drop the tools: every step that *is* an action still needs them.
        val request = requestMadeBy(oneTool)
        assertEquals(1, request.tools.size)
        val body = JSONObject(dev.pocketagent.llm.okhttp.RequestJson.encode(request))
        assertEquals("phone_tap", body.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test
    fun aTextReplyIsStillWhatEndsTheLoop() {
        // The other half: with `auto`, the shape the prompt asks for reaches `AgentLoop` as a plain reply. This is
        // asserted without a loop-run because `MikaEndingContractTest.aPlainTextReplyEndsTheRunAsSucceeded` already
        // covers the ending; here it only has to be *possible* on the wire.
        val request = requestMadeBy(oneTool)
        assertEquals(
            "a request whose tools are offered but not required leaves every reply shape open",
            WireRequestShape.ANY,
            WireRequestShape.of(request),
        )
    }

    /** What a request permits the model to answer with. */
    private enum class WireRequestShape {
        /** Tools offered, no choice forced: text, a call, or both. */
        ANY,

        /** A call is mandatory: the loop's text ending is unreachable. */
        CALL_ONLY,

        /** No tools at all. */
        NO_TOOLS;

        companion object {
            fun of(r: ChatRequest): WireRequestShape = when {
                r.tools.isEmpty() -> NO_TOOLS
                r.requireToolUse -> CALL_ONLY
                else -> ANY
            }
        }
    }
}
