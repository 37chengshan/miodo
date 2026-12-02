package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.agent.WaitingForOwner.Action
import dev.pocketagent.agent.WaitingForOwner.Kind
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.ui.kit.MiodoButton
import dev.pocketagent.appui.ui.kit.miodoSheetSurface

/**
 * The run is frozen inside the task and needs the owner (W2a; PORT-BACKLOG UI #1, after Mika's takeover card).
 *
 * It sits where the owner's hands already are — right above the field — and offers exactly [WaitingForOwner.actions],
 * nothing more: a question is answered in the field below (whose hint says so), a captcha is taken over or handled.
 * One button is filled (the most likely next step), one is tinted, and the rest wait behind "more" with cancelling the
 * task last in red, so the destructive choice is never the easy one. [handedOver] is true after a take-over moved the app to
 * the owner's screen; the card then says that coming back here and pressing "Handled" carries on.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OwnerCard(
    waiting: WaitingForOwner?,
    handedOver: Boolean,
    onTakeOver: () -> Unit,
    onHandled: () -> Unit,
    onFinished: () -> Unit,
    onSkip: () -> Unit,
    onCancel: () -> Unit,
    onOpenLive: () -> Unit,
) {
    // UIAUDIT P0-8: the stack's fold spring, and the card keeps its last words while it folds away.
    var lastWaiting by remember { mutableStateOf(waiting) }
    if (waiting != null) lastWaiting = waiting
    AnimatedVisibility(waiting != null,
        enter = expandVertically(Physics.fold(), expandFrom = Alignment.Bottom) + fadeIn(Physics.quick()),
        exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Bottom) + fadeOut(Physics.quick())) {
        val w = lastWaiting ?: return@AnimatedVisibility
        val t = tint
        val shape = RoundedCornerShape(Radius.group)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).clip(shape).background(t.card)
                .then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, shape))
                .animateContentSize(Physics.fold())
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(start = Space.l, end = Space.m, top = 14.dp, bottom = Space.m),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(3.dp).height(16.dp).clip(RoundedCornerShape(2.dp)).background(t.amber))
                BasicText(stringResource(titleOf(w.kind)), Modifier.padding(start = 8.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.SemiBold))
            }
            (w.detail?.takeIf { it.isNotBlank() } ?: if (w.kind == Kind.Blocked) stringResource(R.string.owner_blocked_why) else null)?.let {
                BasicText(it, Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                    style = TextStyle(color = t.label, fontSize = IosType.subheadline, lineHeight = 21.sp))
            }
            val note = when {
                w.problem == WaitingForOwner.Problem.MoveToMainFailed -> R.string.owner_move_failed
                w.problem == WaitingForOwner.Problem.MoveBackFailed -> R.string.owner_move_back_failed
                w.problem == WaitingForOwner.Problem.NoTaskDisplay -> R.string.owner_no_display
                handedOver -> R.string.owner_handed_over
                Action.Answer in w.actions -> R.string.owner_answer_below
                else -> null
            }
            note?.let {
                BasicText(stringResource(it), style = TextStyle(color = if (w.problem != null) t.amberInk else t.secondaryLabel,
                    fontSize = IosType.footnote, lineHeight = 17.sp))
            }
            // U25 (tt 12-02): icon + short word, one filled, like every other card; at most three in the open.
            Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val (shown, more) = ownerChoices(w, handedOver)
                val live = w.problem == WaitingForOwner.Problem.MoveToMainFailed
                val act: (Action) -> Unit = { a ->
                    when (a) {
                        Action.TakeOver -> onTakeOver(); Action.Handled -> onHandled(); Action.FinishedMyself -> onFinished()
                        Action.Skip -> onSkip(); Action.Cancel -> onCancel(); Action.Answer -> Unit
                    }
                }
                if (live) CardActionChip(CardAct(Glyph.Screen, stringResource(R.string.owner_open_live), primary = true, enabled = waiting != null, onClick = onOpenLive))
                shown.forEachIndexed { i, a ->
                    CardActionChip(CardAct(glyphOf(a), stringResource(actionOf(a)), primary = i == 0 && !live, enabled = waiting != null) { act(a) })
                }
                if (more.isNotEmpty()) MoreChoices(more, act)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelAnswerChoices(choices: List<String>, enabled: Boolean = true, choose: (String) -> Unit) {
    if (choices.isEmpty()) return
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // F4: a closed question's pills stay visible (the owner can still read what was asked) but do nothing.
        choices.forEach { choice -> OwnerPill(choice, primary = false, onClick = { choose(choice) }, enabled = enabled) }
    }
}

/** A capsule: filled for the one likely step, tinted for the rest (one Prominent per surface). */
@Composable
private fun OwnerPill(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    // D1 (11-29): the primary pill is ink like every other primary action; the other a quiet grey.
    val fill: Color = if (primary) t.solid else t.tertiaryFill
    val ink: Color = if (primary) t.onSolid else t.label
    BasicText(label, Modifier.heightIn(min = 48.dp).pressableScale(source, shape = RoundedCornerShape(Radius.card)).clip(RoundedCornerShape(Radius.card))
        .background(if (enabled) fill else fill.copy(alpha = .35f))
        .clickable(source, null, enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 11.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
}

private fun titleOf(kind: Kind) = when (kind) {
    Kind.Captcha -> R.string.owner_title_captcha
    Kind.Login -> R.string.owner_title_login
    Kind.Payment -> R.string.owner_title_payment
    Kind.Question -> R.string.owner_title_question
    Kind.Blocked -> R.string.owner_title_blocked
}

private fun glyphOf(a: Action) = when (a) {
    Action.TakeOver -> Glyph.Hand
    Action.Handled, Action.FinishedMyself -> Glyph.Check
    Action.Skip -> Glyph.Chevron
    Action.Cancel, Action.Answer -> Glyph.Cross
}

private fun actionOf(a: Action) = when (a) {
    Action.TakeOver -> R.string.owner_take_over
    Action.Handled -> R.string.owner_handled
    Action.FinishedMyself -> R.string.owner_finished
    Action.Skip -> R.string.owner_skip
    Action.Cancel, Action.Answer -> R.string.owner_cancel
}

/**
 * U25 (tt 12-02): "我弄好了" (Handled) leads — the agent re-reads the screen, so it also covers "I finished it myself",
 * which no longer has its own button. Then "I'll do it" until the app is on the owner's screen; then cancel. Skip, when
 * offered, waits behind "more" with cancel, so at most three choices show.
 */
internal fun ownerChoices(w: WaitingForOwner, handedOver: Boolean): Pair<List<Action>, List<Action>> {
    val lead = listOfNotNull(Action.Handled, Action.TakeOver.takeUnless { handedOver || w.problem != null }).filter { it in w.actions }
    val rest = listOf(Action.Skip, Action.Cancel).filter { it in w.actions }
    return if (rest.size <= 1) (lead + rest) to emptyList() else lead to rest
}

@Composable
private fun MoreChoices(choices: List<Action>, onPick: (Action) -> Unit) {
    val t = tint
    var open by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val shadowPad = 24.dp
    val padPx = with(density) { shadowPad.roundToPx() }
    val rimColor = if (t.dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)
    Box {
        CardActionChip(CardAct(Glyph.Menu, stringResource(R.string.owner_more)) { open = true })
        MenuPopup(
            visible = open,
            onDismissRequest = { open = false },
            reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion(),
            origin = TransformOrigin(.5f, 1f),
            positioner = positionedAt { anchor, window, _, popup ->
                val minX = gap - padPx
                val maxX = (window.width - popup.width - gap + padPx).coerceAtLeast(minX)
                IntOffset((anchor.right - popup.width + padPx).coerceIn(minX, maxX), (anchor.top - popup.height + padPx - gap).coerceAtLeast(0))
            },
        ) {
            val shape = RoundedCornerShape(Radius.card)
            Box(Modifier.padding(shadowPad)) {
                Column(
                    Modifier.width(204.dp)
                        .softMenuShadow(Radius.card, t.dark)
                        .clip(shape)
                        .background(if (t.dark) Color(0xFF2C2C2E) else Color.White.copy(alpha = .97f))
                        .border(0.5.dp, rimColor, shape)
                        .padding(vertical = 4.dp),
                ) {
                    choices.forEachIndexed { i, a ->
                        if (i > 0) Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(t.line))
                        val ink = if (a == Action.Cancel) t.redInk else t.label
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(role = Role.Button) { open = false; onPick(a) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            GlyphIcon(glyphOf(a), if (a == Action.Cancel) t.redInk else t.secondaryLabel, size = IconSize.small, weight = IconStroke.bold)
                            BasicText(stringResource(actionOf(a)), Modifier.weight(1f), style = TextStyle(color = ink, fontSize = IosType.body))
                        }
                    }
                }
            }
        }
    }
}

/**
 * F4: the approval card, which is a different thing from a question.
 *
 * Poki's `ApprovalAskCard` is the reference: the card says what will happen (action, app, target, effect), how long
 * the answer is good for, and offers two answers — approve once, or don't. The countdown is the point, not decoration:
 * an approval whose window closed must say so and refuse the tap, because a late approval is an approval of a
 * situation that no longer exists.
 *
 * Kept apart from [OwnerCard] on purpose. A question is answered in words and continues the same run; an approval is
 * a decision about a specific action, and the two on one card is how "I typed an answer" gets read as consent.
 */
@Composable
internal fun ApprovalAskCard(
    approval: RunApproval,
    live: Boolean,
    now: Long,
    onDecide: (Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val t = tint
    val expired = approval.expiresAtMs?.let { now >= it } == true
    val left = approval.expiresAtMs?.let { ((it - now).coerceAtLeast(0)) / 1000 }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE)
            .miodoSheetSurface(highlightAmber = !expired)
            .padding(Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                stringResource(R.string.run_ui_approval),
                Modifier.weight(1f),
                style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold),
            )
            // Its own width, so the question does not jump each second.
            left?.let { seconds ->
                BasicText(
                    stringResource(R.string.run_ui_approval_left, "%d:%02d".format(seconds / 60, seconds % 60)),
                    style = TextStyle(color = t.amberInk, fontSize = IosType.caption, fontWeight = FontWeight.Medium),
                )
            }
        }
        ApprovalFact(stringResource(R.string.run_ui_approval_action), approval.action)
        ApprovalFact(stringResource(R.string.run_ui_approval_app), approval.app)
        approval.target?.let { ApprovalFact(stringResource(R.string.run_ui_approval_target), it) }
        approval.effect?.let { ApprovalFact(stringResource(R.string.run_ui_approval_effect), it) }
        if (expired) {
            BasicText(
                stringResource(R.string.run_ui_approval_expired),
                style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ApprovalButton(stringResource(R.string.run_ui_approval_deny), t.tertiaryFill, t.label,
                Modifier.weight(1f), live && !expired) { onDecide(false) }
            HoldToAllowButton(stringResource(R.string.run_ui_approval_allow_hold), stringResource(R.string.run_ui_approval_allow),
                t.solid, t.onSolid, Modifier.weight(1.35f), live && !expired, approval.requestId) { onDecide(true) }
        }
        dev.pocketagent.appui.ui.kit.MiodoButton(
            text = stringResource(R.string.run_ui_approval_cancel),
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth(),
            style = dev.pocketagent.appui.ui.kit.MiodoButtonStyle.Destructive,
            shape = CircleShape,
            leadingIcon = Glyph.Cross,
        )
    }
}

/** One answer on the approval card; a 48 dp target, disabled when the window is closed. */
@Composable
private fun ApprovalButton(
    text: String,
    ground: Color,
    ink: Color,
    modifier: Modifier,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    MiodoButton(text = text, onClick = onClick, modifier = modifier, enabled = enabled, groundOverride = ground, inkOverride = ink, leadingIcon = Glyph.Cross)
}

@Composable
private fun ApprovalFact(label: String, value: String) {
    val t = tint
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BasicText(label, Modifier.widthIn(min = 44.dp, max = 96.dp), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote))
        BasicText(value, Modifier.weight(1f), style = TextStyle(color = t.label, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
    }
}
