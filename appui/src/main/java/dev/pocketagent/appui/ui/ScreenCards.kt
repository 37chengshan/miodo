package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.agent.DegradeCause
import dev.pocketagent.agent.DegradeNotice
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.agent.ScreenStatus
import dev.pocketagent.agent.SessionNotice
import dev.pocketagent.agent.SessionNoticeAction
import dev.pocketagent.agent.SessionNoticeKind
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import kotlinx.coroutines.delay

/*
 * What the app says as itself (tt 11-23: a message is only ever the model's own words). Everything here sits above
 * the field, never in the conversation: which screen a task uses and how to change it, the question before a task
 * takes the owner's screen, and the notices.
 */

@Composable
private fun Strip(amber: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val t = tint
    val shape = RoundedCornerShape(Radius.group)
    Column(Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).padding(bottom = 8.dp).clip(shape).background(t.card)
        .then(if (amber) Modifier.border(1.dp, t.amberLine, shape) else if (t.dark) Modifier else Modifier.border(1.dp, t.line, shape))
        .semantics { liveRegion = LiveRegionMode.Polite }, content = content)
}

@Composable
private fun Reveal(visible: Boolean, content: @Composable () -> Unit) = AnimatedVisibility(visible,
    enter = expandVertically(Physics.fold(), expandFrom = Alignment.Bottom) + fadeIn(Physics.quick()),
    exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Bottom) + fadeOut(Physics.quick())) { content() }

/** The mode a task runs in, always in sight, with what is true right now: the dot is green only when it can be kept. */
@Composable
fun ModeChip(status: ScreenStatus, onPair: () -> Unit) {
    val t = tint
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(RunModePref.get(ctx)) }
    // The settings page and a sentence ("only your own screen") write the same preference.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) { mode = RunModePref.get(ctx); onPauseOrDispose { } }
    LaunchedEffect(status) { mode = RunModePref.get(ctx) }
    var open by remember { mutableStateOf(false) }
    // The link's own state: what the pairing page says is what this says, with or without a task.
    val link = vdLink()
    val line = when {
        status.actual == ScreenActual.Virtual -> R.string.mode_now_virtual
        status.actual == ScreenActual.Main -> R.string.mode_now_main
        mode == RunMode.Foreground -> null
        link == VdLink.Link.NotPaired -> R.string.mode_not_paired
        link == VdLink.Link.Down -> R.string.mode_disconnected
        link == VdLink.Link.Connecting -> R.string.mode_connecting
        else -> null
    }
    val warn = mode != RunMode.Foreground && status.actual != ScreenActual.Virtual && link != VdLink.Link.Up
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    val edge = with(LocalDensity.current) { COMPOSER_EDGE.roundToPx() }
    Box(Modifier.padding(start = COMPOSER_EDGE, end = COMPOSER_EDGE, bottom = 4.dp)) {
        Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.DropdownList, onClickLabel = stringResource(R.string.run_mode)) { open = true },
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clip(CircleShape).background(t.card).then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, CircleShape)).padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (warn) t.amber else t.green))
                BasicText(stringResource(runModeName(mode)), Modifier.padding(start = 8.dp), style = TextStyle(color = t.label, fontSize = IosType.footnote, fontWeight = FontWeight.Medium))
                if (line != null) BasicText(stringResource(line), Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = TextStyle(color = if (warn) t.amberInk else t.secondaryLabel, fontSize = IosType.footnote))
            }
        }
        MenuPopup(visible = open, onDismissRequest = { open = false }, origin = androidx.compose.ui.graphics.TransformOrigin(0f, 1f),
            positioner = positionedAt { anchor, _, _, popup -> IntOffset(anchor.left.coerceAtLeast(edge), (anchor.top - popup.height - gap).coerceAtLeast(0)) }) {
            Column(Modifier.width(288.dp).shadow(18.dp, RoundedCornerShape(Radius.card), ambientColor = Color.Black.copy(alpha = .12f), spotColor = Color.Black.copy(alpha = .12f))
                .clip(RoundedCornerShape(Radius.card)).background(if (t.dark) Color(0xFF2C2C2E) else Color.White).padding(vertical = 6.dp)) {
                RunMode.entries.forEach { m ->
                    Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { mode = m; RunModePref.set(ctx, m); open = false }.padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(stringResource(runModeName(m)), style = TextStyle(color = t.label, fontSize = IosType.body))
                            BasicText(stringResource(when (m) { RunMode.Auto -> R.string.mode_auto_is; RunMode.VirtualOnly -> R.string.mode_virtual_is; RunMode.Foreground -> R.string.mode_foreground_is }),
                                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 16.sp))
                        }
                        if (m == mode) GlyphIcon(Glyph.Check, t.blue, Modifier.padding(start = 12.dp), size = IconSize.medium, weight = IconStroke.bold)
                    }
                }
                if (warn) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp).height(0.5.dp).background(t.line))
                    BasicText(stringResource(if (link == VdLink.Link.NotPaired) R.string.mode_pair else R.string.mode_reconnect),
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { open = false; onPair() }.padding(horizontal = 18.dp, vertical = 12.dp), style = TextStyle(color = t.blueText, fontSize = IosType.body))
                }
            }
        }
    }
}

