package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C-B3 item 1: a tool call whose arguments are not valid JSON is passed through, not refused.
 *
 * Measured on VD01 20261128-121033 (`m1-55157920`, screen turn 11): a BadResponse whose detail was
 * `tool call call_00_u1lv4to6jb32rrn0imwg5fl7 arguments: expected ':'`, after ten good steps. Our
 * transport validated the arguments and threw LlmError.Malformed, which MikaChatModel reported as a
 * model failure and the loop treated as a dead model. Mika's own transport does no such check: the
 * arguments travel as they are and its tool layer turns an unparsable call into `invalid_arguments`,
 * which the model reads and corrects on its next turn.
 *
 * The fixture is `sse/malformed-arguments.sse`: a real-shaped reply whose tool call carries
 * `arguments: "{\"reason\" \"x\"}"` (missing colon), then finish_reason=tool_calls, then [DONE].
 */
class MikaMalformedArgumentsTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = true)

    private fun fixture(): String = javaClass.classLoader!!
        .getResourceAsStream("sse/malformed-arguments.sse")!!
        .bufferedReader().use { it.readText() }

    private fun model(server: MockWebServer): MikaChatModel = MikaChatModel(
        client = dev.pocketagent.llm.okhttp.OkHttpChatClient(server.url("/v1").toString(), "synthetic-no-key"),
        name = "fake",
        caps = capabilities,
        streams = true,
    )

    private fun ask(m: ChatModel): Result<ModelReply> = runBlocking {
        runCatching {
            m.complete("sys", listOf(Message(Role.User, listOf(Part.Text("go")), Author.User)), emptyList())
        }
    }

    @Test
    fun aMalformedCallIsAToolCallNotAProtocolFailure() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(fixture()))
            val reply = ask(model(server)).getOrThrow()
            val call = reply.parts.filterIsInstance<Part.ToolCall>().single()
            assertEquals("call_00_u1lv4to6jb32rrn0imwg5fl7", call.id)
            assertEquals("phone_back", call.name)
            assertEquals(
                "the arguments travel exactly as the provider sent them, unvalidated",
                """{"reason" "x"}""",
                call.argsJson,
            )
            assertEquals("and the finish_reason is still read", StopReason.ToolUse, reply.stopReason)
        }
    }

    @Test
    fun theStrictClientStillRefusesTheSameFixture() {
        // The old engine keeps the strict check: its own client is constructed without the lenient flag.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(fixture()))
            val strict = dev.pocketagent.llm.okhttp.OkHttpChatClient(server.url("/v1").toString(), "synthetic-no-key")
            val failure = runBlocking {
                runCatching {
                    strict.start(
                        ChatRequest("fake", emptyList(), emptyList(), stream = true),
                    ).await()
                }.exceptionOrNull()
            }
            assertTrue("the strict path must still report a malformed reply: $failure", failure is dev.pocketagent.llm.LlmError.Malformed)
        }
    }

    /**
     * The trace row for such a turn is a **normal** row: the raw arguments, scrubbed, and no `error`.
     *
     * A bad call is evidence about the model, not a failure of the exchange, so it must not be recorded as one
     * (item 1's last requirement). It is also the row a reader needs next time: the arguments are what was wrong.
     */
    @Test
    fun theTraceRowCarriesTheRawArgumentsAndNoError() {
        val file = java.io.File.createTempFile("model-trace", ".jsonl").apply { deleteOnExit() }
        val trace = dev.pocketagent.agent.ModelTrace(file, "run-bad-args")
        trace.mika(
            "call",
            MikaTraceEvent(
                runId = "run-bad-args", turn = 11, phase = "screen", attempt = 1, model = "fake",
                firstTokenMs = null, durationMs = 5_597, reasoning = "", reply = "",
                toolCalls = listOf(MikaToolCall("call_00_u1lv4to6jb32rrn0imwg5fl7", "phone_back", """{"reason" "x"}""")),
                callIds = listOf("call_00_u1lv4to6jb32rrn0imwg5fl7"), usage = null,
                error = null, httpAttempts = 1,
            ),
        )
        val row = org.json.JSONObject(file.readText().trim())
        assertTrue("not an error row: $row", !row.has("error") || row.isNull("error"))
        val call = row.getJSONArray("toolCalls").getJSONObject(0)
        assertEquals("the arguments are kept, scrubbed, as the evidence", """{"reason" "x"}""", call.getString("arguments"))
        assertEquals("and the call still has its id", "call_00_u1lv4to6jb32rrn0imwg5fl7", call.getString("id"))
    }

    /**
     * And the loop reads the tool's refusal: `invalid_arguments` next turn, and the run still answers.
     *
     * This is the half that was actually killing runs: the tool layer always produced `invalid_arguments`
     * (ToolDispatcher), it just never got the chance, because the transport refused the reply first.
     */
    @Test
    fun theLoopShowsInvalidArgumentsAndStillAnswers() {
        val calls = mutableListOf<String>()
        val model = object : ChatModel {
            override val capabilities = this@MikaMalformedArgumentsTest.capabilities
            private var turns = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turns++
                if (turns > 1) {
                    calls += messages.filter { it.role == Role.Tool }
                        .flatMap { it.parts }.filterIsInstance<Part.ToolResult>()
                        .joinToString(" ") { it.content }
                }
                return if (turns == 1) {
                    ModelReply(listOf(Part.ToolCall("c1", "phone_back", """{"reason" "x"}""")), StopReason.ToolUse, null)
                } else {
                    ModelReply(listOf(Part.Text("Android 版本是 14")), StopReason.EndTurn, null)
                }
            }
        }
        val screen = object : ScreenPort {
            override suspend fun snapshot() = ScreenSnapshot("s1", "com.android.settings", emptyList(), 1080, 2400)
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
        val state = runBlocking {
            AgentLoop(model = model, tools = toolDispatcher(screen), basePrompt = "screen", maxSteps = 6)
                .run("去设置看 Android 版本")
        }
        assertTrue("the run must still answer: $state", state is TaskState.Succeeded)
        assertTrue(
            "the model must have been shown invalid_arguments: $calls",
            calls.any { it.contains("invalid_arguments") },
        )
    }
}
