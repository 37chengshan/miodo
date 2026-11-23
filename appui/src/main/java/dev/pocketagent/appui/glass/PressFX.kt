// Template from ui-37-design/templates/liquid-glass (extracted from 今日小票 xiaopiao, 2026-11-16).
// Change the package, then map GlassPalette to your theme once (see README.md §映射). Needs io.github.kyant0:backdrop:2.0.0.
package dev.pocketagent.appui.glass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.CubicBezierEasing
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import kotlinx.coroutines.launch
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp

/** Press-down depth for every tappable surface. */
private const val DefaultPressScale = 0.96f

/** Strong ease-out, the same curve as --ease-out on the web. */
private val PressEase = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

/** Shortest time a press stays visible, so a quick tap still reads as pressed. */
private const val MinPressMs = 110L

/**
 * Presses down to [scaleDown] (0.96) while [interactionSource] is pressed, and ticks once when the tap lands.
 * tt 11-23: no press may ever show a grey block, so there is no veil any more — only the surface's own shrink.
 * The ramp is a 100ms tween so the first frame after `DOWN` already shows movement; releasing springs back
 * without overshoot (a tap carries no momentum). The value is only read in the layer/draw phase, so a press never
 * recomposes the content.
 */
fun Modifier.pressableScale(
    interactionSource: MutableInteractionSource,
    scaleDown: Float = DefaultPressScale,
    /** Kept for callers; nothing is drawn in it any more. */
    @Suppress("UNUSED_PARAMETER") shape: Shape = RectangleShape,
    /** tt 11-23: every button and switch answers with a light tick when the tap lands (not on a cancelled press). */
    haptic: Boolean = true,
): Modifier = composed {
    val view = androidx.compose.ui.platform.LocalView.current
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
                    if (haptic && interaction is PressInteraction.Release) tick(view)
                    val heldMs = (System.nanoTime() - downAt) / 1_000_000
                    if (heldMs < MinPressMs) delay(MinPressMs - heldMs)
                    pressed = false
                }
            }
        }
    }
    val reduced = rememberReducedMotion()
    val press = animateFloatAsState(
        targetValue = if (pressed) 1f else 0f,
        animationSpec = if (pressed) tween(100, easing = PressEase) else spring(dampingRatio = 1f, stiffness = 620f, visibilityThreshold = 0.001f),
        label = "press",
    )
    this.graphicsLayer {
        // Reduced motion: the shrink is the feedback, so it stays, only shallower.
        val depth = if (reduced) (1f - scaleDown) / 2f else 1f - scaleDown
        val scale = 1f - depth * press.value
        scaleX = scale; scaleY = scale
    }
}

/** The one tap tick (light, the keyboard's). Silent when the owner turned touch feedback off system-wide. */
internal fun tick(view: android.view.View) {
    view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
}

/**
 * The app-wide indication for plain `clickable`s (replaces the platform's grey square): the pressed thing shrinks a
 * little inside its own bounds and the phone ticks when the tap lands. Nothing is ever painted over it (tt 11-23:
 * 严禁方块阴影). Installed once at each Compose root: `CompositionLocalProvider(LocalIndication provides PressIndication)`.
 */
object PressIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = ShrinkNode(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 1

    private class ShrinkNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode,
        androidx.compose.ui.node.CompositionLocalConsumerModifierNode {
        private val k = androidx.compose.animation.core.Animatable(0f)
        override fun onAttach() {
            coroutineScope.launch {
                var downAt = 0L
                source.interactions.collect { i ->
                    when (i) {
                        is PressInteraction.Press -> { downAt = System.nanoTime(); launch { k.animateTo(1f, tween(100, easing = PressEase)) } }
                        is PressInteraction.Release, is PressInteraction.Cancel -> {
                            if (i is PressInteraction.Release) tick(currentValueOf(androidx.compose.ui.platform.LocalView))
                            launch {
                                val heldMs = (System.nanoTime() - downAt) / 1_000_000
                                if (heldMs < MinPressMs) delay(MinPressMs - heldMs)
                                k.animateTo(0f, spring(dampingRatio = 1f, stiffness = 620f))
                            }
                        }
                    }
                }
            }
        }
        override fun ContentDrawScope.draw() {
            val p = k.value
            if (p <= 0f) { drawContent(); return }
            // Wide things (a list row) shrink by a few pixels, not 4 % of their width.
            val dx = minOf(size.width * (1f - DefaultPressScale), 8.dp.toPx()) * p
            val s = 1f - dx / size.width.coerceAtLeast(1f)
            scale(s, s, center) { this@draw.drawContent() }
        }
    }
}

/** Indication-free click with the press feedback above (shrink, and a tick when the tap lands — tt 11-23). */
fun Modifier.pressableClick(
    enabled: Boolean = true,
    scaleDown: Float = DefaultPressScale,
    haptic: Boolean = true,
    /** See [pressableScale]. */
    shape: Shape = RectangleShape,
    onClick: () -> Unit,
): Modifier = composed {
    val source = remember { MutableInteractionSource() }
    this
        .pressableScale(source, scaleDown, shape, haptic)
        .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}
