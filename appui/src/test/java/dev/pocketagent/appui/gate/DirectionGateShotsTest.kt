package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.CrossAppAnswer
import dev.pocketagent.agent.Quote
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.TaskState
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ChatPage
import dev.pocketagent.appui.ui.LocalNames
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.SettingsScreen
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.rememberNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F9 UI Direction baseline & verification screenshots for the three primary scenes:
 * 1) Home (empty greeting + brand-tinted shortcut pills + floating glass composer)
 * 2) Chat + TaskCard (conversation bubbles + running/done steps + floating glass top bar)
 * 3) Settings (inset grouped sections + tinted 28dp icon tiles)
 *
 * Writes PNGs into `build/gate-shots/direction-*.png` at 411dp small-screen width.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class DirectionGateShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setup() {
        Shaders.enabled = false
        ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("names", 0)
            .edit()
            .putString("user", "tt")
            .putBoolean("asked", true)
            .commit()
    }

    private class StaticSession(rows: List<Row> = emptyList()) : AgentSession {
        override val state: StateFlow<AgentUiState> = MutableStateFlow(AgentUiState(rows = rows))
        override fun send(text: String) {}
        override fun approveCrossApp(requestId: String) = CrossAppAnswer.Stale
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}
        override fun reset() {}
        override fun restore(rows: List<Row>) = false
        override fun close() {}
        override fun quoteLast(quote: Quote) {}
    }

    private fun capture(name: String) {
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$name.png").outputStream().use { out ->
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun renderHome(dark: Boolean, shot: String) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalNames provides rememberNames(),
            ) {
                ChatPage(StaticSession(), "zh", null)
            }
        }
        capture(shot)
    }

    private fun renderChatTask(dark: Boolean, shot: String) {
        val now = System.currentTimeMillis()
        val task = Row.Task(
            id = 2L,
            title = "查看当前连接的 Wi-Fi",
            app = "设置",
            pkg = "com.android.settings",
            steps = listOf(
                Step("打开设置", StepState.Done),
                Step("进入网络与互联网", StepState.Current),
            ),
            upcoming = listOf("读取当前 Wi-Fi 名称"),
            state = TaskState.Running,
            startedAt = now - 8_000L,
        )
        val rows = listOf(
            Row.User(1L, "打开设置看看连的是哪个 Wi-Fi", at = now - 10_000L),
            task,
            Row.Assistant(3L, "正在为你查看 **设置** 中的 Wi-Fi 状态。"),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalNames provides rememberNames(),
            ) {
                ChatPage(StaticSession(rows), "zh", null)
            }
        }
        capture(shot)
    }

    private fun renderSettings(dark: Boolean, shot: String) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalNames provides rememberNames(),
            ) {
                SettingsScreen(onClose = {}, onWelcome = {})
            }
        }
        capture(shot)
    }

    @Test fun directionHomeLight() = renderHome(dark = false, shot = "direction-home-light")

    @Test fun directionHomeDark() = renderHome(dark = true, shot = "direction-home-dark")

    @Test fun directionChatTaskLight() = renderChatTask(dark = false, shot = "direction-chat-task-light")

    @Test fun directionChatTaskDark() = renderChatTask(dark = true, shot = "direction-chat-task-dark")

    @Test fun directionSettingsLight() = renderSettings(dark = false, shot = "direction-settings-light")

    @Test fun directionSettingsDark() = renderSettings(dark = true, shot = "direction-settings-dark")
}
