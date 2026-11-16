package dev.pocketagent.appui.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.pocketagent.appui.R
import dev.pocketagent.appui.mascot.Mascot
import dev.pocketagent.appui.mascot.MascotState
import dev.pocketagent.appui.proto.*
import java.time.LocalTime

private val ease = FastOutSlowInEasing

@Composable
fun MainScreen(session: FakeSession, onGalleryNext: (() -> Unit)? = null) {
    val c = LocalAppColors.current
    val started = session.started
    // MO1: the mascot shrinks from the home hero into the header when the first message is sent.
    val mascotSize by animateDpAsState(if (started) 64.dp else Size.mascotHome, tween(Motion.HOME_TO_CHAT_MS, easing = ease), label = "mascot")
    var homeState by remember { mutableStateOf(MascotState.Wave) }
    val mascotState = if (!started) homeState else when (session.mood) {
        Mood.Thinking -> MascotState.Thinking
        Mood.Working -> MascotState.PhoneUse
        Mood.Waiting -> MascotState.Idle
        Mood.Success -> MascotState.Wave
        Mood.Fail, Mood.Idle -> MascotState.Idle
    }
    Column(Modifier.fillMaxSize().background(c.bg).systemBarsPadding().imePadding()) {
        // Header: mascot + live status (our addition: the mascot doubles as the task status light).
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (started) Arrangement.Start else Arrangement.Center,
        ) {
            Mascot(mascotState, Modifier.size(mascotSize), stringResource(R.string.cd_mascot), onFinished = { if (!started) homeState = MascotState.Idle })
            AnimatedVisibility(started, enter = fadeIn(tween(Motion.BLOCK_IN_MS, delayMillis = 160)), exit = fadeOut(tween(Motion.CARD_OUT_MS))) {
                Column(Modifier.padding(start = Space.m).weight(1f, fill = false)) {
                    BasicText(stringResource(R.string.app_name), style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold))
                    BasicText(statusLine(session), style = TextStyle(color = c.sub, fontSize = Type.caption))
                }
            }
            if (started) {
                Spacer(Modifier.weight(1f))
                PlainButton(stringResource(R.string.new_chat)) { session.reset(); homeState = MascotState.Wave }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (!started) Home(onChip = { session.send(it) }) else Conversation(session)
        }
        WaitingLayer(session)
        Composer(busy = session.busy, onSend = { session.send(it) }, onStop = { session.stop() })
        if (onGalleryNext != null) {
            Box(Modifier.fillMaxWidth().padding(bottom = Space.s), contentAlignment = Alignment.Center) {
                PlainButton(stringResource(R.string.gallery_next), onGalleryNext)
            }
        }
    }
}

@Composable
private fun statusLine(s: FakeSession): String {
    val t = s.rows.lastOrNull { it is Row.Task } as? Row.Task
    return when {
        s.thinking -> stringResource(R.string.thinking)
        s.waiting is Waiting.Approve -> stringResource(R.string.wait_approve_title)
        t?.phase == TaskPhase.Running -> stringResource(R.string.task_running)
        t?.phase == TaskPhase.Done -> stringResource(R.string.task_done)
        t?.phase == TaskPhase.Stopped -> stringResource(R.string.task_stopped)
        else -> ""
    }
}

@Composable
private fun Home(onChip: (String) -> Unit) {
    val c = LocalAppColors.current
    val hour = remember { LocalTime.now().hour }
    val greet = stringResource(if (hour < 12) R.string.greeting_morning else if (hour < 18) R.string.greeting_afternoon else R.string.greeting_evening)
    Column(Modifier.fillMaxSize().padding(horizontal = Space.xl), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(Space.xs))
        BasicText(greet, style = TextStyle(color = c.ink, fontSize = Type.greeting, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center))
        Spacer(Modifier.height(Space.s))
        BasicText(stringResource(R.string.home_prompt), style = TextStyle(color = c.sub, fontSize = Type.body, textAlign = TextAlign.Center, lineHeight = 1.4.em))
        Spacer(Modifier.weight(1f))
        val chips = listOf(R.string.chip_wechat, R.string.chip_settings, R.string.chip_search).map { stringResource(it) }
        FlowRowChips(chips, onChip)
        Spacer(Modifier.height(Space.m))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowChips(items: List<String>, onClick: (String) -> Unit) {
    val c = LocalAppColors.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        items.forEach { t ->
            Pressable(onClick = { onClick(t) }, modifier = Modifier.clip(RoundedCornerShape(Radius.pill)).background(c.surface).border(1.dp, c.line, RoundedCornerShape(Radius.pill))) {
                BasicText(t, Modifier.padding(horizontal = Space.l, vertical = Space.m), style = TextStyle(color = c.ink, fontSize = Type.body))
            }
        }
    }
}

