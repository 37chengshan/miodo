package dev.pocketagent.appui.gate

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ApprovalCard
import dev.pocketagent.appui.ui.HOLD_TO_ALLOW_MS
import dev.pocketagent.appui.ui.HoldToAllowButton
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** tt 11-27: Allow on the approval cards takes Poki's 0.7 s hold; a tap, or a hold cut short, allows nothing. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class HoldToAllowGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private var allowed = 0

    private fun show(enabled: Boolean = true) {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                HoldToAllowButton("按住允许", "允许", Color.Blue, Color.White, Modifier, enabled, identity = 1L) { allowed++ }
            }
        }
        compose.waitForIdle()
    }

    private fun hold(ms: Long) {
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("允许").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(ms)
        compose.onNodeWithContentDescription("允许").performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    @Test fun aTapAllowsNothing() { show(); hold(120); assertEquals(0, allowed) }

    @Test fun aHoldCutShortAllowsNothing() { show(); hold(HOLD_TO_ALLOW_MS - 150L); assertEquals(0, allowed) }

    @Test fun aFullHoldAllowsOnce() { show(); hold(HOLD_TO_ALLOW_MS + 150L); assertEquals(1, allowed) }

    @Test fun holdingOnAfterItFilledStillAllowsOnce() { show(); hold(HOLD_TO_ALLOW_MS * 3L); assertEquals(1, allowed) }

    @Test fun talkBackActivatesItDirectly() {
        show()
        compose.onNodeWithContentDescription("允许").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, allowed)
    }

    @Test fun aClosedWindowIgnoresTheHold() { show(enabled = false); hold(HOLD_TO_ALLOW_MS + 150L); assertEquals(0, allowed) }

    @Test fun theApprovalCardUsesTheHold() {
        var cardAllowed = 0
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                ApprovalCard(Waiting.Approve("M0 Inbox", "测试收件人", "你好"), {}, { cardAllowed++ })
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val node = compose.onNodeWithContentDescription("允许并解锁")
        node.performTouchInput { down(center) }; compose.mainClock.advanceTimeBy(120); node.performTouchInput { up() }
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        assertEquals(0, cardAllowed)
        compose.mainClock.autoAdvance = false
        node.performTouchInput { down(center) }; compose.mainClock.advanceTimeBy(HOLD_TO_ALLOW_MS + 150L); node.performTouchInput { up() }
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        assertEquals(1, cardAllowed)
    }

    /** GPT review F-2: a request swapped in under the finger is never allowed by the hold that began on the old one. */
    @Test fun aSwapUnderTheFingerAllowsNeitherRequest() {
        var shown by mutableStateOf(Waiting.Approve("M0 Inbox", "甲", "你好"))
        val answered = mutableListOf<Long>()
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                val w = shown
                ApprovalCard(w, {}, { answered += w.requestId })
            }
        }
        compose.waitForIdle()
        val first = shown.requestId
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("允许并解锁").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(400)
        shown = Waiting.Approve("M0 Inbox", "乙", "转账")            // B replaces A mid-hold
        compose.mainClock.advanceTimeBy(HOLD_TO_ALLOW_MS.toLong())
        compose.onNodeWithContentDescription("允许并解锁").performTouchInput { up() }
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        assertEquals(emptyList<Long>(), answered)
        // B still takes its own full hold, and then exactly once.
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("允许并解锁").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(HOLD_TO_ALLOW_MS + 150L)
        compose.onNodeWithContentDescription("允许并解锁").performTouchInput { up() }
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        assertEquals(listOf(shown.requestId), answered)
        check(shown.requestId != first)
    }

    @Test fun theCardGoingAwayMidHoldAllowsNothing() {
        var visible by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                if (visible) HoldToAllowButton("按住允许", "允许", Color.Blue, Color.White, Modifier, true, identity = 7L) { allowed++ }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("允许").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(400)
        visible = false
        compose.mainClock.advanceTimeBy(HOLD_TO_ALLOW_MS.toLong())
        compose.mainClock.autoAdvance = true; compose.waitForIdle()
        assertEquals(0, allowed)
    }
}
