package dev.pocketagent.m0c.routines

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W4b: the Android side of a route, tested where it can be — turning an observation into the nodes a replay matches.
 *
 * The decisions live in `m0c-core`; what is here is the mapping, and the two things it can get wrong are a fraction
 * taken against the wrong frame and an element that should not be a replay target at all.
 */
class ReplayNodesTest {

    private fun window(pkg: String, id: Int = 1, type: WindowType = WindowType.APPLICATION) =
        Window(pkg = pkg, type = type, windowId = id)

    private fun element(
        ref: String,
        label: String,
        bounds: Bounds,
        pkg: String = "com.tencent.mm",
        visible: Boolean = true,
        role: ElementRole = ElementRole.BUTTON,
        windowId: Int = 1,
    ) = Element(
        ref = ref,
        role = role,
        label = label,
        pkg = pkg,
        windowId = windowId,
        bounds = bounds,
        visible = visible,
    )

    private fun observation(vararg elements: Element, windows: List<Window> = listOf(window("com.tencent.mm"))) =
        Observation(
            taskId = "t1",
            epoch = 1,
            capturedAt = 0,
            generation = 1,
            windows = windows,
            elements = elements.toList(),
        )

    private val screen = Bounds(0, 0, 1000, 2000)

    @Test
    fun `an element's centre becomes a fraction of the screen`() {
        val nodes = ReplayNodes.of(
            observation(element("e1", "发送", Bounds(800, 1800, 1000, 1900))),
            "com.tencent.mm",
            screen,
        )
        assertEquals(1, nodes.size)
        assertEquals(0.9, nodes[0].xFraction, 0.001)
        assertEquals(0.925, nodes[0].yFraction, 0.001)
        assertEquals("发送", nodes[0].label)
        assertEquals("button", nodes[0].role)
    }

    @Test
    fun `an invisible element is not a replay target`() {
        val nodes = ReplayNodes.of(
            observation(element("e1", "发送", Bounds(0, 0, 100, 100), visible = false)),
            "com.tencent.mm",
            screen,
        )
        assertTrue("an offscreen row is not the thing the recording tapped", nodes.isEmpty())
    }

    @Test
    fun `another app's window is not a replay target`() {
        val nodes = ReplayNodes.of(
            observation(
                element("e1", "发送", Bounds(0, 0, 100, 100)),
                element("e2", "允许", Bounds(0, 0, 100, 100), pkg = "com.android.permissioncontroller"),
            ),
            "com.tencent.mm",
            screen,
        )
        assertEquals(listOf("发送"), nodes.map { it.label })
    }

    @Test
    fun `a zero-area screen yields no fraction rather than a NaN`() {
        val node = element("e1", "发送", Bounds(0, 0, 100, 100))
        assertNull("no area means no fraction", ReplayNodes.fraction(node, Bounds(5, 5, 5, 5)))
        val nodes = ReplayNodes.of(observation(element("e1", "x", Bounds(0, 0, 0, 0))), "com.tencent.mm", screen)
        assertTrue(nodes.isEmpty())
    }

    @Test
    fun `an element outside the frame is clamped, so a fraction stays a fraction`() {
        val node = element("e1", "发送", Bounds(1200, 2100, 1300, 2200))
        val (x, y) = ReplayNodes.fraction(node, screen)!!
        assertTrue("got $x,$y", x in 0.0..1.0 && y in 0.0..1.0)
        assertEquals(1.0, x, 0.001)
    }

    @Test
    fun `an empty observation reads as no nodes, which the replay waits through`() {
        assertTrue(ReplayNodes.of(observation(), "com.tencent.mm", screen).isEmpty())
    }

    @Test
    fun `a blank package keeps every app's elements, for a task with no app yet`() {
        val nodes = ReplayNodes.of(
            observation(
                element("e1", "发送", Bounds(0, 0, 100, 100)),
                element("e2", "允许", Bounds(0, 0, 100, 100), pkg = "com.android.permissioncontroller"),
            ),
            "",
            screen,
        )
        assertEquals(2, nodes.size)
    }
}
