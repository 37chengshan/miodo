package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.SpeedFlags
import com.wangzan101.mika.core.agent.TokenEstimate
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Core speed & token budget (<8k) regression tests for MikaRun and StructuredSummaryPrompt. */
class CoreSpeedOptimizationTest {

    @Test
    fun structuredSummaryPromptGatesHeavySectionsByGoalInCompactMode() {
        val full = StructuredSummaryPrompt.forRun(hasWebSearch = true)
        val chatCompact = StructuredSummaryPrompt.forRun(
            hasWebSearch = true,
            goal = "打开微聊给爸发一条消息：明天晚上回家吃饭",
            compact = true,
        )
        assertTrue("chat task compact prompt must be <25% of full", chatCompact.length < full.length * 0.25)
        assertFalse("chat task must not inject 4-section table template", "### 对比一览" in chatCompact)
        assertFalse("chat task must not inject slider scale rules", "1-based" in chatCompact)

        val fontCompact = StructuredSummaryPrompt.forRun(
            hasWebSearch = true,
            goal = "查看手机设置里的字体大小现在是第几档，不要修改",
            compact = true,
        )
        assertTrue("font task must include 1-based slider rules", "1-based" in fontCompact && "第 1 档" in fontCompact)
        assertFalse("font task must not inject price comparison table", "### 对比一览" in fontCompact)

        val compareCompact = StructuredSummaryPrompt.forRun(
            hasWebSearch = true,
            goal = "帮我网上查一下 Mac mini M4 和 M2 的 Geekbench 6 跑分做个对比",
            compact = true,
        )
        assertTrue("compare task must include table guidance", "### 对比一览" in compareCompact)
        assertTrue("compare task must include concise web search rule", "1–2 次" in compareCompact)
    }

    @Test
    fun selectCompactInstalledAppsCapsLargeListsAndPreservesTargetAndMentioned() {
        val apps = (1..120).map { "com.vendor.app$it" to "应用 $it" } +
            listOf("dev.pocketagent.benchchat" to "微聊", "com.android.settings" to "设置")
        val picked = MikaRun.selectCompactInstalledApps(
            all = apps,
            goal = "打开微聊给爸发消息",
            targetPkg = "",
        )
        assertTrue("capped to <=40 apps, got ${picked.size}", picked.size <= 40)
        assertTrue("mentioned app 微聊 must be kept", picked.any { it.first == "dev.pocketagent.benchchat" })
        assertTrue("core Settings app must be kept", picked.any { it.first == "com.android.settings" })
    }

