package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.ThoughtRow
import dev.pocketagent.appui.ui.Tint
import kotlinx.coroutines.delay

/** Debug only: the thinking row's states, with the live one streaming a scripted reasoning (zh or en by locale). */
class ThinkingPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val zh = resources.configuration.locales[0].language.startsWith("zh")
        val script = if (zh) ZH else EN
        setContent {
            val t = Tint(isSystemInDarkTheme())
            CompositionLocalProvider(LocalTint provides t) {
                val start = remember { System.currentTimeMillis() }
                var streamed by remember { mutableStateOf("") }
                LaunchedEffect(Unit) { while (true) { for (piece in script.chunked(3)) { streamed += piece; delay(40) }; delay(1500); streamed = "" } }
                Column(Modifier.fillMaxSize().background(t.page).systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    ThoughtRow(streamed, start, null)
                    ThoughtRow("", start, null)
                    ThoughtRow(script, start, start + 4_200)
                    ThoughtRow("", start, start + 1_300)
                }
            }
        }
    }

    private companion object {
        const val ZH = "我们需要规划一个 Android 任务。用户要给测试收件人发消息，说今晚七点到家。目前只支持 M0 Inbox，所以用它。收件人是「测试收件人」。正文写「我今晚七点到家」。步骤：打开 M0 Inbox，找到收件人，填写正文，等主人确认后发送。"
        const val EN = "We need to plan one Android task. The user wants to text the test recipient that they will be home at seven. Only M0 Inbox is supported, so use it. The recipient is the test recipient. The body is: I'll be home at seven tonight. Steps: open M0 Inbox, find the recipient, write the message, then send once the owner approves."
    }
}