/**
 * Before a task takes the owner's screen it asks, with the reason; after a refusal it says why. The run is frozen
 * while [DegradeNotice.asksMain], so this card is the only way on. A verdict stays until read.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DegradeCard(notice: DegradeNotice?, onAnswer: (Boolean) -> Unit, onPair: () -> Unit) {
    var read by remember { mutableStateOf<DegradeNotice?>(null) }
    var shown by remember { mutableStateOf<DegradeNotice?>(null) }
    if (notice != null) shown = notice
    Reveal(notice != null && notice != read) {
        val n = shown ?: return@Reveal
        val t = tint
        Strip(amber = true) {
            Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(stringResource(degradeTitle(n.cause)), style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
                BasicText(if (n.asksMain) stringResource(R.string.degrade_ask, n.appLabel) else stringResource(degradeVerdict(n.cause)),
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, lineHeight = 20.sp))
                FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (n.asksMain) {
                        StripPill(stringResource(R.string.degrade_yes), true) { onAnswer(true) }
                        StripPill(stringResource(R.string.degrade_no), false) { onAnswer(false) }
                    } else StripPill(stringResource(R.string.notice_ok), false) { read = n }
                    if (n.cause == DegradeCause.NOT_PAIRED || n.cause == DegradeCause.DISCONNECTED)
                        StripPill(stringResource(if (n.cause == DegradeCause.NOT_PAIRED) R.string.mode_pair else R.string.mode_reconnect), false, onPair)
                }
            }
        }
    }
}

private fun degradeTitle(c: DegradeCause) = when (c) {
    DegradeCause.NOT_PAIRED -> R.string.degrade_not_paired
    DegradeCause.DISCONNECTED -> R.string.degrade_disconnected
    DegradeCause.CREATE_FAILED -> R.string.degrade_create_failed
    DegradeCause.ESCAPED_TO_MAIN -> R.string.degrade_escaped
    DegradeCause.IN_USE_ON_MAIN -> R.string.degrade_in_use
    DegradeCause.APP_CLOSED_BY_SYSTEM -> R.string.degrade_closed
    DegradeCause.NO_PICTURE -> R.string.degrade_no_picture
}

private fun degradeVerdict(c: DegradeCause) = when (c) {
    DegradeCause.NOT_PAIRED, DegradeCause.DISCONNECTED, DegradeCause.CREATE_FAILED -> R.string.degrade_stopped
    DegradeCause.ESCAPED_TO_MAIN -> R.string.degrade_escaped_is
    DegradeCause.IN_USE_ON_MAIN -> R.string.degrade_in_use_is
    DegradeCause.APP_CLOSED_BY_SYSTEM -> R.string.degrade_closed_is
    DegradeCause.NO_PICTURE -> R.string.degrade_no_picture_is
}

/** The kinds that are only good news: they leave on their own. Anything the owner must know waits to be read. */
private val passing = setOf(SessionNoticeKind.TRIGGER_QUEUED, SessionNoticeKind.SCHEDULE_SAVED, SessionNoticeKind.MEMORY_RESULT, SessionNoticeKind.DECLINED)