    @Test
    fun compactContextKeepsExpandedPhoneTurnWellUnder8kTokensAndHidesNoisyTools() = runBlocking {
        val pkg = "dev.pocketagent.benchchat"
        val display = 2
        val elements = (1..24).map { i ->
            Element(
                ref = "$pkg:id/row_$i",
                role = ElementRole.BUTTON,
                label = "会话条目 $i",
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(20, 100 + i * 80, 1000, 170 + i * 80),
                actionable = true,
                displayId = display,
            )
        }
        val obs = Observation(
            taskId = "speed-opt",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = display,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
            elements = elements,
        )
        val world = MikaCardLedgerTest().world().apply { current = obs }

        var step = 0
        var expandedSystem = ""
        var expandedTools = emptyList<ToolSpec>()
        var expandedMessages = emptyList<Message>()
        val model = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                step++
                expandedSystem = system
                expandedTools = tools
                expandedMessages = messages
                return when (step) {
                    1 -> ModelReply(listOf(Part.ToolCall("c1", "phone_launch_app", """{"package":"$pkg"}""")), StopReason.ToolUse, null)
                    2 -> ModelReply(listOf(Part.ToolCall("c2", "phone_observe", "{}")), StopReason.ToolUse, null)
                    else -> ModelReply(listOf(Part.Text("已查看完成。")), StopReason.EndTurn, null)
                }
            }
        }
        val installed = (1..80).map { "com.vendor.extra$it" to "测试应用 $it" } +
            listOf(pkg to "微聊", "com.android.settings" to "设置")

        val run = MikaRun(
            options = MikaRun.Options(
                runId = "run-compact-budget",
                goal = "打开微聊查看张明的消息",
                app = "微聊",
                pkg = "",
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, deepLinks = true, compactContext = true),
                engine = world.engine,
                observe = { world.current!! },
                bindsTo = { true },
                launchApp = { _, _ -> true },
                installedApps = installed,
                maxSteps = 5,
            ),
            ledger = TaskRunLedger(),
        )
        run.runInline()

        val toolNames = expandedTools.map { it.name }.toSet()
        assertFalse("compact mode must defer skill_read on non-skill task", "skill_read" in toolNames)
        assertFalse("compact mode must hide wait to avoid idle step-1 stalls", "wait" in toolNames)
        assertFalse("compact mode must defer phone_query until requested", "phone_query" in toolNames)
        assertFalse("compact mode must defer phone_extract until requested", "phone_extract" in toolNames)
        assertFalse("compact mode must defer phone_set_alarm on chat task", "phone_set_alarm" in toolNames)
        assertTrue("compact mode exposes load_tool_guide for on-demand loading", "load_tool_guide" in toolNames)
        assertTrue("compact mode system prompt includes on-demand guide index", "guide:summary_table" in expandedSystem)
        assertTrue("compact mode keeps core phone_tap", "phone_tap" in toolNames)
        assertTrue("compact mode keeps core phone_type_text", "phone_type_text" in toolNames)
        assertTrue("direct target hint names resolved package", "Direct launch hint: Target app is 微聊 ($pkg)" in expandedSystem)

        val estSystem = TokenEstimate.of(expandedSystem)
        val estTools = expandedTools.sumOf { TokenEstimate.of(it.name + it.description + it.parametersJsonSchema) }
        val estMsgs = TokenEstimate.of(expandedMessages)
        val totalEst = estSystem + estTools + estMsgs
        assertTrue(
            "total estimated tokens ($totalEst = sys:$estSystem + tools:$estTools + msgs:$estMsgs) must stay under 8000",
            totalEst < 8_000,
        )
    }

    @Test
    fun alarmTaskKeepsAlarmToolAndAddsShortcutHint() = runBlocking {
        val display = 2
        val obs = Observation(
            taskId = "alarm-opt",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = display,
            windows = emptyList(),
            elements = emptyList(),
        )
        val world = MikaCardLedgerTest().world().apply { current = obs }
        var seenSystem = ""
        var seenTools = emptySet<String>()
        val model = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                seenSystem = system
                seenTools = tools.map { it.name }.toSet()
                return ModelReply(listOf(Part.Text("已定好闹钟。")), StopReason.EndTurn, null)
            }
        }
        val run = MikaRun(
            options = MikaRun.Options(
                runId = "run-alarm-shortcut",
                goal = "帮我定一个明天早上 8 点 30 分的闹钟，备注开会",
                app = "",
                pkg = "",
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, deepLinks = true, compactContext = true),
                engine = world.engine,
                observe = { world.current!! },
                bindsTo = { true },
                readNextAlarm = { null },
                maxSteps = 3,
            ),
            ledger = TaskRunLedger(),
        )
        run.runInline()
        assertTrue("alarm task must offer phone_set_alarm: $seenTools", "phone_set_alarm" in seenTools)
        assertTrue("alarm task must include shortcut hint", "Alarm shortcut" in seenSystem)
    }

    @Test
    fun preLaunchedTargetExposesPhoneToolsOnTheFirstTurn() = runBlocking {
        // Speed-review P0-1: on a phone the host launches the target app before MikaRun and the prompt says
        // "start by inspecting the current screen (phone_observe)". Compact mode used to fold the phone group, so
        // that tool (and the phone safety guide) was missing on the very first turn.
        val pkg = "com.tencent.mm"
        val display = 2
        val obs = Observation(
            taskId = "prelaunch-phone",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 1L,
            displayId = display,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
            elements = emptyList(),
        )
        val world = MikaCardLedgerTest().world().apply { current = obs }
        var firstTools = emptySet<String>()
        var firstSystem = ""
        var first = true
        val model = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                if (first) {
                    first = false
                    firstTools = tools.map { it.name }.toSet()
                    firstSystem = system
                }
                return ModelReply(listOf(Part.Text("done")), StopReason.EndTurn, null)
            }
        }
        val run = MikaRun(
            options = MikaRun.Options(
                runId = "run-prelaunch-phone",
                goal = "给爸发一条消息：明天晚上回家吃饭",
                app = "微信",
                pkg = pkg,
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = MIKA_CAPABILITIES,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, deepLinks = true, compactContext = true),
                engine = world.engine,
                observe = { world.current!! },
                bindsTo = { true },
                launchApp = { _, _ -> true },
                installedApps = listOf(pkg to "微信"),
                maxSteps = 3,
            ),
            ledger = TaskRunLedger(),
        )
        run.runInline()

        for (tool in listOf("phone_observe", "phone_tap", "phone_type_text", "phone_scroll")) {
            assertTrue("pre-launched target must expose $tool on turn one: $firstTools", tool in firstTools)
        }
        assertTrue("the phone safety guide must be in the first system prompt", "Read-only tasks" in firstSystem)
        assertTrue("uncertain send no-resend safety rule must be in the first system prompt", "NEVER resend" in firstSystem)
        assertTrue("handover safety section must be in the first system prompt", "## Handover & Confirmation" in firstSystem)
        assertTrue("and the payment-only confirmation rule", "host's approval card is the only confirmation" in firstSystem)
        assertFalse("compact handover must not trigger request_confirmation on generic external submission", "irreversible external submission" in firstSystem)

        // Non-compact real-device path (`pkg` non-empty, `compactContext = false`) also pre-expands phone on turn 1,
        // while `initialLaunchFailed = true` keeps phone folded until `phone_launch_app` runs.
        var nonCompactFirstTools = emptySet<String>()
        var nonCompactFirstSystem = ""
        val nonCompactModel = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities: Capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                if (nonCompactFirstTools.isEmpty()) {
                    nonCompactFirstTools = tools.map { it.name }.toSet()
                    nonCompactFirstSystem = system
                }
                return ModelReply(listOf(Part.Text("done")), StopReason.EndTurn, null)
            }
        }
        MikaRun(
            options = MikaRun.Options(
                runId = "run-prelaunch-noncompact",
                goal = "给爸发一条消息：明天晚上回家吃饭",
                app = "微信",
                pkg = pkg,
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 2L,
                model = nonCompactModel,
                capabilities = MIKA_CAPABILITIES,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, deepLinks = true, compactContext = false),
                engine = world.engine,
                observe = { world.current!! },
                bindsTo = { true },
                launchApp = { _, _ -> true },
                installedApps = listOf(pkg to "微信"),
                maxSteps = 2,
            ),
            ledger = TaskRunLedger(),
        ).runInline()
        for (tool in listOf("phone_observe", "phone_tap", "phone_type_text", "phone_scroll")) {
            assertTrue("non-compact pre-launched target must also expose $tool on turn one", tool in nonCompactFirstTools)
        }
        assertTrue("non-compact turn 1 includes Phone section and Handing over section", "## Phone" in nonCompactFirstSystem && "Handing over to the user" in nonCompactFirstSystem)

        var failedLaunchFirstTools = emptySet<String>()
        val failedLaunchModel = object : ChatModel {
            override val name: String = "deepseek-v4.1-flash-eco"
            override val capabilities = MIKA_CAPABILITIES
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                if (failedLaunchFirstTools.isEmpty()) failedLaunchFirstTools = tools.map { it.name }.toSet()
                return ModelReply(listOf(Part.Text("done")), StopReason.EndTurn, null)
            }
        }
        MikaRun(
            options = MikaRun.Options(
                runId = "run-prelaunch-failed",
                goal = "给爸发一条消息：明天晚上回家吃饭",
                app = "微信",
                pkg = pkg,
                initialLaunchFailed = true,
                mode = "Auto",
                displayId = display,
                approvals = "",
                taskRowId = 3L,
                model = failedLaunchModel,
                capabilities = MIKA_CAPABILITIES,
                flags = SpeedFlags(inlineScreen = true, adaptiveVision = true, tablesAtBirth = true, deepLinks = true, compactContext = true),
                engine = world.engine,
                observe = { world.current!! },
                bindsTo = { true },
                launchApp = { _, _ -> false },
                installedApps = listOf(pkg to "微信"),
                maxSteps = 2,
            ),
            ledger = TaskRunLedger(),
        ).runInline()
        assertFalse("when initialLaunchFailed=true, phone_tap stays folded until phone_launch_app", "phone_tap" in failedLaunchFirstTools)
        assertTrue("phone_launch_app remains available to retry launch", "phone_launch_app" in failedLaunchFirstTools)
    }
}
