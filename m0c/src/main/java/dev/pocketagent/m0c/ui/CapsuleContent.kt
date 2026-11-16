package dev.pocketagent.m0c.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import dev.pocketagent.m0c.R

/** One fact on the checklist. value == null means the device could not verify it. */
data class Fact(val label: String, val value: String?)

/** Everything the capsule can show. Plain data so previews and tests do not need the engine. */
sealed interface CapsuleState {
    data object Hidden : CapsuleState
    data class Working(val step: String) : CapsuleState
    data class Review(val facts: List<Fact>) : CapsuleState {
        val allVerified: Boolean get() = facts.all { it.value != null }
    }
}

enum class CapsuleButton { ALLOW, DENY, STOP }

@Composable
fun Capsule(
    state: CapsuleState,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onStop: () -> Unit,
    onButtonPlaced: (CapsuleButton, LayoutCoordinates) -> Unit = { _, _ -> },
    onBallDrag: (Float) -> Unit = {},
    maxCardWidth: androidx.compose.ui.unit.Dp = Size.cardMaxWidth,
    maxCardHeight: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp.Unspecified,
) {
    if (state is CapsuleState.Hidden) return
    // The card grows out of the ball, which sits at the end edge (right in LTR, left in RTL).
    val origin = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TransformOrigin(0f, 0f) else TransformOrigin(1f, 0f)
    // Transparent margin only for shadows: the whole window rectangle intercepts touches, so keep it minimal.
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(Space.xs)) {
        AnimatedVisibility(
            visible = state is CapsuleState.Review,
            enter = fadeIn(tween(Motion.CARD_IN_MS, easing = FastOutSlowInEasing)) +
                scaleIn(tween(Motion.CARD_IN_MS, easing = FastOutSlowInEasing), initialScale = 0.92f, transformOrigin = origin),
            exit = fadeOut(tween(Motion.CARD_OUT_MS)) +
                scaleOut(tween(Motion.CARD_OUT_MS), targetScale = 0.96f, transformOrigin = origin),
        ) {
            val review = state as? CapsuleState.Review
            if (review != null) ReviewCard(review, onAllow, onDeny, onStop, onButtonPlaced, maxCardWidth, maxCardHeight)
        }
        if (state is CapsuleState.Working) {
            StepBubble(state.step, onStop, onButtonPlaced)
        }
        Spacer(Modifier.width(Space.s))
        Ball(attention = state is CapsuleState.Review, onDrag = onBallDrag)
    }
}

@Composable
private fun StepBubble(step: String, onStop: () -> Unit, onPlaced: (CapsuleButton, LayoutCoordinates) -> Unit) {
    val c = LocalCapsuleColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = Space.xs)
            .shadow(6.dp, CircleShape, clip = false)
            .background(c.ball, CircleShape)
            .padding(start = Space.l),
    ) {
        BasicText(
            step,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = c.onBall, fontSize = Type.label),
            modifier = Modifier.widthIn(max = 200.dp),
        )
        PlainButton(stringResource(R.string.capsule_stop), c.onBallDanger, onStop,
            Modifier.onGloballyPositioned { onPlaced(CapsuleButton.STOP, it) })
    }
}

@Composable
private fun ReviewCard(
    review: CapsuleState.Review,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onStop: () -> Unit,
    onPlaced: (CapsuleButton, LayoutCoordinates) -> Unit,
    maxWidth: androidx.compose.ui.unit.Dp,
    maxHeight: androidx.compose.ui.unit.Dp,
) {
    val c = LocalCapsuleColors.current
    val shape = RoundedCornerShape(Size.cardRadius)
    Column(
        modifier = Modifier
            .widthIn(max = maxWidth)
            .then(if (maxHeight != androidx.compose.ui.unit.Dp.Unspecified) Modifier.heightIn(max = maxHeight) else Modifier)
            .shadow(12.dp, shape, clip = false)
            .background(c.card, shape)
            .padding(start = Space.l, end = Space.s, top = Space.s, bottom = Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            BasicText(
                stringResource(R.string.capsule_review_title),
                style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.weight(1f),
            )
            PlainButton(stringResource(R.string.capsule_stop), c.danger, onStop,
                Modifier.onGloballyPositioned { onPlaced(CapsuleButton.STOP, it) })
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(Space.m),
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(end = Space.s, top = Space.xs),
        ) {
            review.facts.forEachIndexed { i, fact -> FactRow(fact, i) }
        }
        Spacer(Modifier.size(Space.xl))
        if (!review.allVerified) {
            BasicText(
                stringResource(R.string.capsule_cannot_verify),
                style = TextStyle(color = c.danger, fontSize = Type.caption),
                modifier = Modifier.padding(end = Space.s, bottom = Space.m),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s), modifier = Modifier.padding(end = Space.s)) {
            PillButton(
                stringResource(R.string.capsule_deny), c.neutralFill, c.ink, onDeny,
                Modifier.weight(1f).onGloballyPositioned { onPlaced(CapsuleButton.DENY, it) },
            )
            if (review.allVerified) {
                PillButton(
                    stringResource(R.string.capsule_allow), c.primary, c.onPrimary, onAllow,
                    Modifier.weight(1.4f).onGloballyPositioned { onPlaced(CapsuleButton.ALLOW, it) },
                    bold = true,
                )
            }
        }
        if (review.allVerified) {
            BasicText(
                stringResource(R.string.capsule_auth_hint),
                style = TextStyle(color = c.sub, fontSize = Type.caption),
                modifier = Modifier.padding(top = Space.s),
            )
        }
    }
}

