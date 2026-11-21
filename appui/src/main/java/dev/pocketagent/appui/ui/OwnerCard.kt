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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.agent.WaitingForOwner.Action
import dev.pocketagent.agent.WaitingForOwner.Kind
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.pressableScale

/**
 * The run is frozen inside the task and needs the owner (W2a; PORT-BACKLOG UI #1, after Mika's takeover card).
 *
 * It sits where the owner's hands already are — right above the field — and offers exactly [WaitingForOwner.actions],
 * nothing more: a question is answered in the field below (whose hint says so), a captcha is taken over or handled.
 * One button is filled (the most likely next step), the rest are tinted, and cancelling the task is plain red text
 * at the end, so the destructive choice is never the easy one. [handedOver] is true after a take-over moved the app to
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
    AnimatedVisibility(waiting != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        val w = waiting ?: return@AnimatedVisibility
        val t = tint
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = COMPOSER_EDGE).clip(shape).background(t.card)
                .then(if (t.dark) Modifier else Modifier.border(1.dp, t.line, shape))
                .animateContentSize(spring(1f, 500f))
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(3.dp).height(16.dp).clip(RoundedCornerShape(2.dp)).background(t.amber))
                BasicText(stringResource(titleOf(w.kind)), Modifier.padding(start = 8.dp),
                    style = TextStyle(color = t.label, fontSize = IosType.body, fontWeight = FontWeight.SemiBold))
            }
            w.detail?.takeIf { it.isNotBlank() }?.let {
                BasicText(it, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, lineHeight = 20.sp))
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
            FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // The filled one is the likely next step: take it over first, then "handled" once it is in your hands.
                val primary = when {
                    w.problem == WaitingForOwner.Problem.MoveToMainFailed -> null
                    handedOver && Action.Handled in w.actions -> Action.Handled
                    Action.TakeOver in w.actions -> Action.TakeOver
                    else -> null
                }
                if (w.problem == WaitingForOwner.Problem.MoveToMainFailed) OwnerPill(stringResource(R.string.owner_open_live), true, onOpenLive)
                w.actions.forEach { a ->
                    when (a) {
                        Action.TakeOver -> if (!handedOver && w.problem == null) OwnerPill(stringResource(R.string.owner_take_over), a == primary, onTakeOver)
                        Action.Handled -> OwnerPill(stringResource(R.string.owner_handled), a == primary, onHandled)
                        Action.FinishedMyself -> OwnerPill(stringResource(R.string.owner_finished), false, onFinished)
                        Action.Skip -> OwnerPill(stringResource(R.string.owner_skip), false, onSkip)
                        Action.Answer, Action.Cancel -> Unit
                    }
                }
                if (Action.Cancel in w.actions) BasicText(stringResource(R.string.owner_cancel),
                    Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button, onClick = onCancel)
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    style = TextStyle(color = t.red, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
            }
        }
    }
}

/** A capsule: filled for the one likely step, tinted for the rest (one Prominent per surface). */
@Composable
private fun OwnerPill(label: String, primary: Boolean, onClick: () -> Unit) {
    val t = tint
    val source = remember { MutableInteractionSource() }
    val fill: Color = if (primary) t.blue else t.blue.copy(alpha = .12f)
    val ink: Color = if (primary) Color.White else t.blueText
    BasicText(label, Modifier.heightIn(min = 40.dp).pressableScale(source, shape = RoundedCornerShape(20.dp)).clip(RoundedCornerShape(20.dp))
        .background(fill).clickable(source, null, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp),
        style = TextStyle(color = ink, fontSize = IosType.subheadline, fontWeight = FontWeight.Medium))
}

private fun titleOf(kind: Kind) = when (kind) {
    Kind.Captcha -> R.string.owner_title_captcha
    Kind.Login -> R.string.owner_title_login
    Kind.Payment -> R.string.owner_title_payment
    Kind.Question -> R.string.owner_title_question
    Kind.Blocked -> R.string.owner_title_blocked
}
