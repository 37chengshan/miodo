package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.VoiceCallPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** VOICE-CHAT P1: the call panel's states, its buttons and what TalkBack hears. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class VoiceCallGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private val approve = Waiting.Approve("M0 Inbox", "Test recipient", "Home at seven")
    private var ended = 0; private var allowed = 0; private var denied = 0; private var retried = 0

    private fun show(state: CallUi, muted: Boolean = false, onMute: () -> Unit = {}) = compose.setContent {
        CompositionLocalProvider(LocalTint provides Tint(false)) {
            VoiceCallPanel(state, { 0.5f }, muted, onMute, { ended++ }, { allowed++ }, { denied++ }, { retried++ })
        }
    }

    @Test fun eachStateSaysWhatItIsDoing() {
        var s by mutableStateOf<CallUi>(CallUi.Listening())
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false)) { VoiceCallPanel(s, { 0f }, false, {}, {}, {}, {}, {}) } }
        val expect = listOf(CallUi.Listening() to "Listening", CallUi.Thinking to "Thinking", CallUi.Speaking("Hi") to "Miodo is speaking",
            CallUi.Confirm(approve, true) to "Waiting for you", CallUi.Verifying to "Finish the system check", CallUi.Finished("Sent.") to "Done",
            CallUi.Problem("Lost it", true) to "Something went wrong")
        for ((state, word) in expect) {
            s = state; compose.waitForIdle()
            val node = compose.onNodeWithText(word).fetchSemanticsNode()
            assertEquals("$word is a polite live region", androidx.compose.ui.semantics.LiveRegionMode.Polite, if (SemanticsProperties.LiveRegion in node.config) node.config[SemanticsProperties.LiveRegion] else null)
        }
    }

    @Test fun endIsAlwaysThereAndCalls() {
        show(CallUi.Thinking)
        compose.onNodeWithContentDescription("End voice chat").performClick()
        assertEquals(1, ended)
    }

    @Test fun confirmShowsTheApprovalCardWhoseButtonsWork() {
        show(CallUi.Confirm(approve, true))
        compose.onNodeWithText("Test recipient").assertExists()
        compose.onNodeWithText("Say “send it”, or tap below").assertExists()
        compose.onNode(hasText("Don’t allow") and hasClickAction()).performClick()
        assertEquals(1, denied)
    }

    @Test fun canDenyAfterCallTransitionsToApproval() {
        var state by mutableStateOf<CallUi>(CallUi.Speaking("Checking the draft"))
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                VoiceCallPanel(state, { 0f }, false, {}, {}, {}, { denied++ }, {})
            }
        }
        compose.onNodeWithText("Checking the draft").assertExists()
        state = CallUi.Confirm(approve, false)
        compose.onNodeWithText("Waiting for you").assertExists()
        compose.onNode(hasText("Don’t allow") and hasClickAction()).performClick()
        assertEquals(1, denied)
    }

    @Test fun whatYouSaidStaysAboveTheAnswer() {
        var s by mutableStateOf<CallUi>(CallUi.Listening("Text Mom I'm late"))
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false)) { VoiceCallPanel(s, { 0f }, false, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Text Mom I'm late").assertExists()
        s = CallUi.Thinking; compose.waitForIdle()
        compose.onNodeWithText("“Text Mom I'm late”").assertExists()
        s = CallUi.Speaking("Sure, sending it now"); compose.waitForIdle()
        compose.onNodeWithText("“Text Mom I'm late”").assertExists()
        compose.onRoot().captureToImage().asAndroidBitmap().let { b ->
            java.io.File("build/gate-shots").mkdirs()
            java.io.FileOutputStream("build/gate-shots/call-echo-en.png").use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        s = CallUi.Listening(); compose.waitForIdle()
        compose.onNodeWithText("“Text Mom I'm late”").assertDoesNotExist()
    }

    @Test fun noApprovalCardOutsideConfirm() {
        show(CallUi.Speaking("OK"))
        compose.onNodeWithText("Test recipient").assertDoesNotExist()
    }

    @Test fun retryOnlyWhenTheProblemAllowsIt() {
        show(CallUi.Problem("Lost it", retry = false))
        compose.onNodeWithContentDescription("Try again").assertDoesNotExist()
    }

    @Test fun retryCallsBack() {
        show(CallUi.Problem("Lost it", retry = true))
        compose.onNodeWithContentDescription("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test fun mutedListeningSaysMuted() {
        show(CallUi.Listening(), muted = true)
        compose.onNodeWithText("Muted").assertExists()
        compose.onNodeWithText("Listening").assertDoesNotExist()
    }

    @Test fun everyButtonIsAtLeast48dp() {
        show(CallUi.Problem("Lost it", true))
        val small = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            val d = it.layoutInfo.density.density; it.size.width / d < 47.5f || it.size.height / d < 47.5f }
        assertTrue("under 48dp: ${small.map { it.config }}", small.isEmpty())
    }
}
