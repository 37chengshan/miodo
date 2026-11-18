package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Mood
import dev.pocketagent.agent.Row
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** THINK on the chat page: reasoning that streams into the engine's live thought row shows while it is live. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class ThinkingChatGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private class Streaming : AgentSession {
        val flow = MutableStateFlow(AgentUiState(rows = listOf(Row.User(1, "发消息"), Row.Thought(2, "", System.currentTimeMillis())), thinking = true, mood = Mood.Thinking))
        override val state: StateFlow<AgentUiState> = flow
        fun reason(text: String) = flow.update { ui -> ui.copy(rows = ui.rows.map { if (it is Row.Thought) it.copy(text = text) else it }) }
        override fun say(text: String) {}; override fun answer(text: String, reply: String) {}; override fun send(text: String) {}
        override fun stop() {}; override fun allow() {}; override fun deny() {}; override fun dismissHandoff() {}; override fun reset() {}
        override fun restore(rows: List<Row>) = false; override fun close() {}
        override fun quoteLast(quote: dev.pocketagent.agent.Quote) {}
    }

    @Test fun streamedReasoningShowsInTheLiveRow() {
        val s = Streaming()
        compose.mainClock.autoAdvance = false
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false), dev.pocketagent.appui.ui.LocalNames provides dev.pocketagent.appui.ui.rememberNames()) { ChatPage(s, "zh", null) } }
        compose.mainClock.advanceTimeBy(300)
        s.reason("用户要给测试收件人发消息。")
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("用户要给测试收件人发消息。", useUnmergedTree = true).assertExists()
    }
}
