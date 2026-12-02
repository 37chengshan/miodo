package dev.pocketagent.appui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.ui.AsciiRecordingCard
import dev.pocketagent.appui.ui.AsciiStageMode
import dev.pocketagent.appui.ui.AsciiVoiceStage
import dev.pocketagent.appui.ui.BarPhase
import dev.pocketagent.appui.ui.LocalTint
import dev.pocketagent.appui.ui.Tint
import dev.pocketagent.appui.ui.VoiceMorphButtonMode
import dev.pocketagent.appui.ui.VoiceStageBadge
import dev.pocketagent.appui.ui.VoiceStageMorphButton
import dev.pocketagent.appui.ui.VoiceStagePalette
import dev.pocketagent.appui.ui.VoiceWaveVariant
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.sin

/**
 * Debug-only full-motion showcase activity for side-by-side comparison against `tt-reference.mp4`.
 *
 * Extras:
 * - `--es lang en|zh` (default `en`)
 * - `--es mode both|single|card` (default `both`: top Variant A ASCII + bottom Variant B Pixel)
 * - `--es variant ascii|pixel` (used when `mode` is `single` or `card`, default `ascii`)
 */
class AsciiVoicePreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val lang = intent.getStringExtra("lang") ?: "en"
        val mode = intent.getStringExtra("mode") ?: "both"
        val variant = VoiceWaveVariant.fromWire(intent.getStringExtra("variant"))
        val isZh = lang.startsWith("zh", ignoreCase = true)

        setContent {
            CompositionLocalProvider(LocalTint provides Tint(true)) {
                VoicePreviewHarness(isZh = isZh, layoutMode = mode, singleVariant = variant)
            }
        }
    }
}

private val EN_ASR_STEPS = listOf(
    1_150L to "Remind me",
    1_750L to "Remind me to call",
    2_350L to "Remind me to call Maya",
    3_000L to "Remind me to call Maya tomorrow morning",
    3_850L to "Remind me to call Maya tomorrow morning about the project",
    4_650L to "Remind me to call Maya tomorrow morning about the project update",
    5_450L to "Remind me to call Maya tomorrow morning about the project update and let her know",
    6_250L to "Remind me to call Maya tomorrow morning about the project update and let her know we can move the review to Thursday afternoon",
)

private val ZH_ASR_STEPS = listOf(
    1_100L to "帮我提醒",
    1_750L to "帮我提醒明天上午",
    2_450L to "帮我提醒明天上午给陈明打个电话，",
    3_350L to "帮我提醒明天上午给陈明打个电话，同步一下项目进度，",
    4_450L to "帮我提醒明天上午给陈明打个电话，同步一下项目进度，顺便告诉她把评审",
    5_650L to "帮我提醒明天上午给陈明打个电话，同步一下项目进度，顺便告诉她把评审改到周四下午三点。",
)

