package dev.pocketagent.agent

import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * THINK-FIX1 item 1: only the OpenAI-compatible adapter streams. Anthropic and Gemini must plan over
 * the non-streaming path their shared transport actually implements — the real adapters, not stubs,
 * against MockWebServer, so the recorded request is exactly what each provider would receive.
 */
class LlmPlannerProviderTest {

    private class Recorder : Dispatcher() {
        val requests = ArrayList<RecordedRequest>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests.add(request)
            val path = request.path.orEmpty()
            val body = when {
                path.contains("messages") -> """
                    {"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5",
                     "content":[{"type":"text","text":${JSONObject.quote(PLAN)}}],
                     "stop_reason":"end_turn","usage":{"input_tokens":9,"output_tokens":60}}
                """.trimIndent()
                else -> """
                    {"candidates":[{"content":{"parts":[{"text":${JSONObject.quote(PLAN)}}]},"finishReason":"STOP"}],
                     "usageMetadata":{"promptTokenCount":9,"candidatesTokenCount":60}}
                """.trimIndent()
            }
            return MockResponse().setResponseCode(200).setBody(body)
        }
    }

    private val configPrefs = MemoryKeyValueStore()
    private val config = ModelConfigStore(configPrefs)
    private val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())

    private fun plan(provider: String, model: String, server: MockWebServer, base: String = server.url("/").toString().trimEnd('/')): AgentPlan {
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save(provider, base, model)
        return LlmPlanner(config, secrets).plan("给妈妈发消息", PlanContext(language = "zh"))
    }

    @Test
    fun anthropicPlansWithoutStreaming() {
        val server = MockWebServer()
        val recorder = Recorder()
        server.dispatcher = recorder
        server.start()
        try {
            val plan = plan(Providers.ANTHROPIC, "claude-sonnet-4-5", server)
            assertEquals("M0 Inbox", plan.app)
            val body = JSONObject(recorder.requests.single().body.readUtf8())
            assertFalse("the shared transport rejects stream=true before any HTTP", body.optBoolean("stream", false))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun geminiPlansWithoutStreaming() {
        val server = MockWebServer()
        val recorder = Recorder()
        server.dispatcher = recorder
        server.start()
        try {
            val plan = plan(Providers.GEMINI, "gemini-2.5-flash", server)
            assertEquals("M0 Inbox", plan.app)
            val body = JSONObject(recorder.requests.single().body.readUtf8())
            assertFalse(body.has("stream"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aLocaleWithNoResourcesReasonsInTheShipsDefault() {
        // The app ships values (Chinese) and values-en only: a French phone renders Chinese, so the
        // reasoning must not silently be English.
        assertEquals("zh", LlmPlanner.reasoningLanguage("fr"))
        assertEquals("zh", LlmPlanner.reasoningLanguage("zh"))
        assertEquals("en", LlmPlanner.reasoningLanguage("en"))
        val prompt = LlmPlanner.plannerSystemPrompt(LlmPlanner.reasoningLanguage("fr"))
        assertTrue("Simplified Chinese", prompt.contains("简体中文"))
    }

    @Test
    fun theCapabilityMatchesTheAdapterTheFactoryReturns() {
        val base = "https://example.invalid"
        assertTrue(ProviderClients.supportsStreaming(ModelSettings(Providers.DEEPSEEK, base, "deepseek-reasoner")))
        assertTrue(ProviderClients.supportsStreaming(ModelSettings(Providers.OPENAI, base, "gpt-5")))
        assertTrue(ProviderClients.supportsStreaming(ModelSettings(Providers.CUSTOM, base, "llama3")))
        assertFalse(ProviderClients.supportsStreaming(ModelSettings(Providers.ANTHROPIC, base, "claude-sonnet-4-5")))
        assertFalse(ProviderClients.supportsStreaming(ModelSettings(Providers.GEMINI, base, "gemini-2.5-flash")))
    }

    @Test
    fun aNonStreamingPlanFillsTheRowFromTheFinishedTurn() {
        // Anthropic and Gemini have no live pieces, so a plan that never published the finished
        // reasoning would leave the thought row empty. The planner must hand the Turn's reasoning to
        // the context once (THINK-FIX1 item 1).
        val seen = ArrayList<String>()
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save(Providers.ANTHROPIC, "https://example.invalid", "claude-sonnet-4-5")
        val planner = LlmPlanner(config, secrets) { _, _ ->
            object : dev.pocketagent.llm.ChatClient {
                override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn =
                    object : dev.pocketagent.llm.PendingTurn {
                        override fun await(): dev.pocketagent.llm.Turn = dev.pocketagent.llm.Turn(
                            PLAN, "先看任务，再规划", emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
                            dev.pocketagent.llm.Usage(9, 60, 0, 0), 1,
                        )

                        override fun cancel() {}
                    }
            }
        }
        planner.plan("给妈妈发消息", PlanContext(language = "zh") { seen.add(it) })
        assertEquals(listOf("先看任务，再规划"), seen)
    }

    @Test
    fun aStreamingPlanNeverRepeatsTheFinishAsAPiece() {
        // The live pieces already delivered; the finished Turn carries the same text and must not be
        // appended again (that would show every thought twice).
        val seen = ArrayList<String>()
        secrets.put(SecretStore.LLM, "sk-test-key")
        config.save(Providers.DEEPSEEK, "https://example.invalid", "deepseek-reasoner")
        val planner = LlmPlanner(config, secrets) { _, _ ->
            object : dev.pocketagent.llm.ChatClient {
                override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn =
                    start(request, object : dev.pocketagent.llm.TurnListener {})

                override fun start(
                    request: dev.pocketagent.llm.ChatRequest,
                    listener: dev.pocketagent.llm.TurnListener,
                ): dev.pocketagent.llm.PendingTurn = object : dev.pocketagent.llm.PendingTurn {
                    override fun await(): dev.pocketagent.llm.Turn {
                        listener.onReasoning("先看任务")
                        return dev.pocketagent.llm.Turn(
                            PLAN, "先看任务", emptyList(), dev.pocketagent.llm.StopReason.EndTurn,
                            dev.pocketagent.llm.Usage(9, 60, 0, 0), 1,
                        )
                    }

                    override fun cancel() {}
                }
            }
        }
        planner.plan("给妈妈发消息", PlanContext(language = "zh") { seen.add(it) })
        assertEquals(listOf("先看任务"), seen)
    }

    private companion object {
        val PLAN = """{"title":"发消息","app":"M0 Inbox","pkg":"dev.pocketagent.m0target","to":"测试收件人","body":"你好","steps":["打开 M0 Inbox"]}"""
    }
}
