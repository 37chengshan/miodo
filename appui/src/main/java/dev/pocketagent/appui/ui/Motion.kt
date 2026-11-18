package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/*
 * The app's motion tokens and the one menu transition (BCD-D, after ui-37-design motion-recipes.md):
 * enter/leave on ease-out, everything interruptible, nothing longer than ~250 ms, opacity and transform only.
 * Ported timings of the iOS-ported flight/pills stay in HomeMotion; new motion reads these.
 */

object Motion {
    /** Enter and leave: fast at the start, so the interface answers on the first frame (motion-recipes §tokens). */
    val easeOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
    /** Moving inside the screen, and morphing (not used for entrances). */
    val easeInOut = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)

    /** A menu, popover or card arriving: 200 ms is the popover budget. */
    const val popMs = 200
    /** Leaving is quicker than arriving; a menu that lingers reads as lag. */
    const val popOutMs = 140
    /** A touch of movement for a panel that changes the page's height (motion-recipes §7: keep it short). */
    const val foldMs = 200
    /** Cross-fade of a whole page or bar. */
    const val fadeMs = 180

    /** A menu grows out of its anchor rather than out of its own middle (motion-recipes §2). */
    const val popScale = 0.96f
}

/**
 * A popup menu that leaves as well as it arrives: it stays composed while its exit runs, then goes away.
 * All five menus in the app (name, copy, plus, pill, delete) draw through this so they cannot drift apart;
 * [origin] is the point on the popup that stays still — the anchor's edge, never the middle.
 */
@Composable
fun MenuPopup(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    positioner: PopupPositionProvider,
    origin: TransformOrigin,
    content: @Composable () -> Unit,
) {
    val state = remember { MutableTransitionState(visible) }
    state.targetState = visible
    if (!state.currentState && !state.targetState) return
    Popup(
        popupPositionProvider = positioner,
        // A dismiss during the exit would only re-enter: the caller's state is already false.
        onDismissRequest = { if (visible) onDismissRequest() },
        // A menu on its way out is not a target: it still draws (the fade is the point) but it must not take
        // the keyboard either, or the row underneath could not be tapped until the exit finished.
        properties = PopupProperties(focusable = visible),
    ) {
        AnimatedVisibility(
            state,
            enter = fadeIn(tween(Motion.popMs, easing = Motion.easeOut)) +
                scaleIn(spring(1f, 700f), initialScale = Motion.popScale, transformOrigin = origin),
            exit = fadeOut(tween(Motion.popOutMs, easing = Motion.easeOut)) +
                scaleOut(tween(Motion.popOutMs, easing = Motion.easeOut), targetScale = Motion.popScale, transformOrigin = origin),
        ) {
            // Closing is not a gesture in progress: an exiting menu swallows every pointer event, so the tap
            // that dismissed it can never also land on an item that is still fading over the row. The rule is
            // here rather than at each call site because all five menus share this popup.
            Box(if (visible) Modifier else Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    }
                }
            }) { content() }
        }
    }
}

/** A short fixed positioner, so the menus read the same way at the call sites. */
fun positionedAt(where: (anchor: IntRect, window: IntSize, layout: LayoutDirection, popup: IntSize) -> IntOffset) =
    object : PopupPositionProvider {
        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
            where(anchorBounds, windowSize, layoutDirection, popupContentSize)
    }
