package dev.pocketagent.m0c.ui

import android.graphics.BitmapFactory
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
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
import androidx.compose.animation.togetherWith
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.em
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import dev.pocketagent.m0c.R

/** One fact on the checklist. value == null means the device could not verify it. */
data class Fact(val label: String, val value: String?)

/** Everything the capsule can show. Plain data so previews and tests do not need the engine. */
sealed interface CapsuleState {
    data object Hidden : CapsuleState
    /** A step under way; index/total (1-based) show as "2/4" when total > 0. */
    /** [needsYou]: the task waits for the owner, so the bubble leads to the app instead of stopping it. */
    data class Working(val step: String, val needsYou: Boolean = false) : CapsuleState
    /** The task ended: ok = done, otherwise failed or stopped. Shown briefly, then the capsule goes. */
    data class Finished(val ok: Boolean, val text: String) : CapsuleState
    /** [send] false: a sensitive tap that sends nothing; the title says "check before tapping". */
    data class Review(val facts: List<Fact>, val send: Boolean = true) : CapsuleState {
        val allVerified: Boolean get() = facts.all { it.value != null }
    }
    /** Unified host card + ball driven by [CapsuleHostState] across `:appui` and `:m0c-lib` (F09). */
    data class Host(val host: CapsuleHostState) : CapsuleState
}

enum class CapsuleButton { ALLOW, DENY, STOP }

@Composable
fun Capsule(
    state: CapsuleState,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onStop: () -> Unit,
    onOpen: () -> Unit = {},
    onButtonPlaced: (CapsuleButton, LayoutCoordinates) -> Unit = { _, _ -> },
    onBallDrag: (Float) -> Unit = {},
    onBallDragDelta: (Float, Float) -> Unit = { _, dy -> onBallDrag(dy) },
    onBallDragEnd: () -> Unit = {},
    onBallDoubleTap: () -> Unit = {},
    onHostToggleExpanded: () -> Unit = {},
    onHostTogglePause: () -> Unit = {},
    onHostStop: () -> Unit = {},
    onHostHandBack: () -> Unit = {},
    onHostSelectOption: (String) -> Unit = {},
    onHostSendFollowUp: (String, CapsuleFollowUpMode) -> Unit = { _, _ -> },
    onHostFollowUpModeChange: (CapsuleFollowUpMode) -> Unit = {},
    onHostScreenshot: () -> Unit = {},
    onHostFocusInput: (Boolean) -> Unit = {},
    maxCardWidth: androidx.compose.ui.unit.Dp = Size.cardMaxWidth,
    maxCardHeight: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp.Unspecified,
) {
    if (state is CapsuleState.Hidden) return
    if (state is CapsuleState.Host) {
        HostCapsule(
            host = state.host,
            onOpen = onOpen,
            onBallDragDelta = onBallDragDelta,
            onBallDragEnd = onBallDragEnd,
            onBallDoubleTap = onBallDoubleTap,
            onToggleExpanded = onHostToggleExpanded,
            onTogglePause = onHostTogglePause,
            onStop = onHostStop,
            onHandBack = onHostHandBack,
            onSelectOption = onHostSelectOption,
            onSendFollowUp = onHostSendFollowUp,
            onFollowUpModeChange = onHostFollowUpModeChange,
            onScreenshot = onHostScreenshot,
            onFocusInput = onHostFocusInput,
            maxCardWidth = maxCardWidth,
            maxCardHeight = maxCardHeight,
        )
        return
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // Felt once: when it needs your yes, and when the task ends.
    LaunchedEffect(state is CapsuleState.Review) { if (state is CapsuleState.Review) capsuleBuzz(ctx, needsYou = true) }
    LaunchedEffect(state is CapsuleState.Finished) { if (state is CapsuleState.Finished) capsuleBuzz(ctx, needsYou = false) }
    // The step bubble folds into the ball on a tap of the ball; a card asking for your yes always opens it.
    var folded by remember { mutableStateOf(false) }
    val asksYou = state is CapsuleState.Review || (state as? CapsuleState.Working)?.needsYou == true
    LaunchedEffect(asksYou) { if (asksYou) folded = false }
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
        AnimatedVisibility(
            visible = !folded && (state is CapsuleState.Working || state is CapsuleState.Finished),
            enter = fadeIn(tween(Motion.CARD_IN_MS)) + scaleIn(androidx.compose.animation.core.spring(0.75f, 520f), initialScale = 0.6f, transformOrigin = TransformOrigin(1f, 0.5f)),
            exit = fadeOut(tween(Motion.CARD_OUT_MS)) + scaleOut(tween(Motion.CARD_OUT_MS), targetScale = 0.6f, transformOrigin = TransformOrigin(1f, 0.5f)),
        ) {
            when (state) {
                is CapsuleState.Working -> StepBubble(state, onStop, onOpen, onButtonPlaced)
                is CapsuleState.Finished -> EndBubble(state)
                else -> Unit
            }
        }
        Spacer(Modifier.width(Space.s))
        Ball(
            mode = when (state) { is CapsuleState.Review -> BallMode.Attention; is CapsuleState.Finished -> if (state.ok) BallMode.Done else BallMode.Failed; is CapsuleState.Working -> if (state.needsYou) BallMode.Attention else BallMode.Working; else -> BallMode.Working },
            onTap = { if (state !is CapsuleState.Review) folded = !folded },
            onDoubleTap = onBallDoubleTap,
            onDragDelta = onBallDragDelta,
            onDragEnd = onBallDragEnd,
        )
    }
}

