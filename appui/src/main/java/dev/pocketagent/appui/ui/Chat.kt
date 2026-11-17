package dev.pocketagent.appui.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.Chrome
import dev.pocketagent.appui.glass.Chrome.chromeEdge
import dev.pocketagent.appui.glass.liquidGlass
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.proto.*
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * The chat page, ported from Poki iOS `Chat/ChatView.swift`, `HomeView.swift`, `TaskCard.swift` (AGPL-3.0)
 * and `MessageBubble.swift` (from Mackarous/ConversationUI, MIT, Copyright (c) 2024 Andrew Mackarous).
 * The message field is our own (the iOS one derives from a project with no licence).
 */

private fun Mood.mascot() = when (this) {
    Mood.Ready, Mood.Tripped -> MascotState.Idle
    Mood.Thinking -> MascotState.Thinking
    Mood.Working -> MascotState.PhoneUse
    Mood.Waiting -> MascotState.Idle
    Mood.Done -> MascotState.Wave
}

@Composable
fun ChatPage(session: FakeSession, lang: String, onGalleryNext: (() -> Unit)?) {
    val t = tint
    val home = !session.started
    val backdrop = rememberLayerBackdrop()
    // The light alone, for glass cards inside the conversation (they cannot sample the layer they are drawn in).
    val ground = rememberLayerBackdrop()
    val density = LocalDensity.current
    var homePlace by remember { mutableStateOf(Offset.Unspecified) }
    var topPlace by remember { mutableStateOf(Offset.Unspecified) }
    var barBottom by remember { mutableFloatStateOf(0f) }
    var composerH by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf("") }
    val reduce = rememberReducedMotion()
    val flight by animateFloatAsState(if (home) 0f else 1f, if (reduce) tween(200) else HomeMotion.flight(), label = "flight")
    val pills by animateFloatAsState(if (home) 1f else 0f, HomeMotion.pills(home), label = "pills")
    val mood = session.mood
    val working = mood == Mood.Working || mood == Mood.Thinking

    Box(Modifier.fillMaxSize()) {
        // Everything glass may sample: the light and the conversation. Glass controls are siblings of this layer.
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            Box(Modifier.fillMaxSize().layerBackdrop(ground)) { HomeBackdrop(home = home, working = working, dark = t.dark) }
            CompositionLocalProvider(LocalCardBackdrop provides ground) { Conversation(session, topPad = with(density) { barBottom.toDp() } + 8.dp, bottomPad = with(density) { composerH.toDp() } + 16.dp) }
        }

        // Home page: greeting under the picture, pills over the message field.
        val rise = if (homePlace.isSpecified && topPlace.isSpecified) homePlace.y - topPlace.y else 0f
        BoxWithConstraints(Modifier.fillMaxSize().padding(top = with(density) { barBottom.toDp() }, bottom = with(density) { composerH.toDp() })) {
            val inset = (maxHeight.value * 0.29f - 72f).coerceIn(24f, 112f).dp
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier.padding(top = inset, start = 24.dp, end = 24.dp)
                        .graphicsLayer { alpha = 1f - flight; translationY = if (reduce) 0f else -rise * flight },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.padding(bottom = 4.dp).size(HomeMotion.homeAvatar).onGloballyPositioned { homePlace = it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f) })
                    HomeGreeting()
                }
                Spacer(Modifier.weight(1f))
                if (pills > 0.01f) Box(Modifier.graphicsLayer { alpha = pills; translationY = if (reduce) 0f else (1f - pills) * 14.dp.toPx() }) {
                    ShortcutRows(remember(lang) { shortcuts(lang) }, backdrop, running = home && !reduce) { draft = it }
                }
                Spacer(Modifier.height(34.dp - 16.dp))
            }
        }

        TopBar(home, session.busy, backdrop, onNew = { session.reset(); draft = "" },
            topPlace = { topPlace = it }, bottom = { barBottom = it })

        // The one picture of the agent: over the greeting at 80, in the bar at 56; one view all the way.
        if (homePlace.isSpecified && topPlace.isSpecified) {
            val side = lerp(HomeMotion.homeAvatar.value, HomeMotion.avatar.value, flight).dp
            val c = Offset(lerp(homePlace.x, topPlace.x, flight), lerp(homePlace.y, topPlace.y, flight))
            val half = with(density) { side.toPx() / 2f }
            PocketPicture(mood.mascot(), side, Modifier.offset { IntOffset((c.x - half).roundToInt(), (c.y - half).roundToInt()) })
        }

        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().imePadding().onGloballyPositioned { composerH = it.size.height }) {
            AnimatedVisibility(session.waiting != null, enter = fadeIn(tween(200)) + slideInVertically(spring(0.85f, 400f)) { it / 3 }, exit = fadeOut(tween(160))) {
                (session.waiting as? Waiting.Approve)?.let { CompositionLocalProvider(LocalCardBackdrop provides backdrop) { ApprovalCard(it, session::deny, session::allow) } }
            }
            Composer(draft, { draft = it }, busy = session.busy, backdrop = backdrop,
                send = { if (draft.isNotBlank()) { session.send(draft.trim()); draft = "" } }, stop = session::stop)
            if (onGalleryNext != null) {
                BasicText(stringResource(R.string.gallery_next), Modifier.align(Alignment.CenterHorizontally).clickable { onGalleryNext() }.padding(8.dp),
                    style = TextStyle(color = t.blueText, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
            }
        }
    }
}

