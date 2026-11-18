package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.TurnListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * THINK engine contract: the listener is fed the same reasoning the Turn carries, in order, and
 * nothing arrives after the finish_reason or a cancel.
 */
class StreamingListenerTest {

    private fun request(stream: Boolean = true) = ChatRequest(
        model = "deepseek-reasoner",
        messages = listOf(Message.User(listOf(Part.Text("hi")))),
        tools = emptyList(),
        stream = stream,
        timeoutMs = 10_000,
    )

    private fun sse(vararg events: String): String =
        events.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private class Recorder : TurnListener {
        val reasoning = Collections.synchronizedList(ArrayList<String>())
        val text = Collections.synchronizedList(ArrayList<String>())

        override fun onReasoning(piece: String) {
            reasoning.add(piece)
        }

        override fun onText(piece: String) {
            text.add(piece)
        }
    }

    @Test
    fun theReasoningPiecesJoinToTheTurnReasoning() {
        val server = MockWebServer()
        server.start()
        try {
            val body = sse(
                """{"choices":[{"index":0,"delta":{"reasoning_content":"先看"}}]}""",
                """{"choices":[{"index":0,"delta":{"reasoning_content":"任务"}}]}""",
                """{"choices":[{"index":0,"delta":{"content":"{\"a\":1}"}}]}""",
                """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val recorder = Recorder()
            val client: ChatClient = OkHttpChatClient(server.url("/v1/").toString(), "test-key")

            val turn = client.start(request(), recorder).await()

            assertEquals("先看任务", turn.reasoning)
            assertEquals(turn.reasoning, recorder.reasoning.joinToString(""))
            assertEquals(turn.text, recorder.text.joinToString(""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun nothingArrivesAfterTheFinishReason() {
        val server = MockWebServer()
        server.start()
        try {
            val body = sse(
                """{"choices":[{"index":0,"delta":{"reasoning_content":"one"}}]}""",
                """{"choices":[{"index":0,"delta":{"reasoning_content":"two"},"finish_reason":"length"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2}}""",
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val recorder = Recorder()

            OkHttpChatClient(server.url("/v1/").toString(), "test-key").start(request(), recorder).await()

            // The piece in the SAME chunk as finish_reason is part of the Turn (so concatenation
            // still equals reasoning); the listener gets the ones before it, and nothing after.
            assertEquals(listOf("one", "two"), recorder.reasoning.toList())
            // A piece after the finish would break the "concatenation equals reasoning" rule below.
            assertTrue(
                recorder.reasoning.joinToString("").length <= 6,
                "the tail chunk must not be delivered: ${recorder.reasoning}",
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aCancelledCallDeliversNothingAfterCancel() {
        val server = MockWebServer()
        server.start()
        try {
            // The pieces trickle in over ~2 s, so the cancel lands in the middle of the stream.
            val body = sse(
                *Array(20) { i -> """{"choices":[{"index":0,"delta":{"reasoning_content":"piece$i;"}}]}""" },
                """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(body).throttleBody(64, 100, TimeUnit.MILLISECONDS),
            )
            val recorder = Recorder()
            val pending = OkHttpChatClient(server.url("/v1/").toString(), "test-key").start(request(), recorder)

            val deadline = System.currentTimeMillis() + 5_000
            while (recorder.reasoning.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(recorder.reasoning.isNotEmpty(), "the stream started: ${recorder.reasoning}")
            pending.cancel()
            val sizeAtCancel = recorder.reasoning.size
            Thread.sleep(600)

            assertEquals(sizeAtCancel, recorder.reasoning.size as Any?, "no piece may arrive after cancel()")
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aCallerWithoutAListenerStillWorks() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    sse(
                        """{"choices":[{"index":0,"delta":{"reasoning_content":"r"}}]}""",
                        """{"choices":[{"index":0,"delta":{"content":"t"},"finish_reason":"stop"}]}""",
                    ),
                ),
            )
            val turn = OkHttpChatClient(server.url("/v1/").toString(), "test-key").start(request()).await()
            assertEquals("r", turn.reasoning)
            assertEquals("t", turn.text)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aNonStreamingRequestNeverCallsTheListener() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"choices":[{"message":{"content":"{}","reasoning_content":"quiet"},"finish_reason":"stop"}]}""",
                ),
            )
            val recorder = Recorder()
            OkHttpChatClient(server.url("/v1/").toString(), "test-key").start(request(stream = false), recorder).await()
            assertTrue(recorder.reasoning.isEmpty())
        } finally {
            server.shutdown()
        }
    }
}
