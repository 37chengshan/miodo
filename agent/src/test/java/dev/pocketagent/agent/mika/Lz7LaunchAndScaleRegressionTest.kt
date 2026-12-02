package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ScreenJson
import com.wangzan101.mika.core.uistate.ScreenText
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
 * Regression tests for lz7 findings:
 * 1. Slider/SeekBar stateDescription (including 1-based RangeInfo) flows through GateScreenPort into
 *    ScreenJson/ScreenText without polluting EditText drafts.
 * 2. StructuredSummaryPrompt enforces 1-based counting consistency (leftmost = step 1, right of leftmost = step 2).
 * 3. MikaRun basePrompt instructs direct phone_launch_app using the pre-injected full app list instead of
 *    burning round-trips on phone_list_apps, and Settings Font Size finishes cleanly without detours.
 */
class Lz7LaunchAndScaleRegressionTest {

    private fun buildEngine(obs: () -> Observation): ApprovalEngine = ApprovalEngine(
        config = EngineConfig(
            taskId = "lz7-reg",
            recipientRef = "com.android.settings:id/title",
            ownPackage = "dev.pocketagent.appui.proto",
            targetPackage = "com.android.settings",
            epoch = 1L,
            displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-lz7", "lease-lz7") },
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
            override fun now(): Long = 2_000L
        },
        store = InMemoryJournalStore(),
    )

    @Test
    fun gateScreenPortExposesSliderStateDescriptionAndKeepsEditTextClean() = runBlocking {
        val obs = Observation(
            taskId = "lz7-reg",
            epoch = 1L,
            capturedAt = 2_000L,
            generation = 1L,
            displayId = 2,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 10, displayId = 2)),
            elements = listOf(
                Element(
                    ref = "com.android.settings:id/font_size_seekbar",
                    role = ElementRole.OTHER,
                    label = "Font size",
                    stateDescription = "Default (2/7, 1-based)",
                    pkg = "com.android.settings",
                    windowId = 10,
                    bounds = Bounds(80, 700, 1000, 820),
                    actionable = false,
                    displayId = 2,
                ),
                Element(
                    ref = "com.android.settings:id/display_size_seekbar",
                    role = ElementRole.OTHER,
                    label = null,
                    stateDescription = "level 2/5 (1-based)",
                    pkg = "com.android.settings",
                    windowId = 10,
                    bounds = Bounds(80, 950, 1000, 1070),
                    actionable = false,
                    displayId = 2,
                ),
                Element(
                    ref = "com.android.settings:id/search_input",
                    role = ElementRole.EDIT_TEXT,
                    label = "Search",
                    value = "Display",
                    stateDescription = "editing",
                    pkg = "com.android.settings",
                    windowId = 10,
                    bounds = Bounds(80, 120, 1000, 220),
                    actionable = true,
                    displayId = 2,
                ),
            ),
        )
        val port = GateScreenPort(
            engine = buildEngine { obs },
            displayId = 2,
            packageName = "com.android.settings",
            runId = "lz7-reg",
            clock = { 2_000L },
            observe = { obs },
            latestStamp = { null },
        )

        val snap = port.snapshot()
        val names = snap.elements.map { it.name }
        assertTrue("slider label + state must be visible: $names", "Font size [Default (2/7, 1-based)]" in names)
        assertTrue("unlabeled slider must surface state: $names", "level 2/5 (1-based)" in names)
        assertTrue("EditText name must stay clean without stateDescription: $names", "Search" in names)
        assertFalse("EditText must not append stateDescription: $names", names.any { it.contains("[editing]") })

        val renderedJson = ScreenJson.elements(snap, 50).first.toString()
        val renderedText = ScreenText.render(snap)
        assertTrue(renderedJson.contains("Font size [Default (2/7, 1-based)]"))
        assertTrue(renderedText.contains("Font size [Default (2/7, 1-based)]"))
    }

    @Test
    fun structuredSummaryPromptEnforcesOneBasedCountingConsistency() {
        for (hasSearch in listOf(false, true)) {
            val prompt = StructuredSummaryPrompt.forRun(hasWebSearch = hasSearch)
            assertTrue(prompt.contains("1-based"))
            assertTrue(prompt.contains("第 1 档"))
            assertTrue(prompt.contains("第 2 档"))
            assertTrue(prompt.contains("最左侧右侧一格"))
            assertTrue(prompt.contains("phone_describe"))
        }
    }

    @Test
    fun mikaRunPromptDiscouragesDuplicateListAppsAndExposesSliderStateInOneObservation() = runBlocking {
        val fontSizePage = Observation(
            taskId = "lz7-e2e",
            epoch = 1L,
            capturedAt = 2_000L,
            generation = 1L,
            displayId = 2,
            windows = listOf(Window("com.android.settings", WindowType.APPLICATION, windowId = 12, displayId = 2)),
            elements = listOf(
                Element(
                    ref = "com.android.settings:id/title",
                    role = ElementRole.TEXT,
                    label = "Display size and text",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(80, 80, 900, 180),
                    actionable = false,
                    displayId = 2,
                ),
                Element(
                    ref = "com.android.settings:id/font_size",
                    role = ElementRole.OTHER,
                    label = "Font size",
                    stateDescription = "Default (2/7, 1-based)",
                    pkg = "com.android.settings",
                    windowId = 12,
                    bounds = Bounds(80, 620, 1000, 740),
                    actionable = false,
                    displayId = 2,
                ),
            ),
        )
        var capturedSystem = ""
        var observedFontState = false
        val model = object : ChatModel {
            override val name = "deepseek-v4.1-flash-eco"
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 64_000, reasoning = false)
            var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                if (turn == 1) {
                    capturedSystem = system
                    return ModelReply(
                        parts = listOf(Part.ToolCall("c1", "phone_observe", "{}")),
                        stopReason = StopReason.ToolUse,
                        usage = null,
                    )
                }
                val screenPayload = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().last().content
                observedFontState = screenPayload.contains("Font size [Default (2/7, 1-based)]")
                return ModelReply(
                    parts = listOf(Part.Text("当前字体大小为默认档位，从左数第 2 档（共 7 档，即最左侧右侧一格）。")),
                    stopReason = StopReason.EndTurn,
                    usage = null,
                )
            }
        }
        val engine = buildEngine { fontSizePage }
        val finished = MikaRun(
            MikaRun.Options(
                runId = "lz7-e2e",
                goal = "打开设置，查看当前字体大小是第几档",
                app = "Settings",
                pkg = "com.android.settings",
                mode = "Auto",
                displayId = 2,
                approvals = "",
                taskRowId = 1L,
                model = model,
                capabilities = model.capabilities,
                observe = { fontSizePage },
                bindsTo = { true },
                clock = { 2_000L },
                engine = engine,
                installedApps = listOf(
                    "com.android.settings" to "Settings",
                    "com.tencent.mm" to "WeChat",
                    "com.MobileTicket" to "铁路12306",
                ),
            ),
            dev.pocketagent.agent.runui.TaskRunLedger(clock = { 2_000L }),
        ).runInline()

        assertTrue("run must succeed: ${finished.status}", finished.status is TaskState.Succeeded)
        assertTrue("system prompt must instruct skipping redundant phone_list_apps", capturedSystem.contains("without calling phone_list_apps first"))
        assertTrue("system prompt must contain 1-based scale guidance", capturedSystem.contains("1-based"))
        assertTrue("model must receive 1-based slider state directly from phone_observe", observedFontState)
        assertEquals(2, model.turn)
    }
}
