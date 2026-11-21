package dev.pocketagent.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Which of the three window sources an observation answers from, in order.
 *
 * The device run behind this: every read came back with an *empty* `windows` list on the owner's screen while
 * `uiautomator` could see the whole tree. `AccessibilityService.windows` is empty in states that look exactly
 * like "there is no screen" — just after a reconnect, and while the service is attached to another display — so
 * the list alone cannot be the only source. The order is the rule, and the rule is worth testing on its own.
 */
class WindowSourceTest {

    @Test
    fun `the direct list wins when it has anything`() {
        val source = WindowSources.pick(mainDisplay = true, direct = 2, perDisplay = 3, activeRootMatched = true)
        assertEquals(WindowSource.DIRECT, source)
    }

    @Test
    fun `an empty direct list falls through to the per-display map`() {
        // The platform pushes this map on its own; it survives states where `windows` has gone empty.
        val source = WindowSources.pick(mainDisplay = true, direct = 0, perDisplay = 3, activeRootMatched = true)
        assertEquals(WindowSource.PER_DISPLAY, source)
    }

    @Test
    fun `both empty lists fall through to the active window's root`() {
        // Last resort, and only on the owner's own display: "what is in front" is one window, and it is the one
        // an action would target.
        val source = WindowSources.pick(mainDisplay = true, direct = 0, perDisplay = 0, activeRootMatched = true)
        assertEquals(WindowSource.ACTIVE_ROOT, source)
    }

    @Test
    fun `nothing at all is no source, not an empty screen`() {
        val source = WindowSources.pick(mainDisplay = true, direct = 0, perDisplay = 0, activeRootMatched = false)
        assertEquals(WindowSource.NONE, source)
    }

    @Test
    fun `a hidden display answers only from its own list, never from the owner's screen`() {
        assertEquals(
            WindowSource.PER_DISPLAY,
            WindowSources.pick(mainDisplay = false, direct = 3, perDisplay = 1, activeRootMatched = true),
        )
        assertEquals(
            WindowSource.NONE,
            WindowSources.pick(mainDisplay = false, direct = 3, perDisplay = 0, activeRootMatched = true),
        )
    }
}
