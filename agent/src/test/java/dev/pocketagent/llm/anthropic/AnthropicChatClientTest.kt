package dev.pocketagent.llm.anthropic

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AnthropicChatClientTest {

    private lateinit var server: MockWebServer
    private val key = "sk-test-anthropic-key"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(maxTokens: Int = 256) =
        AnthropicChatClient(server.url("/").toString().trimEnd('/'), key, maxTokens)

    private fun request(userText: String = "hello", timeoutMs: Long = 5_000, tools: List<ToolSpec> = emptyList()) = ChatRequest(
        model = "claude-sonnet-4-5",
        messages = listOf(Message.System("You plan one task."), Message.User(listOf(Part.Text(userText)))),
        tools = tools,
        stream = false,
        timeoutMs = timeoutMs,
    )

    private fun turn(client: ChatClient = client(), text: String = "hello", timeoutMs: Long = 5_000, tools: List<ToolSpec> = emptyList()): Turn =
        client.start(request(text, timeoutMs, tools)).await()

    private fun ok(body: String): MockResponse = MockResponse().setResponseCode(200).setBody(body)

    private val textReply = """
        {"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5",
         "content":[{"type":"text","text":"hello"}],"stop_reason":"end_turn",
         "usage":{"input_tokens":12,"output_tokens":3,"cache_read_input_tokens":4}}
    """.trimIndent()

    @Test
    fun sendsTheMessagesShape() {
        server.enqueue(ok(textReply))
        turn(client(maxTokens = 256), text = "plan this")
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/messages", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertNull(recorded.getHeader("Authorization"))

        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("claude-sonnet-4-5", body.getString("model"))
        assertEquals(256, body.getInt("max_tokens"))
        assertEquals(false, body.getBoolean("stream"))
        assertEquals("You plan one task.", body.getString("system"))
        val messages = body.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("plan this", messages.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun parsesTextStopReasonAndUsage() {
        server.enqueue(ok(textReply))
        val reply = turn()
        assertEquals("hello", reply.text)
        assertEquals(StopReason.EndTurn, reply.stop)
        // input_tokens + cache_read_input_tokens (4): every prompt token counts once.
        assertEquals(12 + 4, reply.usage!!.inputTokens)
        assertEquals(3, reply.usage!!.outputTokens)
        assertEquals(4, reply.usage!!.cachedInputTokens)
        assertEquals(1, reply.attempts)
        assertTrue(reply.toolCalls.isEmpty())
    }

    @Test
    fun mapsMaxTokensAndToolUse() {
        server.enqueue(
            ok(
                """
                {"content":[{"type":"text","text":"done"},{"type":"tool_use","id":"tu_1","name":"send",
                  "input":{"to":"a","body":"b"}}],"stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":2}}
                """.trimIndent(),
            ),
        )
        val reply = turn()
        assertEquals(StopReason.ToolUse, reply.stop)
        assertEquals(1, reply.toolCalls.size)
        assertEquals("tu_1", reply.toolCalls[0].id)
        assertEquals("send", reply.toolCalls[0].name)
        assertEquals("b", JSONObject(reply.toolCalls[0].argumentsJson).getString("body"))

        server.enqueue(ok("""{"content":[{"type":"text","text":"cut"}],"stop_reason":"max_tokens"}"""))
        assertEquals(StopReason.MaxTokens, turn().stop)
    }

    @Test
    fun thinkingBlocksBecomeReasoning() {
        server.enqueue(
            ok(
                """
                {"content":[{"type":"thinking","thinking":"hmm"},{"type":"text","text":"answer"}],
                 "stop_reason":"end_turn"}
                """.trimIndent(),
            ),
        )
        val reply = turn()
        assertEquals("answer", reply.text)
        assertEquals("hmm", reply.reasoning)
    }

    @Test
    fun unauthorizedIsAnHttpErrorAndIsNotRetried() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"type":"authentication_error"}}"""))
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertEquals(401, error.code)
        assertEquals(1, error.attempts)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rateLimitHonoursRetryAfterZeroThenSucceeds() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        server.enqueue(ok(textReply))
        val started = System.nanoTime()
        val reply = turn()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(2, reply.attempts)
        assertEquals(2, server.requestCount)
        assertTrue("Retry-After: 0 must not sleep", elapsedMs < 1_000)
    }

    @Test
    fun serverErrorsRetryThenSucceed() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(ok(textReply))
        val reply = turn()
        assertEquals(2, reply.attempts)
        assertEquals(2, server.requestCount)
        assertEquals("hello", reply.text)
    }

    @Test
    fun givesUpAfterThreeAttempts() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(500).setBody("boom")) }
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertEquals(500, error.code)
        assertEquals(3, error.attempts)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun slowBodyBecomesTimeout() {
        server.enqueue(ok(textReply).setBodyDelay(1, TimeUnit.SECONDS))
        val started = System.nanoTime()
        assertThrows(LlmError.Timeout::class.java) { turn(timeoutMs = 150) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
    }

    @Test
    fun badJsonIsMalformed() {
        server.enqueue(ok("this is not json"))
        assertThrows(LlmError.Malformed::class.java) { turn() }
    }

    @Test
    fun errorObjectInsideA200IsMalformed() {
        server.enqueue(ok("""{"type":"error","error":{"message":"overloaded"}}"""))
        assertThrows(LlmError.Malformed::class.java) { turn() }
    }

    @Test
    fun emptyReplyIsEmpty() {
        server.enqueue(ok("""{"content":[],"stop_reason":"end_turn"}"""))
        assertThrows(LlmError.Empty::class.java) { turn() }
    }

    @Test
    fun wrongFieldTypeIsMalformed() {
        server.enqueue(ok("""{"content":"nope","stop_reason":"end_turn"}"""))
        assertThrows(LlmError.Malformed::class.java) { turn() }
    }

    @Test
    fun redirectsAreNotFollowed() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertEquals(302, error.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancelThrowsCancelledAndDropsTheSocket() {
        server.enqueue(ok(textReply).setBodyDelay(3, TimeUnit.SECONDS))
        val pending = client().start(request())
        val started = System.nanoTime()
        pending.cancel()
        assertThrows(LlmError.Cancelled::class.java) { pending.await() }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
    }

    @Test
    fun encodesImagesAndToolSpecs() {
        server.enqueue(ok(textReply))
        val tool = ToolSpec("send", "send a message", """{"type":"object","properties":{}}""")
        val client = client(maxTokens = 64)
        client.start(
            ChatRequest(
                model = "claude-sonnet-4-5",
                messages = listOf(
                    Message.User(listOf(Part.Text("look"), Part.Image(byteArrayOf(1, 2, 3), "image/png"))),
                    Message.Assistant("ok", emptyList()),
                    Message.ToolResult("tu_1", "sent"),
                ),
                tools = listOf(tool),
                stream = false,
                timeoutMs = 5_000,
            ),
        ).await()
        val body = JSONObject(server.takeRequest().body.readUtf8())
        val content = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("image", content.getJSONObject(1).getString("type"))
        assertEquals("image/png", content.getJSONObject(1).getJSONObject("source").getString("media_type"))
        assertEquals("AQID", content.getJSONObject(1).getJSONObject("source").getString("data"))
        val declarations = body.getJSONArray("tools")
        assertEquals("send", declarations.getJSONObject(0).getString("name"))
        assertTrue(declarations.getJSONObject(0).getJSONObject("input_schema").has("properties"))
        // The tool result is a user turn with a tool_result block.
        val last = body.getJSONArray("messages").getJSONObject(body.getJSONArray("messages").length() - 1)
        assertEquals("user", last.getString("role"))
        assertEquals("tool_result", last.getJSONArray("content").getJSONObject(0).getString("type"))
    }

    @Test
    fun aServerThatEchoesTheKeyCannotLeakIt() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":"invalid key $key (from header x-api-key: $key)"}"""),
        )
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertNoLeak(error)

        server.enqueue(ok("""{"type":"error","error":{"message":"echo $key"}}"""))
        val malformed = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertNoLeak(malformed)
    }

    @Test
    fun aKeyOkHttpRefusesIsAFixedProtocolError() {
        val badKey = "sk-test-anthropic-key\nINJECTED"
        val client = AnthropicChatClient(server.url("/").toString().trimEnd('/'), badKey, 128)
        val error = assertThrows(LlmError.Malformed::class.java) { client.start(request()).await() }
        assertTrue("fixed wording, no copied exception text: ${error.message}",
            error.message.orEmpty().contains("the request headers are not valid"))
        assertFalse(error.message.orEmpty().contains("malformed: malformed:"))
        assertFalse(error.toString().contains("sk-test-anthropic-key"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun toolArgumentsAreCappedAtSixtyFourKiB() {
        fun toolReply(pad: Int) = ok(
            """
            {"content":[{"type":"tool_use","id":"tu_1","name":"send","input":{"blob":"${"x".repeat(pad)}"}}],
             "stop_reason":"tool_use"}
            """.trimIndent(),
        )
        // Just under 64 KiB of arguments is allowed; far beyond it is a protocol violation.
        server.enqueue(toolReply(pad = 64 * 1024 - 32))
        assertEquals(1, turn().toolCalls.size)

        server.enqueue(toolReply(pad = 64 * 1024 + 4096))
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertTrue(error.message!!.contains("64 KiB"))
    }

    @Test
    fun usageCountsEveryInputToken() {
        server.enqueue(
            ok(
                """
                {"content":[{"type":"text","text":"hi"}],"stop_reason":"end_turn",
                 "usage":{"input_tokens":10,"cache_read_input_tokens":5,"cache_creation_input_tokens":3,
                          "output_tokens":7}}
                """.trimIndent(),
            ),
        )
        val usage = turn().usage!!
        assertEquals(10 + 5 + 3, usage.inputTokens)
        assertEquals(5, usage.cachedInputTokens)
        assertEquals(7, usage.outputTokens)
    }

    /** No fragment of the key may appear in the message, the body, or the cause chain. */
    private fun assertNoLeak(error: Throwable) {
        assertFalse("message leaks the key", error.message.orEmpty().contains(key))
        assertFalse("toString leaks the key", error.toString().contains(key))
        if (error is LlmError.Http) {
            assertFalse("body leaks the key", error.body.contains(key))
            assertTrue("the secret must be replaced, not truncated away", error.body.contains("***"))
        }
        var cause = error.cause
        while (cause != null) {
            assertFalse("cause leaks the key", cause.message.orEmpty().contains(key))
            cause = cause.cause
        }
    }

    @Test
    fun aKeyStraddlingTheAbbreviateBoundaryIsStillGone() {
        // The provider's error text is ~200 chars before the key, so the 200-char display clip lands
        // inside the key: redaction must run on the full text first.
        val padding = "x".repeat(150)
        val struck = "$padding ${key.take(10)} rest"
        server.enqueue(ok("""{"type":"error","error":{"message":"$struck"}}"""))
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        val message = error.message.orEmpty()
        assertFalse("a key prefix survived the display clip", message.contains(key.take(10)))
        assertTrue(message.contains("***"))
    }

    @Test
    fun aKeyCutByTheByteCapIsRedactedAsATail() {
        // Server echoes the first 12 characters of the key and nothing else; that prefix is what a
        // capped read would keep.
        server.enqueue(MockResponse().setResponseCode(400).setBody("rejected: ${key.take(12)}"))
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertFalse(error.body.contains(key.substring(0, 6)))
    }

    /** OCR-F3: a 200 body spelling the key with \u escapes must not survive in the Malformed text. */
    @Test
    fun aUnicodeEscapedKeyInA200BodyIsOmitted() {
        // The key spelled as `s` + the rest: JSON's own spelling of the same characters.
        val escaped = "[\"\\u0073k" + key.removePrefix("sk") + "\"]"
        server.enqueue(ok(escaped))
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        val message = error.message.orEmpty()
        assertFalse(message.contains(key.removePrefix("sk").take(8)))
        assertTrue("the body is dropped, not quoted", message.contains("<provider body omitted>"))
    }
}
