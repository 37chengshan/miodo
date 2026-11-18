package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * vibedesign 012 §1 on the real chat page: a run of bubbles from one sender is a group, 4 dp apart inside it and
 * 16 dp from the next group. Measured between the bubbles' own edges, so a change to the spacing rule shows here.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class BubbleGroupGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private class Fixed(rows: List<Row>) : AgentSession {
        override val state: StateFlow<AgentUiState> = MutableStateFlow(AgentUiState(rows = rows))
        override fun say(text: String) {}; override fun answer(text: String, reply: String) {}; override fun send(text: String) {}
        override fun stop() {}; override fun allow() {}; override fun deny() {}; override fun dismissHandoff() {}; override fun reset() {}
        override fun restore(rows: List<Row>) = false; override fun close() {}
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
    }

    @Test fun bubblesFromOneSenderSitCloserThanTheNextGroup() {
        val rows = listOf(
            Row.User(1, "第一句", at = 0L), Row.User(2, "第二句", at = 0L),
            Row.Assistant(3, "回第一句"), Row.Assistant(4, "回第二句"),
        )
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), LocalNames provides dev.pocketagent.appui.ui.rememberNames()) {
                ChatPage(Fixed(rows), "zh", null)
            }
        }
        compose.waitForIdle()
        fun box(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val inMine = box("第二句").top - box("第一句").bottom
        val between = box("回第一句").top - box("第二句").bottom
        val inTheirs = box("回第二句").top - box("回第一句").bottom
        assertEquals("inside my group", 4f, inMine.value, 0.6f)
        assertEquals("inside the cat's group", 4f, inTheirs.value, 0.6f)
        assertEquals("between groups", 16f, between.value, 0.6f)
    }
}
