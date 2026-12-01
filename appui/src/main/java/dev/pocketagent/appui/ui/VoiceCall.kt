package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import dev.pocketagent.agent.Waiting
import androidx.compose.foundation.interaction.MutableInteractionSource
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.Mascot
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.voice.CallAudioRoute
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
 * The voice conversation, over the chat: the cat in the middle with a light that follows the sound (your
 * voice while it listens, its own while it speaks), one status word, the sentence in large type, and at the
 * bottom mute and the red end button. A send to approve shows the usual approval card, so a tap still works.
 * [level] is read in the draw phase only (0..1, the microphone or the actual playback, never the download).
 */
@Composable
fun VoiceCallPanel(
    state: CallUi, level: () -> Float, muted: Boolean,
    onMute: () -> Unit, onEnd: () -> Unit, onAllow: () -> Unit, onDeny: () -> Unit, onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    /** The agent's screen while a task runs (VD mode); the panel shows it small under the sentence. */
    frame: dev.pocketagent.agent.LiveFrame? = null,
    stream: dev.pocketagent.agent.LiveStream? = null,
    onMinimize: (() -> Unit)? = null,
    audioRoute: CallAudioRoute = CallAudioRoute.Speaker,
    availableRoutes: Set<CallAudioRoute> = CallAudioRoute.entries.toSet(),
    onSelectAudioRoute: ((CallAudioRoute) -> Unit)? = null,
) {
    // A real modal window, not a full-size sibling: Android's dialog window keeps the chat behind it out of
    // TalkBack, out of focus and out of the drawer's horizontal drag, and gives Back a home (minimizing when available).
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
    // The approval card is glass: it needs the page behind it as its backdrop, as in the chat.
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
                              .size(44.dp)
                              .clip(CircleShape)
                              .background(t.tertiaryFill)
                              .clickable(role = Role.Button, onClickLabel = minLabel, onClick = onMinimize)
                              .semantics { contentDescription = minLabel },
                          contentAlignment = Alignment.Center,
                      ) {
                          GlyphIcon(Glyph.ArrowDown, t.label, size = IconSize.medium, weight = IconStroke.bold)
                      }
                  } else Spacer(Modifier.size(44.dp))
                  if (onSelectAudioRoute != null) {
                      CallAudioRouteChip(route = audioRoute, availableRoutes = availableRoutes, onSelect = onSelectAudioRoute)
                  }
              }
          }
          // Everything above the controls scrolls when it does not fit (large text, a long approval), so the
          // mute and end buttons always keep their place and size.
          BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(0.8f))
            // The cat, with a soft light behind it that swells with the sound.
            val glow = if (speaking) t.blue else t.green
            val moving = (listening || speaking) && !reduce
            val pulse = if (moving) rememberInfiniteTransition(label = "call").animateFloat(
                0f, 6.2832f, infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "ph", // ambient: breathing clock
            ) else null
            // The cat steps back while a send waits, to give the card the room.
            val catSize by animateDpAsState(if (state is CallUi.Confirm || frame != null) 120.dp else 176.dp,
                if (reduce || state is CallUi.Confirm) snap() else Physics.sheet(), label = "cat")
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
            // One status word; TalkBack reads changes, not the waveform.
            val companionName = dev.pocketagent.appui.mascot.MascotLook.character.name
            val label = if (state is CallUi.Speaking) stringResource(R.string.call_speaking, companionName) else stringResource(statusOf(state, muted))
            BasicText(label, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = TextStyle(color = if (state is CallUi.Problem) t.red else t.secondaryLabel, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
            // What you said, kept above the answer (after Mika 8bd0d661's live captions): once the cat is thinking or
            // replying, your own words would otherwise vanish, and a misheard request is only caught by hearing the
            // wrong answer. Remembered here from the last recognised sentence; a new sentence replaces it.
            var said by remember { mutableStateOf("") }
            if (state is CallUi.Listening && state.heard.isNotBlank() && state.heard != said) said = state.heard
            val echo = said.takeIf { it.isNotBlank() && (state is CallUi.Thinking || state is CallUi.Speaking || state is CallUi.Confirm || state is CallUi.Finished) }
            AnimatedVisibility(echo != null, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick())) {
                BasicText(stringResource(R.string.call_you_said, echo ?: said), Modifier.padding(top = Space.m).widthIn(max = 300.dp)
                    .clip(RoundedCornerShape(Radius.row)).background(t.tertiaryFill).padding(horizontal = Space.m, vertical = 6.dp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, textAlign = TextAlign.Center))
            }
            Spacer(Modifier.height(14.dp))
            // The sentence: what you are saying (grey, as it is recognised) or what the cat says (ink).
            val line = when (state) {
                is CallUi.Listening -> state.heard.ifBlank { null }?.let { it to false } ?: (stringResource(R.string.call_prompt) to false)
                is CallUi.Speaking -> state.line to true
                is CallUi.Finished -> state.line to true
                is CallUi.Problem -> state.line to true
                is CallUi.Confirm -> stringResource(if (state.windowOpen) R.string.call_say_confirm else R.string.call_reading) to true
                CallUi.Thinking, CallUi.Verifying -> "" to true
            }
            // Keyed on the *presentation* state, not on the text: a partial transcript updates in place, only a
            // change between listening / speaking / confirmation animates (and only that can leave stale nodes).
            val stage = state::class
            AnimatedContent(stage to line, contentKey = { it.first }, transitionSpec = {
                if (reduce) EnterTransition.None togetherWith ExitTransition.None
                else (fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick())).using(null)
            }, label = "call-line", modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp)) { (shownStage, pair) ->
                val (text, ink) = pair
                // No maxLines: the reply lives inside the scroll region above, so it may take its full height at
                // 2x font. Ellipsizing it here meant the rest was unreachable — scrolling cannot recover clipped text.
                val caption = Modifier.fillMaxWidth().then(if (shownStage == stage) Modifier else Modifier.clearAndSetSemantics {})
                BasicText(text, caption,
                    style = TextStyle(color = if (ink) t.label else t.secondaryLabel, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center))
            }
            // The live picture, while the task is on the agent's screen (the approval card carries its own).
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
                RoundAction(if (muted) Glyph.MicOff else Glyph.Mic, muteLabel, if (muted) t.solid else t.tertiaryFill, if (muted) t.onSolid else t.label, 60.dp,
                    Modifier.semantics { stateDescription = if (muted) "on" else "off" }, onMute)
                RoundAction(Glyph.Cross, stringResource(R.string.call_end), t.red, Color.White, 72.dp, Modifier, onEnd)
                if (hasRetry) {
                    val actionLabel = stringResource(if (state is CallUi.Finished) R.string.call_resume else R.string.call_retry)
                    RoundAction(Glyph.Retry, actionLabel, t.tertiaryFill, t.label, 60.dp, Modifier, onRetry)
                }
            }
        }
    }
}

