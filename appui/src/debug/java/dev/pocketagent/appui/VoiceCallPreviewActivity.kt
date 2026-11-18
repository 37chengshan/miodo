package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.ui.CallUi
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.VoiceCallPanel
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.sin

/** Debug only: the voice call panel in each state (--ei state N), with a fake sound level. Tapping retry/mute steps through. */
class VoiceCallPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val zh = resources.configuration.locales[0].language.startsWith("zh")
        val a = if (zh) Waiting.Approve("M0 Inbox", "测试收件人", "我今晚七点到家") else Waiting.Approve("M0 Inbox", "Test recipient", "I'll be home at seven tonight")
        val states = listOf(
            CallUi.Listening(), CallUi.Listening(if (zh) "给测试收件人发条消息，说我今晚" else "Text the test recipient that I'll be"),
            CallUi.Thinking, CallUi.Speaking(if (zh) "好的，我给测试收件人发：我今晚七点到家。" else "OK, I'll text the test recipient: I'll be home at seven tonight."),
            CallUi.Confirm(a, false), CallUi.Confirm(a, true), CallUi.Verifying,
            CallUi.Finished(if (zh) "发出去了。" else "Sent."), CallUi.Problem(if (zh) "网络断了，没听清。" else "The network dropped, I didn't catch that.", true),
        )
        var i by mutableIntStateOf(intent.getIntExtra("state", 0).coerceIn(0, states.lastIndex))
        setContent {
            CompositionLocalProvider(LocalTint provides Tint(isSystemInDarkTheme())) {
                var muted by remember { mutableStateOf(false) }
                var t by remember { mutableFloatStateOf(0f) }
                LaunchedEffect(Unit) { while (true) { t += 0.05f; delay(16) } }
                VoiceCallPanel(states[i], level = { abs(sin(t * 2.1f)) * 0.7f + 0.15f * abs(sin(t * 7.3f)) }, muted = muted,
                    onMute = { muted = !muted }, onEnd = { i = (i + 1) % states.size }, onAllow = { i = 6 }, onDeny = { i = 0 }, onRetry = { i = 0 })
            }
        }
    }
}
