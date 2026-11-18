package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.TurnListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * THINK-FIX1 items 3, 4, 5 and the reasoning-echo finding: which SSE bodies the parser refuses, how
 * the first-byte budget behaves, and what a failure is allowed to put in its message (a chat row and
 * a history line carry it).
 */
class StreamingRobustnessTest {

    private fun sse(vararg events: String): String =
        events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun request(stream: Boolean = true, timeoutMs: Long = 10_000) = ChatRequest(
        model = "deepseek-reasoner",
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = stream,
        timeoutMs = timeoutMs,
    )

    private class Recorder : TurnListener {
        val reasoning = Collections.synchronizedList(ArrayList<String>())
        override fun onReasoning(piece: String) {
            reasoning.add(piece)
        }
    }

    private fun withServer(block: (MockWebServer) -> Unit) {
        val server = MockWebServer()
        server.start()
        try {
            block(server)
        } finally {
            server.shutdown()
        }
    }

    private fun await(client: dev.pocketagent.llm.ChatClient, recorder: TurnListener = Recorder()) =
        runCatching { client.start(request(), recorder).await() }

    @Test
    fun aSecondIndexZeroChoiceInTheFinishEventIsRefused() = withServer { server ->
        // The Turn would keep reasoning the listener was never allowed to deliver.
        // One SSE event holds both choices (a two-line payload would fail as unparsable JSON and
        // never reach the rule under test).
        val body = sse(
            "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"one\"},\"finish_reason\":\"stop\"}," +
                "{\"index\":0,\"delta\":{\"reasoning_content\":\"two\"}}]}",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val outcome = await(OkHttpChatClient(server.url("/v1/").toString(), "test-key"))
        val error = outcome.exceptionOrNull() as? LlmError.Malformed
        assertTrue(error != null, "expected a malformed error, got $outcome")
        assertTrue(error!!.message!!.contains("after finish_reason"), "${error.message}")
    }

    @Test
    fun aBadEventNeverQuotesTheProviderReasoning() = withServer { server ->
        // A rejected event carrying a reasoning marker must not put that marker in the outward error.
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("data: {\"error\":{\"message\":\"SECRET-REASONING-中\"}}\n\ndata: [DONE]\n\n"),
        )
        val error = await(OkHttpChatClient(server.url("/v1/").toString(), "test-key")).exceptionOrNull() as? LlmError.Malformed
        assertTrue(error != null, "expected a protocol error")
        assertFalse(error!!.message!!.contains("SECRET-REASONING"), "provider text leaked: ${error.message}")
    }

    @Test
    fun aNonJsonEventIsDiagnosedStructurally() = withServer { server ->
        // Valid JSON that is not an object: the parser's own message must not quote it either.
        server.enqueue(MockResponse().setResponseCode(200).setBody("data: [\"SECRET-REASONING\"]\n\ndatan\n"))
        val error = await(OkHttpChatClient(server.url("/v1/").toString(), "test-key")).exceptionOrNull() as? LlmError.Malformed
        assertTrue(error != null, "expected a protocol error")
        assertFalse(error!!.message!!.contains("SECRET-REASONING"), "provider text leaked: ${error.message}")
        assertTrue(error.message!!.contains("bytes"), "${error.message}")
    }

