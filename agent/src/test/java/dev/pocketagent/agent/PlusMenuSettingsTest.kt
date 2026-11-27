package dev.pocketagent.agent

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class PlusMenuSettingsTest {
    private val request = ChatRequest("fake", listOf(Message.User(listOf(Part.Text("hello")))), emptyList(), false)
    private fun success() = MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""")
    private fun MockWebServer.payload() = JSONObject(requireNotNull(takeRequest(5, TimeUnit.SECONDS)).body.readUtf8())

    @Test fun theOwnersDepthPersistsAndAllThreeValuesReachAnOfflineEndpoint() {
        val config = ModelConfigStore(MemoryKeyValueStore())
        assertEquals(ThinkingDepth.Deep, config.thinkingDepth())
        assertTrue(config.setThinkingDepth(ThinkingDepth.Fast))
        assertTrue(config.setThinkingDepth(requireNotNull(ThinkingDepth.fromOwnerText("想深一点。"))))
        assertEquals(ThinkingDepth.Deep, config.read().thinkingDepth)
        MockWebServer().use { server ->
            server.start()
            for (depth in ThinkingDepth.entries) {
                server.enqueue(success())
                ProviderClients.create(
                    ModelSettings(Providers.CUSTOM, server.url("/").toString(), "fake", thinkingDepth = depth),
                    PlannerCredential("synthetic"),
                ).start(request).await()
                assertEquals(depth.effort, server.payload().getString("reasoning_effort"))
            }
        }
    }

    @Test fun customRejectionDropsTheFieldOnceAndRemembersTheEndpoint() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unknown field reasoning_effort"}}"""))
            server.enqueue(success())
            server.enqueue(success())
            val settings = ModelSettings(Providers.CUSTOM, server.url("/custom").toString(), "fake")
            fun client() = ProviderClients.create(settings, PlannerCredential("synthetic"))
            assertEquals(2, client().start(request).await().attempts)
            assertTrue(server.payload().has("reasoning_effort"))
            assertFalse(server.payload().has("reasoning_effort"))
            assertEquals(1, client().start(request).await().attempts)
            assertFalse(server.payload().has("reasoning_effort"))
        }
    }
}