@Composable
private fun VoicePreviewHarness(
    isZh: Boolean,
    layoutMode: String,
    singleVariant: VoiceWaveVariant,
) {
    var clockMs by remember { mutableLongStateOf(0L) }
    var stageMode by remember { mutableStateOf(AsciiStageMode.Idle) }
    var liveText by remember { mutableStateOf("") }
    var level by remember { mutableFloatStateOf(0f) }

    val steps = if (isZh) ZH_ASR_STEPS else EN_ASR_STEPS

    LaunchedEffect(isZh) {
        val cycleMs = 13_200L
        var elapsed = 0L
        while (true) {
            val t = elapsed % cycleMs
            clockMs = t
            when {
                t < 500L -> {
                    stageMode = AsciiStageMode.Idle
                    liveText = ""
                    level = 0f
                }
                t < 7_400L -> {
                    stageMode = AsciiStageMode.Listening
                    val listenMs = t - 500L
                    var cur = ""
                    for ((at, text) in steps) {
                        if (t >= at) cur = text
                    }
                    liveText = cur
                    val sec = listenMs / 1000f
                    // Expressive speech cadence envelope with bursts and brief natural pauses
                    val syllables = abs(sin(sec * 5.8f)) * 0.56f + abs(sin(sec * 11.3f + 0.7f)) * 0.30f
                    val cadence = 0.45f + 0.55f * abs(sin(sec * 1.45f + 0.4f))
                    level = (0.20f + syllables * cadence).coerceIn(0.18f, 0.98f)
                }
                t < 11_400L -> {
                    stageMode = AsciiStageMode.Thinking
                    liveText = steps.last().second
                    level = 0.22f
                }
                else -> {
                    stageMode = AsciiStageMode.Idle
                    liveText = ""
                    level = 0f
                }
            }
            delay(33L)
            elapsed += 33L
        }
    }

    val listenSec = ((clockMs - 500L).coerceAtLeast(0L) / 1000L).toInt()
    val clockLabel = "%d:%02d".format(listenSec / 60, listenSec % 60)
    val idleHint = if (isZh) "点击按钮开始说话" else "Tap the button and speak"
    val listenHint = if (isZh) "正在聆听…" else "Listening..."
    val thinkLabel = if (isZh) "思考中" else "thinking"

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF101010))
            .systemBarsPadding()
            .padding(horizontal = 18.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (layoutMode) {
            "card" -> {
                val barPhase = when (stageMode) {
                    AsciiStageMode.Thinking -> BarPhase.Transcribing
                    else -> BarPhase.Recording((clockMs - 500L).coerceAtLeast(0L), level)
                }
                AsciiRecordingCard(
                    phase = barPhase,
                    partialText = liveText,
                    level = { level },
                    onDelete = {},
                    onStop = {},
                    onSend = {},
                    onSettings = {},
                    variant = singleVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "single" -> {
                ReferenceStageCard(
                    variant = singleVariant,
                    mode = stageMode,
                    text = liveText,
                    level = { level },
                    clockLabel = clockLabel,
                    idleHint = idleHint,
                    listenHint = listenHint,
                    thinkLabel = thinkLabel,
                )
            }
            else -> {
                // Default "both": top Variant A (ASCII), bottom Variant B (Pixel), mirroring tt-reference.mp4
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    ReferenceStageCard(
                        variant = VoiceWaveVariant.Ascii,
                        mode = stageMode,
                        text = liveText,
                        level = { level },
                        clockLabel = clockLabel,
                        idleHint = idleHint,
                        listenHint = listenHint,
                        thinkLabel = thinkLabel,
                    )
                    ReferenceStageCard(
                        variant = VoiceWaveVariant.Pixel,
                        mode = stageMode,
                        text = liveText,
                        level = { level },
                        clockLabel = clockLabel,
                        idleHint = idleHint,
                        listenHint = listenHint,
                        thinkLabel = thinkLabel,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReferenceStageCard(
    variant: VoiceWaveVariant,
    mode: AsciiStageMode,
    text: String,
    level: () -> Float,
    clockLabel: String,
    idleHint: String,
    listenHint: String,
    thinkLabel: String,
) {
    val placeholder = if (mode == AsciiStageMode.Idle) idleHint else listenHint
    val btnMode = when (mode) {
        AsciiStageMode.Idle -> VoiceMorphButtonMode.Mic
        AsciiStageMode.Thinking -> VoiceMorphButtonMode.Thinking
        else -> VoiceMorphButtonMode.Stop
    }
    AsciiVoiceStage(
        mode = mode,
        level = level,
        text = text,
        placeholder = placeholder,
        statusBadge = {
            when (mode) {
                AsciiStageMode.Idle -> Unit
                AsciiStageMode.Thinking -> VoiceStageBadge(
                    dotColor = VoiceStagePalette.BadgeDotThinking,
                    text = thinkLabel,
                    pulsing = true,
                )
                else -> VoiceStageBadge(
                    dotColor = VoiceStagePalette.BadgeDotLive,
                    text = clockLabel,
                    pulsing = true,
                )
            }
        },
        trailingAction = {
            VoiceStageMorphButton(
                buttonMode = btnMode,
                label = when (btnMode) {
                    VoiceMorphButtonMode.Mic -> idleHint
                    VoiceMorphButtonMode.Stop -> listenHint
                    VoiceMorphButtonMode.Thinking -> thinkLabel
                },
                onClick = {},
            )
        },
        minHeight = 186.dp,
        variant = variant,
        useCharcoalSurface = true,
    )
}
