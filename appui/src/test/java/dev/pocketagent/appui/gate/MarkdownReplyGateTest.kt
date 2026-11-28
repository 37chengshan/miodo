package dev.pocketagent.appui.gate

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.Shaders
import dev.pocketagent.appui.ui.Bubble
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ReplyActions
import dev.pocketagent.appui.ui.Tint
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Figma A (tt 11-28): a reply is Markdown with an action row under it. Shots: build/gate-shots/reply-md-*.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-w411dp-h891dp-xxhdpi")
class MarkdownReplyGateTest {
    @get:Rule val compose = createComposeRule()
    @Before fun noShaders() { Shaders.enabled = false }

    private val reply = """
        发好了。明天上海**多云转小雨**，下午记得带伞：

        | 时段 | 天气 | 温度 |
        | --- | --- | --- |
        | 上午 | 多云 | 14–17° |
        | 下午 | 小雨 | 15–18° |
        | 晚上 | 阴 | 12–14° |

        - 微信里发的是一段文字总结，没有发截图
        - 后天转晴，降温 3°

        详情见 [天气网](https://example.com)，命令 `adb shell getprop`。
    """.trimIndent()

    private fun show(text: String, dark: Boolean, shot: String, streaming: Boolean = false, ask: () -> Unit = {}) {
        compose.setContent {
            CompositionLocalProvider(LocalTint provides Tint(dark)) {
                val t = Tint(dark)
                Column(Modifier.fillMaxWidth().background(t.page).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Bubble(text, outgoing = false, streaming = streaming)
                    if (!streaming) ReplyActions(text, onAskAgain = ask)
                }
            }
        }
        compose.waitForIdle()
        java.io.File("build/gate-shots").mkdirs()
        java.io.File("build/gate-shots/$shot.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun aReplyDrawsItsTableListAndBold() {
        show(reply, dark = false, shot = "reply-md-light")
        compose.onNodeWithText("15–18°").assertExists()
        compose.onNodeWithText("后天转晴，降温 3°").assertExists()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
        compose.onNodeWithText("|", substring = true).assertDoesNotExist()
        compose.onNodeWithText("`", substring = true).assertDoesNotExist()
    }

    @Test fun darkToo() {
        show(reply, dark = true, shot = "reply-md-dark")
        compose.onNodeWithText("晚上").assertExists()
    }

    @Test fun theActionRowAsksAgain() {
        var asked = 0
        show(reply, dark = false, shot = "reply-md-actions", ask = { asked++ })
        listOf("复制", "朗读", "分享").forEach { compose.onNodeWithContentDescription(it).assertExists() }
        compose.onNodeWithContentDescription("从这里重问").performClick()
        assertEquals(1, asked)
    }

    @Test fun aHalfTableWhileStreamingStillDraws() {
        show("明天：\n\n| 时段 | 天气 |\n| --- | ---", dark = false, shot = "reply-md-streaming", streaming = true)
        compose.onNodeWithText("明天：").assertExists()
        compose.onNodeWithContentDescription("从这里重问").assertDoesNotExist()
    }
}
