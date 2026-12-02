package dev.pocketagent.appui.gate

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ProcessLog
import dev.pocketagent.appui.ui.ProcessStep
import dev.pocketagent.appui.ui.ownerReason
import dev.pocketagent.appui.ui.processOf
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.ui.ProcessView
import dev.pocketagent.appui.ui.RunProcess
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.Tone
import dev.pocketagent.appui.ui.toolLine
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 11-29 release walk: "View process" on a finished Mika run crashed with MissingFormatArgumentException (the list
 * passed one argument to a two-argument line); once it opened, the lines read "A step · done: {"ok":true,…": Mika's
 * tool names were unmapped and the summary is the call's raw JSON.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh")
class RunProcessToolLineGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun show(view: ProcessView, running: Boolean, over: Boolean, open: Boolean) {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                RunProcess(view, running = running, over = over, open = open, tone = Tone.Plain)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun anOpenProcessSaysEachToolInWordsWithoutItsJson() {
        show(ProcessView(emptyList(), listOf(
            ProcessLog.Tool(R.string.run_ui_tool_committed, listOf("phone_tap", "{\"ok\":true}"), 1L, running = false),
            ProcessLog.Tool(R.string.task_tool_completed, listOf("open_app"), 2L, running = false),
        )), running = false, over = true, open = true)
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_committed, ctx.getString(R.string.tool_tap))).assertExists()
        assertEquals(0, compose.onAllNodesWithText("{", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun theProcessNamesStaleScreensAndMissingTargetsSeparatelyFromSafetyRefusals() {
        val outcomes = listOf(ToolOutcome.RefreshScreen, ToolOutcome.TargetMissing, ToolOutcome.Refused)
        show(ProcessView(emptyList(), outcomes.mapIndexed { index, outcome ->
            ProcessLog.Tool(toolLine(outcome), listOf("phone_tap"), index.toLong(), running = false)
        }), running = false, over = true, open = true)

        val tap = ctx.getString(R.string.tool_tap)
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_refresh_screen, tap)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_target_missing, tap)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_refused, tap)).assertExists()
    }

    /** U2 (11-29 walk): the model's "I moved on" is not proof; only a run that ended done turns its steps green. */
    @Test
    fun stepsTheModelClaimedAreNotShownAsProvenUnlessTheRunEndedDone() {
        val base = TaskRunCard(runId = "m1", taskRowId = 1L, title = "t", app = "信息", plan = listOf("打开信息", "发送短信", "确认"),
            stepStates = listOf(StepUiState.Done, StepUiState.Done, StepUiState.Current), thoughts = emptyList(), tools = emptyList(),
            phase = dev.pocketagent.agent.runui.TaskRunPhase.Question, startedAtMs = 0L, seq = 1L)
        val waiting = processOf(base).steps
        assertEquals(listOf(true, true, false), waiting.map { it.claimed })
        assertEquals(StepState.Done, waiting[1].state)
        val failed = processOf(base.copy(result = RunResult.Failed)).steps
        assertEquals(listOf(true, true, false), failed.map { it.claimed })
        val done = processOf(base.copy(result = RunResult.Done)).steps
        assertEquals(listOf(false, false, false), done.map { it.claimed })
        show(ProcessView(waiting, emptyList()), running = true, over = false, open = false)
        compose.onNodeWithText("发送短信").assertExists()
    }

    /** U1 (11-29 walk): "app_closed_by_system" sat in the SMS card's footer. A rule name never reaches the owner. */
    @Test
    fun aRuleNameIsNeverTheCardsReason() {
        assertEquals(null, ownerReason("app_closed_by_system"))
        assertEquals(null, ownerReason("vd-escape"))
        assertEquals("信息 被系统关掉了", ownerReason("信息 被系统关掉了"))
        assertEquals("Messages was closed by the system.", ownerReason("Messages was closed by the system."))
    }

    @Test
    fun aRunningToolLineFormats() {
        show(ProcessView(emptyList(), listOf(
            ProcessLog.Tool(R.string.run_ui_tool_committed, listOf("phone_launch_app", "{\"ok\":true}"), 1L, running = false),
            ProcessLog.Tool(R.string.run_ui_tool_running, listOf("phone_tap", "{\"x\":1}"), 2L, running = true),
        )), running = true, over = false, open = false)
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_committed, ctx.getString(R.string.tool_open_app))).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_running, ctx.getString(R.string.tool_tap))).assertExists()
        assertEquals(0, compose.onAllNodesWithText("{", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun timelineSheetLocalizesRefreshScreenAndTargetMissingWithoutRawEnumNames() {
        val record = dev.pocketagent.engine.RunRecord().apply {
            step(index = 1, action = "phone_tap", target = "搜索", effect = "refreshscreen", durationMs = 42L)
            step(index = 2, action = "phone_tap", target = "确认", effect = "targetmissing", durationMs = 38L)
        }
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                dev.pocketagent.appui.ui.RunTimelineSheetContent(record = record, onDismiss = {})
            }
        }
        compose.waitForIdle()
        val tap = ctx.getString(R.string.tool_tap)
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_refresh_screen, tap)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_target_missing, tap)).assertExists()
        assertEquals(0, compose.onAllNodesWithText("refreshscreen", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("targetmissing", substring = true, ignoreCase = true).fetchSemanticsNodes().size)
    }
}
