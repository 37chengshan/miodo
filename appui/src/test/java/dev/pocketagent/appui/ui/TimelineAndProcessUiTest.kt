package dev.pocketagent.appui.ui

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunThought
import dev.pocketagent.agent.runui.RunTool
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.TaskRunPhase
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Shaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression suite covering:
 * 1. P0 crash fix: clicking "查看时间线" from a TaskCard nested inside a LazyColumn must never throw
 *    `IllegalStateException: Vertically scrollable component was measured with an infinity maximum height constraints`.
 * 2. Live process transparency: running TaskCard renders every tool call (open app, tap, type, web search, read screen)
 *    with owner-readable targets and never exposes raw JSON `{`.
 * 3. Streaming reasoning continuity: live Chinese deltas stream visibly without disappearing when a tool turn starts,
 *    while 1-3 word English prefixes do not flash before foreign-language suppression kicks in.
 * 4. Dialog action buttons meet the 48dp touch target floor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-xxhdpi")
class TimelineAndProcessUiTest {
    @get:Rule val compose = createComposeRule()
    @Before fun disableShaders() { Shaders.enabled = false }

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun clickingViewTimelineInsideLazyColumnDoesNotCrashAndOpensSheet() {
        val t0 = System.currentTimeMillis() - 10_000L
        val row = Row.Task(
            id = 101L,
            title = "查看字体大小设置",
            app = "设置",
            pkg = "com.android.settings",
            steps = listOf(Step("打开设置", StepState.Done), Step("查看字体大小", StepState.Done)),
            upcoming = emptyList(),
            state = TaskState.Done,
            startedAt = t0,
            endedAt = t0 + 8_000L,
        )
        val projected = TaskRunCard(
            runId = "run-timeline-crash-check",
            taskRowId = 101L,
            title = "查看字体大小设置",
            app = "设置",
            plan = listOf("打开设置", "查看字体大小"),
            stepStates = listOf(StepUiState.Done, StepUiState.Done),
            thoughts = listOf(RunThought(t0 + 200L, "先进入显示与亮度页面查看字体大小。", done = true, endMs = t0 + 1_200L)),
            tools = listOf(
                RunTool("c1", "phone_launch_app", "设置", ToolOutcome.Committed, t0 + 1_300L),
                RunTool("c2", "phone_tap", "显示与亮度", ToolOutcome.Committed, t0 + 2_600L),
            ),
            phase = TaskRunPhase.Result,
            result = RunResult.Done,
            startedAtMs = t0,
            endedAtMs = t0 + 8_000L,
            seq = 10L,
        )

        // Nest TaskCard directly inside a LazyColumn (matching ConversationList's infinite maxHeight constraints).
        compose.setContent {
            MiodoTheme(dark = false) {
                LazyColumn(Modifier.fillMaxSize()) {
                    item(key = row.id) {
                        TaskCard(row, projected = projected)
                    }
                }
            }
        }
        compose.waitForIdle()

        // Expand the finished card, then tap "查看时间线".
        compose.onNodeWithText(ctx.getString(R.string.process_view), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.task_view_timeline), useUnmergedTree = true).assertExists().performClick()
        compose.waitForIdle()

        // RunTimelineSheet renders inside its modal Dialog without crashing, showing title, export pill, and fallback tools.
        compose.onNodeWithText(ctx.getString(R.string.timeline_title)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.timeline_export), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("#1", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("#2", useUnmergedTree = true).assertExists()
        assertTrue(compose.onAllNodesWithText("显示与亮度", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size >= 2)

        // Closing returns cleanly to the conversation.
        compose.onNodeWithContentDescription(ctx.getString(R.string.cd_back)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.timeline_title)).assertDoesNotExist()
    }

