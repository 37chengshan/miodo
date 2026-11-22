package dev.pocketagent.appui.gate

import android.provider.Settings
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import dev.pocketagent.appui.R
import org.junit.After
import org.junit.Assert.assertEquals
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
        compose.onAllNodes(hasClickAction() and hasContentDescription(title)).onLast().performClick()
        gate.settle(1_500)
        assertTrue("settings title should appear after tapping the drawer's settings entry",
            compose.onAllNodesWithText(title).fetchSemanticsNodes().size > before)
    }

    @Test fun drawerSettingsRespondsToTouchWithAnimationsOff() {
        val resolver = gate.context.contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val previous = Settings.Global.getString(resolver, key)
        Settings.Global.putFloat(resolver, key, 0f)
        try {
            gate.launch("skipWelcome" to true, "page" to "drawer")
            val label = gate.context.getString(R.string.settings)
            val before = compose.onAllNodesWithText(label).fetchSemanticsNodes().size
            compose.onAllNodes(hasClickAction() and hasContentDescription(label)).onLast().performTouchInput { click() }
            gate.settle()
            assertTrue(compose.onAllNodesWithText(label).fetchSemanticsNodes().size > before)
        } finally {
            Settings.Global.putString(resolver, key, previous)
        }
    }

    /** AUDIT B2: the gear and the picture open settings; the name between them is not a button. */
    @Test fun onlyThePictureAndTheGearAreButtons() {
        gate.launch("skipWelcome" to true, "page" to "drawer")
        val title = gate.context.getString(R.string.settings)
        val agent = gate.context.getString(R.string.agent_name)
        assertEquals("picture + gear", 2, compose.onAllNodes(hasClickAction() and hasContentDescription(title)).fetchSemanticsNodes().size)
        assertEquals("the name row is not one big button", 0,
            compose.onAllNodes(hasClickAction() and hasAnyDescendant(hasText(agent)), useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
