package dev.pocketagent.agent.vision

import com.wangzan101.mika.core.vision.ImageOps
import dev.pocketagent.agent.mika.capabilities.MikaVisionFactory
import dev.pocketagent.agent.mika.capabilities.VisionImageOps
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelRunSnapshotFactory
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderAccount
import dev.pocketagent.model.ProviderSettingsStore
import dev.pocketagent.model.Providers
import dev.pocketagent.model.ReasoningRole
import dev.pocketagent.model.RoleChoice
import dev.pocketagent.model.RoleChoices
import dev.pocketagent.model.ModelRef
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression suite for P0 eco vision empty/timeout failure:
 * verifies `reasoning_effort: "none"`, SSE streaming, 400 effort fallback ladder,
 * system/user message separation, and VisionImageOps 960/q72 compaction.
 */
class EcoVisionRequestTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        OkHttpChatClient.forgetRefusedEffortsForTests()
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        OkHttpChatClient.forgetRefusedEffortsForTests()
        runCatching { server.shutdown() }
    }

    private fun sseOk(text: String): MockResponse {
        val chunk1 = JSONObject()
            .put("id", "chatcmpl-1")
            .put("choices", org.json.JSONArray().put(
                JSONObject().put("index", 0).put("delta", JSONObject().put("content", text)),
            ))
        val chunk2 = JSONObject()
            .put("id", "chatcmpl-1")
            .put("choices", org.json.JSONArray().put(
                JSONObject().put("index", 0).put("delta", JSONObject()).put("finish_reason", "stop"),
            ))
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "text/event-stream")
            .setBody("data: $chunk1\n\ndata: $chunk2\n\ndata: [DONE]\n\n")
    }

    private fun fakeJpeg(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46,
    )

    private class RecordingImageOps : ImageOps {
        var lastMaxSide: Int = -1
        var lastQuality: Int = -1

        override fun size(img: ByteArray): Pair<Int, Int> = 432 to 960
        override fun aHash(img: ByteArray): Long = 0L
        override fun toJpeg(img: ByteArray, maxSide: Int, quality: Int): ByteArray {
            lastMaxSide = maxSide
            lastQuality = quality
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        }
        override fun drawFrame(img: ByteArray, box: IntArray, expandPx: Int, strokePx: Int): ByteArray = img
        override fun crop(img: ByteArray, box: IntArray): ByteArray = img
        override fun scale(img: ByteArray, factor: Double): ByteArray = img
        override fun pixels(img: ByteArray): IntArray = IntArray(0)
        override fun isMostlyBlack(img: ByteArray): Boolean = false
    }

    @Test
    fun ecoVisionSendsNoneEffortStreamingAndSystemRole() = runBlocking {
        server.enqueue(sseOk("[屏幕] 设置页\n[与任务有关的线索] 7个刻度，当前第2个"))
        val settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "deepseek-v4.1-flash-eco",
            thinkingDepth = ThinkingDepth.Deep,
            vision = true,
            reasoningLevel = null,
        )
        val access = VisionAccess(
            planner = { ModelPair(settings, PlannerCredential("test-key")) },
        )
        val recorder = RecordingImageOps()
        val visionOps = VisionImageOps(recorder)
        val service = MikaVisionFactory.build(access::resolve, ops = visionOps)!!

        val answer = service.ask("Describe the phone screen.", "Find font size slider", listOf(fakeJpeg()))
        assertTrue(answer.contains("7个刻度"))
        assertEquals(VisionImageOps.DEFAULT_MAX_SIDE, recorder.lastMaxSide)
        assertEquals(VisionImageOps.DEFAULT_QUALITY, recorder.lastQuality)

        val recorded = server.takeRequest()
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("deepseek-v4.1-flash-eco", body.getString("model"))
        assertEquals("none", body.getString("reasoning_effort"))
        assertTrue("OpenAI-compatible vision must stream SSE", body.getBoolean("stream"))
        assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))

        val messages = body.getJSONArray("messages")
        assertEquals("system role is separated for cache reuse", 2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("Describe the phone screen.", messages.getJSONObject(0).getString("content"))
        val user = messages.getJSONObject(1)
        assertEquals("user", user.getString("role"))
        val content = user.getJSONArray("content")
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals("image_url", content.getJSONObject(1).getString("type"))
        assertTrue(
            content.getJSONObject(1).getJSONObject("image_url").getString("url")
                .startsWith("data:image/jpeg;base64,"),
        )
    }

    @Test
    fun visionSameAsMainIgnoresMainDeepThinkingLevel() {
        server.enqueue(sseOk("ok"))
        val kv = MemoryKeyValueStore()
        val secrets = SecretStore(kv, AesGcmCrypto())
        val account = ProviderAccount(
            id = "open-design",
            providerId = Providers.CUSTOM,
            name = "Open Design",
            flavor = ApiFlavor.OpenAi,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            models = listOf(CachedModel("deepseek-v4.1-flash-eco")),
            typedModels = setOf("deepseek-v4.1-flash-eco"),
            visionDeclared = true,
        )
        secrets.put(account.keySlot, "test-key")
        val state = ModelSettingsState(
            accounts = listOf(account),
            roles = RoleChoices(
                main = ModelRef(account.id, "deepseek-v4.1-flash-eco"),
                vision = RoleChoice.SameAsMain,
            ),
        )
        val store = ProviderSettingsStore(kv, secrets).also { it.write(state) }
        val snapshots = ModelSnapshots(
            store = store,
            secrets = secrets,
            depthOf = { ThinkingDepth.Deep },
            reasoningLevelOf = { _, role -> if (role == ReasoningRole.Main) "high" else null },
        )
        val frozen = snapshots.snapshot()
        val ready = visionAccessFor(snapshots, frozen).resolve() as VisionAccess.Resolution.Ready

        assertEquals("ok", ready.ask("describe", fakeJpeg()))
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("SameAsMain vision must not inherit main's high effort", "none", body.getString("reasoning_effort"))
    }

    @Test
    fun effortRefusalFallsBackFromNoneToLowThenOmittedAndRemembers() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"invalid reasoning_effort: none"}}"""))
        server.enqueue(sseOk("from-low"))
        server.enqueue(sseOk("remembered-low"))

        val settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "custom-vlm",
            vision = true,
        )
        val access = VisionAccess(planner = { ModelPair(settings, PlannerCredential("test-key")) })
        val ready = access.resolve() as VisionAccess.Resolution.Ready

        assertEquals("from-low", ready.ask("q1", fakeJpeg()))
        assertEquals("remembered-low", ready.ask("q2", fakeJpeg()))

        val req1 = JSONObject(server.takeRequest().body.readUtf8())
        val req2 = JSONObject(server.takeRequest().body.readUtf8())
        val req3 = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("none", req1.getString("reasoning_effort"))
        assertEquals("low", req2.getString("reasoning_effort"))
        assertEquals("second call skips refused 'none' directly to 'low'", "low", req3.getString("reasoning_effort"))
    }

    @Test
    fun effortRefusalOmitsFieldWhenBothNoneAndLowAreRejected() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unknown field reasoning_effort"}}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unknown field reasoning_effort"}}"""))
        server.enqueue(sseOk("from-omitted"))

        val settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "plain-vlm",
            vision = true,
        )
        val ready = VisionAccess(planner = { ModelPair(settings, PlannerCredential("test-key")) })
            .resolve() as VisionAccess.Resolution.Ready

        assertEquals("from-omitted", ready.ask("q", fakeJpeg()))
        val req1 = JSONObject(server.takeRequest().body.readUtf8())
        val req2 = JSONObject(server.takeRequest().body.readUtf8())
        val req3 = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("none", req1.getString("reasoning_effort"))
        assertEquals("low", req2.getString("reasoning_effort"))
        assertFalse("field omitted after all candidates refused", req3.has("reasoning_effort"))
    }

    @Test
    fun nonStreamingProviderKeepsStreamFalseInVisionAccess() {
        val captured = mutableListOf<dev.pocketagent.llm.ChatRequest>()
        val settings = ModelSettings(
            provider = Providers.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            model = "claude-haiku-4-5",
            vision = true,
        )
        val access = VisionAccess(
            planner = { ModelPair(settings, PlannerCredential("test-key")) },
            create = { _, _ ->
                object : dev.pocketagent.llm.ChatClient {
                    override fun start(request: dev.pocketagent.llm.ChatRequest): dev.pocketagent.llm.PendingTurn {
                        captured += request
                        return object : dev.pocketagent.llm.PendingTurn {
                            override fun await() = dev.pocketagent.llm.Turn(
                                text = "ok",
                                reasoning = null,
                                toolCalls = emptyList(),
                                stop = dev.pocketagent.llm.StopReason.EndTurn,
                                usage = null,
                                attempts = 1,
                            )
                            override fun cancel() {}
                        }
                    }
                }
            },
        )
        val ready = access.resolve() as VisionAccess.Resolution.Ready
        assertEquals("ok", ready.ask("describe", fakeJpeg()))
        assertFalse("Anthropic does not stream and must keep stream=false", captured.single().stream)
        assertEquals(VisionAsk.DEFAULT_TIMEOUT_MS, captured.single().timeoutMs)
    }

    @Test
    fun visionClientUsesDedicatedTimeoutsAndRecoversHalfOpenFirstByteStall() {
        assertTrue(
            "Vision first-byte budget must exceed the old 20 s ceiling",
            ProviderClients.VISION_FIRST_BYTE_TIMEOUT_MS > 20_000L,
        )
        assertTrue(
            "Vision idle budget must be >= first-byte budget so watchdog never preempts TTFB as idle",
            ProviderClients.VISION_IDLE_TIMEOUT_MS >= ProviderClients.VISION_FIRST_BYTE_TIMEOUT_MS,
        )
        assertTrue(
            "vision must not give up before the agent loop would",
            ProviderClients.VISION_FIRST_BYTE_TIMEOUT_MS >= ProviderClients.STREAM_FIRST_BYTE_TIMEOUT_MS &&
                ProviderClients.VISION_IDLE_TIMEOUT_MS >= ProviderClients.STREAM_IDLE_TIMEOUT_MS,
        )
        assertTrue(
            "VisionAsk whole-call ceiling must leave room for 1 half-open reconnect retry",
            VisionAsk.DEFAULT_TIMEOUT_MS >= ProviderClients.VISION_FIRST_BYTE_TIMEOUT_MS + 15_000L,
        )

        // Attempt 1 stalls before headers beyond firstByteTimeoutMs; attempt 2 answers promptly.
        server.enqueue(
            sseOk("never-reached").setHeadersDelay(600, java.util.concurrent.TimeUnit.MILLISECONDS),
        )
        server.enqueue(sseOk("recovered-after-first-byte-stall"))

        val settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "deepseek-v4.1-flash-eco",
            vision = true,
        )
        val client = ProviderClients.createForVision(
            settings = settings,
            apiKey = PlannerCredential("test-key"),
            maxTokens = VisionAsk.MAX_TOKENS,
            firstByteTimeoutMs = 150L,
            idleTimeoutMs = 250L,
        )
        val ask = VisionAsk(
            client = client,
            model = settings.model,
            timeoutMs = 5_000L,
            stream = true,
        )

        val answer = ask.ask("Describe screen", "Check slider", fakeJpeg())
        assertEquals("recovered-after-first-byte-stall", answer)
        assertEquals("first-byte stall should trigger 1 reconnect retry", 2, server.requestCount)
    }

    @Test
    fun mikaVisionFactoryLogsSuccessAndTimeoutDiagnostics() = runBlocking {
        val logs = mutableListOf<String>()
        server.enqueue(sseOk("slider at step 2"))
        val settings = ModelSettings(
            provider = Providers.CUSTOM,
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "deepseek-v4.1-flash-eco",
            vision = true,
        )
        val access = VisionAccess(
            planner = { ModelPair(settings, PlannerCredential("secret-do-not-log")) },
            create = { s, k ->
                ProviderClients.createForVision(
                    settings = s,
                    apiKey = k,
                    maxTokens = VisionAsk.MAX_TOKENS,
                    firstByteTimeoutMs = 120L,
                    idleTimeoutMs = 200L,
                )
            },
            timeoutMs = 2_000L,
        )
        val service = MikaVisionFactory.build(
            resolve = access::resolve,
            ops = VisionImageOps(RecordingImageOps()),
            onLog = { logs += it },
        )!!

        val okAnswer = service.ask("Describe", "Check slider", listOf(fakeJpeg()))
        assertEquals("slider at step 2", okAnswer)
        assertEquals(1, logs.size)
        assertTrue(logs[0].contains("vision-call model=custom/deepseek-v4.1-flash-eco ok=true"))
        assertTrue(logs[0].contains("chars=16"))
        assertFalse(logs[0].contains("secret-do-not-log"))

        // Enqueue 2 stalled attempts so initial + 1 reconnect both time out cleanly.
        server.enqueue(sseOk("late1").setHeadersDelay(600, java.util.concurrent.TimeUnit.MILLISECONDS))
        server.enqueue(sseOk("late2").setHeadersDelay(600, java.util.concurrent.TimeUnit.MILLISECONDS))
        var caught: Throwable? = null
        try {
            service.ask("Describe", "Check slider", listOf(fakeJpeg()))
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue("expected Timeout, got $caught", caught is dev.pocketagent.llm.LlmError.Timeout)
        assertEquals(3, server.requestCount)
        assertEquals(2, logs.size)
        assertTrue(logs[1].contains("ok=false"))
        assertTrue(logs[1].contains("err=Timeout(first-byte)"))
        assertFalse(logs[1].contains("secret-do-not-log"))
    }
}
