package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThoughtExpansionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun liveTextKeepsItsHeightAndFinishedTextCanCollapse() {
        val thought = mutableStateOf("Looking for search.")
        val ended = mutableStateOf<Long?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                ThoughtRow(thought.value, 100, ended.value, modifier = Modifier.testTag("thought-row"), now = { 1100 })
            }
        }
        val first = compose.onNodeWithTag("thought-row").fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { thought.value = "Reading the search result.\nReading the price." }
        val current = compose.onNodeWithTag("thought-row").fetchSemanticsNode().boundsInRoot.height
        // The live viewport has a stable height; its text may wrap as streaming advances.
        assertEquals(first, current)
        // Once the answer comes the thought folds to one line (device walk 11-28), and a tap opens it again.
        compose.runOnIdle { ended.value = 1100 }
        compose.onNodeWithText("Reading the search result.\nReading the price.").assertDoesNotExist()
        compose.onNode(hasClickAction()).performClick()
        compose.onNodeWithText("Reading the search result.\nReading the price.").assertExists()
    }

    @Test fun aModelChoiceCallsTheSameQuestionAnswerSurface() {
        val picked = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                ModelAnswerChoices(listOf("Personal", "Work")) { picked += it }
            }
        }
        compose.onNodeWithText("Work").performClick()
        assertEquals(listOf("Work"), picked)
    }
}
