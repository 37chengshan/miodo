package dev.pocketagent.agent

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.probe.ModelProbe
import dev.pocketagent.llm.probe.TestResult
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
        val chat = dev.pocketagent.llm.ProviderClients.create(settings(provider, server.url("/").toString()), dev.pocketagent.secrets.PlannerCredential("sk-test"))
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
    fun theParameterGoesToDeepSeeksOwnEndpoint() {
        // The predicate both call paths share (the planner's client and the probe's encoder).
        assertTrue(ProviderClients.wantsReasoningEffort(Providers.deepSeek, "https://api.deepseek.com"))
        assertTrue(ProviderClients.wantsReasoningEffort(Providers.deepSeek, "https://api.deepseek.com/v1"))
        // The id alone is not enough: the URL is edited independently and a generic server rejects an
        // unknown parameter (THINK-FIX1: ProviderClients selection vs base URL).
        assertFalse(ProviderClients.wantsReasoningEffort(Providers.deepSeek, "https://example.test/v1"))
        assertFalse(ProviderClients.wantsReasoningEffort(Providers.openAi, "https://api.openai.com"))
        assertFalse(ProviderClients.wantsReasoningEffort(Providers.custom, "https://api.deepseek.com"))

        val request = ChatRequest(
            model = "deepseek-reasoner",
            messages = listOf(Message.User(listOf(Part.Text("hi")))),
            tools = emptyList(),
            stream = true,
            timeoutMs = 5_000,
        )
        // The encoded plan body for the official endpoint carries the field...
        val official = JSONObject(
            ProviderClients.requestSpec(Providers.deepSeek, dev.pocketagent.secrets.PlannerCredential("sk-test"), stream = true).encode(request),
        )
        assertEquals("high", official.getString("reasoning_effort"))
        // ...and the same request against a pasted generic URL does not.
        val elsewhere = JSONObject(
            ProviderClients.requestSpec(
                Providers.deepSeek,
                dev.pocketagent.secrets.PlannerCredential("sk-test"),
                stream = true,
                baseUrl = "https://example.test",
            ).encode(request),
        )
        assertFalse("a generic server would reject the unknown field", elsewhere.has("reasoning_effort"))
    }

    @Test
    fun aDeepSeekIdOnAPastedGenericUrlSendsNoUnknownField() {
        val server = MockWebServer()
        server.start()
        try {
            // The planner's own client, against a server that is not DeepSeek's.
            val body = postBody(Providers.DEEPSEEK, server)
            assertFalse("the id must not decide this alone", body.has("reasoning_effort"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun theProbeSendsTheSameShapeAsTheFirstPlan() = kotlinx.coroutines.runBlocking {
        // THINK-FIX1 item 6: a settings check that passes must not be followed by a plan the same
        // endpoint rejects. Both ask for a stream, and the endpoint answers one (SSE), which the
        // probe has to accept — otherwise every streaming setup would look broken.
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"pong\"},\"finish_reason\":null}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            val result = ModelProbe().testConnection(Providers.DEEPSEEK, server.url("/").toString(), "deepseek-reasoner", "sk-test")
            assertTrue("expected Ok, got $result", result is TestResult.Ok)
            val body = JSONObject(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("planning streams, so the probe asks for a stream", true, body.getBoolean("stream"))
            assertTrue("usage is requested the way a plan requests it", body.has("stream_options"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aProbeRejectsAStreamThatCarriesOnlyAnErrorObject() = kotlinx.coroutines.runBlocking {
        // A 200 SSE stream whose every event is an error envelope proves nothing about the setup.
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("data: {\"error\":{\"message\":\"model not found\"}}\n\ndata: [DONE]\n\n"),
            )
            val result = ModelProbe().testConnection(Providers.CUSTOM, server.url("/").toString(), "llama3", "sk-test")
            assertTrue("expected a failure, got $result", result is TestResult.Unexpected)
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
    fun aCustomEndpointReceivesTheConfiguredEffort() {
        val server = MockWebServer()
        server.start()
        try {
            assertEquals("high", postBody(Providers.CUSTOM, server).getString("reasoning_effort"))
        } finally {
            server.shutdown()
        }
    }
}