@Composable
private fun Conversation(session: FakeSession) {
    val list = rememberLazyListState()
    val rows = session.rows
    LaunchedEffect(rows.size, session.thinking) { if (rows.isNotEmpty()) list.animateScrollToItem(rows.size - 1 + if (session.thinking) 1 else 0) }
    LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = Space.l, vertical = Space.s), verticalArrangement = Arrangement.spacedBy(Space.m)) {
        items(rows, key = { it.id }) { r ->
            // MO4: blocks land as a whole (fade + small rise), no typewriter.
            var shown by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { shown = true }
            val a by animateFloatAsState(if (shown) 1f else 0f, tween(Motion.BLOCK_IN_MS, easing = ease), label = "in")
            Box(Modifier.graphicsLayerIn(a)) {
                when (r) {
                    is Row.User -> UserBubble(r.text)
                    is Row.Assistant -> AssistantBlock(r.text)
                    is Row.Task -> TaskCard(r)
                }
            }
        }
        if (session.thinking) item("thinking") { ThinkingDots() }
    }
}

private fun Modifier.graphicsLayerIn(a: Float) = this.then(Modifier.graphicsLayer { alpha = a; translationY = (1f - a) * 12f * density })

@Composable
private fun UserBubble(text: String) {
    val c = LocalAppColors.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        BasicText(text, Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(Radius.bubble)).background(c.bubbleUser).padding(horizontal = Space.l, vertical = Space.m),
            style = TextStyle(color = c.onBubbleUser, fontSize = Type.body, lineHeight = 1.4.em))
    }
}

@Composable
private fun AssistantBlock(text: String) {
    val c = LocalAppColors.current
    BasicText(text, Modifier.fillMaxWidth().padding(end = Space.xxl), style = TextStyle(color = c.ink, fontSize = Type.body, lineHeight = 1.5.em))
}

@Composable
private fun ThinkingDots() {
    val c = LocalAppColors.current
    val t = rememberInfiniteTransition(label = "dots")
    Row(Modifier.padding(vertical = Space.s), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(3) { i ->
            val y by t.animateFloat(0f, 1f, infiniteRepeatable(keyframes { durationMillis = 900; 0f at 0; 1f at 150 + i * 120; 0f at 450 + i * 120 }), label = "d$i")
            Box(Modifier.size(7.dp).graphicsLayerIn(1f).offsetY(-4f * y).clip(CircleShape).background(c.sub))
        }
    }
}

private fun Modifier.offsetY(dpy: Float) = this.then(Modifier.graphicsLayer { translationY = dpy * density })

