package dev.pocketagent.m0c

import dev.pocketagent.m0c.shell.R

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.pocketagent.m0c.ui.Capsule
import dev.pocketagent.m0c.ui.CapsuleState
import dev.pocketagent.m0c.ui.DarkCapsule
import dev.pocketagent.m0c.ui.Fact
import dev.pocketagent.m0c.ui.LightCapsule
import dev.pocketagent.m0c.ui.LocalCapsuleColors

/**
 * Debug-only stress gallery for the capsule (not in release).
 * adb shell am start -n dev.pocketagent.m0c/.UiGalleryActivity --es state normal|long|unverified|working|done|failed|demo
 * demo plays a whole task: steps, the card asking for your yes, then done.
 */
class UiGalleryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = getString(R.string.capsule_fact_app)
        val to = getString(R.string.capsule_fact_recipient)
        val body = getString(R.string.capsule_fact_body)
        val en = resources.configuration.locales[0].language == "en"
        val s = if (en) Samples.EN else Samples.ZH
        val state = when (intent.getStringExtra("state")) {
            "long" -> CapsuleState.Review(listOf(Fact(app, s.app), Fact(to, s.longTo), Fact(body, s.longBody)))
            "unverified" -> CapsuleState.Review(listOf(Fact(app, s.app), Fact(to, null), Fact(body, s.body)))
            "working" -> CapsuleState.Working(s.step, 2, 4)
            "done" -> CapsuleState.Finished(true, if (en) "Sent to Su" else "已发给 苏")
            "failed" -> CapsuleState.Finished(false, if (en) "Couldn't find Su" else "没找到联系人 苏")
            else -> CapsuleState.Review(listOf(Fact(app, "M0 Inbox"), Fact(to, s.to), Fact(body, s.body)))
        }
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        setContent {
            Box(Modifier.fillMaxSize().background(if (dark) Color(0xFF111114) else Color(0xFFEDEDF0))) {
                FakeChat(dark)
                CompositionLocalProvider(LocalCapsuleColors provides if (dark) DarkCapsule else LightCapsule) {
                    Box(Modifier.align(Alignment.TopEnd).padding(top = 220.dp)) {
                        val shown = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(state) }
                        if (intent.getStringExtra("state") == "demo") androidx.compose.runtime.LaunchedEffect(Unit) {
                            val steps = if (en) listOf("Opening WeChat", "Finding “Su”", "Typing the message", "Sending") else listOf("打开微信", "找到「苏」", "输入消息", "发送")
                            while (true) {
                                steps.take(3).forEachIndexed { i, st -> shown.value = CapsuleState.Working(st, i + 1, 4); kotlinx.coroutines.delay(1600) }
                                shown.value = CapsuleState.Review(listOf(Fact(app, s.app), Fact(to, s.to), Fact(body, s.body))); kotlinx.coroutines.delay(3000)
                                shown.value = CapsuleState.Working(steps[3], 4, 4); kotlinx.coroutines.delay(1200)
                                shown.value = CapsuleState.Finished(true, if (en) "Sent to Su" else "已发给 苏"); kotlinx.coroutines.delay(1800)
                                shown.value = CapsuleState.Hidden; kotlinx.coroutines.delay(900)
                            }
                        }
                        Capsule(shown.value, onAllow = {}, onDeny = {}, onStop = {}, maxCardHeight = (resources.displayMetrics.heightPixels / resources.displayMetrics.density - 220 - 56).dp)
                    }
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun FakeChat(dark: Boolean) {
    val bubble = if (dark) Color(0xFF26262B) else Color(0xFFDCDCE0)
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Spacer(Modifier.height(80.dp))
        listOf(0.55f, 0.5f, 0.42f).forEach {
            Box(Modifier.fillMaxWidth(it).height(40.dp).background(bubble, RoundedCornerShape(12.dp)))
            Spacer(Modifier.height(20.dp))
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.fillMaxWidth().height(48.dp).background(bubble, RoundedCornerShape(10.dp)))
    }
}

/** Stress data. Engine-provided strings (step, facts) are not localized by the capsule itself. */
private class Samples(val app: String, val to: String, val body: String, val step: String, val longTo: String, val longBody: String) {
    companion object {
        val ZH = Samples(
            "微信", "苏", "明天见", "正在打开和 苏 的聊天…",
            "超长的群聊名字·周末一起去爬山的那群人（2026 秋季版）",
            "明天早上八点在南门集合，记得带水、雨衣和充电宝。如果下雨就改到下周六，我会提前一天在群里通知大家，有问题直接回复我。".repeat(2),
        )
        val EN = Samples(
            "WeChat", "Su", "See you tomorrow", "Opening the chat with Su…",
            "Weekend Hiking Crew — Autumn 2026 (the very long group name)",
            "Meet at the south gate at 8 a.m. tomorrow. Bring water, a raincoat and a power bank. If it rains we will move it to next Saturday and I will post in the group a day before. Reply to me if you have questions. ".repeat(2),
        )
    }
}
