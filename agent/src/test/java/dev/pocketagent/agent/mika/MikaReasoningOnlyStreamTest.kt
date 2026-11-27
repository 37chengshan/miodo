package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C-B2 item 2/3: what a **reasoning-only** streaming reply does, end to end.
 *
 * Both VD01 runs of 2026-11-28 died on the turn where the model had already said, in `reasoning_content`, that it
 * was about to scroll — and then the call failed with `BadResponse`, `firstTokenMs` set, `reply` empty and
 * `toolCalls` empty. That is the shape of "the model produced reasoning, no visible content and no call".
 *
 * This test uses a fixture of the shape the transport really serves (the same chunk shapes `Time01SseBytesTest`
 * records from a live provider) and drives the **real** `MikaChatModel` over it, so what it pins is the transport's
 * behaviour rather than anyone's belief about it.
 */
class MikaReasoningOnlyStreamTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = true)

    /** A stream that thinks out loud, never calls a tool, and stops. */
    private fun reasoningOnlyStream(): String = buildString {
        append("data: ").append(
            """{"choices":[{"index":0,"delta":{"role":"assistant","content":null,"reasoning_content":"Page unchanged. "}}]}""",
        ).append("\n\n")
        append("data: ").append(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"Let me scroll to find the row."}}]}""",
        ).append("\n\n")
        append("data: ").append(
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        ).append("\n\n")
        append("data: [DONE]\n\n")
    }

    private fun model(server: MockWebServer): MikaChatModel = MikaChatModel(
        client = dev.pocketagent.llm.okhttp.OkHttpChatClient(
            server.url("/v1").toString(),
            "synthetic-no-key",
        ),
        name = "fake",
        caps = capabilities,
        streams = true,
    )

    private fun ask(m: ChatModel): Result<ModelReply> = runBlocking {
        runCatching {
            m.complete(
                "sys",
                listOf(Message(com.wangzan101.mika.core.model.Role.User, listOf(Part.Text("go")), com.wangzan101.mika.core.model.Author.User)),
                emptyList(),
            )
        }
    }

    /**
     * The transport's answer to a reasoning-only stream: a complete reply carrying the reasoning and no text.
     *
     * This is the fact item 2 asks for. `parseStream` throws `Empty` only when **all three** of text, reasoning and
     * tool calls are absent, so a reply with reasoning is returned as a `Turn` — it is not the `BadResponse: empty
     * response` path.
     */
    @Test
    fun theTransportReturnsTheReasoningInsteadOfFailing() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(reasoningOnlyStream()),
            )
            val reply = ask(model(server)).getOrThrow()
            assertEquals("the reasoning survives", "Page unchanged. Let me scroll to find the row.", reply.parts.filterIsInstance<Part.Thinking>().joinToString("") { it.text })
            assertTrue("and there is no visible text", reply.parts.filterIsInstance<Part.Text>().isEmpty())
            assertTrue("and no call", reply.parts.filterIsInstance<Part.ToolCall>().isEmpty())
        }
    }

    /**
     * What Mika's loop does with that reply: it is **not** a failure.
     *
     * `AgentLoop` reads a reply with no action call and no text as "the model said nothing useful", nudges once, and
     * keeps going — so a reasoning-only turn costs a turn, not the run. Pinned here because it is the second half of
     * the item-2 question ("how does Mika expect a task to end"): an answer is a reply with **text and no call**, and
     * a reasoning-only reply is neither an answer nor an error.
     */
    @Test
    fun theLoopTreatsAReasoningOnlyTurnAsATurnNotAFailure() {
        val screen = object : ScreenPort {
            val element = UiElement("@e1", "button", "Settings", 540, 900, listOf(0, 800, 999, 980), null, true, false, false)
            override suspend fun snapshot() = ScreenSnapshot("s1", "com.android.settings", listOf(element), 1080, 2400)
            override suspend fun screenshotPng() = null
            override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(true)
            override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok(true)
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(true)
            override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(true)
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(true)
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(true)
            override suspend fun back() = ActionResult.Ok(true)
            override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(true)
            override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(true)
            override suspend fun waitStable(timeoutMs: Long) = true
            override suspend fun listApps() = emptyList<Pair<String, String>>()
        }
        val scripted = object : ChatModel {
            override val capabilities = this@MikaReasoningOnlyStreamTest.capabilities
            var calls = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                return if (calls == 1) {
                    // Exactly what the adapter makes of the fixture above.
                    ModelReply(listOf(Part.Thinking("Let me scroll.")), StopReason.EndTurn, null)
                } else {
                    ModelReply(listOf(Part.Text("Android 版本是 14")), StopReason.EndTurn, null)
                }
            }
        }
        val state = runBlocking {
            AgentLoop(
                model = scripted,
                tools = toolDispatcher(screen),
                basePrompt = "screen",
                maxSteps = 6,
            ).run("去设置看 Android 版本")
        }
        assertTrue("a reasoning-only turn is not a failed run: $state", state is TaskState.Succeeded)
        assertTrue("the loop asked again instead of giving up", scripted.calls >= 2)
    }

    /**
     * **The fix (item 3).** A stream that finishes having produced nothing is a *reply with no parts*, not a failure.
     *
     * This is Mika's own behaviour, ported rather than invented: `OpenAiStream.finish()` throws only when **zero
     * chunks** arrived (`BadResponse("流式响应没有内容")`); a stream that delivered chunks and a `finish_reason` but no
     * text, no reasoning and no call comes back as an empty `ModelReply`, and `AgentLoop` then nudges once
     * (`TurnPolicy.afterEmpty`) and carries on. Our transport throws `LlmError.Empty` for that same input, which
     * `MikaChatModel` mapped to `ModelError.BadResponse`, which the loop treats as a dead model call — the run
     * ended as MODEL_FAILED on the VD01 traces (turn 5 of `m1-00c613b0`: no first token, no reasoning, no reply).
     *
     * Before this fix the assertion below fails with `ModelError$BadResponse: 模型返回了无法解析的内容: empty response`.
     */
    @Test
    fun aFinishedButEmptyStreamIsAnEmptyReplyNotAFailure() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"),
            )
            val reply = ask(model(server)).getOrThrow()
            assertTrue("no visible text", reply.parts.filterIsInstance<Part.Text>().isEmpty())
            assertTrue("no call", reply.parts.filterIsInstance<Part.ToolCall>().isEmpty())
        }
    }

    /**
     * And the loop survives it: the turn is spent, the run is not.
     *
     * This is the acceptance the VD01 failures needed — the run used to end here with MODEL_FAILED after a run of
     * perfectly good taps.
     */
    @Test
    fun theLoopSurvivesAnEmptyReplyAndStillAnswers() {
        val screen = object : ScreenPort {
            val element = UiElement("@e1", "button", "Settings", 540, 900, listOf(0, 800, 999, 980), null, true, false, false)
            override suspend fun snapshot() = ScreenSnapshot("s1", "com.android.settings", listOf(element), 1080, 2400)
            override suspend fun screenshotPng() = null
            override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(true)
            override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok(true)
            override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(true)
            override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(true)
            override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(true)
            override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(true)
            override suspend fun back() = ActionResult.Ok(true)
            override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(true)
            override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(true)
            override suspend fun waitStable(timeoutMs: Long) = true
            override suspend fun listApps() = emptyList<Pair<String, String>>()
        }
        // An empty reply is what the adapter now hands the loop for a finished-but-empty stream.
        val scripted = object : ChatModel {
            override val capabilities = this@MikaReasoningOnlyStreamTest.capabilities
            var calls = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                calls++
                return if (calls == 1) ModelReply(emptyList(), StopReason.EndTurn, null)
                else ModelReply(listOf(Part.Text("Android 版本是 14")), StopReason.EndTurn, null)
            }
        }
        val state = runBlocking {
            AgentLoop(
                model = scripted,
                tools = toolDispatcher(screen),
                basePrompt = "screen",
                maxSteps = 6,
            ).run("去设置看 Android 版本")
        }
        assertTrue("an empty reply costs a turn, not the run: $state", state is TaskState.Succeeded)
    }
}
