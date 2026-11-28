package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.Bubble
import dev.pocketagent.appui.ui.BubbleActions
import dev.pocketagent.appui.ui.BubbleMenu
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

/** Figma A (tt 11-28): the long-press menu on a reply lists copy, select, ask again, read aloud, share (and reply). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class BubbleMenuGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    @Test fun aReplysMenuOffersAskAgainAndReadAloud() {
        var asked = 0
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(false)) {
                Box(Modifier.fillMaxSize().background(Tint(false).page).padding(16.dp)) {
                    Bubble("周末两天都是晴天，周六最高 20°", outgoing = false, onReply = {}, onAskAgain = { asked++ })
                }
            }
        }
        compose.onNodeWithText("周末两天都是晴天，周六最高 20°").performTouchInput { longClick() }
        compose.waitForIdle()
        listOf("回复", "复制", "选择文字", "朗读", "分享").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("从这里重问").performClick()
        assertEquals(1, asked)
    }

    /** The popup window is not captured under Robolectric, so the card is drawn on its own for the shot. */
    @Test fun theCardShot() {
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                for (dark in listOf(false, true)) CompositionLocalProvider(LocalTint provides Tint(dark)) {
                    Box(Modifier.background(Tint(dark).page).padding(24.dp)) {
                        BubbleMenu(BubbleActions(reply = {}, copy = {}, selectText = {}, askAgain = {}, readAloud = {}, share = {})) {}
                    }
                }
            }
        }
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/bubble-menu.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
