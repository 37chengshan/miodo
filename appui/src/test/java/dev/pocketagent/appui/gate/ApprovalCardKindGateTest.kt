package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.ApprovalCard
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 11-22: a sensitive tap that sends nothing gets a card naming the control, not a "before sending" card. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class ApprovalCardKindGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private fun show(a: Waiting.Approve, shot: String) {
        compose.setContent { CompositionLocalProvider(LocalTint provides Tint(false)) { ApprovalCard(a, {}, {}) } }
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$shot.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun aTapThatSendsNothingNamesTheControl() {
        show(Waiting.Approve("M0 Inbox", "", "", send = false, action = "删除聊天"), "approval-tap-zh")
        compose.onNodeWithText("点之前确认").assertExists()
        compose.onNodeWithText("删除聊天").assertExists()
        compose.onNodeWithText("发给").assertDoesNotExist()
        compose.onNodeWithText("发送前确认").assertDoesNotExist()
    }

    @Test fun aSendStillShowsRecipientAndMessage() {
        show(Waiting.Approve("M0 Inbox", "测试收件人", "AndroidWifi"), "approval-send-zh")
        compose.onNodeWithText("发送前确认").assertExists()
        compose.onNodeWithText("测试收件人").assertExists()
        compose.onNodeWithText("要点").assertDoesNotExist()
    }

    @Config(qualifiers = "en-w411dp-h891dp-xxhdpi")
    @Test fun theEnglishCardReadsTheSameWay() {
        show(Waiting.Approve("M0 Inbox", "", "", send = false, action = "Delete chat"), "approval-tap-en")
        compose.onNodeWithText("Check before tapping").assertExists()
        compose.onNodeWithText("Delete chat").assertExists()
    }
}
