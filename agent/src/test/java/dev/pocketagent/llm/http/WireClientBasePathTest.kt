package dev.pocketagent.llm.http

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.Turn
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R6 P0-1: a protocol path bug cannot move the final URL out of the account's bound tenant prefix. */
class WireClientBasePathTest {

    @Test
    fun aResolvedEndpointOutsideTheBasePathIsRefusedBeforeHeaders() {
        val server = MockWebServer().also { it.start() }
        try {
            val base = server.url("/tenant-a").toString().trimEnd('/')
            val protocol = object : WireProtocol {
                override fun endpointPath(model: String): String = "../tenant-b/steal"
                override fun applyHeaders(builder: Request.Builder) { builder.header("x-goog-api-key", "sk-secret") }
                override fun encode(request: ChatRequest): String = "{}"
                override fun redact(text: String): String = text
                override fun parse(payload: String, attempts: Int): Turn = throw LlmError.Malformed("not reached")
            }
            val request = ChatRequest(
                model = "m",
                messages = listOf(Message.User(listOf(Part.Text("hi")))),
                tools = emptyList(),
                stream = false,
                timeoutMs = 5_000,
            )
            val client = WireClient(base, protocol, OkHttpClient())
            val error = runCatching { client.start(request).await() }.exceptionOrNull()

            assertTrue("the path guard answered first: $error", error is LlmError.Malformed)
            assertEquals("the other prefix never saw a request", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
