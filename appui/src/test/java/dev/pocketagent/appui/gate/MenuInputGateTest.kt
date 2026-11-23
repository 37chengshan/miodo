package dev.pocketagent.appui.gate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.MenuPopup
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.positionedAt
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * CHATS-FIX1 item 1 (OCR high), at the level where the rule lives: a menu that is on its way out must not
 * take input.
 *
 * The drawer's "delete" is one of five menus drawn through [MenuPopup]; the tap that dismissed a menu could
 * land on an item that was still fading over the row, and for the drawer that permanently deleted the
 * conversation. Every call site gets the rule here instead of repeating a guard.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class MenuInputGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    @Test
    fun aFadingMenuTakesNoTap() {
        var visible by mutableStateOf(true)
        var taps = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                MenuPopup(
                    visible = visible,
                    onDismissRequest = {},
                    // Over a fixed spot, so the item is where the test taps whatever the window size.
                    positioner = positionedAt { _, _, _, _ -> IntOffset(40, 40) },
                    origin = TransformOrigin(1f, .5f),
                ) {
                    Box(Modifier.size(120.dp).clickable { taps++ }) { BasicText("删除") }
                }
            }
        }
        compose.mainClock.advanceTimeBy(300) // fully arrived
        compose.onAllNodes(hasText("删除")).onFirst().performClick()
        assertEquals("an open menu takes its taps", 1, taps)

        visible = false
        // Mid-exit: the quick spring takes ~230 ms to leave, so the popup is still drawn here — that is the trap.
        compose.mainClock.advanceTimeBy(60)
        assertEquals("the item is still composed while it fades", 1, compose.onAllNodes(hasText("删除")).fetchSemanticsNodes().size)
        compose.onAllNodes(hasText("删除")).onFirst().performClick()
        assertEquals("a menu on its way out must not take the tap", 1, taps)

        // And once the exit is over it is gone for good.
        compose.mainClock.advanceTimeBy(400)
        assertEquals(0, compose.onAllNodes(hasText("删除")).fetchSemanticsNodes().size)
    }
}
