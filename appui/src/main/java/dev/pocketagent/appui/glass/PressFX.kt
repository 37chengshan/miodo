// Template from ui-37-design/templates/liquid-glass (extracted from 今日小票 xiaopiao, 2026-11-16).
// Change the package, then map GlassPalette to your theme once (see README.md §映射). Needs io.github.kyant0:backdrop:2.0.0.
package dev.pocketagent.appui.glass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import kotlinx.coroutines.launch

/** Press-down depth for every tappable surface: 0.96 + darken. */
private const val DefaultPressScale = 0.96f

/** How much ink is laid over a pressed surface. Small enough to read as "pushed", not as a state. */
private const val PressDimAlpha = 0.07f

/** Strong ease-out, the same curve as --ease-out on the web. */
private val PressEase = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/** Shortest time a press stays visible, so a quick tap still reads as pressed. */
private const val MinPressMs = 110L

/**
 * Presses down to [scaleDown] (0.96) and lays a 7% ink veil over itself while [interactionSource] is pressed.
 * The ramp is a 100ms tween so the first frame after `DOWN` already shows movement; releasing springs back
 * without overshoot (a tap carries no momentum). The value is only read in the layer/draw phase, so a press never
 * recomposes the content. Under reduced motion the scale is
 * skipped and only the veil remains, because the veil is feedback rather than decoration.
 */
fun Modifier.pressableScale(
    interactionSource: MutableInteractionSource,
    scaleDown: Float = DefaultPressScale,
    /**
     * Outline of the veil. Pass the surface's own shape whenever this node is not already clipped to it: a hit box
     * larger than a rounded pill used to show the veil as a hard dark rectangle.
     */
    shape: Shape = RectangleShape,
): Modifier = composed {
    // A press is held on screen for at least [MinPressMs]. Inside a scrolling page Compose delays the press until
    // it knows the finger is not scrolling, so on a quick tap press and release arrive together and the feedback
    // lasted less than a frame.
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(interactionSource) {
        var downAt = 0L
        interactionSource.interactions.collectLatest { interaction ->
            when (interaction) {
                is PressInteraction.Press -> { downAt = System.nanoTime(); pressed = true }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    val heldMs = (System.nanoTime() - downAt) / 1_000_000
                    if (heldMs < MinPressMs) delay(MinPressMs - heldMs)
                    pressed = false
                }
            }
        }
    }
    val reduced = rememberReducedMotion()
    val ink = glassPalette.ink
    val press = animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = if (pressed) tween(100, easing = PressEase) else spring(dampingRatio = 1f, stiffness = 620f, visibilityThreshold = 0.001f),
        label = "press",
    )
    this
        .graphicsLayer {
            val scale = if (reduced) 1f else 1f - (1f - scaleDown) * press.value
            scaleX = scale; scaleY = scale
        }
        .drawWithContent {
            val p = press.value
            if (p <= 0f || shape !== RectangleShape) drawContent()
            if (p > 0f) {
                val veil = ink.copy(alpha = PressDimAlpha * p)
                if (shape === RectangleShape) veilOverContent(veil)
                else drawOutline(shape.createOutline(size, layoutDirection, this), veil)
            }
        }
}

/**
 * Darkens only the pixels this node has already drawn (SrcAtop in a layer), so a press on a rounded card, a pill
 * or a glyph darkens that shape — never the node's square bounds.
 */
internal fun ContentDrawScope.veilOverContent(veil: Color) {
    drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, size), Paint()) }
    drawContent()
    drawRect(veil, blendMode = BlendMode.SrcAtop)
    drawIntoCanvas { it.restore() }
}

/**
 * The app-wide indication for plain `clickable`s (replaces Material's square ripple): the same veil as
 * [pressableScale], laid over the content's own shape.
 */
/** Install once: `CompositionLocalProvider(LocalIndication provides PressIndication(palette.ink))`. */
class PressIndication(private val ink: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = VeilNode(interactionSource, ink)
    override fun equals(other: Any?) = other is PressIndication && other.ink == ink
    override fun hashCode() = ink.hashCode()

    private class VeilNode(private val source: InteractionSource, private val ink: Color) : Modifier.Node(), DrawModifierNode {
        private val dim = androidx.compose.animation.core.Animatable(0f)
        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect { i ->
                    when (i) {
                        is PressInteraction.Press -> launch { dim.animateTo(1f, tween(100)) }
                        is PressInteraction.Release, is PressInteraction.Cancel -> launch { dim.animateTo(0f, tween(220)) }
                    }
                }
            }
        }
        override fun ContentDrawScope.draw() {
            val k = dim.value
            if (k <= 0f) drawContent() else veilOverContent(ink.copy(alpha = PressDimAlpha * k))
        }
    }
}

/**
 * Indication-free click with the press feedback above. Haptics are **off by default** (a buzz only for a
 * meaningful confirmation such as sending, answering or saving); pass
 * `haptic = true` on those, and leave the rest silent so the phone does not rattle while you browse.
 */
fun Modifier.pressableClick(
    enabled: Boolean = true,
    scaleDown: Float = DefaultPressScale,
    haptic: Boolean = false,
    /** See [pressableScale]. */
    shape: Shape = RectangleShape,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    val haptics = LocalHapticFeedback.current
    this
        .pressableScale(source, scaleDown, shape)
        .clickable(interactionSource = source, indication = null, enabled = enabled) {
            if (haptic) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
}