@Composable
private fun HostCapsule(
    host: CapsuleHostState,
    onOpen: () -> Unit,
    onBallDragDelta: (Float, Float) -> Unit,
    onBallDragEnd: () -> Unit,
    onBallDoubleTap: () -> Unit,
    onToggleExpanded: () -> Unit,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onHandBack: () -> Unit,
    onSelectOption: (String) -> Unit,
    onSendFollowUp: (String, CapsuleFollowUpMode) -> Unit,
    onFollowUpModeChange: (CapsuleFollowUpMode) -> Unit,
    onScreenshot: () -> Unit,
    onFocusInput: (Boolean) -> Unit,
    maxCardWidth: androidx.compose.ui.unit.Dp,
    maxCardHeight: androidx.compose.ui.unit.Dp,
) {
    if (host.phase == CapsulePhase.HIDDEN || host.fullscreenHidden) return
    val mode = when (host.phase) {
        CapsulePhase.RUNNING -> BallMode.Working
        CapsulePhase.PAUSED, CapsulePhase.WAITING_OWNER, CapsulePhase.TAKEOVER -> BallMode.Attention
        CapsulePhase.COMPLETED -> BallMode.Done
        CapsulePhase.FAILED -> BallMode.Failed
        CapsulePhase.HIDDEN -> BallMode.Working
    }
    val alpha by animateFloatAsState(if (host.dimmed && !host.expanded) 0.55f else 1f, tween(200), label = "dim")
    val pillText = host.currentAction.ifBlank {
        host.taskTitle.ifBlank {
            when (host.phase) {
                CapsulePhase.PAUSED -> stringResource(R.string.capsule_paused_label)
                CapsulePhase.TAKEOVER, CapsulePhase.WAITING_OWNER -> stringResource(R.string.capsule_takeover_label)
                else -> ""
            }
        }
    }
    val ballBlock: @Composable () -> Unit = {
        Ball(
            mode = mode,
            onTap = onToggleExpanded,
            onDoubleTap = onBallDoubleTap,
            onDragDelta = onBallDragDelta,
            onDragEnd = onBallDragEnd,
        )
    }
    val contentBlock: @Composable () -> Unit = {
        if (host.expanded) {
            HostExpandedCard(
                host = host,
                onOpen = onOpen,
                onCollapse = onToggleExpanded,
                onTogglePause = onTogglePause,
                onStop = onStop,
                onHandBack = onHandBack,
                onSelectOption = onSelectOption,
                onSendFollowUp = onSendFollowUp,
                onFollowUpModeChange = onFollowUpModeChange,
                onScreenshot = onScreenshot,
                onFocusInput = onFocusInput,
                maxCardWidth = maxCardWidth,
                maxCardHeight = maxCardHeight,
            )
        } else if (pillText.isNotBlank() || host.canHandBack) {
            HostCompactPill(
                host = host,
                pillText = pillText,
                onTapPill = onToggleExpanded,
                onHandBack = onHandBack,
                onStop = onStop,
            )
        }
    }
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .padding(Space.xs)
            .graphicsLayer { this.alpha = alpha },
    ) {
        if (host.dockSide == DockSide.START) {
            ballBlock()
            Spacer(Modifier.width(Space.s))
            contentBlock()
        } else {
            contentBlock()
            Spacer(Modifier.width(Space.s))
            ballBlock()
        }
    }
}

