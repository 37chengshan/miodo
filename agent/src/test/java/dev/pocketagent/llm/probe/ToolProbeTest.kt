package dev.pocketagent.llm.probe

import dev.pocketagent.model.Providers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * M6 (tt 11-28): "测试连接：用一次 tool call 来测（证明模型会调工具，不只是 key 有效）".
 *
 * Review §1 P0 item 5 asks for a **sandbox echo tool** and asserts on the request: a legal tool name and a structured
 * parameter schema. It also asks for three negative controls, so the three answers the page renders are each produced
 * by their own input:
 *
 *  | input | answer |
 *  |---|---|
 *  | a tool call | [ToolProbeResult.ToolCalled], with the name and arguments the model emitted |
 *  | plain prose, no call | [ToolProbeResult.NoToolCall] — the key is fine, the setup cannot run a task |
 *  | a malformed tool call | [ToolProbeResult.Failed] with the provider's own classification |
 *  | a timeout | [ToolProbeResult.Failed] with [TestResult.Timeout] |
 */
class ToolProbeTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        // A deliberately slow reply (the timeout case) still holds the socket when the test ends; closing it first
        // keeps MockWebServer's own shutdown from waiting for a queue that is still serving it.
        server.close()
    }

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun probe(client: OkHttpClient = OkHttpClient()) = ToolProbe(client)

    /**
     * An SSE reply carrying one tool call.
     *
     * The probe asks for a stream exactly when a plan would ([dev.pocketagent.llm.ProviderClients.supportsStreaming]),
     * so an OpenAI-compatible endpoint answers with events, not with one JSON document — the same shape
     * `ReasoningRequestTest` uses for the plain probe.
     */
    private fun sseToolCall(name: String = "get_time", arguments: String = "{}"): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[" +
                "{\"index\":0,\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":${'"'}$arguments${'"'}}}]}," +
                "\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                "data: [DONE]\n\n",
        )

    /** An SSE reply with no call: the model said one word. */
    private fun sseProse(text: String = "pong"): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$text\"}," +
                "\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n",
        )

    /** The probe's request, as the provider saw it. */
    private fun sentBody(): JSONObject = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())

    @Test
    fun theRequestCarriesTheSandboxToolWithAStructuredSchema() = runBlocking {
        server.enqueue(sseToolCall())
        val result = probe().probe(Providers.CUSTOM, base(), "fake", "sk-test")
        assertTrue("expected a call, got $result", result is ToolProbeResult.ToolCalled)

        val body = sentBody()
        val tool = body.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", tool.getString("type"))
        val fn = tool.getJSONObject("function")
        assertEquals("get_time", fn.getString("name"))
        // "Structured parameters": the schema is a JSON Schema object, not a string the provider must parse.
        val parameters = fn.getJSONObject("parameters")
        assertEquals("object", parameters.getString("type"))
        // The probe asks for the call rather than hoping for one.
        assertEquals("required", body.getString("tool_choice"))
        // No 16-token cap: a thinking model spends its reasoning before it emits a call, so the plain probe's 16-token
        // limit is exactly the thing that would make every tool-capable setup look like a model that cannot call.
        // OpenAI-compatible requests carry no cap at all (the provider's own default), which is >= any cap this probe
        // would ask for; Anthropic and Gemini get [ToolProbeSpec.maxTokens] explicitly.
        assertTrue(
            "a 16-token cap would truncate before the call",
            !body.has("max_tokens") || body.getInt("max_tokens") >= 1_024,
        )
    }

    @Test
    fun aToolCallIsReportedWithItsNameArgumentsAndLatency() = runBlocking {
        server.enqueue(sseToolCall())
        val result = probe().probe(Providers.CUSTOM, base(), "fake", "sk-test")
        val called = result as ToolProbeResult.ToolCalled
        assertEquals("get_time", called.toolName)
        assertEquals("{}", called.argumentsJson)
        assertTrue("a round trip takes measurable time", called.latencyMs >= 0)
    }

    @Test
    fun plainProseIsNotABrokenKey() = runBlocking {
        // Negative control 1 (review §1 P0 item 5): the model answers, and does not call. The key works; the setup
        // cannot run a task. Reporting this as a failure would send the owner to re-paste a key that is fine.
        server.enqueue(sseProse())
        val result = probe().probe(Providers.CUSTOM, base(), "fake", "sk-test")
        assertTrue("expected prose, got $result", result is ToolProbeResult.NoToolCall)
        assertEquals(ToolProbeSpec.DEFAULT.toolName, sentBody().getJSONArray("tools").getJSONObject(0)
            .getJSONObject("function").getString("name"))
    }

    @Test
    fun aMalformedToolCallIsNamedAsABrokenToolFormat() = runBlocking {
        // Negative control 2: the model emits a call whose arguments are not a JSON object. It tried to call, so this
        // must not read as "no tool call"; and it is not a transport failure either — the page's next step is "this
        // model's tool format is not one a task can send" (review P1-4). The probe asks the transport to pass the raw
        // arguments through so it can make that distinction itself.
        server.enqueue(sseToolCall(arguments = "{not json"))
        val result = probe().probe(Providers.CUSTOM, base(), "fake", "sk-test")
        val broken = result as ToolProbeResult.WrongTool
        assertFalse("the name was right; the arguments were not", broken.wrongName)
        assertEquals("{not json", broken.argumentsJson)
    }

    @Test
    fun aTimeoutIsReportedAsATimeoutWithItsLatency() = runBlocking {
        // Negative control 3: the server accepts the connection and never answers.
        //
        // The deadline is the *request's* (ChatRequest.timeoutMs is the whole-call budget the transport enforces
        // across its own retries), not the injected client's call timeout — the client replaces that on purpose, and
        // production therefore sets the budget on the spec.
        server.enqueue(MockResponse().setResponseCode(200).setBodyDelay(2, TimeUnit.SECONDS).setBody("data: {}\n\n"))
        val result = probe().probe(
            Providers.CUSTOM,
            base(),
            "fake",
            "sk-test",
            spec = ToolProbeSpec.DEFAULT.copy(timeoutMs = 500),
        )
        val failed = result as ToolProbeResult.Failed
        assertEquals("result=$result", TestResult.Timeout, failed.reason)
        assertTrue("a timed-out probe reports how long it waited, not 10 s", failed.latencyMs in 400..3_000)
    }

    @Test
    fun anUnauthorizedKeyStaysABadKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        val result = probe().probe(Providers.CUSTOM, base(), "fake", "sk-test")
        assertEquals(TestResult.BadKey, (result as ToolProbeResult.Failed).reason)
    }

    @Test
    fun aGeminiStyleKeyRefusalIsAlsoABadKey() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"code":400,"status":"API_KEY_INVALID","message":"API key not valid."}}"""),
        )
        val result = probe().probe(Providers.GEMINI, base(), "gemini-2.5-flash", "sk-test")
        assertEquals(TestResult.BadKey, (result as ToolProbeResult.Failed).reason)
    }

    @Test
    fun anUnusableAddressNeverMakesARequest() = runBlocking {
        val result = probe().probe(Providers.CUSTOM, "ftp://nope", "fake", "sk-test")
        assertEquals(TestResult.NotFound, (result as ToolProbeResult.Failed).reason)
        assertEquals("no request may be made", 0, server.requestCount)
    }

    @Test
    fun aMalformedProbeSchemaIsRefusedBeforeAnyRequest() = runBlocking {
        // The schema is *our* input, not the provider's: a probe that sends it anyway would blame the key for our bug.
        val result = probe().probe(
            Providers.CUSTOM,
            base(),
            "fake",
            "sk-test",
            spec = ToolProbeSpec.DEFAULT.copy(parametersJsonSchema = "{not json"),
        )
        assertEquals(TestResult.Unexpected(0), (result as ToolProbeResult.Failed).reason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theOldPlainProbeStillExistsAndIsUnchanged() = runBlocking {
        // M6 says the old probe is kept: the settings page offers both, and a page that only wants "does this key
        // work" must keep its 16-token call rather than paying for a tool-capable one.
        server.enqueue(sseProse())
        val result = ModelProbe().testConnection(Providers.CUSTOM, base(), "fake", "sk-test")
        assertTrue("expected Ok, got $result", result is TestResult.Ok)
        val body = sentBody()
        assertEquals(16, body.getInt("max_tokens"))
        assertEquals(0, body.optJSONArray("tools")?.length() ?: 0)
    }
}
