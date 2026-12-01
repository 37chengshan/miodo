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
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.test.runTest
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
    fun ecoVisionSendsNoneEffortStreamingAndSystemRole() = runTest {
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
        val mem = mutableMapOf<String, String>()
        val secrets = object : SecretStore {
            override fun get(slot: String): String? = mem[slot]
            override fun put(slot: String, value: String): Boolean { mem[slot] = value; return true }
            override fun remove(slot: String): Boolean { mem.remove(slot); return true }
            override fun state(slot: String): SecretState = mem[slot]?.let { SecretState.Readable(it) } ?: SecretState.Absent
        }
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
        val store = ProviderSettingsStore(
            kv = object : dev.pocketagent.model.KeyValueStore {
                private val map = mutableMapOf<String, String>()
                override fun get(key: String): String? = map[key]
                override fun putAll(values: Map<String, String>): Boolean { map.putAll(values); return true }
            },
            secrets = secrets,
        ).also { it.write(state) }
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
}
