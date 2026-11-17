package dev.pocketagent.appui.gate

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import dev.pocketagent.appui.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The back button on settings' pages says what it is (it was read as an unlabeled button). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class LabelGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    @Test fun aSettingsSubPageHasALabelledBackButton() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        compose.onNode(hasClickAction() and hasText(gate.context.getString(R.string.settings_about))).performClick()
        gate.settle(1_500)
        assertEquals("the back button on About", 1,
            compose.onAllNodes(hasClickAction() and hasContentDescription(gate.context.getString(R.string.cd_back))).fetchSemanticsNodes().size)
    }
}