/** Compact top dynamic pill shown when the active voice call is minimized. */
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
                .size(36.dp)
                .clip(CircleShape)
                .background(if (muted) t.solid else t.tertiaryFill)
                .clickable(role = Role.Button, onClickLabel = muteLabel, onClick = onToggleMute),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(if (muted) Glyph.MicOff else Glyph.Mic, if (muted) t.onSolid else t.label, size = IconSize.small, weight = IconStroke.bold)
        }
        val endLabel = stringResource(R.string.call_end)
        Box(
            Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(t.red)
                .clickable(role = Role.Button, onClickLabel = endLabel, onClick = onEnd),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(Glyph.Cross, Color.White, size = IconSize.small, weight = IconStroke.bold)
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
) {
    val t = tint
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
    Row(
        modifier
            .heightIn(min = 38.dp)
            .clip(CircleShape)
            .background(t.tertiaryFill)
            .clickable(role = Role.Button) {
                val idx = cycleOrder.indexOf(route).takeIf { it >= 0 } ?: 0
                onSelect(cycleOrder[(idx + 1) % cycleOrder.size])
            }
            .padding(horizontal = Space.m, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GlyphIcon(Glyph.Speaker, t.label, size = IconSize.small, weight = IconStroke.bold)
        BasicText(label, style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
    }
}

internal fun mascotFor(s: CallUi) = when (s) {
    is CallUi.Listening -> MascotState.Listening
    CallUi.Thinking -> MascotState.Thinking
    is CallUi.Speaking -> MascotState.Talking
    // Holding the phone up to the owner: "this is what I will send" (it plays once and stays there).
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

/** Five soft bars that follow the sound; flat and still when nobody is speaking. Draw phase only. */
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
    Box(modifier.size(size).pressableScale(source, shape = CircleShape).clip(CircleShape).background(ground)
        .clickable(source, null, role = Role.Button, onClickLabel = label, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center) { GlyphIcon(glyph, ink, size = size * 0.4f, weight = IconStroke.bold) }
}