@Composable
private fun HostCompactPill(
    host: CapsuleHostState,
    pillText: String,
    onTapPill: () -> Unit,
    onHandBack: () -> Unit,
    onStop: () -> Unit,
) {
    val c = LocalCapsuleColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = Space.xs)
            .shadow(10.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = .15f), spotColor = Color.Black.copy(alpha = .15f))
            .background(c.card, CircleShape)
            .clickable(onClick = onTapPill)
            .padding(start = Space.l),
    ) {
        BasicText(
            pillText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = c.ink, fontSize = Type.label, fontWeight = FontWeight.Medium),
            modifier = Modifier.widthIn(max = 175.dp),
        )
        if (host.canHandBack) {
            SecondaryButton(
                label = host.handBackLabel.ifBlank { stringResource(R.string.capsule_hand_back) },
                ink = c.primary,
                onClick = onHandBack,
                modifier = Modifier,
            )
        } else {
            SecondaryButton(
                label = stringResource(R.string.capsule_stop),
                ink = c.danger,
                onClick = onStop,
                modifier = Modifier,
                showStop = true,
            )
        }
    }
}

@Composable
private fun HostExpandedCard(
    host: CapsuleHostState,
    onOpen: () -> Unit,
    onCollapse: () -> Unit,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onHandBack: () -> Unit,
    onSelectOption: (String) -> Unit,
    onSendFollowUp: (String, CapsuleFollowUpMode) -> Unit,
    onFollowUpModeChange: (CapsuleFollowUpMode) -> Unit,
    onScreenshot: () -> Unit,
    onFocusInput: (Boolean) -> Unit,
    maxCardWidth: androidx.compose.ui.unit.Dp,
    maxCardHeight: androidx.compose.ui.unit.Dp,
) {
    val c = LocalCapsuleColors.current
    var draft by remember { mutableStateOf("") }
    val shotBitmap = remember(host.screenshotBytes) {
        host.screenshotBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }
    val shape = RoundedCornerShape(Size.cardRadius)
    Column(
        modifier = Modifier
            .widthIn(max = maxCardWidth)
            .then(if (maxCardHeight != androidx.compose.ui.unit.Dp.Unspecified) Modifier.heightIn(max = maxCardHeight) else Modifier)
            .shadow(16.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = .18f), spotColor = Color.Black.copy(alpha = .18f))
            .background(c.card, shape)
            .padding(Space.m)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    host.taskTitle.ifBlank { stringResource(R.string.app_name) },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold),
                )
                if (host.elapsedLabel.isNotBlank() || host.currentAction.isNotBlank()) {
                    BasicText(
                        listOf(host.elapsedLabel, host.currentAction).filter { it.isNotBlank() }.joinToString(" · "),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = c.sub, fontSize = Type.caption),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                SecondaryButton(stringResource(R.string.capsule_open), c.primary, onOpen, Modifier)
                SecondaryButton(stringResource(R.string.capsule_collapse), c.sub, onCollapse, Modifier)
            }
        }

        if (shotBitmap != null) {
            Image(
                bitmap = shotBitmap,
                contentDescription = stringResource(R.string.capsule_screenshot),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(104.dp)
                    .clip(RoundedCornerShape(Size.rowRadius))
                    .background(c.rowFill),
            )
        }

        if (host.steps.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.rowFill, RoundedCornerShape(Size.rowRadius))
                    .padding(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                host.steps.takeLast(4).forEach { step ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(
                                    when {
                                        step.done -> c.verified
                                        step.current -> c.primary
                                        else -> c.sub.copy(alpha = 0.45f)
                                    },
                                    CircleShape,
                                ),
                        )
                        BasicText(
                            if (step.detail.isBlank()) step.title else "${step.title} · ${step.detail}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                color = if (step.current) c.ink else c.sub,
                                fontSize = Type.caption,
                                fontWeight = if (step.current) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                        )
                    }
                }
            }
        }

        host.statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            BasicText(
                msg,
                style = TextStyle(color = c.sub, fontSize = Type.caption),
            )
        }

        if (host.canHandBack) {
            PillButton(
                label = host.handBackLabel.ifBlank { stringResource(R.string.capsule_hand_back) },
                fill = c.primary,
                ink = c.onPrimary,
                onClick = onHandBack,
                modifier = Modifier.fillMaxWidth(),
                bold = true,
            )
        }

        if (host.options.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                host.options.forEach { opt ->
                    PillButton(
                        label = opt.label,
                        fill = if (opt.primary) c.primary else c.neutralFill,
                        ink = if (opt.primary) c.onPrimary else c.ink,
                        onClick = { onSelectOption(opt.id) },
                        modifier = Modifier,
                        bold = opt.primary,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            ModeChip(
                label = stringResource(R.string.capsule_steer),
                selected = host.followUpMode == CapsuleFollowUpMode.STEER,
                onClick = { onFollowUpModeChange(CapsuleFollowUpMode.STEER) },
            )
            ModeChip(
                label = stringResource(R.string.capsule_queue),
                selected = host.followUpMode == CapsuleFollowUpMode.QUEUE,
                onClick = { onFollowUpModeChange(CapsuleFollowUpMode.QUEUE) },
            )
            Spacer(Modifier.weight(1f))
            SecondaryButton(stringResource(R.string.capsule_screenshot), c.primary, onScreenshot, Modifier)
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.rowFill, RoundedCornerShape(Size.rowRadius))
                .border(1.dp, c.neutralFill, RoundedCornerShape(Size.rowRadius))
                .padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (draft.isEmpty()) {
                    BasicText(
                        stringResource(R.string.capsule_input_hint),
                        style = TextStyle(color = c.sub, fontSize = Type.caption),
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    textStyle = TextStyle(color = c.ink, fontSize = Type.body),
                    cursorBrush = SolidColor(c.primary),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { onFocusInput(it.isFocused) },
                )
            }
            SecondaryButton(
                label = stringResource(R.string.capsule_send),
                ink = if (draft.isNotBlank()) c.primary else c.sub,
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isNotEmpty()) {
                        onSendFollowUp(trimmed, host.followUpMode)
                        draft = ""
                        onFocusInput(false)
                    }
                },
                modifier = Modifier,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            val pauseLabel = if (host.paused || host.phase == CapsulePhase.PAUSED) {
                stringResource(R.string.capsule_resume)
            } else {
                stringResource(R.string.capsule_pause)
            }
            PillButton(
                label = pauseLabel,
                fill = c.neutralFill,
                ink = c.ink,
                onClick = onTogglePause,
                modifier = Modifier.weight(1f),
            )
            PillButton(
                label = stringResource(R.string.capsule_stop),
                fill = c.dangerFill,
                ink = c.danger,
                onClick = onStop,
                modifier = Modifier.weight(1f),
                bold = true,
            )
        }
    }
}

