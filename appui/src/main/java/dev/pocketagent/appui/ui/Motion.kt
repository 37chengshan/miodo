package dev.pocketagent.appui.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb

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
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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

/**
 * Every motion in the app is a spring from the feel vocabulary (feel skill: m = 1, Compose stiffness = k, ratio = ζ).
 * No durations and no easing curves: how long something takes falls out of these numbers, and a retarget or a grab
 * mid-flight carries the velocity it has. Alpha, colour and anything that changes layout size use ζ = 1, because an
 * overshoot there reads as flicker, or bounces the whole thread under it. Clocks (a shimmer, a breathing caret, a
 * marquee) are not motion answering anything and stay time-based, tagged `// ambient`.
 */
object Physics {
    /** crisp, 3.8 Hz · ζ 0.92: a press gives way within a frame or two and comes back without a wobble. */
    fun <T> press(threshold: T? = null) = spring(0.92f, 570f, threshold)
    /** snappy, 3.4 Hz · ζ 0.82: something small arriving (a menu, a pill): a 1 % overshoot, the tick of it landing. */
    fun <T> pop(threshold: T? = null) = spring(0.82f, 456f, threshold)
    /** quick, 3.6 Hz · ζ 1: fades, colours and anything leaving: done in about 230 ms, never past its end. */
    fun <T> quick(threshold: T? = null) = spring(1f, 512f, threshold)
    /** firm, 3.8 Hz · ζ 1: a height that changes (a card folding in): fast enough not to hold the page up, no bounce. */
    fun <T> fold(threshold: T? = null) = spring(1f, 570f, threshold)
    /** smooth+quick, 2.4 Hz · ζ 1: a whole page sliding; about 390 ms, and an edge never overshoots to show what is under it. */
    fun <T> page(threshold: T? = null) = spring(1f, 227f, threshold)
    /** smooth, 1.8 Hz · ζ 1: large soft things (the light behind the page, a reply opening): about half a second. */
    fun <T> smooth(threshold: T? = null) = spring(1f, 128f, threshold)
    /** gentle, 1.2 Hz · ζ 1: ambience coming and going (a glow starting to drift), slower than anything you touched. */
    fun <T> gentle(threshold: T? = null) = spring(1f, 57f, threshold)
    /** smooth·snappy blend, 2.5 Hz · ζ 0.91: your own message rising out of the field, landing with a 0.2 % settle. */
    fun <T> rise(threshold: T? = null) = spring(0.91f, 241f, threshold)
    /** instant, 6 Hz · ζ 1: the caret gliding to a tapped spot: there in about 150 ms. */
    fun <T> instant(threshold: T? = null) = spring(1f, 1421f, threshold)
    /** drawer & sheet settle: critically damped (ζ = 1) so full-screen cards never overshoot past 0 or 1. */
    fun <T> drawer(threshold: T? = null) = spring(1f, 420f, threshold)
    /** floating sheets, approval cards, and modal popovers. */
    fun <T> sheet(threshold: T? = null) = spring(0.86f, 380f, threshold)
    /** edge-snapping spring for floating capsule/ball dock transitions. */
    fun <T> snapSpring(threshold: T? = null) = spring(0.85f, 420f, threshold)

    /**
     * Where a thrown thing would come to rest if nothing but its own drag stopped it: x + v·m/c with m = 1 and the
     * coasting drag of a scrolled page (Apple's normal deceleration, 0.998 per ms, so c = 2 /s and x + v·0.5 s).
     * A release decides from this — which side, open or shut — never from a speed threshold or from where the
     * finger happened to stop. [v] is in units of [x] per second.
     */
    fun project(x: Float, v: Float, decelerationRate: Float = 0.998f) = x + v / 1000f * decelerationRate / (1f - decelerationRate)
}

/**
 * Unified task & plan step motion tokens (F9 refactor): gives step entry, completion ticks,
 * and multi-step stagger one coherent spring vocabulary instead of ad-hoc spring() literals.
 */
object PlanMotion {
    /** New step sliding & fading into a task card. */
    fun <T> stepEnter(threshold: T? = null) = spring(0.82f, 200f, threshold)
    /** Step or card completion mark popping cleanly into place. */
    fun <T> stepCheck(threshold: T? = null) = spring(0.78f, 300f, threshold)
    /** Delay before a completed step's tick mark pops. */
    const val StepCheckDelayMs = 100L
    /** Per-step stagger interval when a plan reveals multiple steps at once. */
    const val StepStaggerMs = 200L
}

