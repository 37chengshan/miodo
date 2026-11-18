package dev.pocketagent.agent

import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderSpec
import dev.pocketagent.model.Providers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * THINK clause 4: `reasoning_effort: "high"` reaches DeepSeek and nobody else. Uses the real client
 * against MockWebServer, so the request body is exactly what a provider would see.
 */
class ReasoningRequestTest {

    private fun settings(provider: String, base: String) = ModelSettings(provider, base, "m")

    private fun postBody(provider: String, server: MockWebServer): JSONObject {
        val chat = dev.pocketagent.llm.ProviderClients.create(settings(provider, server.url("/").toString()), "sk-test")
        val request = dev.pocketagent.llm.ChatRequest(
            model = "m",
            messages = listOf(dev.pocketagent.llm.Message.User(listOf(dev.pocketagent.llm.Part.Text("hi")))),
            tools = emptyList(),
            stream = false,
            timeoutMs = 5_000,
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"{}"},"finish_reason":"stop"}]}"""),
        )
        chat.start(request).await()
        return JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
    }

    @Test
    fun deepSeekGetsReasoningEffortHigh() {
        val server = MockWebServer()
        server.start()
        try {
            val body = postBody(Providers.DEEPSEEK, server)
            assertEquals("high", body.getString("reasoning_effort"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun anotherOpenAiProviderNeverGetsTheUnknownField() {
        val server = MockWebServer()
        server.start()
        try {
            val body = postBody(Providers.OPENAI, server)
            assertFalse("an unknown field would be rejected by OpenAI", body.has("reasoning_effort"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aNonDeepSeekCustomEndpointAlsoOmitsIt() {
        val server = MockWebServer()
        server.start()
        try {
            assertFalse(postBody(Providers.CUSTOM, server).has("reasoning_effort"))
        } finally {
            server.shutdown()
        }
    }
}
