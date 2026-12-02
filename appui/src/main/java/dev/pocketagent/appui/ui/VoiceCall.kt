package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.agent.Waiting
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.Mascot
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.voice.CallAudioRoute
import kotlinx.coroutines.delay
import kotlin.math.sin

/** What the voice conversation is doing, as the panel shows it (VOICE-CHAT §2). The controller owns the real state machine. */
sealed interface CallUi {
    /** The microphone is open; [heard] is the words so far once a sentence is being recognised. */
    data class Listening(val heard: String = "") : CallUi
    data object Thinking : CallUi
    /** The cat is speaking [line] (the sentence being played). */
    data class Speaking(val line: String) : CallUi
    /** A send is waiting; [windowOpen] once the whole prompt has been played and a spoken "确认发送" counts. */
    data class Confirm(val approve: Waiting.Approve, val windowOpen: Boolean) : CallUi
    /** The system unlock is up; the microphone is closed meanwhile. */
    data object Verifying : CallUi
    data class Finished(val line: String) : CallUi
    data class Problem(val line: String, val retry: Boolean) : CallUi
}

/**
 * Snapshot passed into [Composer] when **方案一 (Inline Voice Conversation Card)** is active,
 * allowing a full-duplex spoken conversation inside the bottom Composer capsule without covering chat history.
 */
@Stable
class InlineVoiceCallBinding(
    val state: CallUi,
    val level: () -> Float,
    val muted: Boolean,
    val startedAtMs: Long,
    val audioRoute: CallAudioRoute,
    val availableRoutes: Set<CallAudioRoute>,
    val onToggleMute: () -> Unit,
    val onEnd: () -> Unit,
    val onRetryOrResume: () -> Unit,
    val onBargeIn: () -> Unit,
    val onSelectAudioRoute: (CallAudioRoute) -> Unit,
)

/**
 * 方案一：底部内联全双工语音对话卡片（Variant A ASCII 字符山形声浪 + 微粒流式解码）。
 *
 * 直接嵌在底部输入栏的液态玻璃容器内，全程不遮挡上方聊天记录与任务执行卡片：
 * - `Listening`: 实时显示流式识别字（微粒从底部字符声浪飞入末尾解码成词），右上角显示 `• 在听 · 0:12`；
 * - `Thinking` / `Verifying`: 保留你刚才说的话（`“...”`），右上角切换为 `• 思考中`，底部字符声浪收敛为微光脉动；
 * - `Speaking`: 随 TTS 播报真实电平驱动字符声浪律动，支持直接开口打断（硬件 AEC）或点右下角打断键立刻回切倾听；
 * - `Confirm`: 在卡片内提示口令（「说『确认发送』或点上方按钮」），配合输入栏正上方弹出的审批卡完成口头或点击确认；
 * - `Finished`: 单轮任务播报完成后停留 1.8s 自动回切 `Listening` 继续下一轮对话，不僵死。
 */
