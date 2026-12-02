package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.knowledge.GuideView
import com.wangzan101.mika.core.knowledge.KnowledgeStore
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.mika.capabilities.MikaExtraKnowledge
import dev.pocketagent.agent.mika.capabilities.defaultBundledCatalog
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.contracts.ActionParams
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
import dev.pocketagent.m0c.display.OcrLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for vivo real-device fixes:
 * 1. Adaptive vision & maxImages cap prevent unconditional per-step screenshots when the a11y tree is readable.
 * 2. AppSkill loading & package-fallback injection cover dianping, wechat, pinduoduo, jd, and railway-12306.
 * 3. JD home search bar: non-sensitive tapXY and tapRef fall back to coordinate TapAt even when carousel noise
 *    changes the full-screen signature, while sensitive buttons never fall back to TapAt.
 * 4. WeChat empty-tree peek() with current == null reuses its single observe() + OCR read instead of repeating snapshot().
 * 5. Streaming thoughts & live tool-call announcements reach TaskRunLedger before tool execution finishes.
 */
class VivoPerfAndFixesTest {

    private val display = 2
    private val winId = 101

    private fun el(
        ref: String,
        label: String?,
        bounds: Bounds,
        pkg: String = "com.jingdong.app.mall",
        actionable: Boolean = true,
        role: ElementRole = ElementRole.BUTTON,
        focused: Boolean = false,
        value: String? = null,
    ) = Element(
        ref = ref,
        pkg = pkg,
        windowId = winId,
        role = role,
        label = label,
        value = value,
        bounds = bounds,
        actionable = actionable,
        enabled = true,
        visible = true,
        focused = focused,
        displayId = display,
    )

