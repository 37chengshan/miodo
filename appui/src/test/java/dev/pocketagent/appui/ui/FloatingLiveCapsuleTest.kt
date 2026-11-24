package dev.pocketagent.appui.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 5560, 11-24: with the keyboard up the capsule lay over the task card, repeating the step the card says. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FloatingLiveCapsuleTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inTheAppTheCapsuleDoesNotRepeatTheCardsStep() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FloatingLive(null, null, LiveStatus("点了「关于手机」", needsYou = false), {}, 0.dp, 0.dp, compact = true)
        }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("点了「关于手机」", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun outsideTheAppTheCapsuleSaysTheStep() {
        compose.mainClock.autoAdvance = false
        compose.setContent { LiveCapsule(LiveStatus("点了「关于手机」", needsYou = false), {}) }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithText("点了「关于手机」", useUnmergedTree = true).assertExists()
    }
}