@Composable
fun InlineVoiceCallCard(
    binding: InlineVoiceCallBinding,
    modifier: Modifier = Modifier,
    variant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
) {
    val t = tint
    val state = binding.state
    val muted = binding.muted
    val companionName = dev.pocketagent.appui.mascot.MascotLook.character.name

    // Remember the owner's last spoken sentence across Thinking / Speaking so they can verify what was heard
    var lastSaid by remember { mutableStateOf("") }
    if (state is CallUi.Listening && state.heard.isNotBlank() && state.heard != lastSaid) {
        lastSaid = state.heard
    }

    // Multi-turn auto-resume: once a task's terminal line has been shown briefly, return smoothly to Listening
    // (unless the call itself ended with "对话已结束。").
    LaunchedEffect(state) {
        if (state is CallUi.Finished && state.line.isNotBlank() && state.line != "对话已结束。") {
            delay(1_800L) // clock: terminal caption read dwell before resuming listen
            binding.onRetryOrResume()
        }
    }

    val stageMode = when {
        muted && state is CallUi.Listening -> AsciiStageMode.Muted
        state is CallUi.Listening -> AsciiStageMode.Listening
        state is CallUi.Speaking -> AsciiStageMode.Speaking
        state is CallUi.Confirm && state.windowOpen -> AsciiStageMode.Listening
        else -> AsciiStageMode.Thinking
    }

    val statusWord = if (state is CallUi.Speaking) {
        stringResource(R.string.call_speaking, companionName)
    } else {
        stringResource(statusOf(state, muted))
    }

    val badgeDotColor = when {
        state is CallUi.Problem -> Color(0xFFFF6961)
        muted -> Color(0xFFFFD60A)
        state is CallUi.Speaking -> Color(0xFF64D2FF)
        state is CallUi.Confirm -> Color(0xFFFFD60A)
        state is CallUi.Listening -> Color(0xFF30D158)
        else -> VoiceStagePalette.BadgeDotThinking
    }

    val mainText = when (state) {
        is CallUi.Listening -> state.heard
        is CallUi.Speaking -> state.line
        is CallUi.Finished -> state.line
        is CallUi.Problem -> state.line
        is CallUi.Confirm -> stringResource(if (state.windowOpen) R.string.call_say_confirm else R.string.call_reading)
        CallUi.Thinking, CallUi.Verifying -> ""
    }

    val placeholderText = when {
        muted && state is CallUi.Listening -> stringResource(R.string.call_muted)
        state is CallUi.Listening -> stringResource(R.string.voice_stage_listening)
        state is CallUi.Verifying -> stringResource(R.string.call_verifying)
        else -> stringResource(R.string.voice_stage_thinking)
    }

    val showEcho = lastSaid.isNotBlank() &&
        (state is CallUi.Thinking || state is CallUi.Speaking || state is CallUi.Confirm)

    val waveTint = when {
        state is CallUi.Problem -> Color(0xFFFF6961)
        state is CallUi.Speaking -> Color(0xFF70D7FF)
        muted -> Color(0xFF8E8E93)
        else -> VoiceStagePalette.WaveInk
    }

    AsciiVoiceStage(
        mode = stageMode,
        level = binding.level,
        text = mainText,
        placeholder = placeholderText,
        statusBadge = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                VoiceStageBadge(
                    dotColor = badgeDotColor,
                    text = statusWord,
                    pulsing = !muted && state !is CallUi.Finished && state !is CallUi.Problem,
                    livePolite = true,
                )
                ElapsedClock(
                    sinceMs = binding.startedAtMs,
                    style = TextStyle(
                        color = VoiceStagePalette.BadgeText,
                        fontSize = IosType.caption,
                        fontFeatureSettings = "tnum",
                    ),
                ) { sec ->
                    "· ${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
                }
            }
        },
        secondaryHeaderLine = if (showEcho) {
            {
                BasicText(
                    stringResource(R.string.call_you_said, lastSaid),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = Color(0xFF9A9AA0), fontSize = IosType.footnote),
                )
            }
        } else null,
        leadingAction = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val muteLabel = stringResource(R.string.call_mute)
                BarAction(
                    glyph = if (muted) Glyph.MicOff else Glyph.Mic,
                    label = muteLabel,
                    ground = if (muted) VoiceStagePalette.TextPrimary else VoiceStagePalette.SubButtonFill,
                    ink = if (muted) VoiceStagePalette.CardBackground else VoiceStagePalette.ButtonIcon,
                    size = 36.dp,
                    borderColor = VoiceStagePalette.SubButtonBorder,
                    onClick = binding.onToggleMute,
                )
                CallAudioRouteChip(
                    route = binding.audioRoute,
                    availableRoutes = binding.availableRoutes,
                    onSelect = binding.onSelectAudioRoute,
                    groundColor = VoiceStagePalette.SubButtonFill,
                    inkColor = VoiceStagePalette.ButtonIcon,
                    borderColor = VoiceStagePalette.SubButtonBorder,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        },
        trailingAction = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when {
                    state is CallUi.Speaking -> {
                        BarAction(
                            glyph = Glyph.Stop,
                            label = stringResource(R.string.call_barge_in),
                            ground = VoiceStagePalette.ButtonFill,
                            ink = VoiceStagePalette.ButtonIcon,
                            size = 38.dp,
                            borderColor = VoiceStagePalette.ButtonBorder,
                            onClick = binding.onBargeIn,
                        )
                    }
                    (state is CallUi.Problem && state.retry) || state is CallUi.Finished -> {
                        val resumeLabel = stringResource(if (state is CallUi.Finished) R.string.call_resume else R.string.call_retry)
                        BarAction(
                            glyph = Glyph.Retry,
                            label = resumeLabel,
                            ground = VoiceStagePalette.ButtonFill,
                            ink = VoiceStagePalette.ButtonIcon,
                            size = 38.dp,
                            borderColor = VoiceStagePalette.ButtonBorder,
                            onClick = binding.onRetryOrResume,
                        )
                    }
                    state is CallUi.Thinking || state is CallUi.Verifying -> {
                        VoiceStageMorphButton(
                            buttonMode = VoiceMorphButtonMode.Thinking,
                            label = statusWord,
                            onClick = {},
                            enabled = false,
                        )
                    }
                }
                BarAction(
                    glyph = Glyph.Cross,
                    label = stringResource(R.string.call_end),
                    ground = t.red,
                    ink = Color.White,
                    size = 42.dp,
                    onClick = binding.onEnd,
                )
            }
        },
        waveTintOverride = waveTint,
        modifier = modifier.testTag("inline_voice_call_card"),
        minHeight = 186.dp,
        variant = variant,
        useCharcoalSurface = true,
    )
}