@Composable
private fun TaskCard(t: Row.Task) {
    val c = LocalAppColors.current
    val running = t.phase == TaskPhase.Running
    // MO8: same card changes surface/emphasis by phase; finished cards collapse to a result line.
    val bg by animateColorAsState(if (running) c.accentSoft else c.surface, tween(Motion.CARD_IN_MS), label = "bg")
    var expanded by remember(t.phase) { mutableStateOf(t.phase == TaskPhase.Running || t.phase == TaskPhase.WaitingYou) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(bg).border(1.dp, c.line, RoundedCornerShape(Radius.card))
        .clickable { expanded = !expanded }.padding(Space.l).animateContentSize(tween(Motion.CARD_IN_MS, easing = ease))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(t.title, Modifier.weight(1f), style = TextStyle(color = c.ink, fontSize = Type.body, fontWeight = FontWeight.SemiBold))
            val done = t.steps.count { it.done }
            val label = when (t.phase) {
                TaskPhase.Running, TaskPhase.WaitingYou -> stringResource(R.string.task_steps, minOf(done + 1, t.steps.size), t.steps.size)
                TaskPhase.Done -> stringResource(R.string.task_done)
                TaskPhase.Failed -> stringResource(R.string.task_failed)
                TaskPhase.Stopped -> stringResource(R.string.task_stopped)
            }
            val labelColor = when (t.phase) { TaskPhase.Done -> c.success; TaskPhase.Failed, TaskPhase.Stopped -> c.sub; else -> c.accent }
            BasicText(label, style = TextStyle(color = labelColor, fontSize = Type.caption, fontWeight = FontWeight.Medium))
        }
        if (expanded) {
            Spacer(Modifier.height(Space.m))
            t.steps.forEachIndexed { i, s ->
                val current = !s.done && (i == 0 || t.steps[i - 1].done) && (t.phase == TaskPhase.Running || t.phase == TaskPhase.WaitingYou)
                StepRow(s, current)
            }
        }
    }
}

@Composable
private fun StepRow(s: Step, current: Boolean) {
    val c = LocalAppColors.current
    val p = rememberInfiniteTransition(label = "breath")
    val breath by p.animateFloat(0.45f, 1f, infiniteRepeatable(tween(900, easing = ease), RepeatMode.Reverse), label = "b")
    Row(Modifier.padding(vertical = Space.xs), verticalAlignment = Alignment.CenterVertically) {
        val dot = when { s.done -> c.success; current -> c.accent; else -> c.line }
        Box(Modifier.size(10.dp).graphicsLayer { alpha = if (current) breath else 1f }.clip(CircleShape).background(dot))
        Spacer(Modifier.width(Space.m))
        BasicText(s.text, style = TextStyle(color = if (s.done || current) c.ink else c.sub, fontSize = Type.body))
    }
}

@Composable
private fun WaitingLayer(session: FakeSession) {
    val c = LocalAppColors.current
    val haptic = LocalHapticFeedback.current
    // MO11: the waiting card rises from the composer edge; only one card at a time.
    AnimatedContent(session.waiting, transitionSpec = {
        (slideInVertically(tween(Motion.CARD_IN_MS, easing = ease)) { it / 3 } + fadeIn(tween(Motion.CARD_IN_MS))) togetherWith fadeOut(tween(Motion.CARD_OUT_MS))
    }, label = "waiting") { w ->
        when (w) {
            null -> Spacer(Modifier.height(0.dp))
            is Waiting.Approve -> Card {
                BasicText(stringResource(R.string.wait_approve_title), style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold))
                Spacer(Modifier.height(Space.xs))
                BasicText(stringResource(R.string.wait_approve_reason), style = TextStyle(color = c.sub, fontSize = Type.caption, lineHeight = 1.4.em))
                Spacer(Modifier.height(Space.m))
                Fact(stringResource(R.string.wait_fact_app), w.app)
                Fact(stringResource(R.string.wait_fact_to), w.to)
                Fact(stringResource(R.string.wait_fact_body), w.body)
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    PillButton(stringResource(R.string.wait_deny), primary = false, modifier = Modifier.weight(1f)) { session.deny() }
                    PillButton(stringResource(R.string.wait_allow), primary = true, modifier = Modifier.weight(1f)) {
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm); session.allow()
                    }
                }
            }
            Waiting.Handoff -> Card {
                BasicText(stringResource(R.string.wait_handoff_title), style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold))
                BasicText(stringResource(R.string.wait_handoff_body), style = TextStyle(color = c.sub, fontSize = Type.body, lineHeight = 1.4.em))
                Spacer(Modifier.height(Space.m))
                PillButton(stringResource(R.string.wait_continue), primary = true, modifier = Modifier.fillMaxWidth()) { session.next() }
            }
            Waiting.Preparing -> Row(Modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.s), verticalAlignment = Alignment.CenterVertically) {
                ThinkingDots(); Spacer(Modifier.width(Space.s))
                BasicText(stringResource(R.string.wait_preparing), style = TextStyle(color = c.sub, fontSize = Type.caption))
            }
        }
    }
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    val c = LocalAppColors.current
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s).clip(RoundedCornerShape(Radius.card)).background(c.surface)
        .border(1.dp, c.line, RoundedCornerShape(Radius.card)).padding(Space.l), content = content)
}

