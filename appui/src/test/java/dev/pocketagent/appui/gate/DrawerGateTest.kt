package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import dev.pocketagent.appui.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** AUDIT B1 regression: with the drawer open, its settings entry must open settings (MO15 once covered every tap). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class DrawerGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    @Test fun drawerSettingsOpensSettings() {
        gate.launch("skipWelcome" to true, "page" to "drawer")
        val title = gate.context.getString(R.string.settings)
        val before = compose.onAllNodesWithText(title).fetchSemanticsNodes().size
        val agent = gate.context.getString(R.string.agent_name)
        compose.onNode(hasClickAction() and hasAnyDescendant(hasText(agent)), useUnmergedTree = true).performClick()
        gate.settle(1_500)
        assertTrue("settings title should appear after tapping the drawer's settings entry",
            compose.onAllNodesWithText(title).fetchSemanticsNodes().size > before)
    }
}
