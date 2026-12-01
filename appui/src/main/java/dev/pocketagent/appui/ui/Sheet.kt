package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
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
    val settle = spring<Float>(dampingRatio = 1f, stiffness = 380f)
    LaunchedEffect(visible, reduceMotion) {
        val target = if (visible) 1f else 0f
        if (reduceMotion) p.snapTo(target) else p.animateTo(target, settle)
    }
    val settled = p.value == 1f && !p.isRunning
    LaunchedEffect(settled) { onSettled(settled) }

    var height by remember { mutableFloatStateOf(1f) }
    val showing by remember(visible) { derivedStateOf { visible || p.value > 0.001f } }
    if (!showing) return
    val swallowExitTouches = if (!visible && p.value > 0f) {
        Modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    ev.changes.forEach { it.consume() }
                }
            }
        }
    } else Modifier

    Box(Modifier.fillMaxSize().then(swallowExitTouches)) {
        if (p.value > 0.001f) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.24f * p.value)))
        }
        Box(
            Modifier.fillMaxSize().onSizeChanged { height = it.height.toFloat() }
                .graphicsLayer { translationY = (1f - p.value) * height },
        ) { content() }
    }
}
