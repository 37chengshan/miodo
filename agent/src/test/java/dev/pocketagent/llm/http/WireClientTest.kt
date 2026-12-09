package dev.pocketagent.llm.http

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/** The transport the Anthropic and Gemini adapters share, exercised without either protocol. */
class WireClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Sends one text request and returns [text] whatever the body was. */
    private class EchoProtocol : WireProtocol {
        override fun endpointPath(model: String) = "echo"

        override fun applyHeaders(builder: Request.Builder) {
            builder.header("x-test-key", "sk-test-transport")
        }

        override fun encode(request: ChatRequest): String = """{"model":"${request.model}","stream":false}"""

        override fun redact(text: String): String = text

        override fun parse(payload: String, attempts: Int): Turn = Turn(
            text = payload,
            reasoning = null,
            toolCalls = emptyList(),
            stop = StopReason.EndTurn,
            usage = Usage(1, 2, 0, 0),
            attempts = attempts,
        )
    }

    private fun client(baseUrl: String = server.url("/").toString().trimEnd('/')) =
        WireClient(baseUrl, EchoProtocol())

    private fun request(stream: Boolean = false, timeoutMs: Long = 5_000) = ChatRequest(
        model = "m",
        messages = listOf(Message.System("s"), Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = stream,
        timeoutMs = timeoutMs,
    )

    private fun await(stream: Boolean = false, timeoutMs: Long = 5_000, baseUrl: String? = null): Turn {
        val pending: PendingTurn = (if (baseUrl == null) client() else client(baseUrl)).start(request(stream, timeoutMs))
        return pending.await()
    }

    @Test
    fun resolvesTheProtocolPathAgainstTheBaseUrl() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        await()
        val recorded = server.takeRequest()
        assertEquals("/echo", recorded.path)
        assertEquals("sk-test-transport", recorded.getHeader("x-test-key"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("""{"model":"m","stream":false}""", recorded.body.readUtf8())
    }

    @Test
    fun aBaseUrlWithoutATrailingSlashStillResolves() {
        val base = server.url("/").toString().trimEnd('/')
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        await(baseUrl = base)
        assertEquals("/echo", server.takeRequest().path)
    }

    @Test
    fun streamRequestsAreRejectedBeforeTheWire() {
        val error = assertThrows(LlmError.Malformed::class.java) { await(stream = true) }
        assertTrue(error.message!!.contains("non-stream"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun successfulTurnsCarryTheAttemptCount() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("payload"))
        val turn = await()
        assertEquals("payload", turn.text)
        assertEquals(1, turn.attempts)
        assertEquals(StopReason.EndTurn, turn.stop)
    }

    @Test
    fun aDroppedConnectionIsTruncated() {
        // The client retries a truncated connection once (stall recovery), so both attempts must be dropped:
        // on OkHttp 5 the compatibility MockWebServer consumes the queued response even when it closes the
        // socket at request start, and the retry would otherwise block on an empty queue until the deadline.
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        assertThrows(LlmError.Truncated::class.java) { await() }
    }

    @Test
    fun invalidUtf8IsMalformed() {
        val bytes = byteArrayOf(0x7B, 0x22, 0x78, 0x22, 0x3A, 0x22, 0xFF.toByte(), 0x22, 0x7D)
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(bytes)))
        assertThrows(LlmError.Malformed::class.java) { await() }
    }

    @Test
    fun anErrorBodyIsKeptForDiagnostics() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"bad model"}"""))
        val error = assertThrows(LlmError.Http::class.java) { await() }
        assertEquals(400, error.code)
        assertTrue(error.body.contains("bad model"))
        assertEquals(1, error.attempts)
    }

    @Test
    fun retryAfterSecondsIsHonouredAndCappedAtTwoSeconds() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "9"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        val started = System.nanoTime()
        val turn = await()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(2, turn.attempts)
        assertTrue("waited ${elapsedMs}ms, expected the 2s cap", elapsedMs in 1_900..3_500)
    }

    @Test
    fun aBackoffThatCannotFitTheDeadlineTimesOutInsteadOfSleeping() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "2"))
        val started = System.nanoTime()
        assertThrows(LlmError.Timeout::class.java) { await(timeoutMs = 300) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test
    fun oversizedBodiesAreMalformed() {
        val huge = "x".repeat(8 * 1024 * 1024 + 1)
        server.enqueue(MockResponse().setResponseCode(200).setBody(huge))
        assertThrows(LlmError.Malformed::class.java) { await() }
    }

    @Test
    fun tlsFailuresAreRecognisedThroughWrapping() {
        assertTrue(isTlsFailure(SSLHandshakeException("bad cert")))
        assertTrue(isTlsFailure(SSLException("handshake")))
        assertTrue(isTlsFailure(IOException("io", SSLException("inner"))))
        assertFalse(isTlsFailure(IOException("plain")))
        assertFalse(isTlsFailure(SocketTimeoutException()))
        assertFalse(isTlsFailure(RuntimeException("x")))
        assertTrue(tlsDetail(IOException("io", SSLException("inner"))).contains("SSLException"))
    }

    @Test
    fun theWireClientNeverFollowsRedirects() {
        server.enqueue(MockResponse().setResponseCode(303).setHeader("Location", "/elsewhere"))
        val error = assertThrows(LlmError.Http::class.java) { await() }
        assertEquals(303, error.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancelIsIdempotentAndAlwaysCancelled() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok").setBodyDelay(2, TimeUnit.SECONDS))
        val pending = client().start(request())
        pending.cancel()
        pending.cancel()
        assertThrows(LlmError.Cancelled::class.java) { pending.await() }
        assertThrows(LlmError.Cancelled::class.java) { pending.await() }
    }

    @Test
    fun protocolBodiesAreSentVerbatim() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val request = request()
        client().start(request).await()
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("m", sent.getString("model"))
        assertEquals(false, sent.getBoolean("stream"))
    }

    @Test
    fun aClientIsStillUsableAfterACancelledCall() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok").setBodyDelay(2, TimeUnit.SECONDS))
        val chat: ChatClient = client()
        val first = chat.start(request())
        // The request must be on the wire, otherwise its queued response would serve the next call.
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        first.cancel()
        assertThrows(LlmError.Cancelled::class.java) { first.await() }
        server.enqueue(MockResponse().setResponseCode(200).setBody("second"))
        assertEquals("second", chat.start(request()).await().text)
    }
}
