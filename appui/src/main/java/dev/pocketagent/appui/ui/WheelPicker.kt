package dev.pocketagent.appui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SHOWN = 5

/** The row the wheels share: one soft bar through the middle of all of them, so they read as one value. */
@Composable
fun Wheels(content: @Composable RowScope.() -> Unit) {
    val rowH = with(LocalDensity.current) { 34.sp.toDp() }
    Box(Modifier.fillMaxWidth().height(rowH * SHOWN).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        // F5 (11-29): the columns sit together in the middle, like the system clock; across the whole card the hour
        // hugged the left edge, the minute the right, and the band ran wide under empty space.
        Box(Modifier.widthIn(max = 300.dp).fillMaxWidth().height(rowH).clip(RoundedCornerShape(Radius.image)).background(tint.tertiaryFill))
        Row(Modifier.widthIn(max = 300.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/**
 * One wheel (iOS UIPickerView): the row under the bar is the value, a tick per row, a throw lands on a row. [loop]
 * wheels (hours, minutes) go round. For a screen reader it is one adjustable value, not a list of numbers.
 */
@Composable
fun RowScope.Wheel(labels: List<String>, index: Int, description: String, weight: Float = 1f, loop: Boolean = false, onIndex: (Int) -> Unit) {
    val n = labels.size
    if (n == 0) return
    val rowH = with(LocalDensity.current) { 34.sp.toDp() }
    // A looping wheel is the same rows repeated enough times without excessive virtual items.
    val turns = if (loop) 40 else 1
    val start = (turns / 2) * n + index.coerceIn(0, n - 1)
    val list = rememberLazyListState(start)
    val scope = rememberCoroutineScope()
    val centre by remember(list) { derivedStateOf {
        val size = list.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 1
        list.firstVisibleItemIndex + (list.firstVisibleItemScrollOffset.toFloat() / size).roundToInt()
    } }
    val pick by rememberUpdatedState(onIndex)
    val view = LocalView.current
    // The value follows the row under the bar while it turns, so the preview below never waits for the throw to end.
    LaunchedEffect(list, n) {
        var seen = centre
        snapshotFlow { centre }.collect { at -> if (at != seen) { seen = at; view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); pick(at % n) } }
    }
    // A value set from outside (another time chip picked) moves the wheel without a turn of its own.
    LaunchedEffect(index, n) { if (centre % n != index && !list.isScrollInProgress) list.scrollToItem((centre / n) * n + index.coerceIn(0, n - 1)) }
    // The page under the wheel stays where it is when a throw reaches the wheel's end.
    val hold = remember { object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = available
        override suspend fun onPostFling(consumed: Velocity, available: Velocity) = available
    } }
    LazyColumn(
        Modifier.weight(weight).height(rowH * SHOWN).nestedScroll(hold).clearAndSetSemantics {
            contentDescription = description
            stateDescription = labels[index.coerceIn(0, n - 1)]
            progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(n - 1).coerceAtLeast(1).toFloat(), (n - 2).coerceAtLeast(0))
            setProgress { pick(it.roundToInt().coerceIn(0, n - 1)); true }
        },
        state = list, flingBehavior = rememberSnapFlingBehavior(list),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = rowH * (SHOWN / 2)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(n * turns) { i ->
            Box(Modifier.fillMaxWidth().height(rowH).clickable {
                scope.launch { list.animateScrollToItem(i) }
            }.graphicsLayer {
                // Rows fade and shrink away from the bar with their distance from it, read while drawing.
                val size = this.size.height.coerceAtLeast(1f)
                val away = abs(i - list.firstVisibleItemIndex - list.firstVisibleItemScrollOffset / size).coerceIn(0f, 3f)
                alpha = (1f - away * .36f).coerceAtLeast(.12f)
                val s = 1f - away * .06f; scaleX = s; scaleY = s
            }, contentAlignment = Alignment.Center) {
                BasicText(labels[i % n], Modifier.padding(horizontal = 2.dp), maxLines = 1, softWrap = false,
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(11.sp, 19.sp, 0.5.sp), style = TextStyle(color = tint.label, fontSize = 19.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"))
            }
        }
    }
}
