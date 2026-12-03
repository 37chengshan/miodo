package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.display.LoopResult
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM verification of the four production acceptance tasks across the real
 * AgentLoop + MikaRun + GateScreenPort + ApprovalEngine pipeline:
 * 1. WeChat send message to Dad (mandatory human approval + receipt settlement, zero bypass on deny).
 * 2. Pinduoduo read-only order lookup (zero approval prompts, accurate read-only summary).
 * 3. JD Mac mini M4/M6 comparison (unlabeled fake search bar -> real EditText focus -> structured table).
 * 4. Railway 12306 train lookup (single-entry dynamic launch + engine rebind -> structured timetable/fare table).
 */
class FourCoreTasksEndToEndTest {

    private class ScriptedModel(private val script: (Int, List<Message>, List<ToolSpec>) -> ModelReply) : ChatModel {
        override val name: String = "deepseek-v4.1-flash-eco"
        override val capabilities: Capabilities = MIKA_CAPABILITIES
        var turns = 0
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            turns++
            return script(turns, messages, tools)
        }
    }

    private fun buildWorld(
        taskId: String,
        pkg: String,
        initialObs: Observation,
        authAnswer: AuthResult = AuthResult.SUCCESS,
        onCommit: (ActionRequest, InputPolicy) -> Pair<ActionResult, Observation>,
    ): World {
        val world = World(initialObs, authAnswer, onCommit)
        world.engine = ApprovalEngine(
            config = EngineConfig(
                taskId = taskId,
                recipientRef = "$pkg:id/title",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = pkg,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-$taskId", "lease-$taskId") },
            ),
            observationBackend = object : ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation = world.current
            },
            inputBackend = object : InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: InputPolicy,
                    cancelled: () -> Boolean,
                ): InputPreparationResult {
                    world.prepared += request to policy
                    return InputPreparationResult.Ready(object : InputPreparation {
                        override val description: String = request.actionId
                    })
                }

                override fun commit(
                    preparation: InputPreparation,
                    policy: InputPolicy,
                    guard: () -> Boolean,
                ): InputCommit {
                    val (req, pol) = world.prepared.last()
                    return object : InputCommit {
                        override fun awaitResult(): ActionResult {
                            val (res, nextObs) = world.onCommit(req, pol)
                            world.current = nextObs
                            return res
                        }
                    }
                }
            },
            authenticator = object : Authenticator {
                override fun requestAuth(approval: Approval): AuthResult {
                    world.approvals += approval
                    return world.authAnswer
                }
            },
            clock = object : Clock {
                override fun now(): Long = world.now
                override fun elapsedRealtime(): Long = world.now
            },
            store = InMemoryJournalStore(),
        )
        return world
    }

    private class World(
        var current: Observation,
        val authAnswer: AuthResult,
        val onCommit: (ActionRequest, InputPolicy) -> Pair<ActionResult, Observation>,
    ) {
        var now: Long = 10_000L
        val prepared = mutableListOf<Pair<ActionRequest, InputPolicy>>()
        val approvals = mutableListOf<Approval>()
        lateinit var engine: ApprovalEngine
    }

    private fun obs(
        taskId: String,
        pkg: String,
        elements: List<Element>,
        gen: Long = 1L,
        displayId: Int = 2,
        winId: Int = 100,
    ): Observation = Observation(
        taskId = taskId,
        epoch = 1L,
        capturedAt = 10_000L + gen * 100L,
        generation = gen,
        displayId = displayId,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = winId, displayId = displayId)),
        elements = elements,
    )

    private fun el(
        pkg: String,
        ref: String,
        label: String?,
        bounds: Bounds,
        role: ElementRole = ElementRole.BUTTON,
        actionable: Boolean = true,
        value: String? = null,
        focused: Boolean = false,
        searchField: Boolean = false,
        winId: Int = 100,
    ): Element = Element(
        ref = ref,
        role = role,
        label = label,
        value = value,
        pkg = pkg,
        windowId = winId,
        bounds = bounds,
        actionable = actionable,
        focused = focused,
        searchField = searchField,
        displayId = 2,
    )

    private fun lastSnapshotId(messages: List<Message>): String {
        val text = messages.asReversed()
            .flatMap { it.parts }
            .filterIsInstance<Part.ToolResult>()
            .map { it.content }
            .firstOrNull { "\"snapshotId\"" in it }
            .orEmpty()
        val match = Regex("\"snapshotId\"\\s*:\\s*\"([^\"]+)\"").find(text)
        return match?.groupValues?.get(1) ?: error("snapshotId missing in $text")
    }

    private fun aliasFor(messages: List<Message>, labelFragment: String): String {
        val rowExact = Regex("""\["(@e\d+)","[^"]+","${Regex.escape(labelFragment)}"""")
        val objExact = Regex(""""ref"\s*:\s*"(@e\d+)"[^\}]{0,200}"name"\s*:\s*"${Regex.escape(labelFragment)}"""")
        val rowPartial = Regex("""\["(@e\d+)","[^"]+","[^"]*${Regex.escape(labelFragment)}[^"]*"""")
        val toolContents = messages.asReversed()
            .flatMap { it.parts }
            .filterIsInstance<Part.ToolResult>()
            .map { it.content }
        for (text in toolContents) {
            (rowExact.find(text) ?: objExact.find(text))?.let { return it.groupValues[1] }
        }
        for (text in toolContents) {
            rowPartial.find(text)?.let { return it.groupValues[1] }
        }
        error("alias for '$labelFragment' missing in $toolContents")
    }

    @Test
    fun weChatSendRequiresOwnerApprovalAndSettlesReceipt() = runBlocking {
        val pkg = "com.tencent.mm"
        val messageBody = "我是37,现在正从miaodoapp操控手机测试信息发送"
        val chatEmpty = obs(
            "wx",
            pkg,
            listOf(
                el(pkg, "$pkg:id/title", "爸", Bounds(0, 0, 1080, 120), role = ElementRole.TEXT, actionable = false),
                el(pkg, "$pkg:id/input", null, Bounds(100, 2100, 860, 2240), role = ElementRole.EDIT_TEXT, value = "", focused = true),
                el(pkg, "$pkg:id/send_btn", "发送", Bounds(880, 2100, 1050, 2240), role = ElementRole.BUTTON, actionable = true),
            ),
            gen = 1L,
        )
        val chatDraft = obs(
            "wx",
            pkg,
            listOf(
                el(pkg, "$pkg:id/title", "爸", Bounds(0, 0, 1080, 120), role = ElementRole.TEXT, actionable = false),
                el(pkg, "$pkg:id/input", null, Bounds(100, 2100, 860, 2240), role = ElementRole.EDIT_TEXT, value = messageBody, focused = true),
                el(pkg, "$pkg:id/send_btn", "发送", Bounds(880, 2100, 1050, 2240), role = ElementRole.BUTTON, actionable = true),
            ),
            gen = 2L,
        )
        val chatSent = obs(
            "wx",
            pkg,
            listOf(
                el(pkg, "$pkg:id/title", "爸", Bounds(0, 0, 1080, 120), role = ElementRole.TEXT, actionable = false),
                el(pkg, "path:100:0.9", messageBody, Bounds(280, 1400, 1020, 1520), role = ElementRole.TEXT, actionable = false),
                el(pkg, "$pkg:id/input", null, Bounds(100, 2100, 860, 2240), role = ElementRole.EDIT_TEXT, value = "", focused = true),
            ),
            gen = 3L,
        )

        var settleCalled = false
        val world = buildWorld("wx", pkg, chatEmpty, authAnswer = AuthResult.SUCCESS) { req, _ ->
            when (req.params) {
                is ActionParams.SetText -> ActionResult(ActionStatus.COMPLETED, "set_text") to chatDraft
                is ActionParams.Tap -> ActionResult(ActionStatus.COMPLETED, "accessibility_click") to chatSent
                else -> ActionResult(ActionStatus.COMPLETED, "ok") to chatSent
            }
        }
        val seenResults = mutableListOf<String>()
        val model = ScriptedModel { turn, messages, _ ->
            seenResults.clear()
            seenResults += messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().map { it.content }
            when (turn) {
                1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_observe", "{}")), StopReason.ToolUse, usage = null)
                2 -> {
                    val snap = lastSnapshotId(messages)
                    ModelReply(
                        listOf(
                            Part.ToolCall(
                                "c2",
                                "phone_type_text",
                                """{"ref":"@e2","snapshotId":"$snap","text":"$messageBody"}""",
                            ),
                        ),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
                3 -> {
                    val snap = lastSnapshotId(messages)
                    val sendRef = aliasFor(messages, "发送")
                    ModelReply(
                        listOf(Part.ToolCall("c3", "phone_tap", """{"ref":"$sendRef","snapshotId":"$snap"}""")),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
                else -> ModelReply(listOf(Part.Text("已向爸发送消息「$messageBody」。")), StopReason.EndTurn, usage = null)
            }
        }

        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-wx",
                goal = "给爸发「$messageBody」",
                app = "微信",
                pkg = pkg,
                mode = "Auto",
                displayId = 2,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                observe = { world.current },
                bindsTo = { it.displayId == 2 },
                clock = { world.now },
                engine = world.engine,
                settleSend = { _, _, after ->
                    settleCalled = true
                    val hasBubble = after?.elements?.any { it.label == messageBody } == true
                    assertTrue("sent bubble must be visible after send", hasBubble)
                    LoopResult.Done("sent", receipt = true)
                },
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { world.now }),
        ).runInline()

        val diag = "prepared=${world.prepared.map { it.first.params }} approvals=${world.approvals.size} " +
            "journal=${world.engine.journalEvents.map { "${it.stage}:${it.detail}" }} results=$seenResults"
        assertTrue("WeChat send must succeed after approval, got ${finished.status} | $diag", finished.status is TaskState.Succeeded)
        assertTrue("WeChat draft typing must reach engine | $diag", world.prepared.any { it.first.params is ActionParams.SetText })
        assertTrue("WeChat send tap must reach engine | $diag", world.prepared.any { it.first.params is ActionParams.Tap })
        assertEquals("send must require exactly 1 owner approval", 1, world.approvals.size)
        assertTrue("approval must be classified as send", world.approvals.single().isSend)
        assertTrue("send settlement must run", settleCalled)
    }

    @Test
    fun pinduoduoOrderLookupIsReadOnlyWithoutApprovals() = runBlocking {
        val pkg = "com.xunmeng.pinduoduo"
        val home = obs(
            "pdd",
            pkg,
            listOf(
                el(pkg, "path:100:0.1", "首页", Bounds(0, 2200, 270, 2360)),
                el(pkg, "path:100:0.5", "个人中心", Bounds(810, 2200, 1080, 2360)),
            ),
            gen = 1L,
        )
        val orders = obs(
            "pdd",
            pkg,
            listOf(
                el(pkg, "path:100:1.1", "我的订单", Bounds(0, 100, 1080, 200), role = ElementRole.TEXT, actionable = false),
                el(pkg, "path:100:1.2", "机械键盘 87键 · 待收货 · ¥169.00", Bounds(40, 300, 1040, 440), role = ElementRole.TEXT, actionable = false),
                el(pkg, "path:100:1.3", "USB-C 编织数据线 · 已签收 · ¥19.90", Bounds(40, 480, 1040, 620), role = ElementRole.TEXT, actionable = false),
            ),
            gen = 2L,
        )
        val world = buildWorld("pdd", pkg, home) { _, _ ->
            ActionResult(ActionStatus.COMPLETED, "accessibility_click") to orders
        }
        val model = ScriptedModel { turn, messages, _ ->
            when (turn) {
                1 -> ModelReply(listOf(Part.ToolCall("p1", "phone_observe", "{}")), StopReason.ToolUse, usage = null)
                2 -> {
                    val snap = lastSnapshotId(messages)
                    val meRef = aliasFor(messages, "个人中心")
                    ModelReply(
                        listOf(Part.ToolCall("p2", "phone_tap", """{"ref":"$meRef","snapshotId":"$snap"}""")),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
                else -> ModelReply(
                    listOf(
                        Part.Text(
                            "| 商品 | 状态 | 价格 |\n|---|---|---|\n| 机械键盘 87键 | 待收货 | ¥169.00 |\n| USB-C 编织数据线 | 已签收 | ¥19.90 |",
                        ),
                    ),
                    StopReason.EndTurn,
                    usage = null,
                )
            }
        }

        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-pdd",
                goal = "打开拼多多查看最近订单",
                app = "拼多多",
                pkg = pkg,
                mode = "Auto",
                displayId = 2,
                approvals = "",
                taskRowId = 2L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                observe = { world.current },
                bindsTo = { it.displayId == 2 },
                clock = { world.now },
                engine = world.engine,
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { world.now }),
        ).runInline()

        assertTrue(finished.status is TaskState.Succeeded)
        assertTrue("read-only tap must reach engine", world.prepared.any { it.first.params is ActionParams.Tap })
        assertTrue("read-only lookup triggers zero approvals", world.approvals.isEmpty())
        assertTrue(finished.answer.orEmpty().contains("机械键盘"))
        assertTrue(finished.answer.orEmpty().contains("待收货"))
    }

    @Test
    fun jdComparisonTapsUnlabeledFakeSearchBarAndOutputsStructuredTable() = runBlocking {
        val pkg = "com.jingdong.app.mall"
        // Unlabeled clickable container (like JD's home fake search bar) -> opens real EditText -> results page.
        val jdHome = obs(
            "jd",
            pkg,
            listOf(
                el(pkg, "path:100:0.1", null, Bounds(80, 120, 960, 220), role = ElementRole.OTHER, actionable = true),
                // One real label, as JD's home has: keeps the tree from being OCR-only while the search bar itself
                // stays unlabeled, so the tap the test exists for is still the unlabeled one.
                el(pkg, "$pkg:id/tab_home", "首页", Bounds(40, 2090, 260, 2190), role = ElementRole.TEXT, actionable = false),
            ),
            gen = 1L,
        )
        val jdSearchPage = obs(
            "jd",
            pkg,
            listOf(
                el(pkg, "$pkg:id/search_input", null, Bounds(80, 120, 860, 220), role = ElementRole.EDIT_TEXT, focused = true, searchField = true),
                el(pkg, "$pkg:id/search_btn", "搜索", Bounds(880, 120, 1020, 220), role = ElementRole.BUTTON, actionable = true),
            ),
            gen = 2L,
        )
        val jdResults = obs(
            "jd",
            pkg,
            listOf(
                el(pkg, "path:100:2.1", "Apple Mac mini M4 16GB+256GB 京东自营 ¥4499", Bounds(40, 300, 1040, 440), role = ElementRole.TEXT, actionable = false),
                el(pkg, "path:100:2.2", "Apple Mac mini M4 24GB+512GB 京东自营 ¥6499", Bounds(40, 460, 1040, 600), role = ElementRole.TEXT, actionable = false),
            ),
            gen = 3L,
        )
        val world = buildWorld("jd", pkg, jdHome) { req, _ ->
            when (req.params) {
                is ActionParams.Tap -> ActionResult(ActionStatus.COMPLETED, "accessibility_click") to
                    if (req.target.label == "搜索") jdResults else jdSearchPage
                is ActionParams.SetText -> ActionResult(ActionStatus.COMPLETED, "set_text") to jdResults
                else -> ActionResult(ActionStatus.COMPLETED, "ok") to jdResults
            }
        }
        val model = ScriptedModel { turn, messages, _ ->
            when (turn) {
                1 -> ModelReply(listOf(Part.ToolCall("j1", "phone_observe", "{}")), StopReason.ToolUse, usage = null)
                2 -> {
                    val snap = lastSnapshotId(messages)
                    ModelReply(
                        listOf(
                            Part.ToolCall(
                                "j2",
                                "phone_type_text",
                                """{"ref":"@e1","snapshotId":"$snap","text":"Mac mini M4"}""",
                            ),
                        ),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
                else -> ModelReply(
                    listOf(
                        Part.Text(
                            "| 型号配置 | 京东自营价格 | 来源 |\n|---|---|---|\n| Mac mini M4 16GB+256GB | ¥4499 | 京东搜索页 |\n| Mac mini M4 24GB+512GB | ¥6499 | 京东搜索页 |\n\n**结论**：日常办公选 16GB+256GB 性价比更高；重度开发建议 24GB+512GB。",
                        ),
                    ),
                    StopReason.EndTurn,
                    usage = null,
                )
            }
        }

        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-jd",
                goal = "在京东查 Mac mini M4 不同配置价格并对比建议",
                app = "京东",
                pkg = pkg,
                mode = "Auto",
                displayId = 2,
                approvals = "",
                taskRowId = 3L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                observe = { world.current },
                bindsTo = { it.displayId == 2 },
                clock = { world.now },
                engine = world.engine,
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { world.now }),
        ).runInline()

        assertTrue("JD flow must succeed, got ${finished.status}", finished.status is TaskState.Succeeded)
        val tapPair = world.prepared.first { it.first.params is ActionParams.Tap }
        assertTrue("unlabeled non-sensitive search box must carry unlabeledTapAllowed=true", tapPair.second.unlabeledTapAllowed)
        assertTrue("fake search bar must automatically transition to SetText on real EditText", world.prepared.any { it.first.params is ActionParams.SetText })
        assertTrue("unlabeled search bar must not require human confirmation", world.approvals.none { it.requiresHumanConfirmation })
        assertTrue(finished.answer.orEmpty().contains("¥4499"))
        assertTrue(finished.answer.orEmpty().contains("结论"))
    }

    @Test
    fun railway12306SingleEntryLaunchesDynamicallyAndSummarizesTrains() = runBlocking {
        val railPkg = "com.MobileTicket"
        val emptyStart = Observation(
            taskId = "rail-init",
            epoch = 1L,
            capturedAt = 10_000L,
            generation = 1L,
            displayId = 2,
            windows = emptyList(),
            elements = emptyList(),
        )
        val railHome = obs(
            "rail-rebound",
            railPkg,
            listOf(
                el(railPkg, "$railPkg:id/from", "上海", Bounds(40, 300, 440, 400)),
                el(railPkg, "$railPkg:id/to", "沈阳", Bounds(640, 300, 1040, 400)),
                el(railPkg, "$railPkg:id/date", "12月2日 周三", Bounds(40, 440, 600, 520)),
                el(railPkg, "$railPkg:id/query_btn", "查询车票", Bounds(80, 620, 1000, 740)),
            ),
            gen = 2L,
        )
        val railResults = obs(
            "rail-rebound",
            railPkg,
            listOf(
                el(
                    railPkg,
                    "path:100:3.1",
                    "G1228 08:25 上海虹桥 -> 18:10 沈阳北 历时9时45分 二等座¥831 一等座¥1395 商务座¥2615",
                    Bounds(20, 260, 1060, 420),
                    role = ElementRole.TEXT,
                    actionable = false,
                ),
                el(
                    railPkg,
                    "path:100:3.2",
                    "G1258 09:40 上海虹桥 -> 19:52 沈阳北 历时10时12分 二等座¥818 一等座¥1372 商务座¥2580",
                    Bounds(20, 450, 1060, 610),
                    role = ElementRole.TEXT,
                    actionable = false,
                ),
            ),
            gen = 3L,
        )
        var currentObs = emptyStart
        val initialWorld = buildWorld("rail-init", "dev.pocketagent.appui.proto", emptyStart) { _, _ ->
            ActionResult(ActionStatus.COMPLETED, "ok") to currentObs
        }
        val reboundWorld = buildWorld("rail-rebound", railPkg, railHome) { _, _ ->
            currentObs = railResults
            ActionResult(ActionStatus.COMPLETED, "accessibility_click") to railResults
        }
        var launchedPkg: String? = null
        var reboundPkg: String? = null

        val model = ScriptedModel { turn, messages, _ ->
            when (turn) {
                1 -> ModelReply(
                    listOf(Part.ToolCall("r1", "phone_launch_app", """{"package":"$railPkg"}""")),
                    StopReason.ToolUse,
                    usage = null,
                )
                2 -> {
                    val snap = lastSnapshotId(messages)
                    val queryRef = aliasFor(messages, "查询车票")
                    ModelReply(
                        listOf(Part.ToolCall("r2", "phone_tap", """{"ref":"$queryRef","snapshotId":"$snap"}""")),
                        StopReason.ToolUse,
                        usage = null,
                    )
                }
                else -> ModelReply(
                    listOf(
                        Part.Text(
                            "| 车次 | 出发-到达 | 历时 | 二等座 | 一等座 | 商务座 |\n|---|---|---|---|---|---|\n| G1228 | 08:25 上海虹桥 - 18:10 沈阳北 | 9时45分 | ¥831 | ¥1395 | ¥2615 |\n| G1258 | 09:40 上海虹桥 - 19:52 沈阳北 | 10时12分 | ¥818 | ¥1372 | ¥2580 |",
                        ),
                    ),
                    StopReason.EndTurn,
                    usage = null,
                )
            }
        }

        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-12306",
                goal = "查询明天上海到沈阳的高铁车次和票价",
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = 2,
                approvals = "",
                taskRowId = 4L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                observe = { currentObs },
                bindsTo = { it.displayId == 2 },
                clock = { initialWorld.now },
                engine = initialWorld.engine,
                installedApps = listOf(railPkg to "铁路12306"),
                openApp = { pkg, _ ->
                    launchedPkg = pkg
                    currentObs = railHome
                    reboundWorld.current = railHome
                    true
                },
                rebuildEngineFor = { pkg ->
                    reboundPkg = pkg
                    reboundWorld.engine
                },
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { initialWorld.now }),
        ).runInline()

        assertTrue("12306 lookup must succeed, got ${finished.status}", finished.status is TaskState.Succeeded)
        assertEquals(railPkg, launchedPkg)
        assertEquals(railPkg, reboundPkg)
        assertTrue("12306 query tap must reach rebound engine", reboundWorld.prepared.any { it.first.params is ActionParams.Tap })
        assertFalse("read-only 12306 query needs zero approvals", reboundWorld.approvals.isNotEmpty())
        assertTrue(finished.answer.orEmpty().contains("G1228"))
        assertTrue(finished.answer.orEmpty().contains("¥831"))
        assertTrue(finished.answer.orEmpty().contains("9时45分"))
    }
}
