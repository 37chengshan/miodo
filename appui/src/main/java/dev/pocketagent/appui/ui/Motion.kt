package dev.pocketagent.appui.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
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
    /** AUDIT-H: a second surface shown at the same time (the reactions over the menu) must not take focus, or the
     * two popup windows fight over the tap. */
    focusable: Boolean = true,
    content: @Composable () -> Unit,
) {
    val state = remember { MutableTransitionState(visible) }
    state.targetState = visible
    if (!state.currentState && !state.targetState) return
    Popup(
        popupPositionProvider = positioner,
        // A dismiss during the exit would only re-enter: the caller's state is already false.
        onDismissRequest = { if (visible) onDismissRequest() },
        properties = PopupProperties(focusable = focusable),
    ) {
        AnimatedVisibility(
            state,
            enter = fadeIn(tween(Motion.popMs, easing = Motion.easeOut)) +
                scaleIn(spring(1f, 700f), initialScale = Motion.popScale, transformOrigin = origin),
            exit = fadeOut(tween(Motion.popOutMs, easing = Motion.easeOut)) +
                scaleOut(tween(Motion.popOutMs, easing = Motion.easeOut), targetScale = Motion.popScale, transformOrigin = origin),
        ) { content() }
    }
}

/** A short fixed positioner, so the menus read the same way at the call sites. */
fun positionedAt(where: (anchor: IntRect, window: IntSize, layout: LayoutDirection, popup: IntSize) -> IntOffset) =
    object : PopupPositionProvider {
        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
            where(anchorBounds, windowSize, layoutDirection, popupContentSize)
    }

/**
 * AUDIT-H-FIX1: the dim behind a bubble's menu. It is drawn as four rectangles around [hole] rather than one
 * full-screen layer with the bubble copied on top: the bubble stays exactly where it is and keeps its own
 * semantics, and a non-focusable popup can hold a picture (it only failed before when it held *buttons*).
 */
@Composable
fun MenuScrim(visible: Boolean, hole: IntRect?, dark: Boolean, onDismiss: () -> Unit) {
    if (!visible) return
    Popup(popupPositionProvider = positionedAt { _, _, _, _ -> IntOffset.Zero },
        onDismissRequest = onDismiss, properties = PopupProperties(focusable = false)) {
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) {
                val veil = if (dark) 0.30f else 0.08f
                val shade = Color.Black.copy(alpha = veil)
                if (hole == null) { drawRect(shade); return@Canvas }
                val l = hole.left.toFloat().coerceIn(0f, size.width)
                val t = hole.top.toFloat().coerceIn(0f, size.height)
                val r = hole.right.toFloat().coerceIn(0f, size.width)
                val b = hole.bottom.toFloat().coerceIn(0f, size.height)
                // Above, below, left and right of the bubble: everything dims except the bubble.
                drawRect(shade, Offset.Zero, Size(size.width, t))
                drawRect(shade, Offset(0f, b), Size(size.width, (size.height - b).coerceAtLeast(0f)))
                drawRect(shade, Offset(0f, t), Size(l, (b - t).coerceAtLeast(0f)))
                drawRect(shade, Offset(r, t), Size((size.width - r).coerceAtLeast(0f), (b - t).coerceAtLeast(0f)))
            }
        }
    }
}
