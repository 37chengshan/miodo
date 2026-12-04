package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.FailKind
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.agent.mikaEndingOf
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionParams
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
import dev.pocketagent.sysintent.SystemIntent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * End-to-end JVM regression tests for t4 findings:
 * 1. Missing target app endings (WeChat / PDD / JD) always unify to Failed + clear Chinese reason,
 *    even if the model replies with plain text instead of calling `end_not_done`.
 * 2. Repeated target app launch failures or startup crashes (e.g. 12306 crashing on emulator) halt
 *    within 2-3 attempts via [MikaHostEnding.AppLaunchFailed] instead of looping 35 steps.
 * 3. `end_not_done` Chinese reason flows intact into [TaskRunLedger] (`TaskRunProjection.reason`) and
 *    [LoopOutcome.modelGaveUpReason] (`Row.Task.reason`).
 */
class T4EndingAndLaunchGuardTest {

    @Test
    fun standaloneRotationReadPublishesTheAnswerWithoutScreenOrModelCalls() = runBlocking {
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_192, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                error("the system read should finish before the model runs")
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        var reads = 0
        val run = MikaRun(
            MikaRun.Options(
                runId = "t3-system-read",
                goal = "查看旋转\nApp: 设置\n- 查看设置\nOwner: 看看系统设置里的自动旋转屏幕现在是开还是关，只查看不要改",
                ownerInstruction = "看看系统设置里的自动旋转屏幕现在是开还是关，只查看不要改",
                app = "设置",
                pkg = "com.android.settings",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = model.capabilities,
                observe = { error("rotation status is independent of the Settings screen") },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("com.android.settings") { error("no input is needed") },
                plan = listOf("查看自动旋转"),
                readAutoRotate = { reads++; "屏幕自动旋转已关闭。" },
            ),
            ledger,
        ).runInline()
        assertTrue(run.status is TaskState.Succeeded)
        assertEquals("屏幕自动旋转已关闭。", run.answer)
        assertEquals(1, reads)
        assertTrue(run.actions.isEmpty())
    }

    @Test
    fun tomorrowAlarmBefore0830FinishesBeforeModelOrScreenAccess() = runBlocking {
        val requests = mutableListOf<ActionRequest>()
        val result = runDatedAlarm(20, requests) { error("no alarm should be read or written") }
        assertTrue(result.status is TaskState.Failed)
        assertEquals("alarm_date_requires_ui", result.hostDetail)
        assertTrue(result.reason.orEmpty().contains("2026-12-04 08:30"))
        assertTrue(result.reason.orEmpty().contains("I did not create the alarm"))
        assertTrue(result.reason.orEmpty().contains("after 08:30 today"))
        assertTrue(requests.isEmpty())
        assertTrue(result.actions.isEmpty())
    }

