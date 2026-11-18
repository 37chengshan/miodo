package dev.pocketagent.appui.ui

import androidx.compose.ui.unit.dp

import androidx.compose.ui.graphics.nativeCanvas

import androidx.compose.ui.graphics.drawscope.drawIntoCanvas

import androidx.compose.ui.graphics.drawscope.Fill

import androidx.compose.ui.graphics.BlendMode

import androidx.compose.ui.geometry.CornerRadius

import androidx.compose.ui.geometry.RoundRect

import androidx.compose.ui.graphics.Path

import androidx.compose.ui.graphics.Paint

import androidx.compose.ui.geometry.Rect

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
 * AUDIT-H-FIX2: the dim behind a bubble's menu.
 *
 * It used to cut a plain rectangle out of the shade, so it lifted whatever happened to be *under* that rectangle
 * too (a corner of the task card, a strip wider than the bubble) and sliced the neighbours' text. A rectangle is
 * the wrong tool: the shade is now drawn with the bubble's **own shape** subtracted, on a layer of its own, so
 * only the bubble is spared and everything around it — including anything at the same coordinates — is dimmed.
 *
 * [hole] is in the popup window's coordinates (`boundsInWindow` on the bubble, minus the host window's own
 * offset): the shade is drawn inside a popup, so page coordinates would land it in the wrong place.
 * [cornerDp] is the bubble's radius, so the spared area has the bubble's corners and not right angles.
 */
@Composable
fun MenuScrim(visible: Boolean, hole: IntRect?, cornerDp: Float, dark: Boolean, onDismiss: () -> Unit) {
    if (!visible) return
    Popup(popupPositionProvider = positionedAt { _, _, _, _ -> IntOffset.Zero },
        onDismissRequest = onDismiss, properties = PopupProperties(focusable = false)) {
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) {
                val veil = if (dark) 0.30f else 0.08f
                val shade = Color.Black.copy(alpha = veil)
                if (hole == null) { drawRect(shade); return@Canvas }
                val g = scrimHole(hole, cornerDp.dp.toPx()) ?: run { drawRect(shade); return@Canvas }
                val l = g.left; val t = g.top; val w = g.width; val h = g.height; val r = g.corner
                // One layer, then the bubble's shape punched out of it: the shade has a bubble-shaped hole rather
                // than four bands around a rectangle, so nothing else inside that rectangle is spared.
                drawIntoCanvas { canvas ->
                    canvas.saveLayer(Rect(Offset.Zero, size), Paint())
                    drawRect(shade)
                    val holePath = Path().apply { addRoundRect(RoundRect(Rect(Offset(l, t), Size(w, h)), CornerRadius(r, r))) }
                    drawPath(holePath, Color.Transparent, style = Fill, blendMode = BlendMode.Clear)
                    canvas.restore()
                }
            }
        }
    }
}

/**
 * AUDIT-H-FIX2: the region the shade spares, rounded to the bubble's own corners. Pure so the gate can hold it to
 * the bubble's bounds without drawing anything.
 */
data class ScrimHole(val left: Float, val top: Float, val width: Float, val height: Float, val corner: Float)

fun scrimHole(bounds: IntRect?, cornerPx: Float): ScrimHole? {
    if (bounds == null) return null
    val w = (bounds.right - bounds.left).toFloat()
    val h = (bounds.bottom - bounds.top).toFloat()
    if (w <= 0f || h <= 0f) return null
    return ScrimHole(bounds.left.toFloat(), bounds.top.toFloat(), w, h, cornerPx.coerceAtMost(minOf(w, h) / 2f))
}
