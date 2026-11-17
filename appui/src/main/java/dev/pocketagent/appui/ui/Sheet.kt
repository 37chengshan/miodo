package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
 */
@Composable
fun RisingSheet(visible: Boolean, onDismiss: () -> Unit, onSettled: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val state = remember { MutableTransitionState(false) }
    state.targetState = visible
    val settled = state.isIdle && state.currentState
    LaunchedEffect(settled) { onSettled(settled) }
    AnimatedVisibility(state, enter = slideInVertically(spring(1f, 300f)) { it }, exit = slideOutVertically(spring(1f, 380f)) { it }) {
        var pull by remember { mutableFloatStateOf(0f) }
        var height by remember { mutableFloatStateOf(1f) }
        val scope = rememberCoroutineScope()
        var back by remember { mutableStateOf<Job?>(null) }
        fun move(dy: Float) { back?.cancel(); pull = (pull + dy).coerceAtLeast(0f) }
        fun release(v: Float) {
            if (pull <= 0f) return
            if (v > 1200f || (pull > height / 3 && v > -300f)) onDismiss()
            else back = scope.launch { animate(pull, 0f, v, spring(0.82f, 420f)) { x, _ -> pull = x } }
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
        Box(
            Modifier.fillMaxSize().onSizeChanged { height = it.height.toFloat() }
                .graphicsLayer { translationY = pull }
                .nestedScroll(link)
                // The bar and blank areas pull too (the list handles its own drags first).
                .draggable(rememberDraggableState { move(it) }, Orientation.Vertical, onDragStopped = { release(it) }),
        ) { content() }
    }
}
