package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class MeaningfulStreamProgressTest {
    @Test fun heartbeatsDoNotKeepAStreamAliveIndefinitely() {
        MockWebServer().use { server ->
            server.start()
            val ending = """data: {"choices":[{"delta":{"content":"done"},"finish_reason":"stop"}]}"""
            val payload = ": keepalive\n\n".repeat(56) + ending + "\n\ndata: [DONE]\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(payload).throttleBody(64, 25, TimeUnit.MILLISECONDS))
            val client = OkHttpChatClient(server.url("/v1").toString(), "synthetic", idleTimeoutMs = 130,
                firstByteTimeoutMs = 600)
            val error = runCatching {
                client.start(ChatRequest("fake", emptyList(), emptyList(), stream = true, timeoutMs = 2000)).await()
            }.exceptionOrNull()
            assertTrue(error is LlmError.Timeout)
        }
    }
}
