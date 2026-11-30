package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ProcessLog
import dev.pocketagent.appui.ui.ProcessView
import dev.pocketagent.appui.ui.RunProcess
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.Tone
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 11-29 release walk: "View process" on a finished Mika run crashed with MissingFormatArgumentException, because the
 * open process list passed only the tool's name to lines that also take a summary (run_ui_tool_*).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh")
class RunProcessToolLineGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private fun show(view: ProcessView, running: Boolean, over: Boolean, open: Boolean) {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                RunProcess(view, running = running, over = over, open = open, tone = Tone.Plain)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun anOpenProcessShowsEveryToolLineWithItsSummary() {
        show(ProcessView(emptyList(), listOf(
            ProcessLog.Tool(R.string.run_ui_tool_committed, listOf("tap", "WLAN"), 1L, running = false),
            ProcessLog.Tool(R.string.task_tool_completed, listOf("open_app"), 2L, running = false),
        )), running = false, over = true, open = true)
        compose.onNodeWithText("WLAN", substring = true).assertExists()
    }

    @Test
    fun aRunningToolLineFormatsWithItsSummary() {
        show(ProcessView(emptyList(), listOf(
            ProcessLog.Tool(R.string.run_ui_tool_running, listOf("tap", "WLAN"), 1L, running = true),
        )), running = true, over = false, open = false)
    }
}