@Composable
private fun RoundGlassButton(glyph: Glyph, label: String, backdrop: Backdrop, dim: Boolean = false, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier.size(HomeMotion.button).liquidGlass(backdrop, CircleShape, film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null)
            .chromeEdge(CircleShape)
            .clickable(source, null, enabled = !dim, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(glyph, t.label.copy(alpha = if (dim) .35f else 1f), size = 22.dp) }
}

/** iOS ChatTopBar: two round glass buttons at the sides, the picture and the name in a glass capsule between them. */
@Composable
private fun TopBar(home: Boolean, busy: Boolean, backdrop: Backdrop, onNew: () -> Unit, topPlace: (Offset) -> Unit, bottom: (Float) -> Unit) {
    val t = tint
    val haptics = LocalHapticFeedback.current
    val landing by animateFloatAsState(if (home) 0f else 1f, HomeMotion.landing(home), label = "landing")
    Box(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 4.dp)
        .onGloballyPositioned { bottom(it.positionInRoot().y + it.size.height) }) {
        Row(Modifier.fillMaxWidth().padding(top = (HomeMotion.avatar - HomeMotion.button) / 2)) {
            RoundGlassButton(Glyph.Menu, stringResource(R.string.cd_conversations), backdrop) { }
            Spacer(Modifier.weight(1f))
            RoundGlassButton(Glyph.Compose, stringResource(R.string.new_chat), backdrop, dim = busy) {
                if (home) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); onNew()
            }
        }
        Column(Modifier.align(Alignment.TopCenter), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(HomeMotion.avatar).onGloballyPositioned { topPlace(it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f)) })
            Box(Modifier.heightIn(min = 24.dp).graphicsLayer { alpha = landing; scaleX = 0.9f + 0.1f * landing; scaleY = scaleX }) {
                if (landing > 0.01f) BasicText(stringResource(R.string.agent_name),
                    Modifier.liquidGlass(backdrop, RoundedCornerShape(50), film = Chrome.film, rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.caption, fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

/**
 * The message field (ours): one glass capsule with a + in front and the words; beside it one round button
 * that is Talk while empty, Send with words, and Stop while the agent works (iOS: "one button to speak").
 */
@Composable
private fun Composer(draft: String, onDraft: (String) -> Unit, busy: Boolean, backdrop: Backdrop, send: () -> Unit, stop: () -> Unit) {
    val t = tint
    val haptics = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val field = RoundedCornerShape(24.dp)
        Row(Modifier.weight(1f).heightIn(min = 48.dp)
            .liquidGlass(backdrop, field, film = if (t.dark) Chrome.film else Color.White.copy(alpha = .72f), rim = Chrome.halo, shadow = Chrome.haloRadius, innerRim = Chrome.innerRim, highlight = null, interactive = false)
            .chromeEdge(field).padding(start = 6.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(CircleShape).clickable(role = Role.Button) { }.semantics { contentDescription = "+" }, contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.Plus, t.secondaryLabel, size = 18.dp)
            }
            Spacer(Modifier.width(4.dp))
            Box(Modifier.weight(1f).padding(vertical = 12.dp)) {
                if (draft.isEmpty()) BasicText(stringResource(R.string.composer_hint), style = TextStyle(color = t.homePlaceholder.copy(alpha = .8f), fontSize = IosType.body))
                BasicTextField(draft, onDraft, Modifier.fillMaxWidth(), textStyle = TextStyle(color = t.label, fontSize = IosType.body), cursorBrush = SolidColor(t.blue), maxLines = 6)
            }
        }
        val mode = when { busy -> 2; draft.isNotBlank() -> 1; else -> 0 }
        val source = remember { MutableInteractionSource() }
        val ground by animateColorAsState(if (mode == 2) t.solid else t.blue, tween(180), label = "btn")
        Box(Modifier.size(48.dp).pressableScale(source, shape = CircleShape).clip(CircleShape).background(ground)
            .clickable(source, null, role = Role.Button) { when (mode) { 1 -> { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); send() }; 2 -> stop(); else -> {} } }
            .semantics { contentDescription = if (mode == 2) "stop" else "send" },
            contentAlignment = Alignment.Center) {
            AnimatedContent(mode, transitionSpec = { (fadeIn(tween(120)) + scaleIn(spring(0.7f, 600f), 0.6f)) togetherWith fadeOut(tween(90)) }, label = "glyph") { m ->
                when (m) { 2 -> GlyphIcon(Glyph.Stop, t.onSolid, size = 22.dp); 1 -> GlyphIcon(Glyph.ArrowUp, Color.White, size = 20.dp, weight = 2.5.dp); else -> GlyphIcon(Glyph.Wave, Color.White, size = 22.dp) }
            }
        }
    }
}