    @Test fun runningTaskCardDisplaysAllProcessToolsWithoutJsonNoise() {
        val t0 = System.currentTimeMillis() - 6_000L
        val row = Row.Task(
            id = 202L,
            title = "查上海明天天气",
            app = "浏览器",
            pkg = "com.android.chrome",
            steps = listOf(Step("联网查天气", StepState.Current)),
            upcoming = emptyList(),
            state = TaskState.Running,
            startedAt = t0,
        )
        val projected = TaskRunCard(
            runId = "run-tools-live",
            taskRowId = 202L,
            title = "查上海明天天气",
            app = "浏览器",
            plan = listOf("联网查天气"),
            stepStates = listOf(StepUiState.Current),
            thoughts = emptyList(),
            tools = listOf(
                RunTool("t1", "phone_launch_app", "浏览器", ToolOutcome.Committed, t0 + 500L),
                RunTool("t2", "phone_observe", "{\"ok\":true,\"elements\":[]}", ToolOutcome.Committed, t0 + 1_200L),
                RunTool("t3", "web_search", "上海明天天气", ToolOutcome.Running, t0 + 2_000L),
            ),
            phase = TaskRunPhase.Working,
            startedAtMs = t0,
            seq = 5L,
        )

        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = false) {
                TaskCard(row, projected = projected)
            }
        }
        compose.mainClock.advanceTimeBy(400)

        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_committed, ctx.getString(R.string.tool_open_app)), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("浏览器", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_committed, ctx.getString(R.string.tool_read)), useUnmergedTree = true).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.run_ui_tool_running, ctx.getString(R.string.tool_web)), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("上海明天天气", useUnmergedTree = true).assertExists()
        assertEquals(0, compose.onAllNodesWithText("{", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun streamingReasoningFlowsLiveAndSurvivesToolTurnWithoutEnglishFlash() {
        val t0 = System.currentTimeMillis() - 3_000L
        val row = Row.Task(
            id = 303L,
            title = "查快递进度",
            app = "淘宝",
            pkg = "com.taobao.taobao",
            steps = listOf(Step("打开淘宝查物流", StepState.Current)),
            upcoming = emptyList(),
            state = TaskState.Running,
            startedAt = t0,
        )
        var card by mutableStateOf(
            TaskRunCard(
                runId = "run-stream",
                taskRowId = 303L,
                title = "查快递进度",
                app = "淘宝",
                plan = listOf("打开淘宝查物流"),
                stepStates = listOf(StepUiState.Current),
                thoughts = listOf(RunThought(t0 + 100L, "I will", done = false)),
                tools = emptyList(),
                phase = TaskRunPhase.Working,
                startedAtMs = t0,
                seq = 1L,
            ),
        )

        compose.mainClock.autoAdvance = false
        compose.setContent {
            MiodoTheme(dark = false) {
                TaskStatusLine(row, card, lead = null)
            }
        }
        compose.mainClock.advanceTimeBy(200)

        // 1) A 2-word English prefix does not flash in a Chinese UI; the current step stays steady.
        compose.onNodeWithText("I will", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("淘宝查物流", substring = true, useUnmergedTree = true).assertExists()

        // 2) Live Chinese reasoning delta streams into view immediately.
        card = card.copy(
            thoughts = listOf(RunThought(t0 + 100L, "先打开淘宝首页，再点击底部我的淘宝进入待收货。", done = false)),
            seq = 2L,
        )
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithText("进入待收货", substring = true, useUnmergedTree = true).assertExists()

        // 3) Once the turn's thought closes for a tool call, cumulative reasoning remains expandable instead of vanishing.
        card = card.copy(
            thoughts = listOf(RunThought(t0 + 100L, "先打开淘宝首页，再点击底部我的淘宝进入待收货。", done = true, endMs = t0 + 1_500L)),
            tools = listOf(RunTool("c1", "phone_tap", "我的淘宝", ToolOutcome.Running, t0 + 1_600L)),
            seq = 3L,
        )
        compose.mainClock.advanceTimeBy(200)
        val header = compose.onNode(hasText("淘宝查物流", substring = true) and hasClickAction(), useUnmergedTree = false)
        header.assertExists().performClick()
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText("进入待收货", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test fun confirmDialogActionsMeet48dpTouchTargetFloor() {
        var confirmed = false
        compose.setContent {
            MiodoTheme(dark = false) {
                ConfirmCard(
                    title = "停止当前任务？",
                    body = "确认后将立即中止。",
                    confirm = "立即停止",
                    cancel = "继续运行",
                    onConfirm = { confirmed = true },
                    onCancel = {},
                )
            }
        }
        compose.waitForIdle()
        val confirmNode = compose.onNode(hasText("立即停止") and hasClickAction()).fetchSemanticsNode()
        val dp = confirmNode.layoutInfo.density.density
        assertTrue("confirm button height ${confirmNode.size.height / dp}dp >= 48dp", confirmNode.size.height / dp >= 48f - 0.5f)
        compose.onNode(hasText("立即停止") and hasClickAction()).performClick()
        assertTrue(confirmed)
    }
}
