package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.ui.DotMode
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.PreviewScript
import dev.pocketagent.appui.ui.ThinkingDots
import dev.pocketagent.appui.ui.ThoughtRow
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.dotModeForStep
import kotlinx.coroutines.delay

/**
 * Debug only:
 * - Default (`--es mode legacy`): the thinking row's states, with the live one streaming a scripted reasoning.
 * - Grok parity showcase (`--es mode grok`): cycles through the exact Grok timeline (icon-only intro -> 正在思考 ->
 *   搜索中 m6mini [Scanning] -> 搜索中 M6Mini [Working] -> Searching for info [Thinking] ->
 *   Summarizing details [Summarizing] -> 深度推演 [Spinning] -> 等待确认 [Waiting]) plus enlarged 7-state inspection grid.
 */
class ThinkingPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val mode = intent.getStringExtra("mode") ?: "grok"
        val darkOverride = if (intent.hasExtra("dark")) intent.getBooleanExtra("dark", false) else null
        val zh = resources.configuration.locales[0].language.startsWith("zh")
        val script = if (zh) ZH else EN

        setContent {
            val t = Tint(darkOverride ?: isSystemInDarkTheme())
            CompositionLocalProvider(LocalTint provides t) {
                if (mode == "big") {
                    // Comparison capture: one mark, large, on plain white, the same framing as the Grok crop.
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.Center) {
                        ThinkingDots(Color.Black, size = 200.dp, mode = if (intent.getStringExtra("dots") == "searching") DotMode.Searching else DotMode.Thinking)
                    }
                } else if (mode == "legacy") {
                    LegacyThinkingPreview(script)
                } else {
                    GrokMultiStateThinkingPreview(script)
                }
            }
        }
    }

    @Composable
    private fun GrokMultiStateThinkingPreview(script: String) {
        val t = LocalTint.current
        data class Stage(val durationMs: Long, val label: String?, val mode: DotMode, val reasoning: String)

        val stages = remember(script) {
            listOf(
                Stage(2_600L, null, DotMode.Thinking, ""), // Icon-only intro
                Stage(2_400L, "正在思考", DotMode.Thinking, script.take(40)),
                Stage(2_600L, "搜索中 m6mini", dotModeForStep("搜索中 m6mini"), script.take(70)),
                Stage(2_600L, "打开微信", dotModeForStep("打开微信"), script.take(90)),
                Stage(2_600L, "Searching for information on M6 mini", DotMode.Thinking, script.take(110)),
                Stage(2_800L, "Summarizing the Mac mini M6 details", dotModeForStep("Summarizing the Mac mini M6 details"), script),
            )
        }
        var stageIdx by remember { mutableIntStateOf(0) }
        var cycleStart by remember { mutableLongStateOf(System.currentTimeMillis()) }

        LaunchedEffect(stages) {
            while (true) {
                val cur = stages[stageIdx]
                delay(cur.durationMs)
                val next = (stageIdx + 1) % stages.size
                if (next == 0) cycleStart = System.currentTimeMillis()
                stageIdx = next
            }
        }

        val cur = stages[stageIdx]
        Column(
            Modifier
                .fillMaxSize()
                .background(t.page)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Mock user prompt bubble matching Grok layout
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(t.fill)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    BasicText("你好，搜一下m6mini", style = TextStyle(color = t.label, fontSize = 15.sp))
                }
            }

            // Primary live Grok-style status line with real 240ms vertical roll + 380ms dot morph
            ThoughtRow(
                text = cur.reasoning,
                startedAt = cycleStart,
                endedAt = null,
                timed = false,
                liveLabel = cur.label,
                liveMode = cur.mode,
            )

            // Enlarged 7-state inspection grid for crisp side-by-side frame verification
            Spacer(Modifier.height(12.dp))
            BasicText(
                "Grok's two paces + done (enlarged 40dp)",
                style = TextStyle(color = t.secondaryLabel, fontSize = 13.sp, fontWeight = FontWeight.Medium),
            )
            val allModes = DotMode.entries.map { it to it.name }
            allModes.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEach { (m, name) ->
                        Row(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.card)
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ThinkingDots(t.label, size = 40.dp, mode = m)
                            BasicText(name, style = TextStyle(color = t.label, fontSize = 12.sp))
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }

    @Composable
    private fun LegacyThinkingPreview(script: String) {
        val t = LocalTint.current
        val start = remember { System.currentTimeMillis() }
        var streamed by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            val ticker = PreviewScript(script) { streamed = it }
            while (true) ticker.frame(withFrameMillis { it })
        }
        Column(Modifier.fillMaxSize().background(t.page).systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            ThoughtRow(streamed, start, null, liveStreamPreview = true)
            ThoughtRow("", start, null)
            ThoughtRow(script, start, start + 4_200)
            ThoughtRow("", start, start + 1_300)
        }
    }

    private companion object {
        const val ZH = "我们需要规划一个 Android 任务。用户要给测试收件人发消息，说今晚七点到家。目前只支持 M0 Inbox，所以用它。收件人是「测试收件人」。正文写「我今晚七点到家」。步骤：打开 M0 Inbox，找到收件人，填写正文，等主人确认后发送。"
        const val EN = "We need to plan one Android task. The user wants to text the test recipient that they will be home at seven. Only M0 Inbox is supported, so use it. The recipient is the test recipient. The body is: I'll be home at seven tonight. Steps: open M0 Inbox, find the recipient, write the message, then send once the owner approves."
    }
}