    @Test
    fun tomorrowAlarmAfter0830DispatchesOnlyTheDatedOneShotAndChecksTheTimestamp() = runBlocking {
        val tomorrow = LocalDate.of(2026, 12, 4).atTime(8, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        for (displayId in listOf(0, 7)) {
            val requests = mutableListOf<ActionRequest>()
            var reads = 0
            val result = runDatedAlarm(31, requests, displayId = displayId) { if (++reads == 1) null else tomorrow }
            val request = requests.single()
            assertEquals(
                SystemIntent.SetAlarm(hour = 8, minute = 30, label = "开会", targetDate = "2026-12-04"),
                (request.params as ActionParams.System).intent,
            )
            assertEquals(displayId, request.target.displayId)
            assertTrue(result.status is TaskState.Succeeded)
            assertTrue(result.answer.orEmpty().contains("2026-12-04 08:30"))
            assertEquals(2, reads)
        }
    }

    @Test
    fun alarmReadbackOnTodayCannotConfirmTomorrowAndDoesNotTriggerARetry() = runBlocking {
        val requests = mutableListOf<ActionRequest>()
        val today = LocalDate.of(2026, 12, 3).atTime(8, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        var reads = 0
        val result = runDatedAlarm(31, requests) { if (++reads == 1) null else today }
        assertEquals(ALARM_READBACK_UNCONFIRMED, result.hostDetail)
        assertTrue((result.status as TaskState.Succeeded).doubtful)
        assertTrue(result.answer.orEmpty().contains("sent the alarm request"))
        assertTrue(result.answer.orEmpty().contains("check Clock before setting it again"))
        val outcome = dev.pocketagent.agent.mikaEndingOf(result) as dev.pocketagent.agent.display.LoopResult.Done
        assertTrue(outcome.verificationPending)
        assertTrue(reads in 2..6)
        assertEquals(1, requests.size)
    }

    private suspend fun runDatedAlarm(
        minute: Int, requests: MutableList<ActionRequest>, displayId: Int = 0, readNextAlarm: () -> Long?,
    ): MikaRun.Finished {
        val midnight = LocalDate.of(2026, 12, 3)
        val now = midnight.atTime(8, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val pkg = "com.android.deskclock"
        val goal = "帮我定一个明天早上 8 点 30 分的闹钟，备注开会"
        val obs = launcherScreen().copy(
            displayId = displayId,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 20, displayId = displayId)),
            elements = emptyList(),
        )
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_192, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                error("the dated alarm must finish before a model call")
        }
        return MikaRun(
            MikaRun.Options(
                runId = "t4-reg", goal = "Alarm task\nOwner: $goal", ownerInstruction = goal,
                app = "", pkg = "", mode = if (displayId == 0) "Foreground" else "Auto",
                displayId = displayId, approvals = "", taskRowId = 1L,
                model = model, capabilities = model.capabilities,
                observe = { check(minute > 30); obs }, bindsTo = { true }, clock = { now },
                engine = buildEngine(pkg, onPrepare = { requests += it }) { check(minute > 30); obs },
                readNextAlarm = readNextAlarm,
            ),
            TaskRunLedger(clock = { now }),
        ).runInline()
    }

