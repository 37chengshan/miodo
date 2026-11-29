package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A full-height page that rises from the bottom on a spring and can be pulled back down (iOS sheet).
 * The pull only starts once the page's own list is at its top; a flick or a pull past a third of the
 * height lets it go, anything less springs back with the finger's speed. Grabbing it mid-spring catches it.
 * [onSettled] is true only while it fully covers what is underneath (so that can stop animating).
 *
 * BCD-D D5: a flick used to be thrown away — the page snapped back to the top and then left on a fixed spring,
 * so the sheet stopped dead under the finger before departing. Progress is one [Animatable] now (the shape the
 * drawer already uses): the pull, the spring back and the exit all continue from the current value carrying the
 * speed they had (motion-recipes §12: the gesture hands its velocity to the spring that finishes it).
 */
@Composable
fun RisingSheet(visible: Boolean, onDismiss: () -> Unit, onSettled: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val p = remember { Animatable(0f) }
    // Progress units per second handed over by a flick (a flick to close is negative).
    var flingV by remember { mutableFloatStateOf(0f) }
    val settle = spring<Float>(dampingRatio = 1f, stiffness = 380f)
    LaunchedEffect(visible) { val v = flingV; flingV = 0f; p.animateTo(if (visible) 1f else 0f, settle, v) }
    val settled = p.value == 1f && !p.isRunning
    LaunchedEffect(settled) { onSettled(settled) }

    var pull by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableFloatStateOf(1f) }
    val scope = rememberCoroutineScope()
    var back by remember { mutableStateOf<Job?>(null) }
    fun move(dy: Float) {
        if (dy == 0f) return
        back?.cancel()
        pull = (pull + dy).coerceAtLeast(0f)
        val target = (1f - pull / height.coerceAtLeast(1f)).coerceIn(0f, 1f)
        // Undispatched: the snap lands now, so a release's spring can never arrive late and cancel it.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { p.snapTo(target) }
    }
    fun release(v: Float) {
        if (pull <= 0f) return
        // v is px/s downward, so a flick to close is positive. feel: it closes if it would coast past a third of its
        // height (Physics.project), so a quick flick from the top closes it and a flick back up keeps it, from anywhere.
        if (Physics.project(pull, v) > height / 3) { flingV = -v / height.coerceAtLeast(1f); onDismiss() }
        else back = scope.launch { p.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 420f), -v / height.coerceAtLeast(1f)) } // v down = p falling
        pull = 0f
    }
    val link = remember {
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
    // Composed while it is anywhere but fully closed; the position itself is only read while drawing.
    val showing by remember(visible) { derivedStateOf { visible || p.value > 0.001f } }
    if (!showing) return
    Box(
        Modifier.fillMaxSize().onSizeChanged { height = it.height.toFloat() }
            .graphicsLayer { translationY = (1f - p.value) * height }
            .nestedScroll(link)
            // The bar and blank areas pull too (the list handles its own drags first).
            .draggable(rememberDraggableState { move(it) }, Orientation.Vertical, onDragStopped = { release(it) }),
    ) { content() }
}
