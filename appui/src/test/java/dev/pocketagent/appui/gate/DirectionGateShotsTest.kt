package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F9 UI Direction verification screenshots & dark-mode surface regression gate:
 * 1) Home (light, dark + dark chrome pixel assertion, 2x font)
 * 2) Chat + TaskCard (light, dark + dark chrome pixel assertion)
 * 3) Settings (light, dark, English)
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

    private fun capture(name: String): Bitmap {
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$name.png").outputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return bmp
    }

    /**
     * Regression gate for P0 dark-mode white-block bug: verifies that glass-fallback surfaces
     * (top-left menu button, top-right new-chat button, and bottom composer field) stay dark
     * rather than falling back to pure white when Shaders.enabled == false.
     */
    private fun assertDarkChromeNotWhite(bmp: Bitmap, scene: String) {
        fun meanLuma(x0Frac: Float, y0Frac: Float, x1Frac: Float, y1Frac: Float): Double {
            val x0 = (bmp.width * x0Frac).toInt().coerceIn(0, bmp.width - 1)
            val y0 = (bmp.height * y0Frac).toInt().coerceIn(0, bmp.height - 1)
            val x1 = (bmp.width * x1Frac).toInt().coerceIn(x0 + 1, bmp.width)
            val y1 = (bmp.height * y1Frac).toInt().coerceIn(y0 + 1, bmp.height)
            var sum = 0.0
            var count = 0
            for (y in y0 until y1 step 2) {
                for (x in x0 until x1 step 2) {
                    val p = bmp.getPixel(x, y)
                    val luma = (0.2126 * AndroidColor.red(p) + 0.7152 * AndroidColor.green(p) + 0.0722 * AndroidColor.blue(p)) / 255.0
                    sum += luma
                    count++
                }
            }
            return if (count == 0) 0.0 else sum / count
        }

        val topLeftLuma = meanLuma(0.04f, 0.01f, 0.16f, 0.08f)
        val topRightLuma = meanLuma(0.84f, 0.01f, 0.96f, 0.08f)
        val composerLuma = meanLuma(0.18f, 0.88f, 0.78f, 0.96f)
        assertTrue("$scene top-left glass button is too bright (white block regression): luma=$topLeftLuma", topLeftLuma < 0.35)
        assertTrue("$scene top-right glass button is too bright (white block regression): luma=$topRightLuma", topRightLuma < 0.35)
        assertTrue("$scene composer surface is too bright (white block regression): luma=$composerLuma", composerLuma < 0.35)
    }

    private fun renderHome(dark: Boolean, shot: String, fontScale: Float = 1f): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalNames provides rememberNames(),
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
            ) {
                ChatPage(StaticSession(), "zh", null)
            }
        }
        return capture(shot)
    }

    private fun renderChatTask(dark: Boolean, shot: String): Bitmap {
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
        return capture(shot)
    }

    private fun renderSettings(dark: Boolean, shot: String): Bitmap {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalTint provides Tint(dark),
                LocalNames provides rememberNames(),
            ) {
                SettingsScreen(onClose = {}, onWelcome = {})
            }
        }
        return capture(shot)
    }

    @Test fun directionHomeLight() {
        renderHome(dark = false, shot = "direction-home-light")
    }

    @Test fun directionHomeDark() {
        val bmp = renderHome(dark = true, shot = "direction-home-dark")
        assertDarkChromeNotWhite(bmp, "direction-home-dark")
    }

    @Test fun directionHome2x() {
        renderHome(dark = false, shot = "direction-home-2x", fontScale = 2f)
    }

    @Test fun directionChatTaskLight() {
        renderChatTask(dark = false, shot = "direction-chat-task-light")
    }

    @Test fun directionChatTaskDark() {
        val bmp = renderChatTask(dark = true, shot = "direction-chat-task-dark")
        assertDarkChromeNotWhite(bmp, "direction-chat-task-dark")
    }

    @Test fun directionSettingsLight() {
        renderSettings(dark = false, shot = "direction-settings-light")
    }

    @Test fun directionSettingsDark() {
        renderSettings(dark = true, shot = "direction-settings-dark")
    }

    @Config(qualifiers = "en-w411dp-h891dp-xxhdpi")
    @Test fun directionSettingsEn() {
        renderSettings(dark = false, shot = "direction-settings-en")
    }
}
