package dev.pocketagent.appui.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.pocketagent.appui.SessionHolder
import dev.pocketagent.appui.glass.Shaders
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** UI-POLISH-1129 R: About offers the problem-log export (BACKEND-CLOSE-1129 ProblemLogs); with no run yet it says so in place. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class ProblemLogEntryTest {
    @get:Rule val compose = createComposeRule()
    @Before fun setUp() { Shaders.enabled = false; SessionHolder.resetForTest() }

    @Test fun aboutOffersTheExportAndSaysWhenThereIsNothingYet() {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false), LocalNames provides rememberNames()) { SettingsScreen(onClose = {}, onWelcome = {}) }
        }
        compose.onNode(hasText("About") and hasClickAction()).performScrollTo().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Nothing yet").assertDoesNotExist()
        compose.onNodeWithText("Export problem log").performClick(); compose.waitForIdle()
        compose.onNodeWithText("Nothing yet").assertExists()
    }
}