/**
 * Classic full-screen voice conversation panel (preserved for classic UI mode & `VoiceCallGateTest`).
 */
@Composable
fun VoiceCallPanel(
    state: CallUi, level: () -> Float, muted: Boolean,
    onMute: () -> Unit, onEnd: () -> Unit, onAllow: () -> Unit, onDeny: () -> Unit, onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    frame: dev.pocketagent.agent.LiveFrame? = null,
    stream: dev.pocketagent.agent.LiveStream? = null,
    onMinimize: (() -> Unit)? = null,
    audioRoute: CallAudioRoute = CallAudioRoute.Speaker,
    availableRoutes: Set<CallAudioRoute> = CallAudioRoute.entries.toSet(),
    onSelectAudioRoute: ((CallAudioRoute) -> Unit)? = null,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { onMinimize?.invoke() ?: onEnd() },
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
        ),
    ) {
        VoiceCallContent(
            state, level, muted, onMute, onEnd, onAllow, onDeny, onRetry, modifier,
            frame, stream, onMinimize, audioRoute, availableRoutes, onSelectAudioRoute,
        )
    }
}

@Composable
internal fun VoiceCallContent(
    state: CallUi, level: () -> Float, muted: Boolean,
    onMute: () -> Unit, onEnd: () -> Unit, onAllow: () -> Unit, onDeny: () -> Unit, onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    frame: dev.pocketagent.agent.LiveFrame? = null,
    stream: dev.pocketagent.agent.LiveStream? = null,
    onMinimize: (() -> Unit)? = null,
    audioRoute: CallAudioRoute = CallAudioRoute.Speaker,
    availableRoutes: Set<CallAudioRoute> = CallAudioRoute.entries.toSet(),
    onSelectAudioRoute: ((CallAudioRoute) -> Unit)? = null,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val listening = state is CallUi.Listening && !muted
    val speaking = state is CallUi.Speaking
    val ground = rememberLayerBackdrop()
    Box(modifier.fillMaxSize().background(t.page)) {
        Box(Modifier.fillMaxSize().layerBackdrop(ground)) { HomeBackdrop(home = false, working = state is CallUi.Thinking, dark = t.dark) }
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = Space.xxl), horizontalAlignment = Alignment.CenterHorizontally) {
            if (onMinimize != null || onSelectAudioRoute != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (onMinimize != null) {
                        val minLabel = stringResource(R.string.call_minimize)
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(t.tertiaryFill)
                                .clickable(role = Role.Button, onClickLabel = minLabel, onClick = onMinimize)
                                .semantics { contentDescription = minLabel },
                            contentAlignment = Alignment.Center,
                        ) {
                            GlyphIcon(Glyph.ArrowDown, t.label, size = IconSize.medium, weight = IconStroke.bold)
                        }
                    } else Spacer(Modifier.size(48.dp))
                    if (onSelectAudioRoute != null) {
                        CallAudioRouteChip(
                            route = audioRoute,
                            availableRoutes = availableRoutes,
                            onSelect = onSelectAudioRoute,
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.weight(0.8f))
                    val glow = if (speaking) t.blue else t.green
                    val moving = (listening || speaking) && !reduce
                    val pulse = if (moving) rememberInfiniteTransition(label = "call").animateFloat(
                        0f, 6.2832f, infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "ph", // ambient: breathing clock
                    ) else null
                    val catSize by animateDpAsState(
                        if (state is CallUi.Confirm || frame != null) 120.dp else 176.dp,
                        if (reduce || state is CallUi.Confirm) snap() else Physics.sheet(),
                        label = "cat",
                    )
                    Box(Modifier.size(catSize * 1.32f).drawBehind {
                        val k = if (moving) level().coerceIn(0f, 1f) else 0f
                        val breathe = pulse?.let { 0.02f * sin(it.value) } ?: 0f
                        val r = size.minDimension / 2f * (0.78f + 0.2f * k + breathe)
                        drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = if (listening || speaking) 0.22f else 0.08f), glow.copy(alpha = 0f)), center, r * 1.15f), r * 1.15f)
                    }, contentAlignment = Alignment.Center) {
                        val companionName = dev.pocketagent.appui.mascot.MascotLook.character.name
                        Mascot(mascotFor(state), Modifier.size(catSize), description = stringResource(R.string.call_mascot, companionName))
                    }
                    Spacer(Modifier.height(Space.xl))
                    val companionName = dev.pocketagent.appui.mascot.MascotLook.character.name
                    val label = if (state is CallUi.Speaking) stringResource(R.string.call_speaking, companionName) else stringResource(statusOf(state, muted))
                    BasicText(
                        label,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = TextStyle(color = if (state is CallUi.Problem) t.red else t.secondaryLabel, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium),
                    )
                    var said by remember { mutableStateOf("") }
                    if (state is CallUi.Listening && state.heard.isNotBlank() && state.heard != said) said = state.heard
                    val echo = said.takeIf { it.isNotBlank() && (state is CallUi.Thinking || state is CallUi.Speaking || state is CallUi.Confirm || state is CallUi.Finished) }
                    AnimatedVisibility(echo != null, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick())) {
                        BasicText(
                            stringResource(R.string.call_you_said, echo ?: said),
                            Modifier.padding(top = Space.m).widthIn(max = 300.dp)
                                .clip(RoundedCornerShape(Radius.row)).background(t.tertiaryFill).padding(horizontal = Space.m, vertical = 6.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, textAlign = TextAlign.Center),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    val line = when (state) {
                        is CallUi.Listening -> state.heard.ifBlank { null }?.let { it to false } ?: (stringResource(R.string.call_prompt) to false)
                        is CallUi.Speaking -> state.line to true
                        is CallUi.Finished -> state.line to true
                        is CallUi.Problem -> state.line to true
                        is CallUi.Confirm -> stringResource(if (state.windowOpen) R.string.call_say_confirm else R.string.call_reading) to true
                        CallUi.Thinking, CallUi.Verifying -> "" to true
                    }
                    val stage = state::class
                    AnimatedContent(stage to line, contentKey = { it.first }, transitionSpec = {
                        if (reduce) EnterTransition.None togetherWith ExitTransition.None
                        else (fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick())).using(null)
                    }, label = "call-line", modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp)) { (shownStage, pair) ->
                        val (text, ink) = pair
                        val caption = Modifier.fillMaxWidth().then(if (shownStage == stage) Modifier else Modifier.clearAndSetSemantics {})
                        BasicText(
                            text,
                            caption,
                            style = TextStyle(color = if (ink) t.label else t.secondaryLabel, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center),
                        )
                    }
                    AnimatedVisibility(frame != null && state !is CallUi.Confirm, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick())) {
                        FramePicture(frame, Modifier.padding(top = Space.s).width(128.dp).aspectRatio(frameAspect(frame, stream)).clip(RoundedCornerShape(Radius.group)), stream = stream)
                    }
                    Spacer(Modifier.weight(1f))
                    if (state is CallUi.Confirm) {
                        Box(Modifier.padding(bottom = Space.l)) {
                            CompositionLocalProvider(LocalCardBackdrop provides ground) {
                                ApprovalCard(state.approve, onDeny, onAllow)
                            }
                        }
                    }
                }
            }
            Bars(active = (listening || speaking) && !reduce, color = if (speaking) t.blue else t.label.copy(alpha = 0.55f), level = level)
            Spacer(Modifier.height(Space.xl))
            val hasRetry = (state is CallUi.Problem && state.retry) || state is CallUi.Finished
            Row(
                Modifier.fillMaxWidth().padding(bottom = Space.xl),
                horizontalArrangement = Arrangement.spacedBy(if (hasRetry) Space.xxl else Space.x3, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val muteLabel = stringResource(R.string.call_mute)
                RoundAction(
                    if (muted) Glyph.MicOff else Glyph.Mic,
                    muteLabel,
                    if (muted) t.solid else t.tertiaryFill,
                    if (muted) t.onSolid else t.label,
                    60.dp,
                    Modifier.semantics { stateDescription = if (muted) "on" else "off" },
                    onMute,
                )
                RoundAction(Glyph.Cross, stringResource(R.string.call_end), t.red, Color.White, 72.dp, Modifier, onEnd)
                if (hasRetry) {
                    val actionLabel = stringResource(if (state is CallUi.Finished) R.string.call_resume else R.string.call_retry)
                    RoundAction(Glyph.Retry, actionLabel, t.tertiaryFill, t.label, 60.dp, Modifier, onRetry)
                }
            }
        }
    }
}

