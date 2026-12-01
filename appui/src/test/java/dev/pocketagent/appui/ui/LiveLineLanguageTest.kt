package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskActivity
import dev.pocketagent.agent.TaskState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S5 (12-01): in a Chinese app the live line never shows English reasoning; it says the step under way instead. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN")
class LiveLineLanguageTest {
    @get:Rule val compose = createComposeRule()

    private fun running(thought: String) = Row.Task(1, "查看字体大小设置", "设置", "com.android.settings",
        listOf(Step("打开设置", StepState.Done), Step("查看字体大小", StepState.Current)),
        emptyList(), TaskState.Running, 100,
        activity = listOf(TaskActivity.Reasoning(Row.Thought(2, thought, 100))))

    private fun show(task: Row.Task) = compose.setContent {
        CompositionLocalProvider(LocalTint provides Tint(false)) { TaskStatusLine(task, null, null) }
    }

    @Test fun englishReasoningGivesWayToTheStep() {
        show(running("The seekbar has no value info. Let's check the screenshot: font size s"))
        compose.onNodeWithText("seekbar", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("字体大小", useUnmergedTree = true).assertExists()
    }

    @Test fun chineseReasoningStillShows() {
        show(running("字体大小滑块在第二档。我再确认一下。"))
        compose.onNodeWithText("我再确认一下", substring = true, useUnmergedTree = true).assertExists()
    }
}