@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalCapsuleColors.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) c.primary.copy(alpha = 0.14f) else c.neutralFill)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.xs),
    ) {
        BasicText(
            label,
            style = TextStyle(
                color = if (selected) c.primary else c.sub,
                fontSize = Type.caption,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun StepBubble(state: CapsuleState.Working, onStop: () -> Unit, onOpen: () -> Unit, onPlaced: (CapsuleButton, LayoutCoordinates) -> Unit) {
    val c = LocalCapsuleColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = Space.xs)
            .shadow(10.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = .15f), spotColor = Color.Black.copy(alpha = .15f))
            .background(c.card, CircleShape)
            .padding(start = Space.l),
    ) {
        // A new step slides up into place; the old one slides up and away.
        androidx.compose.animation.AnimatedContent(
            targetState = state.step,
            transitionSpec = {
                (androidx.compose.animation.slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 2 } + fadeIn(tween(220))) togetherWith
                    (androidx.compose.animation.slideOutVertically(tween(160)) { -it / 2 } + fadeOut(tween(140)))
            },
            label = "step",
        ) { step ->
            BasicText(
                step,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = c.ink, fontSize = Type.label, fontWeight = FontWeight.Medium),
                modifier = Modifier.widthIn(max = 190.dp),
            )
        }
        if (state.needsYou) SecondaryButton(stringResource(R.string.capsule_open), c.ink, onOpen, Modifier)
        else SecondaryButton(stringResource(R.string.capsule_stop), c.danger, onStop,
            Modifier.onGloballyPositioned { onPlaced(CapsuleButton.STOP, it) }, showStop = true)
    }
}