/** At most two at once, an unknown result always among them. */
internal fun noticesToShow(all: List<SessionNotice>): List<SessionNotice> =
    all.sortedWith(compareByDescending<SessionNotice> { it.kind == SessionNoticeKind.RESULT_UNKNOWN }.thenByDescending { it.id }).take(2)

@Composable
fun NoticeStrips(notices: List<SessionNotice>, onDismiss: (Long) -> Unit, onPair: () -> Unit, onModel: () -> Unit, onUndoMemory: (() -> Unit)? = null, onReviewSends: () -> Unit = {}) {
    val t = tint
    val close = stringResource(R.string.notice_close)
    noticesToShow(notices).forEach { n ->
        key(n.id) {
            var shown by remember { mutableStateOf(false) }
            // UIAUDIT P0-8: a strip folds away first and only then leaves the list, so the stack never jumps.
            var leaving by remember { mutableStateOf(false) }
            val leave = { shown = false; leaving = true }
            LaunchedEffect(leaving) { if (leaving) { delay(280); onDismiss(n.id) } }
            val undo = onUndoMemory?.takeIf { n.id == notices.lastOrNull { m -> m.kind == SessionNoticeKind.MEMORY_RESULT }?.id }
            LaunchedEffect(undo != null) { if (!leaving) shown = true; if (n.kind in passing && undo == null) { delay(6_000); leave() } } // clock: how long good news stays
            Reveal(shown) {
                Strip(amber = n.kind == SessionNoticeKind.RESULT_UNKNOWN) {
                    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(n.text, Modifier.weight(1f).padding(vertical = 12.dp), style = TextStyle(color = t.label, fontSize = IosType.subheadline, lineHeight = 20.sp))
                        val go = if (undo != null) R.string.memory_undo_action to undo else when (n.action) {
                            SessionNoticeAction.OPEN_PAIRING -> R.string.mode_pair to onPair
                            SessionNoticeAction.OPEN_MODEL_SETTINGS -> R.string.notice_model to onModel
                            SessionNoticeAction.REVIEW_SENDS -> R.string.notice_review_sends to onReviewSends
                            else -> null
                        }
                        if (go != null) BasicText(stringResource(go.first), Modifier.heightIn(min = 48.dp).clickable(enabled = !leaving, role = Role.Button, onClick = go.second).padding(horizontal = 8.dp, vertical = 14.dp),
                            style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
                        Box(Modifier.size(48.dp).clip(CircleShape).clickable(enabled = !leaving, role = Role.Button) { leave() }.semantics { contentDescription = close }, contentAlignment = Alignment.Center) {
                            GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro)
                        }
                    }
                }
            }
        }
    }
}

/** First launch: what to call the owner, asked by the app and not in the model's name. Opens the names card; gone once anything is sent. */
@Composable
fun NameAsk(visible: Boolean, onTell: () -> Unit, onSkip: () -> Unit) {
    val t = tint
    val close = stringResource(R.string.names_skip)
    Reveal(visible) {
        Strip {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(stringResource(R.string.name_ask), Modifier.weight(1f).clickable(role = Role.Button, onClick = onTell).heightIn(min = 48.dp).padding(vertical = 14.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.subheadline))
                GlyphIcon(Glyph.Pencil, t.blueText, size = IconSize.medium)
                Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onSkip).semantics { contentDescription = close }, contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.Cross, t.secondaryLabel, size = IconSize.micro)
                }
            }
        }
    }
}

@Composable
private fun StripPill(label: String, primary: Boolean, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    // D1 (UIREVIEW3): ink for the primary, quiet grey for the other — no brand blue on buttons.
    BasicText(label, Modifier.heightIn(min = Space.x4).pressableScale(source, shape = CircleShape).clip(CircleShape).background(if (primary) t.solid else t.tertiaryFill)
        .clickable(source, null, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        style = TextStyle(color = if (primary) t.onSolid else t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
}
