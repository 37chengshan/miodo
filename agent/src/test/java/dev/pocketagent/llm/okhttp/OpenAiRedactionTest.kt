package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The shipped OpenAI client's key handling. The 60-case conformance oracle lives in the standalone
 * M0-D build and covers protocol behaviour; these three cover what the oracle cannot: a server that
 * echoes the key, and OkHttp refusing a header value (whose exception quotes it).
 */
class OpenAiRedactionTest {

    private lateinit var server: MockWebServer
    private val key = "sk-test-openai-secret"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(baseUrl: String = server.url("/v1/").toString(), apiKey: String = key) =
        OkHttpChatClient(baseUrl, apiKey)

    private fun request() = ChatRequest(
        model = "gpt-4o-mini",
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = false,
        timeoutMs = 5_000,
    )

    @Test
    fun anErrorBodyThatEchoesTheKeyIsRedacted() {
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"invalid Authorization: Bearer $key"}}"""),
        )
        val error = assertThrows(LlmError.Http::class.java) { client().start(request()).await() }
        assertEquals(400, error.code)
        assertFalse(error.body.contains(key))
        assertTrue("the secret must be substituted, not truncated away", error.body.contains("***"))
        assertFalse(error.message.orEmpty().contains(key))
        assertFalse(error.toString().contains(key))
    }

    @Test
    fun aRejectedBodyThatEchoesTheKeyIsRedactedInTheMessage() {
        // A 200 body that is valid JSON but not an object: the parser quotes it in the detail.
        server.enqueue(MockResponse().setResponseCode(200).setBody(""""proxy said: Bearer $key"""".trim()))
        val error = assertThrows(LlmError.Malformed::class.java) { client().start(request()).await() }
        assertFalse(error.message.orEmpty().contains(key))
        assertTrue(error.message.orEmpty().contains("***"))
        assertFalse(error.message.orEmpty().contains("malformed: malformed:"))
    }

    @Test
    fun aKeyOkHttpRefusesIsAFixedProtocolError() {
        val badKey = "sk-test-openai-secret\nINJECTED"
        val error = assertThrows(LlmError.Malformed::class.java) {
            client(apiKey = badKey).start(request()).await()
        }
        assertTrue(error.message.orEmpty().contains("the request headers are not valid"))
        assertFalse(error.message.orEmpty().contains("malformed: malformed:"))
        assertFalse(error.toString().contains("sk-test-openai-secret"))
        assertEquals(0, server.requestCount)
    }

    /** OCR-F3: the shipped OpenAI client has the same `\u` escape bypass and must drop the body. */
    @Test
    fun aUnicodeEscapedEchoDropsTheWholeBody() {
        val escaped = "[\"\\u0073k" + key.removePrefix("sk") + "\"]"
        server.enqueue(MockResponse().setResponseCode(200).setBody(escaped))

        val error = assertThrows(LlmError.Malformed::class.java) { client().start(request()).await() }

        assertFalse(error.message.orEmpty().contains(key.removePrefix("sk").take(8)))
        assertTrue("the body is dropped, not quoted", error.message.orEmpty().contains("<provider body omitted>"))
    }
}
