package dev.pocketagent.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Which window an observation is read from, when the platform marks none of them active.
 *
 * Device run (5560, 2026-11-20): the virtual display could not be armed, so the task ran on the owner's own
 * screen. The accessibility service was bound and could retrieve content, `uiautomator dump` showed every
 * settings node — and every observation came back `active=null windows=com.android.settings elements=0`,
 * ending in "I cannot read the screen of 设置".
 *
 * The virtual-display backend had already been fixed for exactly this (FIX3): on a display nothing marks as
 * active, the flag is not evidence of anything, and the window to read is the topmost one that *has content*.
 * The main-display backend still chose by the flag, so a window the platform did not mark active was dropped
 * and the whole read became empty.
 */
class ActiveWindowChoiceTest {

    private fun window(pkg: String, windowId: Int, layer: Int, active: Boolean, elements: Int) =
        WindowFacts(pkg = pkg, windowId = windowId, layer = layer, active = active, focused = false, elements = elements)

    @Test
    fun `a screen nobody marks active is read from its topmost window with content`() {
        // The device case: the settings window is there, has nodes, and is not marked active.
        val captured = listOf(window("com.android.settings", 1, layer = 1, active = false, elements = 57))
        val chosen = ActiveWindowChoice.choose(captured)
        assertEquals("com.android.settings", chosen?.pkg)
        assertEquals(57, chosen?.elements, "its elements are the screen")
    }

    @Test
    fun `the topmost window with content wins, not the first one`() {
        val captured = listOf(
            window("com.android.settings", 1, layer = 1, active = false, elements = 12),
            window("com.android.settings", 2, layer = 2, active = false, elements = 40),
        )
        // `captured` is sorted by layer, so the last one with content is the one in front.
        assertEquals(40, ActiveWindowChoice.choose(captured)?.elements)
    }

    @Test
    fun `an active window wins when it has content`() {
        val captured = listOf(
            window("com.a", 1, layer = 1, active = false, elements = 9),
            window("com.b", 2, layer = 2, active = true, elements = 5),
        )
        assertEquals("com.b", ActiveWindowChoice.choose(captured)?.pkg)
    }

    @Test
    fun `an active window with no content does not win over one with content`() {
        // The virtual-display lesson: an empty window is not a screen. The active flag sitting on a page a tap
        // just left would plan against a screen that is no longer in front.
        val captured = listOf(
            window("com.a", 1, layer = 1, active = false, elements = 30),
            window("com.b", 2, layer = 2, active = true, elements = 0),
        )
        assertEquals(30, ActiveWindowChoice.choose(captured)?.elements, "content beats the flag")
    }

    @Test
    fun `no windows at all is no screen`() {
        assertNull(ActiveWindowChoice.choose(emptyList()))
    }

    @Test
    fun `every window empty is the topmost one, not nothing`() {
        // A page that is drawn but has no nodes yet is a loading screen: the caller waits on it, and returning
        // null here would make "still loading" indistinguishable from "nothing is there".
        val captured = listOf(
            window("com.a", 1, layer = 1, active = false, elements = 0),
            window("com.b", 2, layer = 2, active = true, elements = 0),
        )
        assertEquals("com.b", ActiveWindowChoice.choose(captured)?.pkg)
    }

    @Test
    fun `a tooltip of the same app above the page leaves the page in front`() {
        val page = window("com.clock", 637, layer = 1, active = true, elements = 41)
        val tip = window("com.clock", 638, layer = 2, active = false, elements = 2)
        val chosen = ActiveWindowChoice.choose(listOf(page, tip))
        assertEquals(page, chosen)
        val windows = ActiveWindowChoice.chosenInFront(listOf(page, tip), chosen) { it.pkg }
        assertEquals(listOf(tip, page), windows, "the elements and the foreground window are the same window")
    }

    @Test
    fun `another app above the page stays in front`() {
        val page = window("com.clock", 637, layer = 1, active = true, elements = 41)
        val tip = window("com.clock", 638, layer = 2, active = false, elements = 2)
        val other = window("com.other", 9, layer = 3, active = false, elements = 5)
        val windows = listOf(page, tip, other)
        assertEquals(windows, ActiveWindowChoice.chosenInFront(windows, page) { it.pkg })
    }

    /**
     * B1 (11-29 walk, emulator-5558): Clock's bedtime tooltip (window 313, 3 nodes with "Dismiss") sat over its +
     * button. The page stayed in front and only its 26 nodes reached the model, while every tap on + was refused as
     * occluded_by_window — five refusals, then the guard ended the run. What covers the page has to be readable.
     */
    @Test
    fun `a same-app window above the page is read with it`() {
        val page = window("com.clock", 312, layer = 1, active = true, elements = 26)
        val tip = window("com.clock", 313, layer = 2, active = false, elements = 3)
        assertEquals(listOf(tip), ActiveWindowChoice.sameAppAbove(listOf(page, tip), page) { it.pkg })
    }

    @Test
    fun `another app above the page adds nothing`() {
        val page = window("com.clock", 637, layer = 1, active = true, elements = 41)
        val tip = window("com.clock", 638, layer = 2, active = false, elements = 2)
        val other = window("com.other", 9, layer = 3, active = false, elements = 5)
        assertEquals(emptyList<WindowFacts>(), ActiveWindowChoice.sameAppAbove(listOf(page, tip, other), page) { it.pkg })
    }

    @Test
    fun `a window below the page adds nothing`() {
        val below = window("com.clock", 1, layer = 1, active = false, elements = 7)
        val page = window("com.clock", 2, layer = 2, active = true, elements = 26)
        assertEquals(emptyList<WindowFacts>(), ActiveWindowChoice.sameAppAbove(listOf(below, page), page) { it.pkg })
        assertEquals(emptyList<WindowFacts>(), ActiveWindowChoice.sameAppAbove(listOf(page), null) { it.pkg })
    }

    @Test
    fun `nothing chosen changes nothing`() {
        val windows = listOf(window("com.a", 1, layer = 1, active = false, elements = 0))
        assertEquals(windows, ActiveWindowChoice.chosenInFront(windows, null) { it.pkg })
    }
}
