package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskCardOutcomeTest {
    @get:Rule val compose = createComposeRule()

    // U25 (tt 12-02): an ended card starts folded; why it stopped shows without opening, the steps one tap away.
    @Test fun stoppedCardShowsWhyFoldedAndItsStepsOnATap() {
        val task = Row.Task(1, "Check status", "Settings", "example.settings",
            listOf(Step("Opened settings", StepState.Done), Step("Read status", StepState.Current)),
            emptyList(), TaskState.Stopped, 100, 200, reason = "Confirmation expired")
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false)) { TaskCard(task) } }
        compose.onNodeWithText("Confirmation expired", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Opened settings", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Check status").performClick()
        compose.onNodeWithText("Opened settings", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Confirmation expired", useUnmergedTree = true).assertExists()
    }
}
