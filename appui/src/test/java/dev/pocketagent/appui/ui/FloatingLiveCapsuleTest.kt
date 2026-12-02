package dev.pocketagent.appui.ui

import android.graphics.Bitmap
import android.view.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.LiveStream
import dev.pocketagent.appui.R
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
    private val ctx: android.content.Context = ApplicationProvider.getApplicationContext()

    private class IdleStream : LiveStream {
        override val width: Int = 720
        override val height: Int = 1600
        override fun attach(surface: Surface) {}
        override fun detach(surface: Surface) {}
        override fun setFps(fps: Int) {}
    }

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

    /** U18: before a real non-blank frame arrives, FloatingLive stays a compact capsule instead of a blank box. */
    @Test fun floatingLiveStaysCapsuleUntilRealFrameArrives() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FloatingLive(
                frame = null,
                stream = IdleStream(),
                status = LiveStatus("打开微信", needsYou = false),
                onOpen = {},
                topInset = 0.dp,
                bottomInset = 0.dp,
                compact = false,
            )
        }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithContentDescription(ctx.getString(R.string.live_expand)).assertExists()
        compose.onNodeWithContentDescription(ctx.getString(R.string.live_collapse)).assertDoesNotExist()
    }

    /** U18: once a real non-blank frame is available, FloatingLive opens into the live mini window. */
    @Test fun floatingLiveExpandsOnceRealFrameArrives() {
        compose.mainClock.autoAdvance = false
        val frame = LiveFrame(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), seq = 1L, displayId = 7)
        compose.setContent {
            FloatingLive(
                frame = frame,
                stream = null,
                status = LiveStatus("打开微信", needsYou = false),
                onOpen = {},
                topInset = 0.dp,
                bottomInset = 0.dp,
                compact = false,
            )
        }
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithContentDescription(ctx.getString(R.string.live_collapse)).assertExists()
    }
}