object Motion {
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
    /** AUDIT-H: a surface drawn *under* another popup (the dim behind a bubble's menu) must not take focus, or the
     * two windows fight over the tap. */
    focusable: Boolean = true,
    reduceMotion: Boolean = false,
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
        properties = PopupProperties(focusable = focusable && visible),
    ) {
        // Clear Android PopupLayout's default 8dp window elevation & outline so OEM ROMs (e.g. vivo OriginOS)
        // never cast a rectangular system shadow box around the transparent Popup window bounds.
        val hostView = androidx.compose.ui.platform.LocalView.current
        androidx.compose.runtime.SideEffect {
            if (hostView.javaClass.simpleName.contains("Popup", ignoreCase = true)) {
                hostView.elevation = 0f
                hostView.outlineProvider = null
                hostView.background = null
                hostView.clipToOutline = false
            }
        }
        AnimatedVisibility(
            state,
            enter = if (reduceMotion) androidx.compose.animation.EnterTransition.None else
                fadeIn(Physics.quick()) + scaleIn(Physics.pop(), initialScale = Motion.popScale, transformOrigin = origin),
            exit = if (reduceMotion) androidx.compose.animation.ExitTransition.None else
                fadeOut(Physics.quick()) + scaleOut(Physics.quick(), targetScale = Motion.popScale, transformOrigin = origin),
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

/**
 * Soft rounded drop shadow drawn directly with Skia's BlurMaskFilter (cached per size/theme, zero per-frame
 * allocations). Unlike Android's RenderNode `Modifier.shadow`, its blur falls smoothly to alpha 0 inside a
 * 24 dp outer padding box and never gets hard-clipped into a rectangular shadow square by Popup window bounds.
 */
internal fun Modifier.softMenuShadow(
    cornerRadius: Dp,
    dark: Boolean,
    blurRadius: Dp = 12.dp,
    offsetY: Dp = 4.dp,
): Modifier = this.drawWithCache {
    val r = cornerRadius.toPx()
    val blur = blurRadius.toPx()
    val dy = offsetY.toPx()
    val shadowColor = Color.Black.copy(alpha = if (dark) 0.34f else 0.11f).toArgb()
    val frameworkPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = shadowColor
        if (blur > 0f) {
            maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
    }
    onDrawBehind {
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRoundRect(0f, dy, size.width, size.height + dy, r, r, frameworkPaint)
        }
    }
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
    // UIAUDIT P1-2: the shade fades in and out instead of switching on and off.
    val shown by androidx.compose.animation.core.animateFloatAsState(if (visible) 1f else 0f, Physics.quick(), label = "scrim")
    if (!visible && shown <= 0.001f) return
    val host = androidx.compose.ui.platform.LocalView.current.rootView
    val hostW = host.width
    val hostH = host.height
    Popup(popupPositionProvider = positionedAt { _, _, _, _ -> IntOffset.Zero },
        onDismissRequest = onDismiss,
        // A popup with the platform default width is a *wrapped* window: its content is measured to nothing and
        // the Canvas draws into a zero-sized area, which is why the shade never showed. Full-bleed it is.
        properties = PopupProperties(focusable = false, usePlatformDefaultWidth = false, clippingEnabled = false)) {
        // The whole window, system bars included: stopping at them left a bright band above and below the shade.
        val full = with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.unit.DpSize(hostW.toDp(), hostH.toDp()) }
        // The scrim's own place in the window, so the hole can be expressed relative to it (FIX3).
        var scrimAt by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        Box(Modifier.requiredSize(full).onGloballyPositioned { scrimAt = it.localToScreen(androidx.compose.ui.geometry.Offset.Zero) }) {
            Canvas(Modifier.fillMaxSize()) {
                // tt 11-28 (Figma A): a firmer shade, so the page recedes and the lifted bubble and its menu read.
                val veil = (if (dark) 0.45f else 0.22f) * shown
                val shade = Color.Black.copy(alpha = veil)
                if (hole == null) { drawRect(shade); return@Canvas }
                // FIX3: `boundsInWindow` is the *bubble's* window; the scrim draws inside a popup whose own window
                // starts somewhere else (below any inset, and at its own origin). Subtracting the scrim's own
                // position is what makes the two agree — the hole was one status-bar too low without it.
                val g = scrimHoleFor(hole, scrimAt, cornerDp.dp.toPx()) ?: run { drawRect(shade); return@Canvas }
                val l = g.left; val t = g.top; val w = g.width; val h = g.height; val r = g.corner
                // One layer, then the bubble's shape punched out of it: the shade has a bubble-shaped hole rather
                // than four bands around a rectangle, so nothing else inside that rectangle is spared.
                // One layer: the shade fills it, then the bubble's shape is *subtracted* from that layer with
                // DstOut. (`BlendMode.Clear` after `restore` would clear the page instead of the layer — which is
                // why the dim looked like it had not been drawn at all.)
                drawIntoCanvas { canvas ->
                    canvas.saveLayer(Rect(Offset.Zero, size), Paint())
                    drawRect(shade)
                    val holePath = Path().apply { addRoundRect(RoundRect(Rect(Offset(l, t), Size(w, h)), CornerRadius(r, r))) }
                    drawPath(holePath, Color.Black, style = Fill, blendMode = BlendMode.DstOut)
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

/** FIX3: the bubble's window rect expressed relative to the scrim's own position in the window. */
fun shiftForScrim(bounds: IntRect?, scrimAt: androidx.compose.ui.geometry.Offset): IntRect? =
    bounds?.let {
        IntRect(it.left - scrimAt.x.toInt(), it.top - scrimAt.y.toInt(), it.right - scrimAt.x.toInt(), it.bottom - scrimAt.y.toInt())
    }

/**
 * The hole the shade leaves, in the shade's own coordinates: the bubble's window rect minus the scrim's own
 * position, rounded to the bubble's corners. This is the only place that arithmetic happens, so a test can hold
 * the whole chain — the Canvas just draws what this returns.
 */
fun scrimHoleFor(bubbleWindow: IntRect?, scrimAt: androidx.compose.ui.geometry.Offset, cornerPx: Float): ScrimHole? =
    scrimHole(shiftForScrim(bubbleWindow, scrimAt), cornerPx)

fun scrimHole(bounds: IntRect?, cornerPx: Float): ScrimHole? {
    if (bounds == null) return null
    // UI-SWEEP: the spared area was a hair *wider* than the bubble (1-2 dp), so a bright rim showed around the
    // owner's bubble and read as a glow. The hole is now inset by one pixel: it can only ever be smaller than the
    // bubble, never overlap the dim's edge with an undimmed sliver.
    val inset = 1f
    val w = (bounds.right - bounds.left).toFloat() - inset * 2
    val h = (bounds.bottom - bounds.top).toFloat() - inset * 2
    if (w <= 0f || h <= 0f) return null
    return ScrimHole(bounds.left + inset, bounds.top + inset, w, h, cornerPx.coerceAtMost(minOf(w, h) / 2f))
}
