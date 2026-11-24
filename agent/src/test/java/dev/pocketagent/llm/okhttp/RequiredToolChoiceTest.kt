package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

/**
 * VD-1124 a20: a turn that must call a tool says so, and a provider that refuses is asked once more without it.
 *
 * The measured problem (5560, real model): one to three turns of a five-step task answered in prose instead of
 * calling a tool — four to six seconds each, and three in a row ended the run as MODEL_NO_ACTION
 * (`turn tool=NoAction` in the log). The screen loop's every turn is meant to be an action; chat, planning, vision
 * description and memory calls are meant to be prose, so the switch is off by default and only that loop sets it.
 */
class RequiredToolChoiceTest {

    private lateinit var server: MockWebServer

    private val tool = ToolSpec("tap", "tap a control", """{"type":"object","properties":{}}""")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // The refusal memory is process-wide; one case must not decide another's fallback.
        RefusesRequiredToolChoice.forgetAll()
    }

    @After
    fun tearDown() {
        server.shutdown()
        RefusesRequiredToolChoice.forgetAll()
    }

    private fun client(baseUrl: String = server.url("/v1/").toString()) = OkHttpChatClient(baseUrl, "sk-test")

    private fun request(
        requireToolUse: Boolean,
        tools: List<ToolSpec> = listOf(tool),
        model: String = "m",
    ) = ChatRequest(
        model = model,
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = tools,
        stream = false,
        timeoutMs = 5_000,
        requireToolUse = requireToolUse,
    )

    /** A minimal non-stream chat completion, so the call can succeed and the body be inspected. */
    private fun okBody() = """
        {"id":"x","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"hi"}}],
         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
    """.trimIndent()

    private fun sentToolChoice(): String? {
        val body = JSONObject(server.takeRequest().body.readUtf8())
        return if (body.has("tool_choice")) body.getString("tool_choice") else null
    }

    // ---- the three body shapes ------------------------------------------------------------------------------

    @Test
    fun theSwitchOffSendsAutoExactlyAsBefore() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = false)).await()
        assertEquals("the shape every existing caller has always produced", "auto", sentToolChoice())
    }

    @Test
    fun theSwitchOnSendsRequired() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true)).await()
        assertEquals("required", sentToolChoice())
    }

    @Test
    fun aRequestWithNoToolsCarriesNoChoiceAtAll() {
        // The key only means anything with tools; a request without them must stay byte-identical.
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true, tools = emptyList())).await()
        assertEquals("no tools, no tool_choice", null, sentToolChoice())
    }

    // ---- the one fallback -----------------------------------------------------------------------------------

    @Test
    fun aProviderThatRefusesRequiredIsAskedOnceMoreWithAuto() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"tool_choice: required is not supported"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        val turn = client().start(request(requireToolUse = true)).await()

        assertEquals("required first", "required", sentToolChoice())
        assertEquals("then auto", "auto", sentToolChoice())
        assertEquals("two requests were made, and the refused one counts", 2, turn.attempts)
    }

    @Test
    fun theRefusalIsRememberedForThatEndpointAndModel() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"tool_choice required unsupported"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true)).await()
        assertEquals("required", sentToolChoice())
        assertEquals("auto", sentToolChoice())

        // Next call, same base URL and model: straight to "auto", no refused request.
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true)).await()
        assertEquals("remembered: no second refusal is paid for", "auto", sentToolChoice())
    }

    @Test
    fun aRefusalForOneModelDoesNotChangeAnother() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"tool_choice required unsupported"}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true, model = "m-a")).await()
        sentToolChoice(); sentToolChoice()

        // A different model on the same endpoint may accept it: it must still be asked with "required".
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        client().start(request(requireToolUse = true, model = "m-b")).await()
        assertEquals("required", sentToolChoice())
    }

    // ---- everything else keeps its path ---------------------------------------------------------------

    @Test
    fun anUnrelated4xxIsNotFallenBackFrom() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"invalid api key"}}"""),
        )
        val error = assertThrows(LlmError.Http::class.java) {
            client().start(request(requireToolUse = true)).await()
        }
        assertEquals(400, error.code)
        assertEquals("no second request for our own bad request", 1, error.attempts)
        assertEquals("and it was the only one", 1, server.requestCount)
    }

    @Test
    fun aRateLimitOr5xxKeepsTheExistingRetryPolicy() {
        // 429 is retried by the pre-existing policy (unchanged), never by the tool_choice fallback.
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okBody()))
        val turn = client().start(request(requireToolUse = true)).await()
        assertEquals("the existing retry made the second request", 2, turn.attempts)
        // Both carried "required" — the fallback did not fire.
        assertEquals("required", sentToolChoice())
        assertEquals("required", sentToolChoice())
    }

    @Test
    fun aRefusalWithNoMentionOfToolChoiceIsNotFallenBackFrom() {
        // A 400 that is about something else must not be read as "this provider cannot do required": that would
        // hide our bug and spend a request.
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad body"}}"""))
        assertThrows(LlmError.Http::class.java) { client().start(request(requireToolUse = true)).await() }
        assertEquals(1, server.requestCount)
    }

    // ---- who turns it on -----------------------------------------------------------------------------

    @Test
    fun onlyTheScreenLoopTurnsItOn() {
        // Source-level on purpose: the four other production callers build their request inline with tools that are
        // empty (or are other protocol clients), and what must not happen is a chat/vision/plan call growing the
        // switch by accident. Each non-planner construction is checked to leave it alone.
        val root = java.io.File("src/main/java/dev/pocketagent")
        val callers = listOf(
            "agent/LlmPlanner.kt",
            "agent/vision/VisionAccess.kt",
            "llm/probe/ModelProbe.kt",
        )
        callers.forEach { relative ->
            val text = java.io.File(root, relative).readText()
            assertTrue("$relative has no ChatRequest", text.contains("ChatRequest("))
            assertFalse(
                "$relative turns on requireToolUse; that is the screen loop's decision only",
                text.contains("requireToolUse"),
            )
        }
        val planner = java.io.File(root, "agent/display/ModelDisplayPlanner.kt").readText()
        assertEquals(
            "the screen loop's three requests (tree, text, vision) all require a tool",
            3,
            Regex("requireToolUse = true").findAll(planner).count(),
        )
    }
}