@Composable
private fun Conversation(session: FakeSession, topPad: androidx.compose.ui.unit.Dp, bottomPad: androidx.compose.ui.unit.Dp) {
    val list = rememberLazyListState()
    val rows = session.rows
    LaunchedEffect(rows.size, session.thinking) { if (rows.isNotEmpty()) list.animateScrollToItem(rows.size + 1) }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(top = topPad, bottom = bottomPad, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(rows, key = { it.id }) { row ->
            when (row) {
                is Row.User -> Rising(row.id, fresh = System.currentTimeMillis() - row.at < 600) { Bubble(row.text, outgoing = true) }
                is Row.Assistant -> Bubble(row.text, outgoing = false)
                is Row.Task -> TaskCard(row)
            }
        }
        item(key = "thinking") { AnimatedVisibility(session.thinking, enter = fadeIn(tween(200, 150)), exit = fadeOut(tween(120))) { TypingDots() } }
    }
}

/** Your words rise out of the message field on their own spring (iOS: response 0.45, damping 0.85). */
@Composable
private fun Rising(id: Long, fresh: Boolean, content: @Composable () -> Unit) {
    // Only a message just sent rises; one that scrolls back into view (or was there at launch) is simply there.
    val y = remember(id) { Animatable(if (fresh) 1f else 0f) }
    LaunchedEffect(id) { y.animateTo(0f, spring(0.85f, 195f)) }
    Box(Modifier.graphicsLayer { translationY = y.value * 120.dp.toPx(); alpha = 1f - y.value * 0.6f }) { content() }
}

/** MessageBubble: yours in the brand blue with the small corner bottom-right, the agent's in a white bubble with a soft shadow. */
@Composable
private fun Bubble(text: String, outgoing: Boolean) {
    val t = tint
    val shape = if (outgoing) RoundedCornerShape(22.dp, 22.dp, 7.dp, 22.dp) else RoundedCornerShape(22.dp, 22.dp, 22.dp, 7.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start) {
        if (outgoing) Spacer(Modifier.width(60.dp))
        BasicText(text,
            Modifier.widthIn(max = if (outgoing) 320.dp else 600.dp)
                .then(if (outgoing) Modifier.clip(shape).background(t.blue) else Modifier.glassCard(shape))
                .padding(horizontal = 18.dp, vertical = 13.dp),
            style = TextStyle(color = if (outgoing) Color.White else t.label, fontSize = IosType.body, lineHeight = IosType.body * 1.3f))
        if (!outgoing) Spacer(Modifier.width(60.dp))
    }
}

@Composable
private fun TypingDots() {
    val t = tint
    val phase = rememberInfiniteTransition(label = "dots").animateFloat(0f, 3f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "p")
    Row(Modifier.padding(start = 6.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(3) { i ->
            val k = (1f - kotlin.math.abs(((phase.value - i + 3f) % 3f) - 0.5f).coerceAtMost(1f))
            Box(Modifier.size(7.dp).graphicsLayer { alpha = 0.35f + 0.65f * k; translationY = -2.dp.toPx() * k }.clip(CircleShape).background(t.secondaryLabel))
        }
    }
}