/** The last word before the capsule goes: done with a green tick, otherwise the reason in red. */
@Composable
private fun EndBubble(state: CapsuleState.Finished) {
    val c = LocalCapsuleColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = Space.xs)
            .shadow(10.dp, CircleShape, clip = false, ambientColor = Color.Black.copy(alpha = .15f), spotColor = Color.Black.copy(alpha = .15f))
            .background(c.card, CircleShape)
            .sizeIn(minHeight = Size.touch)
            .padding(horizontal = Space.l),
    ) {
        BasicText(
            state.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = if (state.ok) c.verified else c.danger, fontSize = Type.label, fontWeight = FontWeight.Medium),
            modifier = Modifier.widthIn(max = 230.dp),
        )
    }
}

/** What the capsule makes you feel: one clear buzz when it needs your yes, a double tap when the task ends. */
private fun capsuleBuzz(ctx: android.content.Context, needsYou: Boolean) {
    val v = ctx.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator ?: return
    if (!v.hasVibrator()) return
    val click = android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
    val rise = android.os.VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
    val prims = if (needsYou) intArrayOf(rise, click) else intArrayOf(click)
    val effect = if (v.areAllPrimitivesSupported(*prims)) {
        android.os.VibrationEffect.startComposition().apply {
            if (needsYou) { addPrimitive(rise, .6f); addPrimitive(click, 1f, 30) } else { addPrimitive(click, .6f); addPrimitive(click, 1f, 90) }
        }.compose()
    } else android.os.VibrationEffect.createPredefined(if (needsYou) android.os.VibrationEffect.EFFECT_HEAVY_CLICK else android.os.VibrationEffect.EFFECT_DOUBLE_CLICK)
    // A buzz must never take the capsule down: it is on screen while the owner decides.
    runCatching { v.vibrate(effect) }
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
                stringResource(if (review.send) R.string.capsule_review_title else R.string.capsule_review_title_action),
                style = TextStyle(color = c.ink, fontSize = Type.title, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.weight(1f),
            )
            SecondaryButton(stringResource(R.string.capsule_stop), c.danger, onStop,
                Modifier.onGloballyPositioned { onPlaced(CapsuleButton.STOP, it) }, showStop = true)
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
                stringResource(if (review.send) R.string.capsule_cannot_verify else R.string.capsule_action_cannot_verify),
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

private enum class BallMode { Working, Attention, Done, Failed }

/** The three colours of the app's edge light: blue, violet, pink. */
private val ringColors = listOf(Color(0xFF4D8DFF), Color(0xFFA772FF), Color(0xFFFF73B3))

/**
 * The ball: the cat's face in a white circle. While a task works, a blue-violet-pink arc runs round it; when it
 * needs your yes the ring turns amber and breathes, with a red dot; at the end a green tick or a red mark pops
 * on its corner. A tap squashes it a little (and folds or opens the step bubble); drag it up or down.
 */
@Composable
private fun Ball(
    mode: BallMode,
    onTap: () -> Unit,
    onDoubleTap: () -> Unit = {},
    onDragDelta: (Float, Float) -> Unit,
    onDragEnd: () -> Unit = {},
) {
    val c = LocalCapsuleColors.current
    val ballCd = stringResource(R.string.capsule_cd_ball)
    val loop = rememberInfiniteTransition(label = "ball")
    val angle by loop.animateFloat(0f, 360f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart), label = "a")
    val breath by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "b")
    val badge by animateFloatAsState(if (mode == BallMode.Working) 0f else 1f, androidx.compose.animation.core.spring(0.45f, 600f), label = "badge")
    val squash = remember { androidx.compose.animation.core.Animatable(1f) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val amber = Color(0xFFFFA928)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(Size.ball)
            .graphicsLayer {
                val pulse = if (mode == BallMode.Attention) 1f + 0.05f * breath else 1f
                scaleY = squash.value * pulse; scaleX = (2f - squash.value) * pulse
            }
            .ballDrag(onDragDelta, onDragEnd)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        onDoubleTap()
                        scope.launch {
                            squash.animateTo(0.9f, tween(60)); squash.animateTo(1.06f, tween(90))
                            squash.animateTo(1f, androidx.compose.animation.core.spring(0.45f, 420f))
                        }
                    },
                    onTap = {
                        onTap()
                        scope.launch {
                            squash.animateTo(0.92f, tween(70)); squash.animateTo(1.05f, tween(110))
                            squash.animateTo(1f, androidx.compose.animation.core.spring(0.45f, 420f))
                        }
                    },
                )
            }
            .semantics { contentDescription = ballCd },
    ) {
        Canvas(Modifier.size(Size.ball)) {
            val w = 3.dp.toPx(); val r = size.minDimension / 2f - w / 2f
            when (mode) {
                BallMode.Working -> drawArc(
                    Brush.sweepGradient(listOf(Color.Transparent, ringColors[0], ringColors[1], ringColors[2], Color.Transparent), center),
                    startAngle = angle, sweepAngle = 300f, useCenter = false,
                    topLeft = Offset(center.x - r, center.y - r), size = androidx.compose.ui.geometry.Size(r * 2, r * 2),
                    style = Stroke(w, cap = StrokeCap.Round),
                )
                BallMode.Attention -> {
                    drawCircle(amber.copy(alpha = 0.18f + 0.22f * breath), r + w * (1f + breath))
                    drawCircle(amber, r, style = Stroke(w))
                }
                BallMode.Done -> drawCircle(c.verified, r, style = Stroke(w))
                BallMode.Failed -> drawCircle(c.danger, r, style = Stroke(w))
            }
        }
        Box(
            Modifier.size(Size.ball - 10.dp).shadow(6.dp, CircleShape, clip = false).background(Color.White, CircleShape)
                .then(Modifier.padding(2.dp)),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(R.drawable.capsule_cat), null,
                Modifier.size(Size.ball - 14.dp).clip(CircleShape),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
        }
        if (badge > 0.01f) {
            val (fill, mark) = when (mode) { BallMode.Attention -> c.danger to 0; BallMode.Done -> c.verified to 1; else -> c.danger to 2 }
            Box(
                Modifier.align(Alignment.TopEnd).size(18.dp).graphicsLayer { scaleX = badge; scaleY = badge }
                    .background(fill, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                when (mark) { 1 -> CheckMark(Color.White, 1f); 2 -> Bang(Color.White); else -> Unit }
            }
        }
    }
}


