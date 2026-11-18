package dev.pocketagent.appui.gate

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.pocketagent.appui.R
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** AUDIT-F-UI: the model page's choices and refusals are visible, without any network. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ModelPageGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun s(id: Int, vararg args: Any) = gate.context.getString(id, *args)
    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun field(label: Int) = compose.onNode(hasSetTextAction() and hasContentDescription(s(label)))
    private fun open() = gate.launch("skipWelcome" to true, "page" to "model")

    @Test fun pickingAProviderChangesWhereRequestsGo() {
        open()
        compose.onNode(hasClickAction() and hasText(s(R.string.mdl_provider))).performClick()
        gate.settle(800)
        compose.onAllNodesWithText("OpenRouter").onFirst().performClick()
        gate.settle(800)
        assertTrue("preview should follow the provider", shows("openrouter.ai/api/v1/chat/completions"))
    }

    @Test fun aBadAddressIsSaidAndSaveIsOff() {
        open()
        field(R.string.model_url).performTextInput("ftp://x")
        gate.settle(300)
        assertTrue(shows(s(R.string.mdl_bad_address)))
        compose.onAllNodesWithText(s(R.string.save)).onFirst().assertIsNotEnabled()
    }

    @Test fun aRefusedSaveShowsWhy() {
        open()
        field(R.string.model_key).performTextReplacement("sk-test with space")
        compose.onAllNodesWithText(s(R.string.save)).onFirst().performClick()
        // The refusal is posted after the save coroutine runs; poll instead of trusting one fixed wait.
        var seen = false
        repeat(20) { if (!seen) { gate.settle(100); seen = shows(s(R.string.mdl_key_chars)) } }
        assertTrue("the save problem must be on screen", seen)
    }

    @Test fun testingWithoutAKeyAsksForOne() {
        open()
        compose.onAllNodesWithText(s(R.string.model_test)).onFirst().performClick()
        gate.settle(500)
        assertTrue(shows(s(R.string.mdl_need_key)))
    }
}
