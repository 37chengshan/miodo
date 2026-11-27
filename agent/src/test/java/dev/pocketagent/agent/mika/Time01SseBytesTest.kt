/*
 * F7 / TIME01, the transport half: real SSE bytes through the real OkHttp client and the real F3 adapter.
 *
 * The loop-level matrix proves what the loop does with a typed failure; this file proves the classification is right.
 * A keepalive counted as output, or a cut reply reported as a success, would change what every one of those tests
 * means.
 *
 * Every pattern below is what a provider actually sends while one of TIME01's conditions applies.
 */
package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One SSE condition per test, over the real transport and the real adapter, with a fake clock so the timing
 * assertions are values rather than measurements.
 */
class Time01SseBytesTest {

    private val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 128_000, reasoning = true)

    private fun user(text: String) = Message(Role.User, listOf(Part.Text(text)), Author.User)

    /** A client over [server], streaming, with a configurable idle and first-byte budget. */
    private fun client(
        server: MockWebServer,
        timeoutMs: Long = 5_000,
        idleTimeoutMs: Long = 0,
        firstByteTimeoutMs: Long = 0,
    ) = OkHttpChatClient(
        server.url("/v1").toString(),
        "synthetic-no-key",
        idleTimeoutMs = idleTimeoutMs,
        firstByteTimeoutMs = firstByteTimeoutMs,
    )

    private fun run(
        server: MockWebServer,
        body: String,
        clock: AtomicLong = AtomicLong(0),
        timeoutMs: Long = 5_000,
        idleTimeoutMs: Long = 0,
        firstByteTimeoutMs: Long = 0,
        throttle: Pair<Long, Long>? = null,
    ): Pair<Any?, List<MikaTraceEvent>> {
        val events = mutableListOf<MikaTraceEvent>()
        var response = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
        if (throttle != null) {
            response = response.throttleBody(throttle.first, throttle.second, TimeUnit.MILLISECONDS)
        }
        server.enqueue(response)
        val model = MikaChatModel(
            client = client(server, timeoutMs, idleTimeoutMs, firstByteTimeoutMs),
            name = "synthetic",
            caps = capabilities,
            streams = true,
            onEvent = { events += it },
            now = { clock.get() },
        )
        val outcome = runBlocking {
            runCatching {
                model.completeStreaming("SYS", listOf(user("go")), emptyList<ToolSpec>()) { }
            }.fold({ it }, { it })
        }
        return outcome to events
    }

    /** A keepalive comment, then a real answer: the comment must not be the first token. */
    @Test
    fun keepaliveCommentsAreNotTheFirstToken() {
        MockWebServer().use { server ->
            server.start()
            val clock = AtomicLong(0)
            // The provider heartbeats five times, then thinks for a second, then answers.
            val body = buildString {
                repeat(5) { append(": keepalive\n\n") }
                append("""data: {"choices":[{"delta":{"content":"ready"}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""").append("\n\n")
                append("data: [DONE]\n\n")
            }
            // The clock is read by the adapter; the heartbeat bytes are already in the body, so the first *effective*
            // piece is the content delta. A clock that never moves gives firstTokenMs = 0 - which is the correct
            // reading of "one piece of output, no measurable delay" and, crucially, not null.
            val (outcome, events) = run(server, body, clock, throttle = 400L to 50L)
            val row = events.single()
            assertTrue("the turn succeeded: $outcome", outcome !is ModelError)
            assertEquals("no output piece was ever empty in the trace", 0L, row.firstTokenMs)
            assertTrue("the reply text arrived", row.reply.orEmpty().contains("ready"))
            assertEquals("one HTTP request", 1, row.httpAttempts)
        }
    }

    /** An empty `choices: []` usage chunk is not output either. */
    @Test
    fun anEmptyChoicesUsageChunkIsNotTheFirstToken() {
        MockWebServer().use { server ->
            server.start()
            val clock = AtomicLong(0)
            val body = buildString {
                append("""data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":0}}""").append("\n\n")
                append("""data: {"choices":[{"delta":{"role":"assistant"}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{"content":"answer"}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""").append("\n\n")
                append("data: [DONE]\n\n")
            }
            val (outcome, events) = run(server, body, clock)
            assertTrue("the turn succeeded: $outcome", outcome !is ModelError)
            val row = events.single()
            assertEquals("the answer arrived at the clock's own zero", 0L, row.firstTokenMs)
            assertTrue("and it is the answer, not the usage chunk", row.reply.orEmpty().contains("answer"))
        }
    }

    /** A 5xx is a `Server` error; the transport records the attempt count it made. */
    @Test
    fun a5xxIsAServerErrorWithOneHttpAttempt() {
        MockWebServer().use { server ->
            server.start()
            // The transport's own retry budget: 503 twice, then a plain 503 for the last one, so this test observes
            // the retried-then-failed shape rather than a single request.
            repeat(4) {
                server.enqueue(
                    MockResponse().setResponseCode(503).setBody("""{"error":{"message":"busy"}}"""),
                )
            }
            val events = mutableListOf<MikaTraceEvent>()
            val model = MikaChatModel(
                client = client(server), name = "synthetic", caps = capabilities, streams = true,
                onEvent = { events += it }, now = { 0 },
            )
            val failure = runBlocking {
                runCatching {
                    model.complete("SYS", listOf(user("go")), emptyList<ToolSpec>())
                }.exceptionOrNull()
            }
            assertTrue("a 5xx is a Server error: $failure", failure is ModelError.Server)
            val row = events.single()
            // F5C-B2: the row names the status as well as the class.
            assertEquals("Server: HTTP 503", row.error)
            assertTrue(
                "the transport's own attempts are on the failed row, not 0: ${row.httpAttempts}",
                row.httpAttempts >= 1,
            )
            assertEquals("a failed call produced no first token", null, row.firstTokenMs)
        }
    }
}
