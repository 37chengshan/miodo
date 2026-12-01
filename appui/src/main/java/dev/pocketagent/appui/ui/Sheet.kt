package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
 * A full-height page that rises from the bottom on a spring and can be pulled back down (iOS sheet).
 * Respects reduced motion, renders a dimming scrim synced to [p], and swallows pointer input while dismissing.
 */
@Composable
fun RisingSheet(visible: Boolean, onDismiss: () -> Unit, onSettled: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val reduceMotion = dev.pocketagent.appui.glass.rememberReducedMotion()
    val p = remember { Animatable(0f) }
    var flingV by remember { mutableFloatStateOf(0f) }
    val settle = spring<Float>(dampingRatio = 1f, stiffness = 380f)
    LaunchedEffect(visible, reduceMotion) {
        val v = flingV
        flingV = 0f
        val target = if (visible) 1f else 0f
        if (reduceMotion) p.snapTo(target) else p.animateTo(target, settle, v)
    }
    val settled = p.value == 1f && !p.isRunning
    LaunchedEffect(settled) { onSettled(settled) }

    var pull by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableFloatStateOf(1f) }
    val scope = rememberCoroutineScope()
    var back by remember { mutableStateOf<Job?>(null) }
    fun move(dy: Float) {
        if (dy == 0f || !visible) return
        back?.cancel()
        pull = (pull + dy).coerceAtLeast(0f)
        val target = (1f - pull / height.coerceAtLeast(1f)).coerceIn(0f, 1f)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { p.snapTo(target) }
    }
    fun release(v: Float) {
        if (pull <= 0f) return
        if (Physics.project(pull, v) > height / 3) {
            flingV = -v / height.coerceAtLeast(1f)
            onDismiss()
        } else {
            back = scope.launch {
                val target = 1f
                if (reduceMotion) p.snapTo(target)
                else p.animateTo(target, spring(dampingRatio = 0.82f, stiffness = 420f), -v / height.coerceAtLeast(1f))
            }
        }
        pull = 0f
    }
    val link = remember(visible) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (pull <= 0f || available.y >= 0f) return Offset.Zero
                val used = maxOf(available.y, -pull); move(used); return Offset(0f, used)
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y <= 0f || source != NestedScrollSource.UserInput) return Offset.Zero
                move(available.y); return Offset(0f, available.y)
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (pull <= 0f) return Velocity.Zero
                release(available.y); return available
            }
        }
    }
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
                .graphicsLayer { translationY = (1f - p.value) * height }
                .nestedScroll(link)
                .draggable(rememberDraggableState { move(it) }, Orientation.Vertical, onDragStopped = { release(it) }),
        ) { content() }
    }
}
