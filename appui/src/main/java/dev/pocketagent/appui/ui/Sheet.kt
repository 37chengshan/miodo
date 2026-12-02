package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import kotlinx.coroutines.delay

/**
 * Leaf 1-second stopwatch composable so ticking clocks never trigger parent card or whole-page recompositions (120Hz budget).
 */
@Composable
fun ElapsedClock(
    sinceMs: Long?,
    modifier: Modifier = Modifier,
    style: TextStyle = TextStyle.Default,
    format: @Composable (elapsedSec: Int) -> String,
) {
    if (sinceMs == null) return
    val now by produceState(System.currentTimeMillis(), sinceMs) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000) // clock: isolated 1s leaf ticker
        }
    }
    val sec = ((now - sinceMs) / 1_000L).toInt().coerceAtLeast(0)
    BasicText(format(sec), modifier = modifier, style = style)
}

/**
 * A full-height page that rises from the bottom on a spring (iOS sheet look).
 * tt 11-30: it is not pulled back down — a downward drag on settings closed it to the chat by accident. It leaves by
 * its own back button or the system back. Respects reduced motion, renders a dimming scrim synced to [p], and
 * swallows pointer input while dismissing.
 */
@Composable
fun RisingSheet(visible: Boolean, onDismiss: () -> Unit, onSettled: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion()
    val p = remember { Animatable(0f) }
    val settle = remember { spring<Float>(dampingRatio = 1f, stiffness = 380f, visibilityThreshold = 0.0005f) }
    LaunchedEffect(visible, reduceMotion) {
        val target = if (visible) 1f else 0f
        if (reduceMotion) p.snapTo(target) else p.animateTo(target, settle)
    }
    // Motion fix: derive discrete booleans and read p.value only in draw/graphicsLayer phases so sliding
    // the sheet causes zero per-frame recompositions of SettingsScreen, and know maxHeight on frame 1
    // (avoiding the 1px -> fullHeight jump that reversed velocity during settings_open).
    val settled by remember { derivedStateOf { p.value == 1f && !p.isRunning } }
    LaunchedEffect(settled) { onSettled(settled) }

    val showing by remember(visible) { derivedStateOf { visible || p.value > 0.001f } }
    if (!showing) return
    val exiting by remember(visible) { derivedStateOf { !visible && p.value > 0f } }
    val swallowExitTouches = if (exiting) {
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    ev.changes.forEach { it.consume() }
                }
            }
        }
    } else Modifier

    BoxWithConstraints(Modifier.fillMaxSize().then(swallowExitTouches)) {
        val height = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        Box(
            Modifier.fillMaxSize().drawBehind {
                val a = p.value.coerceIn(0f, 1f)
                if (a > 0.001f) drawRect(Color.Black.copy(alpha = 0.24f * a))
            },
        )
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                translationY = (1f - p.value.coerceIn(0f, 1f)) * height
            },
        ) { content() }
    }
}
