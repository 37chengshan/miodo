package dev.pocketagent.appui.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.agent.ScreenStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 5560, 11-24: in English at 200 % the mode chip ran past the right edge of the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text widths
@Config(sdk = [34], qualifiers = "en-w320dp-h640dp")
class ModeChipFitTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theChipStaysInsideThePage() {
        RunModePref.set(ApplicationProvider.getApplicationContext(), RunMode.VirtualOnly)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                Box(Modifier.width(320.dp)) { ModeChip(ScreenStatus(actual = ScreenActual.Virtual), {}) }
            }
        }
        val line = compose.onNodeWithText("on its own screen", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue("right edge ${line.boundsInRoot.right}", line.positionInRoot.x + line.size.width <= 320 - 16)
    }
}