    private fun obs(pkg: String, elements: List<Element>, gen: Long = 1L) = Observation(
        taskId = "vivo-test",
        epoch = 1L,
        capturedAt = 1_000L + gen,
        generation = gen,
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = winId, displayId = display)),
        elements = elements,
    )

    private class TapWorld(
        var current: Observation,
        val pkg: String,
        val authAnswer: AuthResult = AuthResult.SUCCESS,
        val onCommit: (ActionRequest, TapWorld) -> ActionResult,
    ) {
        var wall = 10_000L
        val prepared = mutableListOf<ActionRequest>()
        val approvals = mutableListOf<Approval>()

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "vivo-test",
                recipientRef = "$pkg:id/recipient",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-vivo", "lease-vivo") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = current
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    prepared += request
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.actionId
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit {
                    val req = prepared.last()
                    return object : InputCommit {
                        override fun awaitResult(): ActionResult = onCommit(req, this@TapWorld)
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    approvals += approval
                    return authAnswer
                }
            },
            clock = object : Clock {
                override fun now(): Long = wall
                override fun elapsedRealtime(): Long = wall
            },
            store = InMemoryJournalStore(),
        )
    }

    @Test
    fun mikaCapabilitiesCapsMaxImagesAndAdaptiveVisionSkipsUnnecessaryScreenshots() = runBlocking {
        assertEquals("MIKA_CAPABILITIES must cap in-flight history images", 2, MIKA_CAPABILITIES.maxImages)

        val pkg = "com.dianping.v1"
        val richElements = (1..20).map { i ->
            el("path:1:0.$i", "餐厅条目 $i", Bounds(20, 120 + i * 90, 1000, 190 + i * 90), pkg = pkg)
        }
        val screen = obs(pkg, richElements)
        val world = TapWorld(screen, pkg) { _, _ -> ActionResult(ActionStatus.COMPLETED, "ok") }
        val captures = AtomicInteger(0)
        val media = ScreenObservationMedia(
            captureFrame = {
                captures.incrementAndGet()
                CapturedScreenFrame(png = byteArrayOf(1, 2, 3, 4), windowWidth = 1080, windowHeight = 2400)
            },
            displaySize = { 1080 to 2400 },
        )
        var step = 0
        val fakeModel = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES.copy(vision = true)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                step++
                return if (step == 1) {
                    ModelReply(
                        parts = listOf(Part.ToolCall("c1", "phone_observe", "{}")),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                } else {
                    ModelReply(
                        parts = listOf(Part.Text("已查看大众点评列表。")),
                        stopReason = StopReason.EndTurn,
                        usage = null,
                    )
                }
            }
        }
        val run = MikaRun(
            options = MikaRun.Options(
                runId = "run-adaptive-vision",
                goal = "用大众点评找附近评分高的餐厅",
                app = "大众点评",
                pkg = pkg,
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 1L,
                model = fakeModel,
                capabilities = MIKA_CAPABILITIES.copy(vision = true),
                visionEnabled = true,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true),
                engine = world.engine,
                observe = { world.current },
                bindsTo = { true },
                media = media,
                installedApps = listOf(pkg to "大众点评"),
                maxSteps = 4,
            ),
            ledger = TaskRunLedger(),
        )

        val finished = run.runInline()
        assertEquals("adaptive vision must not capture screenshots when the a11y tree is rich", 0, captures.get())
        assertTrue(finished.status is com.wangzan101.mika.core.agent.TaskState.Succeeded)
    }

    @Test
    fun appSkillsLoadAllFiveCoreAppsAndInjectByPackageFallback() = runBlocking {
        val entries = MikaExtraKnowledge.withHostEntries(KnowledgeStore.loadBundled())
        val store = KnowledgeStore(entries)
        for (pkg in listOf(
            "com.dianping.v1",
            "com.tencent.mm",
            "com.xunmeng.pinduoduo",
            "com.jingdong.app.mall",
            "com.MobileTicket",
        )) {
            val found = store.byPackage(pkg)
            assertNotNull("expected AppSkill for $pkg", found)
            assertFalse("expected non-empty AppSkill body for $pkg", found!!.body.isNullOrBlank())
        }

        // 12306 must also be searchable & readable via GuideCatalog (knowledge_search / knowledge_read).
        val catalog = defaultBundledCatalog()
        assertTrue(
            "GuideCatalog must find railway-12306",
            catalog.find("12306", kind = "app").any { it.name == "railway-12306" },
        )
        assertTrue(catalog.view("app:railway-12306") is GuideView.Found)

        // Package-fallback injection: goal does NOT mention "大众点评", yet options.pkg = com.dianping.v1
        // ensures dianping's AppSkill is injected into the opening prompt and logged via appskill-match.
        val pkg = "com.dianping.v1"
        val screen = obs(pkg, listOf(el("$pkg:id/search", "搜索", Bounds(40, 100, 900, 200), pkg = pkg)))
        val world = TapWorld(screen, pkg) { _, _ -> ActionResult(ActionStatus.COMPLETED, "ok") }
        val capturedMessages = mutableListOf<String>()
        val timingLogs = mutableListOf<String>()
        val model = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                capturedMessages += system
                messages.forEach { m -> m.parts.filterIsInstance<Part.Text>().forEach { capturedMessages += it.text } }
                return ModelReply(parts = listOf(Part.Text("完成")), stopReason = StopReason.EndTurn, usage = null)
            }
        }
        val run = MikaRun(
            options = MikaRun.Options(
                runId = "run-appskill-pkg",
                goal = "帮我找附近好吃的餐厅",
                app = "大众点评",
                pkg = pkg,
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 2L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                engine = world.engine,
                observe = { world.current },
                bindsTo = { true },
                knowledge = store,
                skills = catalog,
                installedApps = listOf(pkg to "大众点评"),
                onStageTimingLog = { timingLogs += it },
                maxSteps = 2,
            ),
            ledger = TaskRunLedger(),
        )

        run.runInline()
        val combined = capturedMessages.joinToString("\n")
        assertTrue("dianping APP.md content must be injected via package fallback", combined.contains("com.dianping.v1"))
        assertTrue(
            "appskill-match log must record matched dianping",
            timingLogs.any { it.contains("appskill-match") && it.contains("dianping") },
        )
    }

    @Test
    fun jdHomeTapXYAndTapRefFallBackToTapAtDespiteCarouselNoise() = runBlocking {
        val pkg = "com.jingdong.app.mall"
        fun homeElements(carouselTitle: String): List<Element> = listOf(
            el("$pkg:id/search_box", "乌龙茶饮料", Bounds(100, 120, 980, 230), pkg = pkg, role = ElementRole.TEXT),
            el("$pkg:id/tab_home", "首页", Bounds(0, 2200, 216, 2380), pkg = pkg),
            el("$pkg:id/tab_cat", "分类", Bounds(216, 2200, 432, 2380), pkg = pkg),
            el("$pkg:id/tab_cart", "购物车", Bounds(432, 2200, 648, 2380), pkg = pkg),
            el("$pkg:id/tab_mine", "我的", Bounds(648, 2200, 864, 2380), pkg = pkg),
            el("$pkg:id/grid_1", "京东超市", Bounds(40, 400, 240, 560), pkg = pkg),
            el("$pkg:id/grid_2", "京东家电", Bounds(280, 400, 480, 560), pkg = pkg),
            el("$pkg:id/grid_3", "京东生鲜", Bounds(520, 400, 720, 560), pkg = pkg),
            el("$pkg:id/grid_4", "百亿补贴", Bounds(760, 400, 960, 560), pkg = pkg),
            el("$pkg:id/banner", carouselTitle, Bounds(40, 620, 1040, 960), pkg = pkg),
        )
        // Simulate JD home: ACTION_CLICK falsely reports success while banner rotates (mutating screenSignature),
        // yet the search box stays untouched in the same window.
        val world = TapWorld(obs(pkg, homeElements("轮播广告A"), gen = 1L), pkg) { req, w ->
            if (req.params is ActionParams.Tap) {
                w.current = obs(pkg, homeElements("轮播广告B"), gen = w.current.generation + 1)
                ActionResult(ActionStatus.COMPLETED, "accessibility_click")
            } else {
                // TapAt succeeds and opens the real search page with a focused EditText.
                w.current = obs(
                    pkg,
                    listOf(el("$pkg:id/real_search", "", Bounds(100, 120, 900, 220), pkg = pkg, role = ElementRole.EDIT_TEXT, focused = true)),
                    gen = w.current.generation + 1,
                )
                ActionResult(ActionStatus.COMPLETED, "tap_xy")
            }
        }
        val port = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = pkg,
            runId = "run-jd-tapxy",
            clock = { world.wall },
            observe = { world.current },
            latestStamp = { null },
        )
        port.snapshot()

        // 1. tapXY must fall back to TapAt(420, 175) when accessibility_click lies despite carousel drift.
        val xyResult = port.tapXY(420, 175)
        assertTrue(xyResult is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(2, world.prepared.size)
        assertTrue("first attempt is semantic Tap", world.prepared[0].params is ActionParams.Tap)
        val fallbackTapAt = world.prepared[1].params as? ActionParams.TapAt
        assertNotNull("tapXY must fall back to coordinate TapAt", fallbackTapAt)
        assertEquals(420, fallbackTapAt!!.x)
        assertEquals(175, fallbackTapAt.y)

        // 2. tapRef must also fall back to TapAt(cx, cy) despite carousel drift.
        world.prepared.clear()
        world.current = obs(pkg, homeElements("轮播广告C"), gen = 10L)
        val snap = port.snapshot()
        val searchAlias = snap.elements.first { it.name == "乌龙茶饮料" }.ref
        val refResult = port.tapRef(searchAlias, snap.snapshotId)
        assertTrue(refResult is com.wangzan101.mika.core.uistate.ActionResult.Ok)
        assertEquals(2, world.prepared.size)
        assertTrue("tapRef must fall back to TapAt when carousel drifted but search box stayed dead", world.prepared[1].params is ActionParams.TapAt)
    }

    @Test
    fun jdCoordinateRetryRefusesNewControlOverAnUnchangedSearchBox() = runBlocking {
        val pkg = "com.jingdong.app.mall"
        val search = el("$pkg:id/search_box", "搜索商品", Bounds(100, 120, 980, 230), pkg = pkg)
        val home = listOf(
            search,
            el("$pkg:id/home", "首页", Bounds(0, 2200, 216, 2380), pkg = pkg),
            el("$pkg:id/cart", "购物车", Bounds(432, 2200, 648, 2380), pkg = pkg),
        )
        for (label in listOf("提交订单", "活动")) {
            val world = TapWorld(obs(pkg, home), pkg) { _, w ->
                val overlayingButton = el("$pkg:id/new_button", label, Bounds(350, 140, 500, 200), pkg = pkg)
                w.current = obs(pkg, home + overlayingButton, gen = 2L)
                ActionResult(ActionStatus.COMPLETED, "accessibility_click")
            }
            val port = GateScreenPort(
                engine = world.engine,
                displayId = display,
                packageName = pkg,
                runId = "run-jd-tap-retry-guard",
                clock = { world.wall },
                observe = { world.current },
                latestStamp = { null },
            )
            port.snapshot()

            assertTrue(port.tapXY(420, 175) is com.wangzan101.mika.core.uistate.ActionResult.Failed)
            assertEquals(listOf(ActionParams.Tap), world.prepared.map { it.params })
            assertTrue("A fallback must not request approval for the new control", world.approvals.isEmpty())
        }
    }

    @Test
    fun sensitiveTapNeverFallsBackToCoordinateTapAt() = runBlocking {
        val pkg = "com.jingdong.app.mall"
        val screen = obs(
            pkg,
            listOf(
                el("$pkg:id/recipient", "收件人", Bounds(0, 0, 1080, 100), pkg = pkg, actionable = false, role = ElementRole.TEXT),
                el("$pkg:id/input", null, Bounds(0, 100, 1080, 200), pkg = pkg, role = ElementRole.EDIT_TEXT, value = "订单1"),
                el("$pkg:id/buy_now", "立即购买", Bounds(100, 500, 980, 640), pkg = pkg),
            ),
        )
        val world = TapWorld(screen, pkg, authAnswer = AuthResult.SUCCESS) { _, _ ->
            // Screen stays identical even after accessibility_click returns COMPLETED.
            ActionResult(ActionStatus.COMPLETED, "accessibility_click")
        }
        val port = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = pkg,
            runId = "run-sensitive-no-fallback",
            clock = { world.wall },
            observe = { world.current },
            latestStamp = { null },
        )
        port.snapshot()

        port.tapXY(500, 560)
        assertEquals("sensitive action must request approval", 1, world.approvals.size)
        assertEquals("sensitive tap must NEVER emit a second coordinate fallback tap", 1, world.prepared.size)
        assertTrue(world.prepared.single().params is ActionParams.Tap)
    }

    @Test
    fun weChatEmptyTreePeekDoesNotDoubleObserveOrDoubleOcrWhenCurrentIsNull() = runBlocking {
        val pkg = "com.tencent.mm"
        val emptyTree = obs(pkg, emptyList(), gen = 1L)
        val world = TapWorld(emptyTree, pkg) { _, _ -> ActionResult(ActionStatus.COMPLETED, "ok") }
        val observeCalls = AtomicInteger(0)
        val ocrCalls = AtomicInteger(0)
        val captureCalls = AtomicInteger(0)
        val media = ScreenObservationMedia(
            captureFrame = {
                captureCalls.incrementAndGet()
                CapturedScreenFrame(png = byteArrayOf(9, 8, 7, 6), windowWidth = 1080, windowHeight = 2400)
            },
            ocrRead = {
                ocrCalls.incrementAndGet()
                listOf(OcrLine("微信", listOf(40, 120, 220, 180)), OcrLine("文件传输助手", listOf(40, 300, 420, 360)))
            },
            displaySize = { 1080 to 2400 },
        )
        val port = GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = pkg,
            runId = "run-wechat-peek",
            clock = { world.wall },
            observe = {
                observeCalls.incrementAndGet()
                world.current
            },
            latestStamp = { null },
            media = media,
            enrich = { raw -> OcrObservation.enrich(raw, media) },
            ocrFallback = true,
        )

        val snap = port.peek()
        assertEquals("peek() with current == null must call observe() only once", 1, observeCalls.get())
        assertEquals("peek() with current == null must call OCR only once", 1, ocrCalls.get())
        assertTrue("peek() must return OCR elements", snap.elements.isNotEmpty())
        // Immediate screenshotPng() on the same generation reuses the OCR frame instead of recapping.
        assertNotNull(port.screenshotPng())
        assertEquals("same-generation screenshotPng reuses OCR frame", 1, captureCalls.get())
    }

    @Test
    fun completeThoughtAndOnlyTheSelectedToolReachLedgerBeforeExecution() = runBlocking {
        val runId = "run-stream-ui"
        val pkg = "com.dianping.v1"
        val launcher = "com.google.android.apps.nexuslauncher"
        val screen = obs(pkg, listOf(el("$pkg:id/search", "搜索", Bounds(40, 100, 900, 200), pkg = pkg)))
        val world = TapWorld(obs(launcher, listOf(el("dianping", "大众点评", Bounds(40, 100, 900, 200), pkg = launcher))), pkg) { _, _ ->
            ActionResult(ActionStatus.COMPLETED, "ok")
        }
        val ledger = TaskRunLedger()
        var nowMs = 1_000L
        var called = false
        var runningObserved = false
        lateinit var run: MikaRun
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = MIKA_CAPABILITIES

            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                if (called) {
                    val launch = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>()
                        .first { it.callId == "tc_1" }
                    assertFalse("Launch tool failed: ${launch.content}", launch.isError)
                    return ModelReply(listOf(Part.Text("已打开大众点评。")), StopReason.EndTurn, null)
                }
                called = true
                nowMs = 1_100L
                run.publishReasoningPiece("先打开")
                val streamed = requireNotNull(ledger.card(1L)).thoughts.single()
                assertEquals("先打开", streamed.text)
                assertFalse(streamed.done)

                nowMs = 1_500L
                val first = MikaToolCall("tc_1", "phone_launch_app", """{"package":"$pkg"}""")
                val parallel = MikaToolCall("tc_2", "phone_type", """{"text":"private-test-value"}""")
                run.onModelTurnCompleted(
                    MikaTraceEvent(
                        runId = runId,
                        turn = 1,
                        phase = "step",
                        attempt = 1,
                        model = name,
                        firstTokenMs = 120L,
                        durationMs = 400L,
                        reasoning = "先打开大众点评搜索。",
                        reply = null,
                        toolCalls = listOf(first, parallel),
                        callIds = listOf(first.id, parallel.id),
                        usage = null,
                        error = null,
                        httpAttempts = 1,
                    ),
                )
                assertTrue(requireNotNull(ledger.card(1L)).tools.isEmpty())
                return ModelReply(
                    listOf(first, parallel).map { Part.ToolCall(it.id, it.name, it.argumentsJson) },
                    StopReason.ToolUse,
                    null,
                )
            }
        }
        run = MikaRun(
            options = MikaRun.Options(
                runId = runId,
                goal = "打开大众点评",
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                engine = world.engine,
                observe = { world.current },
                bindsTo = { true },
                clock = { nowMs },
                installedApps = listOf(pkg to "大众点评"),
                launchApp = { launched, _ ->
                    assertEquals(pkg, launched)
                    val card = requireNotNull(ledger.card(1L))
                    assertEquals("先打开大众点评搜索。", card.thoughts.single().text)
                    assertTrue(card.thoughts.single().done)
                    assertEquals(1, card.tools.size)
                    val tool = card.tools.single()
                    assertEquals("tc_1", tool.callId)
                    assertEquals(ToolOutcome.Running, tool.outcome)
                    assertEquals("", tool.summary)
                    runningObserved = true
                    world.current = screen.copy(generation = 2L)
                    true
                },
            ),
            ledger = ledger,
        )
        run.runInline()
        assertTrue("Launch must see a running tool row before it executes", runningObserved)
        val card = requireNotNull(ledger.card(1L))
        assertEquals(listOf("tc_1"), card.tools.map { it.callId })
        assertEquals(ToolOutcome.Committed, card.tools.single().outcome)
    }
}
