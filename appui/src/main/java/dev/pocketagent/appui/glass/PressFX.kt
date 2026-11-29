// Template from ui-37-design/templates/liquid-glass (extracted from 今日小票 xiaopiao, 2026-11-16).
// Change the package, then map GlassPalette to your theme once (see README.md §映射). Needs io.github.kyant0:backdrop:2.0.0.
package dev.pocketagent.appui.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Press-down depth for every tappable surface. */
private const val DefaultPressScale = 0.96f

/**
 * The press is a body on a "crisp" spring (feel skill: m 1 · 3.8 Hz · ζ 0.92 → Compose stiffness 570, ratio 0.92).
 * 3.8 Hz: the dip lands within a frame or two of the finger, so it reads as the thing giving way, not as an animation.
 * ζ 0.92: about 0.1 % overshoot, so it comes back up without a wobble (a tap carries no bounce).
 */
private val PressSpring = spring<Float>(dampingRatio = 0.92f, stiffness = 570f, visibilityThreshold = 0.001f)

/**
 * A tap the finger never held long enough to show (a quick tap in a scrolling page arrives as press and release
 * together) is an impulse instead of a timed hold: 40/s into the same spring peaks at about 60 % of the full press
 * (ω 23.9 rad/s, peak ≈ v / (ω·e)) and returns on its own.
 */
private const val TapImpulse = 40f

/**
 * Presses down to [scaleDown] (0.96) while [interactionSource] is pressed, and ticks once when the tap lands.
 *
 * Refactored in F9 P0 from deprecated `Modifier.composed {}` to a pure [ModifierNodeElement] so press feedback
 * allocates zero composition-time state and never recomposes its content on press/release.
 */
fun Modifier.pressableScale(
    interactionSource: MutableInteractionSource,
    scaleDown: Float = DefaultPressScale,
    /** Kept for source compatibility with callers; nothing is drawn over the surface. */
    @Suppress("UNUSED_PARAMETER") shape: Shape = RectangleShape,
    /** Every button and switch answers with a light tick when the tap lands (not on a cancelled press). */
    haptic: Boolean = true,
): Modifier = this then PressableScaleElement(
    interactionSource = interactionSource,
    scaleDown = scaleDown,
    haptic = haptic,
)

private data class PressableScaleElement(
    val interactionSource: InteractionSource,
    val scaleDown: Float,
    val haptic: Boolean,
) : ModifierNodeElement<PressableScaleNode>() {
    override fun create() = PressableScaleNode(interactionSource, scaleDown, haptic)

    override fun update(node: PressableScaleNode) {
        node.updateParams(interactionSource, scaleDown, haptic)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "pressableScale"
        properties["scaleDown"] = scaleDown
        properties["haptic"] = haptic
    }
}

private class PressableScaleNode(
    private var source: InteractionSource,
    private var scaleDown: Float,
    private var haptic: Boolean,
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private val press = Animatable(0f)
    private var collectJob: Job? = null

    fun updateParams(newSource: InteractionSource, newScaleDown: Float, newHaptic: Boolean) {
        scaleDown = newScaleDown
        haptic = newHaptic
        if (source !== newSource) {
            source = newSource
            if (isAttached) restartCollector()
        }
    }

    override fun onAttach() {
        restartCollector()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
    }

    private fun restartCollector() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            source.interactions.collectLatest { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> press.animateTo(1f, PressSpring)
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        if (haptic && interaction is PressInteraction.Release) {
                            tick(currentValueOf(LocalView))
                        }
                        val v = if (interaction is PressInteraction.Release && press.value < 0.05f) {
                            TapImpulse
                        } else {
                            press.velocity
                        }
                        press.animateTo(0f, PressSpring, v)
                    }
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        val p = press.value
        if (p <= 0f) {
            drawContent()
            return
        }
        val depth = 1f - scaleDown
        val s = (1f - depth * p).coerceAtLeast(0.5f)
        scale(s, s, center) { this@draw.drawContent() }
    }
}

/**
 * The one tap tick. VIRTUAL_KEY, the system's own on-screen-button tick: KEYBOARD_TAP follows the keyboard's vibration
 * switch, which vivo ships off, so back buttons and every plain button were silent there (tt 11-28, UIAUDIT P0-3).
 * Still silent when the owner turned touch feedback off system-wide.
 */
internal fun tick(view: android.view.View) {
    view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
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
        CompositionLocalConsumerModifierNode {
        private val k = Animatable(0f)
        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect { i ->
                    when (i) {
                        is PressInteraction.Press -> launch { k.animateTo(1f, PressSpring) }
                        is PressInteraction.Release, is PressInteraction.Cancel -> {
                            if (i is PressInteraction.Release) tick(currentValueOf(LocalView))
                            val v = if (i is PressInteraction.Release && k.value < 0.05f) TapImpulse else k.velocity
                            launch { k.animateTo(0f, PressSpring, v) }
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
