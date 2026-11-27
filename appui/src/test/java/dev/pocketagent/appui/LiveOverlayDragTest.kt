package dev.pocketagent.appui

import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveOverlayDragTest {
    @Test fun dragSurvivesAChildDisallowingParentInterception() {
        val frame = DragFrame(ApplicationProvider.getApplicationContext())
        val childEvents = mutableListOf<Int>()
        val child = View(frame.context).apply {
            setOnTouchListener { view, event ->
                childEvents += event.actionMasked
                if (event.actionMasked == MotionEvent.ACTION_DOWN) view.parent.requestDisallowInterceptTouchEvent(true)
                true
            }
        }
        frame.addView(child, android.widget.FrameLayout.LayoutParams(200, 200))
        val space = View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY)
        frame.measure(space, space)
        frame.layout(0, 0, 200, 200)
        val deltas = mutableListOf<Pair<Int, Int>>()
        var released = 0
        frame.onMove = { x, y -> deltas += x to y }
        frame.onRelease = { released++ }
        listOf(MotionEvent.ACTION_DOWN to 20f, MotionEvent.ACTION_MOVE to 70f, MotionEvent.ACTION_UP to 70f)
            .forEachIndexed { index, (action, x) ->
                MotionEvent.obtain(100, 100 + index * 30L, action, x, 30f, 0).also { event ->
                    frame.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
        assertTrue(childEvents.contains(MotionEvent.ACTION_CANCEL))
        assertEquals(listOf(50 to 0), deltas)
        assertEquals(1, released)
    }
}