    /**
     * Writes one chunked SSE reply: every event plus the terminating chunk, then keeps the socket
     * open without sending more (a "stall"), or closes it (a "drop").
     */
    private fun rawSse(body: String, keepOpen: Boolean): Int {
        val socket = java.net.ServerSocket(0)
        val port = socket.localPort
        Thread {
            val client = socket.accept()
            client.getInputStream().bufferedReader().run { while (readLine()?.isNotEmpty() == true) Unit }
            val chunks = body.toByteArray(Charsets.UTF_8)
            val out = client.getOutputStream()
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n").toByteArray(),
            )
            out.write("${Integer.toHexString(chunks.size)}\r\n".toByteArray())
            out.write(chunks)
            out.write("\r\n".toByteArray())
            if (keepOpen) {
                Thread.sleep(3_000)
            } else {
                out.write("0\r\n\r\n".toByteArray())
            }
            out.flush()
            client.close()
            socket.close()
        }.apply { isDaemon = true }.start()
        return port
    }

    /**
     * The finish chunk and nothing else: no `[DONE]`. A terminator would end the parse by itself and
     * the test would never reach the question it asks (drop vs silence after finish).
     */
    private fun finishOnly(): String =
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{}\"},\"finish_reason\":\"stop\"}]}\n\n"

    @Test
    fun aFinishFollowedByAStallIsNotASuccess() {
        // A drop after finish is a success; silence is not a drop (the idle budget exists for it).
        val port = rawSse(finishOnly(), keepOpen = true)
        val client = OkHttpChatClient("http://127.0.0.1:$port/v1/", "test-key", idleTimeoutMs = 300)
        val outcome = await(client)
        assertTrue(
            outcome.exceptionOrNull() is LlmError.Timeout,
            "a stall after finish must fail; got ${outcome.exceptionOrNull() ?: outcome.getOrNull()}",
        )
    }

    @Test
    fun aFinishFollowedByAnEofIsASuccess() {
        // The same bytes, then a clean close: the contract's other half. Same body as the stall test,
        // so the only difference between the two outcomes is how the connection ended.
        val port = rawSse(finishOnly(), keepOpen = false)
        val client = OkHttpChatClient("http://127.0.0.1:$port/v1/", "test-key", idleTimeoutMs = 300)
        assertTrue(await(client).exceptionOrNull() == null, "a drop after finish is a success")
    }

    @Test
    fun headersInTimeDoNotBuyTheBodyAnotherWindow() = withServer { server ->
        // Headers at once, then a body that starts after the first-byte budget: the per-read idle
        // timeout never fires (it measures the gap since the last read), so only an absolute deadline
        // from start() catches this.
        val body = sse(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"late"}},"finish_reason":"stop"}]}""",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body).setBodyDelay(1, TimeUnit.SECONDS))
        val client = OkHttpChatClient(
            server.url("/v1/").toString(),
            "test-key",
            idleTimeoutMs = 30_000,
            firstByteTimeoutMs = 200,
        )
        val error = runCatching { client.start(request(), Recorder()).await() }.exceptionOrNull()
        assertTrue(error is LlmError.Timeout, "expected a timeout, got $error")
    }

    @Test
    fun aKeyEchoedAcrossTwoReasoningDeltasIsRedacted() = withServer { server ->
        // The provider splits our bearer key over two deltas; per-delta redaction would miss it.
        val key = "sk-test-echoed-key"
        val body = sse(
            // Split below the six characters per-piece redaction recognises: only the concatenation
            // holds the key, and the concatenation is what a row and the history keep.
            """{"choices":[{"index":0,"delta":{"reasoning_content":"thinking about sk-"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_content":"test-echoed-key now"},"finish_reason":"stop"}]}""",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val turn = OkHttpChatClient(server.url("/v1/").toString(), key).start(request(), Recorder()).await()
        assertFalse(turn.reasoning!!.contains(key), "the key reached a row/history: ${turn.reasoning}")
        assertFalse(turn.reasoning!!.contains("sk-test-echoed"), "${turn.reasoning}")
    }

    @Test
    fun reasoningStaysTheConcatenationOfTheListenersPieces() = withServer { server ->
        val body = sse(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"先看"}}]}""",
            """{"choices":[{"index":0,"delta":{"reasoning_content":"任务"},"finish_reason":"stop"}]}""",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val recorder = Recorder()
        val turn = OkHttpChatClient(server.url("/v1/").toString(), "test-key").start(request(), recorder).await()
        assertEquals("先看任务", turn.reasoning)
        assertEquals(turn.reasoning, recorder.reasoning.joinToString(""))
    }
}
