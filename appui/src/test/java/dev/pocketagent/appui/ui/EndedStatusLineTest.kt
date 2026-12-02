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

/** U20 (12-02): a finished run with no reasoning (reasoning_effort=none) shows no status line, not a frozen "Thinking". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class EndedStatusLineTest {
    @get:Rule val compose = createComposeRule()

    private fun done(activity: List<TaskActivity>) = Row.Task(1, "Check font size", "Settings", "com.android.settings",
        listOf(Step("Open Settings", StepState.Done)), emptyList(), TaskState.Done, 100, activity = activity)

    private fun show(task: Row.Task) = compose.setContent {
        CompositionLocalProvider(LocalTint provides Tint(false)) { TaskStatusLine(task, null, null) }
    }

    @Test fun aRunThatNeverReasonedLeavesNoLine() {
        show(done(emptyList()))
        compose.onNodeWithText("Thinking", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Reasoning", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun aRunThatReasonedKeepsItsLine() {
        show(done(listOf(TaskActivity.Reasoning(Row.Thought(2, "The slider is on the second notch.", 100)))))
        compose.onNodeWithText("Thinking", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Reasoning", substring = true, useUnmergedTree = true).assertExists()
    }
}