private fun Modifier.ballDrag(
    onDragDelta: (Float, Float) -> Unit,
    onDragEnd: () -> Unit = {},
): Modifier =
    pointerInput(Unit) {
        detectDragGestures(
            onDragEnd = { onDragEnd() },
            onDragCancel = { onDragEnd() },
        ) { change, dragAmount ->
            change.consume()
            onDragDelta(dragAmount.x, dragAmount.y)
        }
    }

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
private fun SecondaryButton(
    label: String,
    ink: Color,
    onClick: () -> Unit,
    modifier: Modifier,
    showStop: Boolean = false,
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val colors = LocalCapsuleColors.current
    val fill = if (showStop) colors.dangerFill else colors.neutralFill
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.xs, Alignment.CenterHorizontally),
        modifier = modifier
            .sizeIn(minWidth = Size.touch, minHeight = Size.touch)
            .background(if (pressed) lerpDark(fill) else fill, CircleShape)
            .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.m),
    ) {
        if (showStop) Spacer(Modifier.size(10.dp).background(ink, RoundedCornerShape(2.dp)))
        BasicText(label, maxLines = 1, style = TextStyle(color = ink, fontSize = Type.body, fontWeight = FontWeight.Medium))
    }
}

private fun lerpDark(c: Color) = Color(c.red * 0.9f, c.green * 0.9f, c.blue * 0.9f, c.alpha)
