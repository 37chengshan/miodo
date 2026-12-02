package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ThinkText
import dev.pocketagent.appui.ui.ThoughtRow
import dev.pocketagent.appui.ui.Tint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** THINK: the thinking row in the conversation (live ticker, done row that opens, none when there is no reasoning). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class ThinkingGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private val reasoning = "We need to plan one task. Only M0 Inbox is supported. The body is short."

    private fun show(text: String, ended: Long?) = compose.setContent {
        CompositionLocalProvider(LocalTint provides Tint(false)) { ThoughtRow(text, startedAt = 0L, endedAt = ended, now = { 2_400L }) }
    }

    @Test fun doneRowOpensAndClosesWithItsState() {
        show(reasoning, 4_200L)
        val head = compose.onNode(hasText("Thought for 4s") .let { it } and hasClickAction(), useUnmergedTree = false)
        compose.onNodeWithText("Only M0 Inbox", substring = true).assertDoesNotExist()
        assertEquals("Thinking hidden", head.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        assertEquals("Show thinking", head.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        head.performClick(); compose.waitForIdle()
        compose.onNodeWithText("Only M0 Inbox", substring = true).assertExists()
        assertEquals("Thinking shown", head.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        head.performClick(); compose.waitForIdle()
        compose.onNodeWithText("Only M0 Inbox", substring = true).assertDoesNotExist()
    }

    @Test fun noReasoningIsNotClickable() {
        show("", 1_300L)
        compose.onNodeWithText("Thought for 1s", useUnmergedTree = true).assertExists()
        assertTrue("nothing to open", compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().isEmpty())
    }

    @Test fun headIsAtLeast48dpTall() {
        show(reasoning, 4_200L)
        val node = compose.onNode(hasClickAction()).fetchSemanticsNode()
        val dp = node.layoutInfo.density.density
        assertTrue("touch height ${node.size.height / dp}dp", node.size.height / dp >= 48f - 0.5f)
    }

    @Test fun liveShowsElapsedAndTheReasoningStream() {
        compose.mainClock.autoAdvance = false
        show(reasoning, null)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Thinking", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(" · 2s", useUnmergedTree = true).assertExists()
        val head = compose.onNode(hasText("Thinking", substring = true) and hasClickAction(), useUnmergedTree = false)
        head.performClick()
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        compose.onNodeWithText("Only M0 Inbox", substring = true).assertExists()
        head.performClick()
        compose.mainClock.advanceTimeBy(1500)
        compose.waitForIdle()
        compose.onNodeWithText("Only M0 Inbox", substring = true).assertDoesNotExist()
    }

    /** Real plans can think for under two seconds: the first words must not wait for a once-a-second tick. */
    @Test fun firstWordsShowAtOnce() {
        var text by androidx.compose.runtime.mutableStateOf("")
        compose.mainClock.autoAdvance = false
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false)) { ThoughtRow(text, startedAt = 0L, endedAt = null, now = { compose.mainClock.currentTime }) } }
        compose.mainClock.advanceTimeBy(200)
        text = "用户要发消息。"
        compose.mainClock.advanceTimeBy(400)
        compose.onNodeWithText("用户要发消息。", useUnmergedTree = true).assertExists()
    }

    @Test fun tickerPicksTheNewestFinishedSentence() {
        assertEquals("Only M0 Inbox is supported.", ThinkText.latest("We plan. Only M0 Inbox is supported. The bo"))
        assertEquals("我们需要规划。", ThinkText.latest("我们需要规划。"))
        assertEquals("用户要发消息", ThinkText.latest("用户要发消息"))
        assertNull(ThinkText.latest("   "))
        assertTrue(ThinkText.latest("x".repeat(100))!!.startsWith("…"))
        assertEquals(1, ThinkText.seconds(0, 300))
        assertEquals(4, ThinkText.seconds(0, 4_200))
    }

    @Test fun liveStatusRollsSmoothlyBetweenThinkingScanningAndSummarizing() {
        var label by androidx.compose.runtime.mutableStateOf<String?>(null)
        var mode by androidx.compose.runtime.mutableStateOf(dev.pocketagent.appui.ui.DotMode.Thinking)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                ThoughtRow(
                    text = "",
                    startedAt = 0L,
                    endedAt = null,
                    now = { compose.mainClock.currentTime },
                    liveLabel = label,
                    liveMode = mode,
                )
            }
        }
        // Icon-only intro before 2.5s when there is neither reasoning text nor a tool label
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithText("Thinking", useUnmergedTree = true).assertDoesNotExist()

        // After 2.5s, "Thinking" rolls into view
        compose.mainClock.advanceTimeBy(2_500)
        compose.onNodeWithText("Thinking", useUnmergedTree = true).assertExists()

        // Transition to Scanning tool label ("搜索中 m6mini") -> verb and target both render cleanly
        label = "搜索中 m6mini"
        mode = dev.pocketagent.appui.ui.DotMode.Scanning
        compose.mainClock.advanceTimeBy(450)
        compose.onNodeWithText("搜索中", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("m6mini", useUnmergedTree = true).assertExists()

        // Transition to Summarizing -> uniform description renders cleanly
        label = "Summarizing the Mac mini M6 details"
        mode = dev.pocketagent.appui.ui.DotMode.Summarizing
        compose.mainClock.advanceTimeBy(450)
        compose.onNodeWithText("Summarizing the Mac mini M6 details", useUnmergedTree = true).assertExists()
    }
}