@Composable
private fun FactRow(fact: Fact, index: Int) {
    val c = LocalCapsuleColors.current
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val p by animateFloatAsState(
        if (shown) 1f else 0f,
        tween(Motion.ROW_IN_MS, delayMillis = index * Motion.ROW_STAGGER_MS, easing = FastOutSlowInEasing),
        label = "row",
    )
    val ok = fact.value != null
    val verifiedCd = stringResource(R.string.capsule_cd_verified)
    val unverifiedCd = stringResource(R.string.capsule_cd_unverified)
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .graphicsLayer { alpha = p; translationY = (1f - p) * 4.dp.toPx() }
            .semantics(mergeDescendants = true) {},
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(Size.check)
                .background(if (ok) c.verifiedFill else c.dangerFill, CircleShape)
                .semantics { contentDescription = if (ok) verifiedCd else unverifiedCd },
        ) { if (ok) CheckMark(c.verified, p) else Bang(c.danger) }
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            BasicText(fact.label, style = TextStyle(color = c.sub, fontSize = Type.label, lineHeight = 1.6.em))
            Spacer(Modifier.size(2.dp))
            ScrollFade(
                text = fact.value ?: stringResource(R.string.capsule_unverified),
                style = TextStyle(
                    color = if (ok) c.ink else c.danger,
                    fontSize = Type.body,
                    fontWeight = if (ok) FontWeight.Medium else FontWeight.Normal,
                    lineHeight = 1.45.em,
                ),
                fade = c.card,
            )
        }
    }
}

/** Long values scroll inside a capped box; a fade at the bottom shows there is more. */
@Composable
private fun ScrollFade(text: String, style: TextStyle, fade: Color) {
    val scroll = rememberScrollState()
    Box(Modifier.heightIn(max = Size.bodyMaxHeight)) {
        BasicText(text, style = style, modifier = Modifier.verticalScroll(scroll))
        if (scroll.maxValue > 0 && scroll.value < scroll.maxValue) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(28.dp)
                    .background(Brush.verticalGradient(listOf(fade.copy(alpha = 0f), fade))),
            )
        }
    }
}

@Composable
private fun CheckMark(color: Color, progress: Float) {
    Canvas(Modifier.size(12.dp)) {
        val w = size.width
        val path = Path().apply {
            moveTo(w * 0.08f, w * 0.55f); lineTo(w * 0.40f, w * 0.85f); lineTo(w * 0.95f, w * 0.18f)
        }
        drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round), alpha = progress)
    }
}

@Composable
private fun Bang(color: Color) {
    Canvas(Modifier.size(12.dp)) {
        val x = size.width / 2
        drawLine(color, Offset(x, size.height * 0.1f), Offset(x, size.height * 0.6f), 2.dp.toPx(), StrokeCap.Round)
        drawCircle(color, 1.4.dp.toPx(), Offset(x, size.height * 0.88f))
    }
}

@Composable
private fun Ball(attention: Boolean, onDrag: (Float) -> Unit) {
    val c = LocalCapsuleColors.current
    val ballCd = stringResource(R.string.capsule_cd_ball)
    val spin = rememberInfiniteTransition(label = "spin")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart), label = "a")
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(Size.ball)
            .shadow(6.dp, CircleShape, clip = false)
            .background(c.ball, CircleShape)
            .ballDrag(onDrag)
            .semantics { contentDescription = ballCd },
    ) {
        Canvas(Modifier.size(40.dp)) {
            drawArc(
                c.ballArc, startAngle = if (attention) -90f else angle, sweepAngle = if (attention) 360f else 100f,
                useCenter = false, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round), alpha = if (attention) 0.35f else 1f,
            )
        }
        BasicText("P", style = TextStyle(color = c.onBall, fontSize = Type.title, fontWeight = FontWeight.SemiBold))
        if (attention) {
            Box(Modifier.align(Alignment.TopEnd).size(14.dp).background(c.danger, CircleShape))
        }
    }
}

private fun Modifier.ballDrag(onDrag: (Float) -> Unit): Modifier =
    pointerInput(Unit) { detectVerticalDragGestures { change, dy -> change.consume(); onDrag(dy) } }

@Composable
private fun PillButton(label: String, fill: Color, ink: Color, onClick: () -> Unit, modifier: Modifier, bold: Boolean = false) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) Motion.PRESS_SCALE else 1f, tween(Motion.PRESS_MS), label = "press")
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .sizeIn(minHeight = Size.touch)
            .graphicsLayer { scaleX = s; scaleY = s }
            .background(if (pressed) lerpDark(fill) else fill, CircleShape)
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.l, vertical = Space.m),
    ) {
        BasicText(label, maxLines = 1, style = TextStyle(color = ink, fontSize = Type.body, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal))
    }
}

@Composable
private fun PlainButton(label: String, ink: Color, onClick: () -> Unit, modifier: Modifier) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .sizeIn(minWidth = Size.touch, minHeight = Size.touch)
            .graphicsLayer { alpha = if (pressed) 0.6f else 1f }
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.m),
    ) {
        BasicText(label, maxLines = 1, style = TextStyle(color = ink, fontSize = Type.body, fontWeight = FontWeight.Medium))
    }
}

private fun lerpDark(c: Color) = Color(c.red * 0.9f, c.green * 0.9f, c.blue * 0.9f, c.alpha)
