package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.knowledge.KnowledgeStore
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.knowledge.AppNameResolver
import dev.pocketagent.agent.knowledge.AppNameResolver.InstalledApp
import dev.pocketagent.agent.mika.capabilities.MikaExtraKnowledge
import dev.pocketagent.agent.mika.capabilities.MikaSandboxPortAdapter
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import dev.pocketagent.m0c.display.TaskMove
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SingleEntryAndB5RecoveryTest {

    private val installed = listOf(
        InstalledApp("com.tencent.mm", "微信"),
        InstalledApp("com.tencent.wework", "企业微信"),
        InstalledApp("com.xunmeng.pinduoduo", "拼多多"),
        InstalledApp("com.jingdong.app.mall", "京东"),
        InstalledApp("com.MobileTicket", "铁路12306"),
        InstalledApp("com.android.settings", "设置"),
    )

    @Test
    fun sentenceResolverExtractsFourCoreAppsWithoutLlmAndRespectsDisambiguation() {
        val wechat = AppNameResolver.resolveFromSentence(
            "在微信里给爸发「我是37,现在正从miaodoapp操控手机测试信息发送」",
            installed,
        )
        assertEquals(AppNameResolver.Result.Resolved("com.tencent.mm", "微信"), wechat)

        val wecom = AppNameResolver.resolveFromSentence("打开企业微信看看未读消息", installed)
        assertEquals(AppNameResolver.Result.Resolved("com.tencent.wework", "企业微信"), wecom)

        val pdd = AppNameResolver.resolveFromSentence("打开拼多多，查看我最近的订单", installed)
        assertEquals(AppNameResolver.Result.Resolved("com.xunmeng.pinduoduo", "拼多多"), pdd)

        val jd = AppNameResolver.resolveFromSentence("在京东查一下 Mac mini M4 和 M6 的价格", installed)
        assertEquals(AppNameResolver.Result.Resolved("com.jingdong.app.mall", "京东"), jd)

        val rail = AppNameResolver.resolveFromSentence("用12306查明天上海到沈阳的高铁", installed)
        assertEquals(AppNameResolver.Result.Resolved("com.MobileTicket", "铁路12306"), rail)

        val settings = AppNameResolver.resolveFromSentence("打开设置查看当前字体大小", installed)
        assertEquals(AppNameResolver.Result.Resolved("com.android.settings", "设置"), settings)

        // Verb usage must not falsely open Android Settings.
        val alarmVerb = AppNameResolver.resolveFromSentence("帮我设置一个明天早上八点的闹钟", installed)
        assertTrue(alarmVerb is AppNameResolver.Result.Unresolved)

        // Multi-app sentence leaves app selection to AgentLoop.
        val multi = AppNameResolver.resolveFromSentence("把微信里的订单号发到京东客服", installed)
        assertTrue(multi is AppNameResolver.Result.Unresolved)
    }

    @Test
    fun hostExtraKnowledgeMatches12306QueriesWithoutModifyingUpstreamBundle() {
        val store = KnowledgeStore(MikaExtraKnowledge.withHostEntries(KnowledgeStore.loadBundled()))
        val byPkg = store.byPackage("com.MobileTicket")
        assertNotNull("12306 package must be present in host knowledge", byPkg)
        assertTrue(byPkg!!.body.orEmpty().contains("查询车票"))

        val matched = store.matchTask(
            "帮我查明天上海到沈阳的高铁车次和票价",
            installed = listOf("com.MobileTicket" to "铁路12306"),
        )
        assertTrue("12306 knowledge must match rail task", matched.any { it.name == "railway-12306" })
    }

    @Test
    fun okHttpClientDoesNotKillSlowFirstByteWithShorterIdleTimeout() {
        MockWebServer().use { server ->
            server.start()
            val body = """
                data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}

                data: [DONE]

            """.trimIndent() + "\n"
            // First byte arrives at 320 ms: longer than idleTimeoutMs (150 ms), shorter than firstByteTimeoutMs (1200 ms).
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setHeadersDelay(320, TimeUnit.MILLISECONDS)
                    .setBody(body),
            )
            val client = OkHttpChatClient(
                baseUrl = server.url("/v1").toString(),
                apiKey = "synthetic-key",
                idleTimeoutMs = 150,
                firstByteTimeoutMs = 1_200,
                maxStallRetries = 0,
            )
            val turn = client.start(
                ChatRequest("deepseek-v4.1-flash-eco", emptyList(), emptyList(), stream = true, timeoutMs = 4_000),
            ).await()
            assertEquals("ok", turn.text)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun okHttpClientRecoversFromFirstByteTimeoutWithStallRetry() {
        MockWebServer().use { server ->
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val okBody = """
                data: {"choices":[{"delta":{"content":"recovered"},"finish_reason":"stop"}]}

                data: [DONE]

            """.trimIndent() + "\n"
            // First response stalls beyond firstByteTimeoutMs (200 ms), second succeeds immediately.
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setHeadersDelay(700, TimeUnit.MILLISECONDS)
                    .setBody(okBody),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(okBody),
            )
            val client = OkHttpChatClient(
                baseUrl = server.url("/v1").newBuilder().host("127.0.0.1").build().toString(),
                apiKey = "synthetic-key",
                idleTimeoutMs = 200,
                firstByteTimeoutMs = 200,
                maxStallRetries = 1,
            )
            val turn = client.start(
                ChatRequest("deepseek-v4.1-flash-eco", emptyList(), emptyList(), stream = true, timeoutMs = 4_000),
            ).await()
            assertEquals("recovered", turn.text)
            assertEquals("must reconnect once after first-byte stall", 2, server.requestCount)
        }
    }

    @Test
    fun mikaRunRetriesTransientNetworkFailuresUpToThreeTimesAndHidesShareFile() = runBlocking {
        val attempts = AtomicInteger(0)
        var capturedTools: List<String> = emptyList()
        val flakyModel = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                capturedTools = tools.map { it.name }
                val n = attempts.incrementAndGet()
                if (n <= 2) {
                    throw ModelError.Network(InterruptedIOException("transient drop #$n"))
                }
                return ModelReply(listOf(Part.Text("查询完成")), StopReason.EndTurn, usage = null)
            }
        }
        val obs = Observation(
            taskId = "t-b5",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = 2,
            windows = listOf(Window("com.MobileTicket", WindowType.APPLICATION, windowId = 10, displayId = 2)),
            elements = listOf(
                Element(
                    ref = "com.MobileTicket:id/query",
                    role = ElementRole.BUTTON,
                    label = "查询车票",
                    pkg = "com.MobileTicket",
                    windowId = 10,
                    bounds = Bounds(100, 500, 980, 620),
                    actionable = true,
                    displayId = 2,
                ),
            ),
        )
        val engine = buildEngine("t-b5", "com.MobileTicket", obs)
        val sandboxRoot = File(System.getProperty("java.io.tmpdir"), "mika-b5-${System.nanoTime()}").apply { mkdirs() }
        val dummyFolderFiles = object : com.wangzan101.mika.core.cap.sandbox.FolderFiles {
            override fun list(path: String?) =
                com.wangzan101.mika.core.cap.sandbox.FolderPage(emptyList(), truncated = false)
            override fun read(path: String): ByteArray = error("unused")
            override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray =
                error("unused")
        }
        val sandbox = MikaSandboxPortAdapter(folderFiles = dummyFolderFiles, workspaceRoot = sandboxRoot)
        try {
            val finished = MikaRun(
                MikaRun.Options(
                    runId = "run-b5",
                    goal = "查明天上海到沈阳的高铁",
                    app = "铁路12306",
                    pkg = "com.MobileTicket",
                    mode = "Auto",
                    displayId = 2,
                    approvals = "",
                    taskRowId = 1L,
                    model = flakyModel,
                    capabilities = MIKA_CAPABILITIES,
                    observe = { obs },
                    bindsTo = { it.displayId == 2 },
                    engine = engine,
                    sandbox = sandbox,
                    vision = null,
                    visionEnabled = false,
                ),
                dev.pocketagent.agent.runui.TaskRunLedger(clock = { 1_000L }),
            ).runInline()

            assertTrue("third attempt must recover, got ${finished.status}", finished.status is com.wangzan101.mika.core.agent.TaskState.Succeeded)
            assertEquals("查询完成", finished.answer)
            assertEquals("2 transient failures + 1 success = 3 attempts", 3, attempts.get())
            assertFalse("run_command must stay hidden", "run_command" in capturedTools)
            assertFalse("run_bundled_script must stay hidden", "run_bundled_script" in capturedTools)
            assertFalse("share_file must stay hidden on folder-only adapter", "share_file" in capturedTools)
            assertFalse("phone_screenshot must stay hidden without vision", "phone_screenshot" in capturedTools)
            assertFalse("view_image must stay hidden without vision", "view_image" in capturedTools)
        } finally {
            sandboxRoot.deleteRecursively()
        }
    }

    @Test
    fun hostGuardAllowsEmptyDisplayBeforeFirstLaunchAndTracksUpdatedPackage() {
        var now = 1_000L
        val emptyBeforeLaunch = Observation(
            taskId = "t-guard",
            epoch = 1L,
            capturedAt = now,
            generation = 1L,
            displayId = 2,
            windows = emptyList(),
            elements = emptyList(),
        )
        val tasks = mutableListOf(TaskMove.RootTask(id = 42, displayId = 0, pkg = "com.MobileTicket"))
        val moved = mutableListOf<Int>()
        val guard = MikaHostGuard(
            displayId = 2,
            pkg = "",
            displayExists = { true },
            handedOver = { false },
            listTasks = { tasks },
            moveTask = { id ->
                moved += id
                tasks.clear()
                tasks += TaskMove.RootTask(id = id, displayId = 2, pkg = "com.MobileTicket")
                TaskMove.MoveOutcome(taskId = id, toDisplayId = 2, refused = false, verified = true, error = null)
            },
            observe = { emptyBeforeLaunch },
            clock = { now },
        )
        // Even across 20 seconds before any target app is launched, blank pkg must not halt with AppClosed.
        repeat(5) {
            now += 5_000L
            guard.read()
        }
        assertTrue("no move before pkg is bound", moved.isEmpty())

        // Once phone_launch_app binds com.MobileTicket, escape watcher tracks and pulls it back from display 0.
        guard.updatePackage("com.MobileTicket")
        guard.read()
        assertEquals("escape watcher must pull back updated package", listOf(42), moved)
    }

    @Test
    fun unreachableCopyNamesRetriesAndActionableCheck() {
        val text = FixedTexts.text(TextKey.ReasonModelUnreachable)
        assertTrue(text.contains("could not reach"))
        assertTrue(text.contains("retries"))
        assertTrue(text.contains("endpoint"))
    }

    @Test
    fun agentLoopDefaultsToExplicitNoneAndHonoursExplicitLevels() {
        OkHttpChatClient.forgetRefusedEffortsForTests()
        val server = MockWebServer()
        server.start()
        try {
            val req = ChatRequest(
                model = "deepseek-v4.1-flash-eco",
                messages = listOf(dev.pocketagent.llm.Message.User(listOf(dev.pocketagent.llm.Part.Text("hi")))),
                tools = emptyList(),
                stream = false,
                timeoutMs = 5_000L,
            )
            val ok = MockResponse().setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}""")
            val base = server.url("/v1").toString()
            val cred = dev.pocketagent.secrets.PlannerCredential("sk-test")

            // 1. Unset reasoningLevel (default / seed) sends explicit "none" so eco does not burn 10-40s on deep reasoning.
            server.enqueue(ok)
            dev.pocketagent.llm.ProviderClients.createForAgentLoop(
                dev.pocketagent.model.ModelSettings(dev.pocketagent.model.Providers.CUSTOM, base, "deepseek-v4.1-flash-eco"),
                cred,
            ).start(req).await()
            val defaultBody = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("none", defaultBody.getString("reasoning_effort"))

            // 2. Explicit "none" (owner picked off) also sends explicit "none" rather than omitting the field.
            server.enqueue(ok)
            dev.pocketagent.llm.ProviderClients.createForAgentLoop(
                dev.pocketagent.model.ModelSettings(
                    dev.pocketagent.model.Providers.CUSTOM,
                    base,
                    "deepseek-v4.1-flash-eco",
                    reasoningLevel = dev.pocketagent.model.ReasoningOptions.OFF,
                ),
                cred,
            ).start(req).await()
            val offBody = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("none", offBody.getString("reasoning_effort"))

            // 3. Explicit non-off level (e.g. "high" or "low") is respected verbatim.
            server.enqueue(ok)
            dev.pocketagent.llm.ProviderClients.createForAgentLoop(
                dev.pocketagent.model.ModelSettings(
                    dev.pocketagent.model.Providers.CUSTOM,
                    base,
                    "deepseek-v4.1-flash-eco",
                    reasoningLevel = "high",
                ),
                cred,
            ).start(req).await()
            val highBody = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("high", highBody.getString("reasoning_effort"))

            // 4. Gateway rejecting "none" with HTTP 400 automatically steps down "none" -> "low" -> omitted.
            val fallbackBase = server.url("/fallback/v1").toString()
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"invalid reasoning_effort: none"}}"""))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"invalid reasoning_effort: low"}}"""))
            server.enqueue(ok)
            val turn = dev.pocketagent.llm.ProviderClients.createForAgentLoop(
                dev.pocketagent.model.ModelSettings(dev.pocketagent.model.Providers.CUSTOM, fallbackBase, "custom-model"),
                cred,
            ).start(req).await()
            assertEquals(3, turn.attempts)
            val first = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            val second = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            val third = org.json.JSONObject(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals("none", first.getString("reasoning_effort"))
            assertEquals("low", second.getString("reasoning_effort"))
            assertFalse("after none and low are refused, reasoning_effort is omitted", third.has("reasoning_effort"))
        } finally {
            OkHttpChatClient.forgetRefusedEffortsForTests()
            server.shutdown()
        }
    }

    private fun buildEngine(taskId: String, pkg: String, obs: Observation): ApprovalEngine = ApprovalEngine(
        config = EngineConfig(
            taskId = taskId,
            recipientRef = "$pkg:id/recipient",
            ownPackage = "dev.pocketagent.appui.proto",
            targetPackage = pkg,
            epoch = 1L,
            displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
        ),
        observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = obs
        },
        inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult = InputPreparationResult.Ready(object : InputPreparation {
                override val description: String = request.actionId
            })

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "ok")
            }
        },
        authenticator = object : Authenticator {
            override fun requestAuth(approval: Approval): AuthResult = AuthResult.SUCCESS
        },
        clock = object : Clock {
            override fun now(): Long = 1_000L
            override fun elapsedRealtime(): Long = 1_000L
        },
        store = InMemoryJournalStore(),
    )
}
