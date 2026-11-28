package dev.pocketagent.llm.gemini

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class GeminiChatClientTest {

    private lateinit var server: MockWebServer
    private val key = "sk-test-gemini-key"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(model: String = "gemini-2.5-flash", maxTokens: Int = 256): ChatClient =
        GeminiChatClient(server.url("/").toString().trimEnd('/'), key, maxTokens)

    private fun request(model: String = "gemini-2.5-flash", timeoutMs: Long = 5_000) = ChatRequest(
        model = model,
        messages = listOf(Message.System("You plan one task."), Message.User(listOf(Part.Text("hello")))),
        tools = emptyList(),
        stream = false,
        timeoutMs = timeoutMs,
    )

    private fun turn(model: String = "gemini-2.5-flash", timeoutMs: Long = 5_000): Turn =
        client(model).start(request(model, timeoutMs)).await()

    private fun ok(body: String): MockResponse = MockResponse().setResponseCode(200).setBody(body)

    private val textReply = """
        {"candidates":[{"content":{"role":"model","parts":[{"text":"hello"}]},"finishReason":"STOP","index":0}],
         "usageMetadata":{"promptTokenCount":9,"candidatesTokenCount":2,"cachedContentTokenCount":3,"thoughtsTokenCount":1}}
    """.trimIndent()

    @Test
    fun sendsTheGenerateContentShape() {
        server.enqueue(ok(textReply))
        turn()
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", recorded.path)
        assertEquals(key, recorded.getHeader("x-goog-api-key"))
        assertNull(recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals(256, body.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        assertEquals(
            "You plan one task.",
            body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"),
        )
        val contents = body.getJSONArray("contents")
        assertEquals(1, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals("hello", contents.getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test
    fun stripsTheModelsPrefixFromThePath() {
        server.enqueue(ok(textReply))
        turn(model = "models/gemini-2.5-flash")
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", server.takeRequest().path)
    }

    @Test
    fun parsesTextStopReasonAndUsage() {
        server.enqueue(ok(textReply))
        val reply = turn()
        assertEquals("hello", reply.text)
        assertEquals(StopReason.EndTurn, reply.stop)
        assertEquals(9, reply.usage!!.inputTokens)
        assertEquals(2, reply.usage!!.outputTokens)
        assertEquals(3, reply.usage!!.cachedInputTokens)
        assertEquals(1, reply.usage!!.reasoningTokens)
        assertEquals(1, reply.attempts)
    }

    @Test
    fun mapsMaxTokensAndSafety() {
        server.enqueue(ok("""{"candidates":[{"content":{"parts":[{"text":"cut"}]},"finishReason":"MAX_TOKENS"}]}"""))
        assertEquals(StopReason.MaxTokens, turn().stop)

        server.enqueue(ok("""{"candidates":[{"content":{"parts":[{"text":"no"}]},"finishReason":"SAFETY"}]}"""))
        assertEquals(StopReason.ContentFilter, turn().stop)

        server.enqueue(ok("""{"candidates":[{"content":{"parts":[{"text":"?"}]},"finishReason":"SOMETHING_NEW"}]}"""))
        assertEquals(StopReason.Unknown("SOMETHING_NEW"), turn().stop)
    }

    @Test
    fun thoughtPartsBecomeReasoning() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"text":"thinking","thought":true},{"text":"answer"}]},
                  "finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val reply = turn()
        assertEquals("answer", reply.text)
        assertEquals("thinking", reply.reasoning)
    }

    @Test
    fun functionCallsBecomeToolCalls() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"functionCall":{"name":"send","args":{"to":"a"}}}]},
                  "finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val reply = turn()
        assertEquals(1, reply.toolCalls.size)
        assertEquals("send", reply.toolCalls[0].name)
        assertEquals("a", JSONObject(reply.toolCalls[0].argumentsJson).getString("to"))
    }

    @Test
    fun unauthorizedIsAnHttpErrorAndIsNotRetried() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":401}}"""))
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
        assertEquals(2, reply.attempts)
        assertEquals(2, server.requestCount)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test
    fun serverErrorsRetryThenSucceed() {
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(ok(textReply))
        assertEquals(2, turn().attempts)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun givesUpAfterThreeAttempts() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertEquals(503, error.code)
        assertEquals(3, error.attempts)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun slowBodyBecomesTimeout() {
        server.enqueue(ok(textReply).setBodyDelay(1, TimeUnit.SECONDS))
        assertThrows(LlmError.Timeout::class.java) { turn(timeoutMs = 150) }
    }

    @Test
    fun badJsonIsMalformed() {
        server.enqueue(ok("{not json"))
        assertThrows(LlmError.Malformed::class.java) { turn() }
    }

    @Test
    fun errorObjectInsideA200IsMalformed() {
        server.enqueue(ok("""{"error":{"code":500,"message":"internal"}}"""))
        assertThrows(LlmError.Malformed::class.java) { turn() }
    }

    @Test
    fun blockedOrEmptyCandidatesAreEmpty() {
        server.enqueue(ok("""{"candidates":[],"promptFeedback":{"blockReason":"SAFETY"}}"""))
        assertThrows(LlmError.Empty::class.java) { turn() }
        server.enqueue(ok("""{"candidates":[{"content":{"parts":[]},"finishReason":"STOP"}]}"""))
        assertThrows(LlmError.Empty::class.java) { turn() }
    }

    @Test
    fun redirectsAreNotFollowed() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/elsewhere")))
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertEquals(307, error.code)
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
    fun encodesImagesAndFunctionDeclarations() {
        server.enqueue(ok(textReply))
        client(maxTokens = 32).start(
            ChatRequest(
                model = "gemini-2.5-flash",
                messages = listOf(
                    Message.System("sys"),
                    Message.User(listOf(Part.Text("look"), Part.Image(byteArrayOf(1, 2, 3), "image/png"))),
                    Message.Assistant("ok", emptyList()),
                ),
                tools = listOf(dev.pocketagent.llm.ToolSpec("send", "send it", """{"type":"object","properties":{}}""")),
                stream = false,
                timeoutMs = 5_000,
            ),
        ).await()
        val body = JSONObject(server.takeRequest().body.readUtf8())
        val contents = body.getJSONArray("contents")
        val image = contents.getJSONObject(0).getJSONArray("parts").getJSONObject(1)
        assertEquals("image/png", image.getJSONObject("inline_data").getString("mime_type"))
        assertEquals("AQID", image.getJSONObject("inline_data").getString("data"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        val declaration = body.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0)
        assertEquals("send", declaration.getString("name"))
        assertTrue(declaration.getJSONObject("parameters").has("properties"))
    }

    @Test
    fun aServerThatEchoesTheKeyCannotLeakIt() {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":{"message":"bad x-goog-api-key: $key"}}"""),
        )
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertFalse(error.body.contains(key))
        assertTrue(error.body.contains("***"))
        assertFalse(error.toString().contains(key))

        server.enqueue(ok("""{"error":{"message":"echo $key"}}"""))
        val malformed = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertFalse(malformed.message.orEmpty().contains(key))
    }

    @Test
    fun aKeyOkHttpRefusesIsAFixedProtocolError() {
        val badKey = "sk-test-gemini-key\nINJECTED"
        val client = GeminiChatClient(server.url("/").toString().trimEnd('/'), badKey, 128)
        val error = assertThrows(LlmError.Malformed::class.java) { client.start(request()).await() }
        assertTrue("fixed wording, no copied exception text: ${error.message}",
            error.message.orEmpty().contains("the request headers are not valid"))
        assertFalse(error.message.orEmpty().contains("malformed: malformed:"))
        assertFalse(error.toString().contains("sk-test-gemini-key"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun stopWithAFunctionCallIsToolUse() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"functionCall":{"name":"send","args":{"to":"a"}}}]},
                  "finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val reply = turn()
        assertEquals(StopReason.ToolUse, reply.stop)
        assertEquals("send", reply.toolCalls.single().name)
    }

    @Test
    fun aFunctionCallWithoutArgsGetsAnEmptyObject() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"functionCall":{"name":"now"}}]},"finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val args = turn().toolCalls.single().argumentsJson
        assertEquals("{}", args)
    }

    @Test
    fun thoughtMustBeABoolean() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"text":"hmm","thought":"yes"},{"text":"answer"}]},
                  "finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertTrue(error.message!!.contains("thought"))
    }

    @Test
    fun toolArgumentsAreCappedAtSixtyFourKiB() {
        fun callReply(pad: Int) = ok(
            """
            {"candidates":[{"content":{"parts":[{"functionCall":{"name":"send","args":{"blob":"${"x".repeat(pad)}"}}}]},
              "finishReason":"STOP"}]}
            """.trimIndent(),
        )
        server.enqueue(callReply(pad = 64 * 1024 - 32))
        assertEquals(1, turn().toolCalls.size)

        server.enqueue(callReply(pad = 64 * 1024 + 4096))
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertTrue(error.message!!.contains("64 KiB"))
    }

    @Test
    fun theThinkingBudgetFollowsTheModelFamily() {
        fun budgetOf(model: String): Int? {
            server.enqueue(ok(textReply))
            turn(model = model)
            val config = JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("generationConfig")
            if (!config.has("thinkingConfig")) return null
            return config.getJSONObject("thinkingConfig").getInt("thinkingBudget")
        }

        // Flash can switch thinking off; Pro cannot and rejects 0 (documented minimum is 128).
        assertEquals(0, budgetOf("gemini-2.5-flash"))
        assertEquals(0, budgetOf("gemini-2.5-flash-lite"))
        assertEquals(128, budgetOf("gemini-2.5-pro"))
        // No per-request budget field for these: 2.0 rejects it, 3.x uses thinkingLevel.
        assertNull(budgetOf("gemini-2.0-flash"))
        assertNull(budgetOf("gemini-3-pro-preview"))
    }

    @Test
    fun aThoughtFieldOnAFunctionCallPartIsValidatedToo() {
        server.enqueue(
            ok(
                """
                {"candidates":[{"content":{"parts":[{"functionCall":{"name":"send","args":{}},"thought":"yes"}]},
                  "finishReason":"STOP"}]}
                """.trimIndent(),
            ),
        )
        val error = assertThrows(LlmError.Malformed::class.java) { turn() }
        assertTrue(error.message!!.contains("thought"))
    }

    @Test
    fun aKeyStraddlingTheErrorMessageBoundaryIsStillGone() {
        val padding = "y".repeat(150)
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":"$padding ${key.take(10)} more"}"""),
        )
        val error = assertThrows(LlmError.Http::class.java) { turn() }
        assertFalse(error.body.contains(key.take(10)))
        assertTrue(error.body.contains("***"))
    }

    @Test
    fun aTenantPrefixIsKeptForANormalModel() {
        server.enqueue(ok(textReply))
        val base = server.url("/tenant-a").toString().trimEnd('/')
        GeminiChatClient(base, key).start(request()).await()
        assertEquals("/tenant-a/v1beta/models/gemini-2.5-flash:generateContent", server.takeRequest().path)
    }

    @Test
    fun aModelNameCannotWalkIntoAnotherTenantBeforeAnyRequest() {
        val base = server.url("/tenant-a").toString().trimEnd('/')
        for (model in listOf("../tenant-b/steal", "models/../../tenant-b", "gemini%2F..%2Ftenant-b", "gemini/../x", "gemini?x=1", "gemini#x")) {
            val error = runCatching { GeminiChatClient(base, key).start(request(model)).await() }.exceptionOrNull()
            assertTrue("$model must be refused: $error", error is LlmError.Malformed)
        }
        assertEquals("the other prefix saw no request", 0, server.requestCount)
    }

    @Test
    fun onlyAFamilyIdWithAnOptionalModelsPrefixIsAValidGeminiSegment() {
        assertEquals("gemini-2.5-flash", validGeminiModelId("models/gemini-2.5-flash"))
        assertEquals("gemini-3-pro-preview", validGeminiModelId("gemini-3-pro-preview"))
        assertNull(validGeminiModelId("../tenant-b"))
        assertNull(validGeminiModelId("models/../x"))
        assertNull(validGeminiModelId("gemini%2f.."))
        assertNull(validGeminiModelId("gemini%2e%2e"))
        assertNull(validGeminiModelId("gemini\\x"))
        assertNull(validGeminiModelId("gemini?x=1"))
        assertNull(validGeminiModelId("gemini#x"))
        assertNull(validGeminiModelId("models/gemini/../../x"))
    }
}
