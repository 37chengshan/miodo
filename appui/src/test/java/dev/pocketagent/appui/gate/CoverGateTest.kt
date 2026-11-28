package dev.pocketagent.appui.gate

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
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

/**
 * AUDIT C6: a settings field row focuses on a tap anywhere in it, not only on the text line.
 * AUDIT BCD (new): with settings over it, the chat underneath is gone from the semantics tree (TalkBack).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class CoverGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    // Not the first field: Robolectric hands focus back to the first text field on any tap, which would pass by itself.
    // The fully custom provider form (model settings A): its address field, the third field on the page.
    private fun url() = compose.onNode(hasSetTextAction() and hasContentDescription(gate.context.getString(R.string.ma_address)))
    private fun focused() = url().fetchSemanticsNode().config.getOrElse(SemanticsProperties.Focused) { false }

    private fun tapRow(where: String, at: (field: androidx.compose.ui.geometry.Rect, dp: Float) -> Offset) {
        gate.launch("skipWelcome" to true, "page" to "model")
        listOf(R.string.ma_providers, R.string.ma_add_provider, R.string.ma_tab_custom).forEach {
            compose.onNode(androidx.compose.ui.test.hasText(gate.context.getString(it)) and androidx.compose.ui.test.hasClickAction()).performClick()
            gate.settle(700)
        }
        gate.dropFocus()
        val dp = gate.context.resources.displayMetrics.density
        val f = url().fetchSemanticsNode().boundsInRoot
        assertEquals("starts unfocused", false, focused())
        compose.onNode(isRoot()).performTouchInput { click(at(f, dp)) }
        gate.settle(500)
        assertEquals("a tap $where should focus the field", true, focused())
    }

    /** Control: the text line itself. */
    @Test fun theTextLineFocuses() = tapRow("on the text line") { f, _ -> f.center }

    // A one-line field's own touch area already reaches ~13 dp above and below it (the 48 dp minimum), so these probe past that.
    @Test fun theLabelFocuses() = tapRow("on the row's label") { f, dp -> Offset(f.left + 8 * dp, f.top - 18 * dp) }

    @Test fun theLeftPaddingFocuses() = tapRow("on the row's left padding") { f, dp -> Offset(f.left - 10 * dp, f.center.y) }

    private fun chatPlusCount() = compose.onAllNodes(hasContentDescription(gate.context.getString(R.string.cd_add))).fetchSemanticsNodes().size

    /** Control: with nothing over it, the chat's plus is reachable. */
    @Test fun theChatIsReachableWhenUncovered() {
        gate.launch("skipWelcome" to true)
        assertEquals(1, chatPlusCount())
    }

    @Test fun theChatIsHiddenUnderSettings() {
        gate.launch("skipWelcome" to true, "page" to "settings")
        gate.settle(1_500)
        assertEquals("the chat under settings must not be in the semantics tree", 0, chatPlusCount())
    }
}
