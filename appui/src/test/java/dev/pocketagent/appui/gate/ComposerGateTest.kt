package dev.pocketagent.appui.gate

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertTrue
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
 * AUDIT C1: the whole glass capsule opens the keyboard, not only the text line. On the phone only the middle
 * worked; the emulator probe missed at the left edge, next to the plus.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ComposerGateTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val gate = Gate(compose)
    @After fun tearDown() = gate.close()

    private fun focused() = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config.getOrElse(SemanticsProperties.Focused) { false }

    private fun tapAndCheck(where: String, at: (field: androidx.compose.ui.geometry.Rect, plus: androidx.compose.ui.geometry.Rect, dp: Float) -> Offset) {
        gate.launch("skipWelcome" to true)
        gate.dropFocus()
        val dp = gate.context.resources.displayMetrics.density
        val field = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val plus = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_add))).fetchSemanticsNode().boundsInRoot
        assertEquals("starts unfocused", false, focused())
        compose.onNode(isRoot()).performTouchInput { click(at(field, plus, dp)) }
        gate.settle(500)
        assertEquals("a tap $where should focus the composer", true, focused())
        gate.close()
    }

    /** Control: the text line itself always worked; if this fails the taps are not landing. */
    @Test fun theTextLineFocuses() = tapAndCheck("on the text line") { f, _, _ -> f.center }

    /** 6 dp, not 4: the plus's own touch area reaches 4 dp past its 40 dp circle (the 48 dp minimum). */
    @Test fun theGapNextToThePlusFocuses() = tapAndCheck("between the plus and the text") { f, p, dp -> Offset(p.right + 6 * dp, f.center.y) }

    @Test fun theCapsuleAboveTheTextFocuses() = tapAndCheck("on the capsule above the text line") { f, _, dp -> Offset(f.left + 20 * dp, f.top - 6 * dp) }

    @Test fun theCapsuleBelowTheTextFocuses() = tapAndCheck("on the capsule below the text line") { f, _, dp -> Offset(f.center.x, f.bottom + 6 * dp) }

    /**
     * tt 11-28 (Figma A, GPT's box) + tt 11-29 (Muse / ChatGPT, "对话框为什么这么大"): a one-line draft keeps the single
     * 48 dp pill with the send button beside it; only a draft that wraps makes two rows — the text gets the whole width
     * and the buttons sit under it.
     */
    @Test fun aWrappingDraftMakesTwoRows() {
        gate.launch("skipWelcome" to true)
        gate.dropFocus()
        val dp = gate.context.resources.displayMetrics.density
        val oneRow = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val plus = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_add))).fetchSemanticsNode().boundsInRoot
        assertTrue("one row: the plus is beside the text", plus.right <= oneRow.left + 1)
        compose.onNode(hasSetTextAction()).performTextInput("发截图")
        gate.settle(800)
        val short = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val sendShort = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_send))).fetchSemanticsNode().boundsInRoot
        assertTrue("one line: send sits beside the text, not under it", sendShort.left >= short.right - 1)
        assertTrue("one line: the pill stays one row (${short.height / dp} dp)", short.height <= 48 * dp)
        compose.onNode(hasSetTextAction()).performTextInput("，帮我把今天的截图都发到电脑上，再把相册里昨天拍的三张照片整理到一个新的文件夹里")
        gate.settle(800)
        val field = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val send = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_send))).fetchSemanticsNode().boundsInRoot
        val plus2 = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_add))).fetchSemanticsNode().boundsInRoot
        assertTrue("two rows: send (top ${send.top}) sits under the text (bottom ${field.bottom})", send.top >= field.bottom - 2 * dp)
        assertTrue("two rows: the text starts where the plus used to be, not after it", field.left < plus.right)
        assertTrue("two rows: the plus is under the text too", plus2.top >= field.bottom - 2 * dp)
    }

    /** U11: launching home must never auto-focus the composer or pop the soft keyboard. */
    @Test fun homeStartsUnfocusedAndManifestHidesKeyboard() {
        gate.launch("skipWelcome" to true)
        assertEquals("home must not auto-focus the input field on entry", false, focused())
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "MainActivity must hide the soft keyboard by default",
            manifest.contains("android:windowSoftInputMode=\"stateAlwaysHidden|adjustResize\""),
        )
    }

    /** U11: the voice-call button and the send button occupy distinct slots so tapping send never starts a call. */
    @Test fun voiceCallAndSendNeverShareTheSameSpot() {
        gate.launch("skipWelcome" to true)
        gate.dropFocus()
        val voice = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_voice_call))).fetchSemanticsNode().boundsInRoot
        val sendEmpty = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_send))).fetchSemanticsNode().boundsInRoot
        assertTrue("voice call (${voice.right}) must sit to the left of send (${sendEmpty.left})", voice.right <= sendEmpty.left + 1f)
        compose.onNode(hasSetTextAction()).performTextInput("查订单")
        gate.settle(500)
        val sendFilled = compose.onNode(hasContentDescription(gate.context.getString(R.string.cd_send))).fetchSemanticsNode().boundsInRoot
        assertEquals("send keeps the exact same horizontal slot when typing", sendEmpty.left, sendFilled.left, 2f)
        assertTrue("voice call never overlaps send", voice.right <= sendFilled.left + 1f)
    }
}