/** Compact top dynamic pill shown when the active voice call is minimized in classic mode. */
@Composable
fun VoiceCallMinimizedBar(
    state: CallUi,
    startedAtMs: Long,
    muted: Boolean,
    onRestore: () -> Unit,
    onToggleMute: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tint
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Space.m, vertical = Space.xs)
            .clip(CircleShape)
            .background(t.card)
            .clickable(role = Role.Button, onClick = onRestore)
            .padding(horizontal = Space.m, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (muted) t.amber else t.green),
        )
        BasicText(
            stringResource(statusOf(state, muted)),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.SemiBold),
        )
        ElapsedClock(
            sinceMs = startedAtMs,
            style = TextStyle(color = t.secondaryLabel, fontSize = IosType.caption, fontFeatureSettings = "tnum"),
        ) { sec ->
            "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
        }
        val muteLabel = stringResource(R.string.call_mute)
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = muteLabel, onClick = onToggleMute),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (muted) t.solid else t.tertiaryFill),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(if (muted) Glyph.MicOff else Glyph.Mic, if (muted) t.onSolid else t.label, size = IconSize.small, weight = IconStroke.bold)
            }
        }
        val endLabel = stringResource(R.string.call_end)
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = endLabel, onClick = onEnd),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(t.red),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(Glyph.Cross, Color.White, size = IconSize.small, weight = IconStroke.bold)
            }
        }
    }
}

