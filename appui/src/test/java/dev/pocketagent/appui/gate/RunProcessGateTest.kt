package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskActivity
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.ToolActivityState
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunThought
import dev.pocketagent.agent.runui.RunTool
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunCard
import dev.pocketagent.agent.runui.TaskRunPhase
import dev.pocketagent.agent.runui.ToolOutcome
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.TaskCard
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.processOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Figma A (tt 11-28): the task card's process. Running: steps on a rail and the live thought. Over: one line,
 * "✦ 思考 14 秒 · 做了 5 步  查看过程", that opens to every step and the log. Shots in build/gate-shots/process-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class RunProcessGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    // Near the real clock: the live thought counts its seconds from System.currentTimeMillis().
    private val t0 = System.currentTimeMillis() - 12_000L

    private fun thought(id: Long, text: String, from: Long, to: Long?) = TaskActivity.Reasoning(Row.Thought(id, text, t0 + from, to?.let { t0 + it }))

    private val running = Row.Task(
        id = 1, title = "查看淘宝订单物流", app = "淘宝", pkg = "com.taobao.taobao",
        steps = listOf(Step("打开淘宝", StepState.Done), Step("进入「我的淘宝」", StepState.Done), Step("打开「待收货」", StepState.Current)),
        upcoming = listOf("读取最新一单的物流"), state = TaskState.Running, startedAt = t0,
        activity = listOf(
            TaskActivity.Tool(10, "tap", ToolActivityState.Completed),
            thought(11, "首页底部有「我的淘宝」，物流在「待收货」里。页面还在转圈，再等一秒再点。", 4_000, null),
        ),
    )

    private val done = Row.Task(
        id = 2, title = "查天气并发给妈妈", app = "微信", pkg = "com.tencent.mm",
        steps = listOf("打开天气", "读明天上海的天气", "打开微信", "找到妈妈", "发出总结").map { Step(it, StepState.Done) },
        upcoming = emptyList(), state = TaskState.Done, startedAt = t0, endedAt = t0 + 72_000,
        activity = listOf(
            thought(20, "先看天气。", 0, 6_000),
            TaskActivity.Tool(21, "open_app", ToolActivityState.Completed),
            thought(22, "明天多云转小雨，整理成一段话发给妈妈。", 30_000, 38_000),
            TaskActivity.Tool(23, "send", ToolActivityState.Completed),
        ),
    )

    private fun show(task: Row.Task, shot: String, advance: Long = 1_200) {
        // Only a running card has endless motion (the breathing mark, the shimmer); a finished one can idle normally.
        compose.mainClock.autoAdvance = task.state != TaskState.Running
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                Box(Modifier.background(Color(0xFFF2F2F7)).padding(16.dp)) { TaskCard(task) }
            }
        }
        if (compose.mainClock.autoAdvance) compose.waitForIdle() else compose.mainClock.advanceTimeBy(advance)
        save(shot)
    }

    private fun save(shot: String) {
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$shot.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun runningShowsTheRailAndTheLiveThought() {
        show(running, "process-running")
        compose.onNodeWithText("打开「待收货」").assertExists()
        compose.onNodeWithText("读取最新一单的物流").assertExists()
        // 11-29 (F1): the live thought moved out of the card to the turn's status line above it (TaskStatusLine), so
        // the card alone no longer says it; one line per turn, Grok-style.
        compose.onNodeWithText("正在思考", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("查看过程").assertDoesNotExist()
    }

    @Test fun overIsOneLineThatOpens() {
        show(done, "process-done")
        // tt 11-30: the thinking time is the status line's above the card; the card says only the steps.
        compose.onNodeWithText("做了 5 步", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("思考 14 秒", substring = true, useUnmergedTree = true).assertDoesNotExist()
        // U25: the steps open from one icon + word chip.
        compose.onNodeWithText("过程", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("找到妈妈").assertDoesNotExist()
        compose.onNodeWithText("查天气并发给妈妈").performClick()
        compose.waitForIdle()
        save("process-done-open")
        compose.onNodeWithText("找到妈妈").assertExists()
        compose.onNodeWithText("收起", useUnmergedTree = true).assertExists()
    }

    @Test fun aRunWithNoThoughtsSaysNothingAboutThinking() {
        show(done.copy(activity = emptyList()), "process-done-nothought")
        compose.onNodeWithText("做了 5 步", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("思考", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun stepsCountWhatHappenedAndThinkingAddsUpKnownEnds() {
        val v = processOf(done)
        assertEquals(5, v.stepCount)
        assertEquals(14_000L, v.thinkMs)
        assertEquals(1, processOf(running).let { it.steps.count { s -> s.state == null } })
    }

    @Test fun aProjectedThoughtHasNoLengthAndAPendingStepIsToCome() {
        val card = TaskRunCard(
            runId = "r", taskRowId = 1, title = "t", app = "a", plan = listOf("one", "two"),
            stepStates = listOf(StepUiState.Done, StepUiState.Pending),
            thoughts = listOf(RunThought(t0, "x", done = true)), tools = emptyList(),
            phase = TaskRunPhase.Working, startedAtMs = t0, seq = 1,
        )
        val v = processOf(card)
        assertNull("first-seen time only: no honest length", v.thinkMs)
        // A thought its producer closed (Mika closes each turn's at the reply) has a real length.
        assertEquals(3_000L, processOf(card.copy(thoughts = listOf(RunThought(t0, "x", done = true, endMs = t0 + 3_000)))).thinkMs)
        assertEquals(StepState.Done, v.steps[0].state)
        assertNull("not started is to come, not waiting on the owner", v.steps[1].state)
        assertEquals(1, v.stepCount)
    }

    /** U21 (12-02): a Mika run that called 13 tools with one plan step done says 13, not "1 step". */
    @Test fun aProjectedRunCountsItsToolCalls() {
        val tools = (0 until 13).map { i ->
            RunTool("c$i", "tool$i", "did something", ToolOutcome.Committed, t0 + i * 100)
        }
        val card = TaskRunCard(
            runId = "r", taskRowId = 1, title = "t", app = "a", plan = listOf("字体大小"),
            stepStates = listOf(StepUiState.Done),
            thoughts = emptyList(), tools = tools,
            phase = TaskRunPhase.Result, startedAtMs = t0, seq = 1, result = RunResult.Done,
        )
        val v = processOf(card)
        assertEquals(1, v.stepCount)
        assertEquals(13, v.actionCount)
        // A run that recorded no tool call still says how many plan steps it finished.
        assertEquals(1, processOf(card.copy(tools = emptyList())).actionCount)
    }

    @Test fun theCardsSubtitleSaysTheToolCount() {
        val tools = (0 until 13).map { i ->
            RunTool("c$i", "tool$i", "did something", ToolOutcome.Committed, t0 + i * 100)
        }
        val row = Row.Task(3, "查看字体大小", "设置", "com.android.settings", emptyList(), emptyList(),
            TaskState.Running, t0, null)
        val card = TaskRunCard(
            runId = "r", taskRowId = 3, title = "查看字体大小", app = "设置", plan = listOf("字体大小"),
            stepStates = listOf(StepUiState.Done), thoughts = emptyList(), tools = tools,
            phase = TaskRunPhase.Result, startedAtMs = t0, endedAtMs = t0 + 72_000, seq = 1, result = RunResult.Done,
        )
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                Box(Modifier.background(Color(0xFFF2F2F7)).padding(16.dp)) { TaskCard(row, projected = card) }
            }
        }
        compose.waitForIdle()
        save("u21-card-steps")
        compose.onNodeWithText("做了 13 步", substring = true, useUnmergedTree = true).assertExists()
    }

    /** U25: a run with no checkpoint says only "重来"; a checkpointed one also offers "继续". */
    private fun failedJd() = Pair(
        Row.Task(4, "打开京东", "京东", "com.jingdong.app.mall", emptyList(), emptyList(),
            TaskState.Running, t0, null),
        TaskRunCard(
            runId = "run-4", taskRowId = 4, title = "打开京东", app = "京东", plan = listOf("打开京东"),
            stepStates = emptyList(), thoughts = emptyList(), tools = emptyList(),
            phase = TaskRunPhase.Result, startedAtMs = t0, endedAtMs = t0 + 20_000, seq = 1,
            result = RunResult.Failed, reason = "这台手机没装京东，没法在京东里查",
        ),
    )

    private fun showFailed(can: Boolean) {
        val (row, card) = failedJd()
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                TaskCard(row, projected = card, onResumeRun = {}, canResume = { can }, onRestartTask = {})
            }
        }
        compose.waitForIdle()
    }

    @Test fun aRunWithNoCheckpointOffersRestartOnly() {
        showFailed(false)
        compose.onNodeWithText("继续", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("重来", useUnmergedTree = true).assertExists()
    }

    @Test fun aCheckpointedRunAlsoOffersContinue() {
        showFailed(true)
        compose.onNodeWithText("继续", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("重来", useUnmergedTree = true).assertExists()
    }
}
