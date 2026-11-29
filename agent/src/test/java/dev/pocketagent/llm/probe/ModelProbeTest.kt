package dev.pocketagent.llm.probe

import dev.pocketagent.llm.LlmError
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import java.util.concurrent.TimeUnit

class ModelProbeTest {

    private lateinit var server: MockWebServer
    private val key = "sk-test-probe-key"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun probe(callTimeoutSeconds: Long = 5) = ModelProbe(
        OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .build(),
    )

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun chatReply() = """
        {"choices":[{"message":{"content":"pong"},"finish_reason":"stop"}]}
    """.trimIndent()

    @Test
    fun aTwoHundredIsOkAndSendsASmallRealRequest() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()))
        val result = probe().testConnection("custom", base(), "llama3", key)
        assertTrue("expected Ok, got $result", result is TestResult.Ok)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals(16, body.getInt("max_tokens"))
        assertEquals("llama3", body.getString("model"))
        // The probe mirrors planning: the OpenAI-compatible flavor streams, so a server that rejects
        // `stream_options` fails here rather than on the first plan (THINK-FIX1 item 6). The custom
        // flavor is OpenAI-compatible, so it shares that shape; only Anthropic/Gemini do not stream.
        assertEquals(true, body.getBoolean("stream"))
        assertTrue(body.has("stream_options"))
        assertTrue(body.getJSONArray("messages").length() >= 2)
    }

    @Test
    fun anthropicProbesUseTheMessagesEndpoint() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"ok"}]}"""))
        val result = probe().testConnection("anthropic", base(), "claude-sonnet-4-5", key)
        assertTrue(result is TestResult.Ok)
        val recorded = server.takeRequest()
        assertEquals("/v1/messages", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
        assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        assertEquals(16, JSONObject(recorded.body.readUtf8()).getInt("max_tokens"))
    }

    @Test
    fun geminiProbesUseGenerateContent() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""),
        )
        val result = probe().testConnection("gemini", base(), "models/gemini-2.5-flash", key)
        assertTrue(result is TestResult.Ok)
        val recorded = server.takeRequest()
        assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", recorded.path)
        assertEquals(key, recorded.getHeader("x-goog-api-key"))
        assertEquals(16, JSONObject(recorded.body.readUtf8()).getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test
    fun aReasoningModelRejectionRetriesWithMaxCompletionTokens() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"error":{"message":"Unsupported parameter: 'max_tokens' is not supported with this model. """ +
                    """Use 'max_completion_tokens' instead.","type":"invalid_request_error"}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()))

        val result = probe().testConnection("custom", base(), "o4-mini", key)

        assertTrue("expected Ok after the retry, got $result", result is TestResult.Ok)
        assertEquals(2, server.requestCount)
        val first = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(16, first.getInt("max_tokens"))
        assertFalse(first.has("max_completion_tokens"))
        val second = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(16, second.getInt("max_completion_tokens"))
        assertFalse("the rejected parameter must be gone", second.has("max_tokens"))
        assertEquals("o4-mini", second.getString("model"))
    }

    @Test
    fun theTokenRetryHappensOnlyOnce() = runBlocking {
        repeat(2) {
            server.enqueue(
                MockResponse().setResponseCode(400)
                    .setBody("""{"error":{"message":"Unsupported parameter: 'max_tokens'"}}"""),
            )
        }
        val result = probe().testConnection("custom", base(), "o4-mini", key)
        assertEquals(TestResult.NotFound, result)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aFourHundredAboutSomethingElseIsNotRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"unknown model"}"""))
        assertEquals(TestResult.NotFound, probe().testConnection("custom", base(), "nope", key))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun onlyOpenAiFlavorRetriesTheTokenParameter() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"max_tokens or max_completion_tokens: nope"}}"""),
        )
        assertEquals(
            TestResult.NotFound,
            probe().testConnection("anthropic", base(), "claude-sonnet-4-5", key),
        )
        assertEquals("Anthropic has one fixed field and must not re-send", 1, server.requestCount)
    }

    @Test
    fun aBlankKeySendsNoAuthHeader() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()))
        probe().testConnection("custom", "http://127.0.0.1:${server.port}", "llama3", "")
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun badKeysAreBadKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid key"}"""))
        assertEquals(TestResult.BadKey, probe().testConnection("custom", base(), "m", key))
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))
        assertEquals(TestResult.BadKey, probe().testConnection("openai", base(), "m", key))
        // Gemini reports a bad key as 400 API_KEY_INVALID.
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"status":"API_KEY_INVALID"}}"""))
        assertEquals(TestResult.BadKey, probe().testConnection("gemini", base(), "gemini-2.5-flash", key))
    }

    @Test
    fun addressOrModelProblemsAreNotFound() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))
        assertEquals(TestResult.NotFound, probe().testConnection("custom", base(), "nope", key))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"unknown model"}"""))
        assertEquals(TestResult.NotFound, probe().testConnection("anthropic", base(), "nope", key))
    }

    @Test
    fun rateLimitAndServerErrorsKeepTheirCode() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(TestResult.RateLimited, probe().testConnection("custom", base(), "m", key))
        server.enqueue(MockResponse().setResponseCode(402))
        assertEquals(TestResult.NoCredit, probe().testConnection("deepseek", base(), "m", key))
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(TestResult.Unexpected(500), probe().testConnection("custom", base(), "m", key))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(TestResult.Unexpected(503), probe().testConnection("custom", base(), "m", key))
    }

    @Test
    fun aSlowServerIsATimeout() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()).setBodyDelay(3, TimeUnit.SECONDS))
        assertEquals(TestResult.Timeout, probe(callTimeoutSeconds = 1).testConnection("custom", base(), "m", key))
    }

    @Test
    fun aClosedPortIsNetwork() = runBlocking {
        val port = server.port
        server.shutdown()
        assertEquals(TestResult.Network, probe().testConnection("custom", "http://127.0.0.1:$port", "m", key))
    }

    @Test
    fun listsOpenAiModelIds() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"data":[{"id":"deepseek-chat"},{"id":"deepseek-reasoner"}]}"""),
        )
        val result = probe().listModels("deepseek", base(), key)
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), result.getOrThrow())
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/v1/models", recorded.path)
        assertEquals("Bearer $key", recorded.getHeader("Authorization"))
    }

    @Test
    fun listsAnthropicModelIds() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"claude-sonnet-4-5"}]}"""))
        assertEquals(listOf("claude-sonnet-4-5"), probe().listModels("anthropic", base(), key).getOrThrow())
        val recorded = server.takeRequest()
        assertEquals("/v1/models", recorded.path)
        assertEquals(key, recorded.getHeader("x-api-key"))
    }

    @Test
    fun listsGeminiModelsAndSkipsThoseWithoutGenerateContent() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"models":[
                  {"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent","countTokens"]},
                  {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]},
                  {"name":"models/gemini-2.5-pro"}
                ]}
                """.trimIndent(),
            ),
        )
        val result = probe().listModels("gemini", base(), key).getOrThrow()
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), result)
        val recorded = server.takeRequest()
        assertEquals("/v1beta/models", recorded.path)
        assertEquals(key, recorded.getHeader("x-goog-api-key"))
    }

    @Test
    fun modelListErrorsSurfaceAsFailures() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("nope"))
        val badKey = probe().listModels("custom", base(), key)
        assertTrue(badKey.isFailure)
        assertEquals(401, (badKey.exceptionOrNull() as LlmError.Http).code)

        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        val malformed = probe().listModels("custom", base(), key)
        assertTrue(malformed.exceptionOrNull() is LlmError.Malformed)
    }

    @Test
    fun aKeyOkHttpRefusesIsUnexpectedAndNeverAppears() = runBlocking {
        // OkHttp throws IllegalArgumentException for a header value with a newline, and its message
        // contains the whole value; the probe must turn that into a value, not an exception.
        val badKey = "sk-test-very-secret\nMORE"
        val result = probe().testConnection("custom", base(), "m", badKey)
        assertEquals(TestResult.Unexpected(0), result)
        assertEquals(0, server.requestCount)

        val listed = probe().listModels("custom", base(), badKey)
        assertTrue(listed.isFailure)
        val error = listed.exceptionOrNull()!!
        assertFalse(error.message.orEmpty().contains("sk-test"))
        assertFalse(error.message.orEmpty().contains("very-secret"))
        assertTrue(error is dev.pocketagent.llm.LlmError.Malformed)
    }

    @Test
    fun aBadBaseUrlIsNotFoundWithoutARequest() = runBlocking {
        assertEquals(TestResult.NotFound, probe().testConnection("deepseek", "ftp://nope", "m", key))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun anInjectedClientCannotTurnOnRedirects() = runBlocking {
        // OkHttp's default client follows redirects; the probe refuses them regardless.
        val following = OkHttpClient.Builder().followRedirects(true).build()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()))
        val result = ModelProbe(following).testConnection("custom", base(), "m", key)
        assertEquals(TestResult.Unexpected(302), result)
        assertEquals("a 3xx must not be followed to another host", 1, server.requestCount)
    }

    @Test
    fun aTwoHundredMustHaveTheReplyShapeToBeOk() = runBlocking {
        // An HTML landing page answered with 200 and the right content type is not a working setup.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html><body>Welcome to the proxy</body></html>"),
        )
        assertEquals(TestResult.Unexpected(200), probe().testConnection("custom", base(), "m", key))

        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(TestResult.Unexpected(204), probe().testConnection("custom", base(), "m", key))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"error":{"message":"nope"}}"""))
        assertEquals(TestResult.Unexpected(200), probe().testConnection("custom", base(), "m", key))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[]}"""))
        assertEquals(TestResult.Unexpected(200), probe().testConnection("custom", base(), "m", key))
    }

    @Test
    fun aTwoHundredWithTheRightShapeIsOkForEveryFlavor() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(chatReply()))
        assertTrue(probe().testConnection("custom", base(), "m", key) is TestResult.Ok)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[{"type":"text","text":"pong"}]}"""))
        assertTrue(probe().testConnection("anthropic", base(), "m", key) is TestResult.Ok)

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"candidates":[{"content":{"parts":[{"text":"pong"}]},"finishReason":"STOP"}]}"""),
        )
        assertTrue(probe().testConnection("gemini", base(), "m", key) is TestResult.Ok)
    }

    @Test
    fun anthropicModelListsFollowLastIdPages() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"data":[{"id":"claude-a"}],"has_more":true,"last_id":"claude-a"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"data":[{"id":"claude-b"}],"has_more":false}"""),
        )
        val ids = probe().listModels("anthropic", base(), key).getOrThrow()
        assertEquals(listOf("claude-a", "claude-b"), ids)
        assertEquals("/v1/models", server.takeRequest().path)
        assertEquals("/v1/models?after_id=claude-a", server.takeRequest().path)
    }

    @Test
    fun geminiModelListsFollowNextPageToken() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """{"models":[{"name":"models/gemini-2.5-flash"}],"nextPageToken":"page2"}""",
                ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"models":[{"name":"models/gemini-2.5-pro"}]}"""),
        )
        val ids = probe().listModels("gemini", base(), key).getOrThrow()
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), ids)
        assertEquals("/v1beta/models", server.takeRequest().path)
        assertEquals("/v1beta/models?pageToken=page2", server.takeRequest().path)
    }

    @Test
    fun aRepeatingPageTokenDoesNotLoopForever() = runBlocking {
        repeat(12) {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"models":[{"name":"models/gemini-2.5-flash"}],"nextPageToken":"same"}"""),
            )
        }
        val ids = probe().listModels("gemini", base(), key).getOrThrow()
        assertEquals(listOf("gemini-2.5-flash"), ids)
        assertEquals("bounded by the page cap", 10, server.requestCount)
    }

    @Test
    fun anEchoStraddlingTheDisplayLimitKeepsNoKeyPrefix() = runBlocking {
        // The key starts before the 4000-char display clip: clipping first would keep 20 characters
        // of it, so the body must be redacted in full before it is shortened.
        val body = "x".repeat(3_980) + key + "y".repeat(100)
        server.enqueue(MockResponse().setResponseCode(400).setBody(body))
        val result = probe().listModels("custom", base(), key)
        val error = result.exceptionOrNull() as dev.pocketagent.llm.LlmError.Http
        assertFalse(error.body.contains(key.substring(0, 6)))
        assertTrue(error.body.contains("***"))
    }

    @Test
    fun aStatusLineThatEchoesTheKeyIsNotSurfaced() = runBlocking {
        // A raw socket answering with a status line containing the key: OkHttp puts that line in a
        // ProtocolException. The probe must keep only the exception family.
        //
        // The status code is four digits on purpose: a 3-digit 999 parses as a valid HTTP status, so
        // the reply would become LlmError.Http (a different family) whenever the socket happened to
        // deliver the whole line — the assertion would then depend on timing, not on redaction.
        val socket = java.net.ServerSocket(0)
        val port = socket.localPort
        val worker = Thread {
            runCatching {
                socket.accept().use { client ->
                    client.getOutputStream().write("HTTP/1.1 2000 $key\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                }
            }
            runCatching { socket.close() }
        }
        worker.isDaemon = true
        worker.start()
        try {
            val result = probe().listModels("custom", "http://127.0.0.1:$port", key)
            val error = result.exceptionOrNull()!!
            assertTrue("type family is kept: ${error.javaClass}", error is java.io.IOException)
            assertFalse(error.message.orEmpty().contains(key))
            assertFalse(error.toString().contains(key))
            assertNull("no original cause may travel", error.cause)
        } finally {
            runCatching { socket.close() }
        }
    }

    @Test
    fun nestedEnvelopesAreCheckedNotJustTheirPresence() = runBlocking {
        // message/candidate/content null are all unusable envelopes, even though the arrays exist.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":null}]}"""))
        assertEquals(TestResult.Unexpected(200), probe().testConnection("custom", base(), "m", key))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"candidates":[null]}"""))
        assertEquals(TestResult.Unexpected(200), probe().testConnection("gemini", base(), "gemini-2.5-flash", key))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":[null]}"""))
        assertEquals(TestResult.Unexpected(200), probe().testConnection("anthropic", base(), "claude-sonnet-4-5", key))

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"candidates":[{"content":{"parts":null}}],"finishReason":"STOP"}"""),
        )
        assertEquals(TestResult.Unexpected(200), probe().testConnection("gemini", base(), "gemini-2.5-flash", key))
    }

    @Test
    fun aTokenLimitedReplyIsStillOk() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"content":""},"finish_reason":"length"}]}""",
            ),
        )
        assertTrue(probe().testConnection("custom", base(), "m", key) is TestResult.Ok)
    }

    /** OCR-F3: the same escape trick in a model-list error body. */
    @Test
    fun aGeminiModelCannotMoveAProbeToAnotherTenantPrefix() = runBlocking {
        val tenant = server.url("/tenant-a").toString().trimEnd('/')
        val result = probe().testConnection("gemini", tenant, "../tenant-b/steal", key)

        assertEquals(TestResult.NotFound, result)
        assertEquals("the other prefix saw no request", 0, server.requestCount)
    }

    @Test
    fun aUnicodeEscapedKeyInAModelListErrorIsOmitted() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":"\u0073k-test-123456789 is not valid"}"""),
        )
        val error = probe().listModels("custom", base(), "sk-test-123456789").exceptionOrNull() as dev.pocketagent.llm.LlmError.Http
        assertEquals("<provider body omitted>", error.body)
        assertFalse(error.body.contains("123456789"))
    }
}