/** Cycles or picks earpiece / speaker / Bluetooth SCO audio routing during a call. */
@Composable
fun CallAudioRouteChip(
    route: CallAudioRoute,
    onSelect: (CallAudioRoute) -> Unit,
    modifier: Modifier = Modifier,
    availableRoutes: Set<CallAudioRoute> = CallAudioRoute.entries.toSet(),
    groundColor: Color? = null,
    inkColor: Color? = null,
    borderColor: Color? = null,
) {
    val t = tint
    val bg = groundColor ?: t.tertiaryFill
    val fg = inkColor ?: t.label
    val label = stringResource(
        when (route) {
            CallAudioRoute.Earpiece -> R.string.call_route_earpiece
            CallAudioRoute.Speaker -> R.string.call_route_speaker
            CallAudioRoute.BluetoothSco -> R.string.call_route_bluetooth
        },
    )
    val cycleOrder = remember(availableRoutes) {
        CallAudioRoute.entries.filter { it in availableRoutes }.ifEmpty { CallAudioRoute.entries }
    }
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label) {
                val idx = cycleOrder.indexOf(route).takeIf { it >= 0 } ?: 0
                onSelect(cycleOrder[(idx + 1) % cycleOrder.size])
            }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .clip(CircleShape)
                .background(bg)
                .then(if (borderColor != null) Modifier.border(0.5.dp, borderColor, CircleShape) else Modifier)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            GlyphIcon(Glyph.Speaker, fg, size = IconSize.small, weight = IconStroke.bold)
            BasicText(label, style = TextStyle(color = fg, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
        }
    }
}