    private fun buildEngine(
        targetPkg: String, onPrepare: (ActionRequest) -> Unit = {}, obs: () -> Observation,
    ): ApprovalEngine = ApprovalEngine(
        config = EngineConfig(
            taskId = "t4-reg",
            recipientRef = "$targetPkg:id/title",
            ownPackage = "dev.pocketagent.appui.proto",
            targetPackage = targetPkg.ifBlank { "dev.pocketagent.appui.proto" },
            epoch = 1L,
            displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-t4", "lease-t4") },
        ),
        observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation = obs()
        },
        inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                onPrepare(request)
                return InputPreparationResult.Ready(object : InputPreparation {
                    override val description: String = request.actionId
                })
            }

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
            override fun now(): Long = 5_000L
        },
        store = InMemoryJournalStore(),
    )

    private fun launcherScreen(gen: Long = 1L): Observation = Observation(
        taskId = "t4-reg",
        epoch = 1L,
        capturedAt = 5_000L,
        generation = gen,
        displayId = 14,
        windows = listOf(Window("com.google.android.apps.nexuslauncher", WindowType.APPLICATION, windowId = 20, displayId = 14)),
        elements = listOf(
            Element(
                ref = "path:20:0",
                role = ElementRole.BUTTON,
                label = "铁路12306",
                pkg = "com.google.android.apps.nexuslauncher",
                windowId = 20,
                bounds = Bounds(100, 300, 300, 500),
                actionable = true,
                displayId = 14,
            ),
        ),
    )

    private fun ticketScreen(gen: Long = 2L): Observation = Observation(
        taskId = "t4-reg",
        epoch = 1L,
        capturedAt = 6_000L,
        generation = gen,
        displayId = 14,
        windows = listOf(Window("com.MobileTicket", WindowType.APPLICATION, windowId = 21, displayId = 14)),
        elements = listOf(
            Element(
                ref = "com.MobileTicket:id/search",
                role = ElementRole.BUTTON,
                label = "查询车票",
                pkg = "com.MobileTicket",
                windowId = 21,
                bounds = Bounds(100, 600, 980, 720),
                actionable = true,
                displayId = 14,
            ),
        ),
    )

    @Test
    fun missingPddPlainTextReplyUnifiesToFailedWithChineseReasonMatchingWeChatEndNotDone() = runBlocking {
        val installed = listOf(
            "com.android.settings" to "Settings",
            "com.MobileTicket" to "铁路12306",
        )
        val pddReason = "这台手机上并没有安装拼多多这个 App，因此我无法查看订单。"
        var launchToolResult = ""
        var capturedSystem = ""
        val pddModel = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                if (turn == 1) {
                    capturedSystem = system
                    return ModelReply(
                        parts = listOf(Part.ToolCall("c1", "phone_launch_app", """{"package":"com.xunmeng.pinduoduo"}""")),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                }
                launchToolResult = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().last().content
                // Reproduces t4-pdd-v2: model forgets to call end_not_done and answers in plain text.
                return ModelReply(
                    parts = listOf(Part.Text(pddReason)),
                    stopReason = StopReason.EndTurn,
                    usage = null,
                )
            }
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        val obs = launcherScreen()
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-pdd-missing",
                goal = "打开拼多多，查看我最近的订单",
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 1L,
                model = pddModel,
                capabilities = pddModel.capabilities,
                observe = { obs },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("") { obs },
                installedApps = installed,
                launchApp = { _, _ -> false },
            ),
            ledger,
        ).runInline()

        assertTrue("basePrompt must flag missing PDD upfront", capturedSystem.contains("Missing target app note"))
        assertTrue("launch failure for uninstalled app must report app_not_installed: $launchToolResult", launchToolResult.contains("app_not_installed"))
        assertTrue("PDD missing app must end as Failed, not Succeeded: ${finished.status}", finished.status is TaskState.Failed)
        val failed = finished.status as TaskState.Failed
        assertEquals(FailKind.GaveUp, failed.kind)
        assertEquals(pddReason, failed.reason)

        val projected = ledger.state.value[1L]!!
        assertEquals(RunResult.Failed, projected.result)
        assertEquals(pddReason, projected.reason)

        val handback = mikaEndingOf(finished) as LoopResult.HandedBack
        assertEquals(LoopHandback.LOOP_GAVE_UP, handback.reason)
        assertEquals(pddReason, LoopOutcome.modelGaveUpReason(handback))
    }

    @Test
    fun successfulAppThenMissingAppAndPlainTextStillEndsFailed() = runBlocking {
        val settingsPkg = "com.android.settings"
        val pddPkg = "com.xunmeng.pinduoduo"
        val answer = "已打开设置，但这台手机未安装拼多多，无法查看订单。"
        val finished = runCrossAppLaunches(
            goal = "打开设置，再打开拼多多查看订单",
            packages = listOf(settingsPkg, pddPkg),
            answer = answer,
            expectedLaunchResults = listOf(true, false),
        )
        assertEquals(TaskState.Failed(answer, FailKind.GaveUp), finished.first.status)
        assertEquals(RunResult.Failed, finished.second.result)
        assertEquals(answer, finished.second.reason)
    }

    @Test
    fun retryingTheSamePackageOnlyClearsItsOwnMissingLaunch() = runBlocking {
        val settingsPkg = "com.android.settings"
        val pddPkg = "com.xunmeng.pinduoduo"
        val jdPkg = "com.jingdong.app.mall"
        val answer = "已打开设置和京东，但这台手机未安装拼多多。"
        val (finished, card) = runCrossAppLaunches(
            goal = "打开设置、拼多多和京东",
            packages = listOf(settingsPkg, pddPkg, jdPkg, jdPkg),
            answer = answer,
            expectedLaunchResults = listOf(true, false, false, true),
            installedOnRetry = jdPkg,
        )
        assertEquals(TaskState.Failed(answer, FailKind.GaveUp), finished.status)
        assertEquals(RunResult.Failed, card.result)
    }

    private suspend fun runCrossAppLaunches(
        goal: String,
        packages: List<String>,
        answer: String,
        expectedLaunchResults: List<Boolean>,
        installedOnRetry: String? = null,
    ): Pair<MikaRun.Finished, dev.pocketagent.agent.runui.TaskRunCard> {
        val settingsPkg = "com.android.settings"
        var screen = launcherScreen()
        var turn = 0
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                if (turn in 1..packages.size) {
                    val previous = packages[turn - 1]
                    val result = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().last()
                    assertEquals("call$turn", result.callId)
                    if (expectedLaunchResults[turn - 1]) {
                        assertTrue("Expected successful launch of $previous: ${result.content}", !result.isError)
                    } else {
                        assertTrue("Expected missing launch of $previous: ${result.content}", result.content.contains("app_not_installed"))
                    }
                }
                val pkg = packages.getOrNull(turn++)
                return if (pkg == null) ModelReply(listOf(Part.Text(answer)), StopReason.EndTurn, null)
                else ModelReply(
                    listOf(Part.ToolCall("call$turn", "phone_launch_app", """{"package":"$pkg"}""")),
                    StopReason.ToolUse,
                    null,
                )
            }
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        val installed = listOf(settingsPkg to "设置")
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-cross-app-missing",
                goal = goal,
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 6L,
                model = model,
                capabilities = model.capabilities,
                observe = { screen },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("") { screen },
                installedApps = installed,
                listApps = {
                    if (installedOnRetry != null && turn >= packages.size) {
                        installed + (installedOnRetry to "京东")
                    } else installed
                },
                launchApp = { pkg, _ ->
                    val layout = ticketScreen(screen.generation + 1)
                    screen = layout.copy(
                        windows = layout.windows.map { it.copy(pkg = pkg) },
                        elements = layout.elements.map { it.copy(pkg = pkg, ref = "$pkg:id/title") },
                    )
                    true
                },
            ),
            ledger,
        ).runInline()
        assertTrue("Expected all scripted launches to produce a result", turn > packages.size)
        return finished to requireNotNull(ledger.card(6L))
    }

    @Test
    fun endNotDoneChineseReasonPropagatesToProjectionAndLoopOutcome() = runBlocking {
        val wechatReason = "无法打开微信：这台手机未安装微信（com.tencent.mm），未发送任何消息。"
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
                ModelReply(
                    parts = listOf(
                        Part.ToolCall(
                            "c1",
                            "end_not_done",
                            """{"message":"$wechatReason","subtype":"interaction_failed","recoverable":false}""",
                        ),
                    ),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                )
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        val obs = launcherScreen()
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-wx-missing",
                goal = "打开微信，给爸发消息",
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 2L,
                model = model,
                capabilities = model.capabilities,
                observe = { obs },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("") { obs },
                installedApps = listOf("com.android.settings" to "Settings"),
            ),
            ledger,
        ).runInline()

        assertTrue(finished.status is TaskState.Failed)
        val projected = ledger.state.value[2L]!!
        assertEquals(RunResult.Failed, projected.result)
        assertEquals(wechatReason, projected.reason)

        val handback = mikaEndingOf(finished) as LoopResult.HandedBack
        assertEquals(wechatReason, LoopOutcome.modelGaveUpReason(handback))
    }

    @Test
    fun repeated12306LaunchFailuresHaltAfterTwoLoopRetriesWhenUpfrontLaunchCrashed() = runBlocking {
        var launchCalls = 0
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            var turns = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turns++
                // Even if the model keeps trying to launch 12306 endlessly, host guard must stop it fast.
                return ModelReply(
                    parts = listOf(Part.ToolCall("c$turns", "phone_launch_app", """{"package":"com.MobileTicket"}""")),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                )
            }
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        val obs = launcherScreen()
        val hostReason = "铁路12306 多次启动失败或反复闪退，无法打开，任务已停止"
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-12306-crash",
                goal = "打开12306查询明天上海到沈阳的高铁",
                app = "铁路12306",
                pkg = "com.MobileTicket",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 3L,
                model = model,
                capabilities = model.capabilities,
                observe = { obs },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("com.MobileTicket") { obs },
                installedApps = listOf("com.MobileTicket" to "铁路12306"),
                initialLaunchFailed = true,
                launchApp = { _, _ ->
                    launchCalls++
                    false
                },
                hostEndingText = { ending ->
                    if (ending == MikaHostEnding.AppLaunchFailed) hostReason else null
                },
            ),
            ledger,
        ).runInline()

        assertEquals("upfront failure #1 + 2 in-loop failures must halt immediately", 2, launchCalls)
        assertEquals("must halt within 2 turns instead of 35", 2, model.turns)
        assertEquals(MikaHostEnding.AppLaunchFailed, finished.hostEnding)
        val handback = mikaEndingOf(finished) as LoopResult.HandedBack
        assertEquals(LoopHandback.APP_LAUNCH_FAILED, handback.reason)
        assertEquals(hostReason, ledger.state.value[3L]?.reason)
    }

    @Test
    fun repeatedLauncherDetourAfterStartupCrashAlsoHaltsPromptly() = runBlocking {
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            var turns = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turns++
                // Model keeps observing the launcher screen after 12306 crashed on upfront launch.
                return ModelReply(
                    parts = listOf(Part.ToolCall("obs$turns", "phone_observe", "{}")),
                    stopReason = StopReason.ToolUse,
                    usage = null,
                )
            }
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        var gen = 1L
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-12306-launcher-spin",
                goal = "打开12306查车次",
                app = "铁路12306",
                pkg = "com.MobileTicket",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 4L,
                model = model,
                capabilities = model.capabilities,
                observe = { launcherScreen(gen++) },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("com.MobileTicket") { launcherScreen(gen) },
                installedApps = listOf("com.MobileTicket" to "铁路12306"),
                initialLaunchFailed = true,
            ),
            ledger,
        ).runInline()

        assertEquals(MikaHostEnding.AppLaunchFailed, finished.hostEnding)
        assertTrue("must halt within 4 off-target snapshots, took ${model.turns}", model.turns <= 4)
    }

    @Test
    fun transientSingleLaunchFailureThatRecoversOnRetryCompletesNormally() = runBlocking {
        var currentObs = launcherScreen(1L)
        var attempts = 0
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            var turns = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turns++
                return when (turns) {
                    1 -> ModelReply(
                        parts = listOf(Part.ToolCall("c1", "phone_launch_app", """{"package":"com.MobileTicket"}""")),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                    2 -> ModelReply(
                        parts = listOf(Part.ToolCall("c2", "phone_launch_app", """{"package":"com.MobileTicket"}""")),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                    else -> ModelReply(
                        parts = listOf(Part.Text("已打开12306并查到车次。")),
                        stopReason = StopReason.EndTurn,
                        usage = null,
                    )
                }
            }
        }
        val ledger = TaskRunLedger(clock = { 5_000L })
        val finished = MikaRun(
            MikaRun.Options(
                runId = "run-12306-recover",
                goal = "打开12306查车次",
                app = "铁路12306",
                pkg = "com.MobileTicket",
                mode = "Auto",
                displayId = 14,
                approvals = "",
                taskRowId = 5L,
                model = model,
                capabilities = model.capabilities,
                observe = { currentObs },
                bindsTo = { true },
                clock = { 5_000L },
                engine = buildEngine("com.MobileTicket") { currentObs },
                installedApps = listOf("com.MobileTicket" to "铁路12306"),
                launchApp = { _, _ ->
                    attempts++
                    if (attempts >= 2) {
                        currentObs = ticketScreen(2L)
                        true
                    } else {
                        false
                    }
                },
            ),
            ledger,
        ).runInline()

        assertTrue("recovered launch should succeed: ${finished.status}", finished.status is TaskState.Succeeded)
        assertEquals(2, attempts)
    }
}
