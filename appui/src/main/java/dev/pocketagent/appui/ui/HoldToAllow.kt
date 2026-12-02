package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.launch

/** Poki's HoldToAllowButton.hold: long enough to be meant, short enough not to drag. */
internal const val HOLD_TO_ALLOW_MS = 700

/**
 * Allow on an approval card takes a hold, as Poki's `HoldToAllowButton` (TaskCard.swift): touch and hold, the button
 * fills from the leading edge over [HOLD_TO_ALLOW_MS] and allows when it is full, so a stray tap never lets a step
 * through. Letting go early, or sliding more than 44 dp away, empties it again. TalkBack and Switch Access activate it
 * directly, as they can't hold; [a11yLabel] is what they read. [identity] is the request the card shows.
 */
@Composable
internal fun HoldToAllowButton(
    text: String,
    a11yLabel: String,
    ground: Color,
    ink: Color,
    modifier: Modifier,
    enabled: Boolean,
    identity: Any,
    onAllow: () -> Unit,
) {
    // A hold belongs to the request it started on. If the card is swapped for another request under the
    // finger, the gesture, its fill and its callback are thrown away with the old identity, so finishing that
    // hold can never allow the new request; the new one needs its own full hold.
    key(identity) { HoldBody(text, a11yLabel, ground, ink, modifier, enabled, onAllow) }
}

@Composable
private fun HoldBody(
    text: String,
    a11yLabel: String,
    ground: Color,
    ink: Color,
    modifier: Modifier,
    enabled: Boolean,
    onAllow: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val reduce = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val allow by rememberUpdatedState(onAllow)
    val fill = remember { Animatable(0f) }
    var pressing by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressing && !reduce) .97f else 1f, Physics.press(), label = "hold-scale")
    val shape = RoundedCornerShape(Radius.card)
    val wash = ink.copy(alpha = .32f)
    Box(
        modifier.heightIn(min = 48.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(if (enabled) ground else ground.copy(alpha = .4f))
            .drawBehind { if (fill.value > 0f) drawRect(wash, size = Size(size.width * fill.value, size.height)) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = a11yLabel
                if (enabled) onClick { allow(); true } else disabled()
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val reach = 44.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressing = true
                    haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                    val filling = scope.launch { fill.animateTo(1f, tween(HOLD_TO_ALLOW_MS, easing = LinearEasing)) } // clock: hold-to-allow fill progress
                    // null: the hold lasted. false: the finger left first (lifted, slid away, or a scroll took it).
                    val leftEarly = withTimeoutOrNull(HOLD_TO_ALLOW_MS.toLong()) {
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed || c.isConsumed || (c.position - down.position).getDistance() > reach) break
                        }
                        false
                    }
                    filling.cancel()
                    pressing = false
                    if (leftEarly == null) {
                        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { fill.snapTo(0f) }
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        allow()
                        waitForUpOrCancellation()
                    } else {
                        scope.launch { fill.snapTo(0f) }
                    }
                }
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        val fg = if (enabled) ink else ink.copy(alpha = .6f)
        androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Space.xs)) {
            GlyphIcon(Glyph.Check, fg, size = IconSize.small, weight = IconStroke.bold)
            BasicText(
                text,
                style = TextStyle(color = fg, fontSize = IosType.body, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            )
        }
    }
}