@Composable
private fun Fact(label: String, value: String) {
    val c = LocalAppColors.current
    Column(Modifier.fillMaxWidth().padding(vertical = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, Modifier.weight(1f), style = TextStyle(color = c.sub, fontSize = Type.caption))
            BasicText("✓ " + stringResource(R.string.wait_verified), style = TextStyle(color = c.success, fontSize = Type.caption))
        }
        BasicText(value, style = TextStyle(color = c.ink, fontSize = Type.body, lineHeight = 1.4.em))
    }
}

@Composable
private fun Composer(busy: Boolean, onSend: (String) -> Unit, onStop: () -> Unit) {
    val c = LocalAppColors.current
    val haptic = LocalHapticFeedback.current
    var text by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f).heightIn(min = Size.composer).clip(RoundedCornerShape(26.dp)).background(c.surface).border(1.dp, c.line, RoundedCornerShape(26.dp))
            .padding(horizontal = Space.l, vertical = 14.dp), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) BasicText(stringResource(R.string.composer_hint), style = TextStyle(color = c.sub, fontSize = Type.body))
            BasicTextField(text, { text = it }, Modifier.fillMaxWidth(), textStyle = TextStyle(color = c.ink, fontSize = Type.body, lineHeight = 1.4.em), cursorBrush = SolidColor(c.accent), maxLines = 5)
        }
        Spacer(Modifier.width(Space.s))
        // Single primary button morphs between send and stop (MO23).
        val canSend = text.isNotBlank() && !busy
        val desc = stringResource(if (busy) R.string.cd_stop else R.string.cd_send)
        val bg by animateColorAsState(if (busy) c.ink else if (canSend) c.accent else c.surfaceAlt, tween(Motion.MORPH_MS), label = "btn")
        Pressable(enabled = busy || canSend, onClick = {
            if (busy) onStop() else { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onSend(text.trim()); text = "" }
        }, modifier = Modifier.size(Size.composer).clip(CircleShape).background(bg).semantics { contentDescription = desc; role = Role.Button }) {
            AnimatedContent(busy, transitionSpec = { (fadeIn(tween(Motion.MORPH_MS)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(Motion.MORPH_MS / 2)) }, label = "icon") { b ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (b) Box(Modifier.size(16.dp).clip(RoundedCornerShape(3.dp)).background(c.bg))
                    else BasicText("↑", style = TextStyle(color = if (canSend) c.onAccent else c.sub, fontSize = Type.title, fontWeight = FontWeight.Bold))
                }
            }
        }
    }
}

@Composable
fun Pressable(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable BoxScope.() -> Unit) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) Motion.PRESS_SCALE else 1f, tween(Motion.PRESS_MS), label = "press")
    Box(modifier.scale(s).clickable(src, null, enabled = enabled, onClick = onClick).defaultMinSize(Size.touch, Size.touch), contentAlignment = Alignment.Center, content = content)
}

@Composable
private fun PillButton(text: String, primary: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = LocalAppColors.current
    Pressable(onClick, modifier.clip(RoundedCornerShape(Radius.pill)).background(if (primary) c.accent else c.surfaceAlt).semantics { role = Role.Button }) {
        BasicText(text, Modifier.padding(horizontal = Space.l, vertical = Space.m), style = TextStyle(color = if (primary) c.onAccent else c.ink, fontSize = Type.body, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center))
    }
}

@Composable
private fun PlainButton(text: String, onClick: () -> Unit) {
    val c = LocalAppColors.current
    Pressable(onClick) { BasicText(text, Modifier.padding(horizontal = Space.m), style = TextStyle(color = c.accent, fontSize = Type.body, fontWeight = FontWeight.Medium), softWrap = false, maxLines = 1) }
}