internal fun mascotFor(s: CallUi) = when (s) {
    is CallUi.Listening -> MascotState.Listening
    CallUi.Thinking -> MascotState.Thinking
    is CallUi.Speaking -> MascotState.Talking
    is CallUi.Confirm -> MascotState.PhoneShow
    CallUi.Verifying -> MascotState.Idle
    is CallUi.Finished -> MascotState.Wave
    is CallUi.Problem -> MascotState.Fail
}

internal fun statusOf(s: CallUi, muted: Boolean) = when (s) {
    is CallUi.Listening -> if (muted) R.string.call_muted else R.string.call_listening
    CallUi.Thinking -> R.string.call_thinking
    is CallUi.Speaking -> R.string.call_speaking
    is CallUi.Confirm -> R.string.call_confirm
    CallUi.Verifying -> R.string.call_verifying
    is CallUi.Finished -> R.string.call_done
    is CallUi.Problem -> R.string.call_problem
}

@Composable
private fun Bars(active: Boolean, color: Color, level: () -> Float) {
    val phase = if (active) rememberInfiniteTransition(label = "bars").animateFloat(
        0f, 6.2832f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "b", // ambient: waveform clock
    ) else null
    Box(Modifier.size(width = 96.dp, height = 36.dp).clearAndSetSemantics {}.drawBehind {
        val bw = 6.dp.toPx(); val gap = (size.width - bw * 5) / 4
        val k = if (active) level().coerceIn(0f, 1f) else 0f
        for (i in 0 until 5) {
            val wob = 0.55f + 0.45f * sin((phase?.value ?: 0f) + i * 1.3f)
            val h = (bw + (size.height - bw) * k * wob * (if (i == 2) 1f else if (i == 1 || i == 3) .8f else .55f)).coerceAtLeast(bw)
            drawRoundRect(color, Offset(i * (bw + gap), (size.height - h) / 2f), Size(bw, h), CornerRadius(bw / 2f))
        }
    })
}

@Composable
private fun RoundAction(glyph: Glyph, label: String, ground: Color, ink: Color, size: androidx.compose.ui.unit.Dp, modifier: Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.size(size).pressableScale(source, shape = CircleShape).clip(CircleShape).background(ground)
            .clickable(source, null, role = Role.Button, onClickLabel = label, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, ink, size = size * 0.4f, weight = IconStroke.bold) }
}
