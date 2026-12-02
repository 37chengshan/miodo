package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.search.WebSearchResult
import com.wangzan101.mika.core.search.WebSearch
import com.wangzan101.mika.core.search.WebSearchHit
import dev.pocketagent.agent.mika.capabilities.FallbackWebSearch
import dev.pocketagent.agent.mika.capabilities.RetryingWebSearch
import dev.pocketagent.agent.mika.capabilities.MikaCapabilityRegistry
import dev.pocketagent.agent.mika.capabilities.MikaWebSearch
import dev.pocketagent.agent.mika.capabilities.SearchBackend
import dev.pocketagent.secrets.AesGcmCrypto
import dev.pocketagent.secrets.MemoryKeyValueStore
import dev.pocketagent.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MikaWebSearchTest {

    @Test
    fun rateLimitAndTimeoutRemainVisibleWhenEncyclopediaHasNoHits() = runBlocking {
        var primaryCalls = 0
        val limited = WebSearchResult.Failure("rate_limited", "busy", retryAfterSeconds = 60)
        val primary = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult {
                primaryCalls++
                return limited
            }
        }
        val slow = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult = awaitCancellation()
        }
        val empty = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult = WebSearchResult.Success(emptyList())
        }
        val result = FallbackWebSearch(
            listOf(RetryingWebSearch(primary, sleepMs = { error("long Retry-After must go to the next provider") }), slow, empty),
            totalTimeoutMs = 2_000, providerTimeoutMs = 40,
        ).search("train fare", 1)
        assertEquals(limited, result)
        assertEquals(1, primaryCalls)
    }

    @Test
    fun emptyPrimarySuccessIsNotTurnedIntoFailureWhenDownstreamProvidersAreUnreachable() = runBlocking {
        val emptyPrimary = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult = WebSearchResult.Success(emptyList())
        }
        val blockedDownstream = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult =
                WebSearchResult.Failure("network_error", "zh.wikipedia.org unreachable")
        }
        val result = FallbackWebSearch(
            listOf(emptyPrimary, blockedDownstream),
            totalTimeoutMs = 2_000,
            providerTimeoutMs = 200,
        ).search("obscure internal codename", 3)
        assertEquals(WebSearchResult.Success(emptyList()), result)
    }

    @Test
    fun aSlowProviderIsCancelledBeforeTheNextProviderIsTried() = runBlocking {
        var cancelled = false
        val slow = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult =
                try { awaitCancellation() } finally { cancelled = true }
        }
        val hits = WebSearchResult.Success(listOf(WebSearchHit("Result", "https://example.com", "")))
        val fast = object : WebSearch {
            override suspend fun search(query: String, count: Int): WebSearchResult = hits
        }
        val result = FallbackWebSearch(listOf(slow, fast), totalTimeoutMs = 2_000, providerTimeoutMs = 40)
            .search("fixture", 1)
        assertEquals(hits, result)
        assertTrue(cancelled)
        val timeout = FallbackWebSearch(listOf(slow), totalTimeoutMs = 40, providerTimeoutMs = 2_000)
            .search("fixture", 1) as WebSearchResult.Failure
        assertEquals("timeout", timeout.code)
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun primaryYouSearchRetriesTransient429AndCachesResult() = runBlocking {
        val youCalls = AtomicInteger(0)
        val slept = mutableListOf<Long>()
        var now = 1_000L

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/you")) {
                    val call = youCalls.incrementAndGet()
                    if (call == 1) {
                        return MockResponse()
                            .setResponseCode(429)
                            .addHeader("Retry-After", "1")
                            .setBody("""{"error":"rate limited"}""")
                    }
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "results": {
                                "web": [
                                  {
                                    "title": "Mac mini M4 Geekbench 6 评测",
                                    "url": "https://example.com/mac-mini-m4",
                                    "description": "单核 3800 分，多核 14900 分，16GB 内存日常流畅。"
                                  }
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val search = MikaWebSearch.createDefault(
            client = OkHttpClient(),
            youUrl = server.url("/you"),
            zhWikiApi = server.url("/zh-wiki"),
            enWikiApi = server.url("/en-wiki"),
            sleepMs = { slept += it },
            nowMs = { now },
        )

        val first = search.search("Mac mini M4 跑分", 5) as WebSearchResult.Success
        assertEquals(1, first.hits.size)
        assertEquals("Mac mini M4 Geekbench 6 评测", first.hits[0].title)
        assertEquals("https://example.com/mac-mini-m4", first.hits[0].url)
        assertEquals(listOf(1_000L), slept)
        assertEquals("retried once after 429", 2, youCalls.get())

        // Cached hit within TTL makes zero extra network calls.
        now += 60_000L
        val cached = search.search("Mac mini M4 跑分", 5) as WebSearchResult.Success
        assertEquals(first.hits, cached.hits)
        assertEquals(2, youCalls.get())

        // After 5-minute TTL expires, a fresh lookup runs.
        now += 6 * 60_000L
        val refreshed = search.search("Mac mini M4 跑分", 5) as WebSearchResult.Success
        assertEquals(1, refreshed.hits.size)
        assertEquals(3, youCalls.get())
    }

    @Test
    fun fallsBackToWikipediaAndStripsHtmlWhenPrimaryFails() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/you") -> MockResponse().setResponseCode(503).setBody("unavailable")
                    path.startsWith("/zh-wiki") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "query": {
                                "search": [
                                  {
                                    "title": "Apple M4",
                                    "snippet": "<span class=\"searchmatch\">M4</span> 是苹果研发的 3nm 芯片 &amp; 10核 CPU。"
                                  }
                                ]
                              }
                            }
                            """.trimIndent(),
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val search = MikaWebSearch.createDefault(
            client = OkHttpClient(),
            youUrl = server.url("/you"),
            zhWikiApi = server.url("/zh-wiki"),
            enWikiApi = server.url("/en-wiki"),
            sleepMs = {},
        )

        val result = search.search("Mac mini M4 芯片", 3) as WebSearchResult.Success
        assertEquals(1, result.hits.size)
        assertEquals("Apple M4", result.hits[0].title)
        assertEquals("https://zh.wikipedia.org/wiki/Apple_M4", result.hits[0].url)
        assertEquals("M4 是苹果研发的 3nm 芯片 & 10核 CPU。", result.hits[0].snippet)
    }

    @Test
    fun webSearchToolExposesInDispatcherAndCompletesStructuredLoop() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "results": {
                        "web": [
                          {
                            "title": "Mac mini M4 与 M6 跑分对比",
                            "url": "https://example.com/m4-vs-m6",
                            "description": "M4 Geekbench 6 单核 3800 / 多核 14900；M6 单核 4500 / 多核 19500。"
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                ),
        )
        val search = MikaWebSearch.createDefault(
            client = OkHttpClient(),
            youUrl = server.url("/you"),
            zhWikiApi = server.url("/zh-wiki"),
            enWikiApi = server.url("/en-wiki"),
            sleepMs = {},
        )
        val dispatcher = toolDispatcher(MikaFolderFilesTest.SilentScreen(), webSearch = search)
        assertTrue(
            "WEB_SEARCH capability resolves to live web_search tool",
            MikaCapabilityRegistry.STANDARD.isBacked(MikaCapabilityRegistry.WEB_SEARCH, dispatcher.index),
        )

        val offeredToolNames = mutableListOf<List<String>>()
        var turn = 0
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 16_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                offeredToolNames += tools.map { it.name }
                turn++
                return if (turn == 1) {
                    ModelReply(
                        listOf(Part.ToolCall("c1", "web_search", """{"query":"Mac mini M4 M6 跑分","count":3}""")),
                        StopReason.ToolUse,
                        null,
                    )
                } else {
                    val toolReply = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().single().content
                    assertTrue("tool returned benchmark snippet", toolReply.contains("Geekbench 6"))
                    assertTrue("tool wrapped untrusted URL", toolReply.contains("https://example.com/m4-vs-m6"))
                    ModelReply(
                        listOf(
                            Part.Text(
                                """
                                ### 核心结论
                                **日常办公选 M4 16GB 最具性价比，重度多核与本地 AI 选 M6 24GB。**

                                ### 对比一览
                                | 型号 | 配置 | 价格 | 跑分 |
                                | --- | --- | --- | --- |
                                | Mac mini M4 | 16GB | 4499元[1] | 3800 / 14900[2] |
                                | Mac mini M6 | 24GB | 6499元[1] | 4500 / 19500[2] |

                                ### 购买 / 选择建议
                                - **预算优先**：选 M4 16GB。

                                ### 信息来源
                                - [1] 京东 App 内实查
                                - [2] [Mac mini M4 与 M6 跑分对比](https://example.com/m4-vs-m6)
                                """.trimIndent(),
                            ),
                        ),
                        StopReason.EndTurn,
                        null,
                    )
                }
            }
        }

        val basePrompt = MIKA_BASE_PROMPT + "\n\n" + StructuredSummaryPrompt.forRun(hasWebSearch = true)
        val state = AgentLoop(model = model, tools = dispatcher, basePrompt = basePrompt, maxSteps = 5)
            .run("查一下 Mac mini M4 和 M6 性能对比")
        assertTrue("web_search is advertised to the model", "web_search" in offeredToolNames.first())
        assertTrue("loop succeeds with structured report: $state", state is TaskState.Succeeded)
        val answer = (state as TaskState.Succeeded).answer
        assertTrue(answer.contains("### 核心结论"))
        assertTrue(answer.contains("### 对比一览"))
        assertTrue(answer.contains("### 信息来源"))
    }

    @Test
    fun structuredSummaryPromptCoversJdAnd12306ChecklistAndSessionWiresSearch() {
        val withSearch = StructuredSummaryPrompt.forRun(hasWebSearch = true)
        val withoutSearch = StructuredSummaryPrompt.forRun(hasWebSearch = false)

        assertTrue("enables web_search workflow when search is wired", withSearch.contains("web_search"))
        assertFalse("omits web_search workflow when search is absent", withoutSearch.contains("已启用 web_search 工具"))

        for (required in listOf(
            "### 核心结论",
            "### 对比一览",
            "### 购买 / 选择建议",
            "### 信息来源",
            "最多 3-4 列",
            "禁止把「来源」「出处」「备注」单独做成一列",
            "[1]、[2]",
            "每个型号/配置/车次只占一行",
            "只选最可信、最具代表性的 1 个来源",
            "语句必须自然通顺",
            "不要写多余的「说明」段落",
            "| 型号 | 单核 | 多核 |",
            "| 型号 | 配置 | 价格 | 跑分 |",
            "| 车次 | 出发—到达 | 历时 | 票价 |",
            "最快车次",
            "最便宜车次",
            "京东 App 内",
            "禁止省略号截断",
        )) {
            assertTrue("template must include '$required'", withSearch.contains(required))
        }

        // Guard every example table row in the template: <= 4 columns and never a dedicated source column.
        val exampleTableRows = Regex("\\|[^\\n]+\\|").findAll(StructuredSummaryPrompt.SUMMARY_TEMPLATE_GUIDANCE)
            .map { it.value.trim() }
            .toList()
        assertTrue("template must include compact table examples", exampleTableRows.size >= 3)
        for (row in exampleTableRows) {
            val cols = row.trim('|').split('|').map { it.trim() }
            assertTrue("example table '$row' must have 3-4 columns, got ${cols.size}", cols.size in 3..4)
            assertFalse("example table '$row' must not allocate a source column", cols.any { it.contains("来源") })
        }

        val engineSession = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue(
            "production EngineSession wires MikaWebSearch.forSecrets(...) into MikaRun.Options",
            engineSession.contains("webSearch = dev.pocketagent.agent.mika.capabilities.MikaWebSearch.forSecrets("),
        )
    }

    @Test
    fun deepSeekSearchIsPrimaryWhenKeyPresentAndFallsBackToYouThenWikipedia() = runBlocking {
        val dsCalls = AtomicInteger(0)
        val youCalls = AtomicInteger(0)
        var lastAuth: String? = null
        var lastBody: String? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/ds") -> {
                        val n = dsCalls.incrementAndGet()
                        lastAuth = request.getHeader("Authorization")
                        lastBody = request.body.readUtf8()
                        if (n == 1) {
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(
                                    """
                                    {
                                      "results": [
                                        {
                                          "title": "苹果 M6 Mac mini 跑分曝光",
                                          "url": "https://www.ithome.com/1/002/849.htm",
                                          "summary": "单核较 M4 高 24%、多核高 48%"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                )
                        } else {
                            MockResponse().setResponseCode(503).setBody("down")
                        }
                    }
                    path.startsWith("/you") -> {
                        youCalls.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Content-Type", "application/json")
                            .setBody(
                                """
                                {
                                  "results": {
                                    "web": [
                                      {
                                        "title": "You fallback result",
                                        "url": "https://example.com/you-fallback",
                                        "description": "fallback snippet"
                                      }
                                    ]
                                  }
                                }
                                """.trimIndent(),
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val search = MikaWebSearch.createDefault(
            client = OkHttpClient(),
            searchKey = "sk-ds-test-key",
            deepSeekUrl = server.url("/ds"),
            youUrl = server.url("/you"),
            zhWikiApi = server.url("/zh-wiki"),
            enWikiApi = server.url("/en-wiki"),
            sleepMs = {},
        )

        // 1. DeepSeek succeeds as primary without touching You.com.
        val first = search.search("Mac mini M4/M6 性能评测", 5) as WebSearchResult.Success
        assertEquals("苹果 M6 Mac mini 跑分曝光", first.hits.single().title)
        assertEquals("Bearer sk-ds-test-key", lastAuth)
        assertTrue(lastBody.orEmpty().contains("\"need_content\":false"))
        assertEquals(1, dsCalls.get())
        assertEquals(0, youCalls.get())

        // 2. When DeepSeek fails (after retry), seamlessly falls back to You.com.
        val second = search.search("另一个查询触发降级", 3) as WebSearchResult.Success
        assertEquals("You fallback result", second.hits.single().title)
        assertEquals(3, dsCalls.get()) // 1 initial success + 2 attempts (1 + 1 retry) for second query
        assertEquals(1, youCalls.get())
    }

    @Test
    fun searchKeyResolutionPrefersDedicatedSearchSlotThenFallsBackToAsrSlot() {
        val secrets = SecretStore(MemoryKeyValueStore(), AesGcmCrypto())
        assertEquals(null, MikaWebSearch.resolveSearchKey(secrets))
        assertEquals(SearchBackend.Free, MikaWebSearch.activeBackend(secrets))

        // Only ASR DeepSeek key present -> reused for search (tt 12-01).
        secrets.put(SecretStore.ASR, "sk-asr-deepseek")
        assertEquals("sk-asr-deepseek", MikaWebSearch.resolveSearchKey(secrets))
        assertEquals(SearchBackend.DeepSeek, MikaWebSearch.activeBackend(secrets))

        // Dedicated SEARCH key takes precedence over ASR key.
        secrets.put(SecretStore.SEARCH, "sk-dedicated-search")
        assertEquals("sk-dedicated-search", MikaWebSearch.resolveSearchKey(secrets))
        assertEquals(SearchBackend.DeepSeek, MikaWebSearch.activeBackend(secrets))
    }
}
