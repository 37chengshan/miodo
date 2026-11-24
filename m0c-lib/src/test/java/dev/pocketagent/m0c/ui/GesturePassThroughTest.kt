package dev.pocketagent.m0c.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 review item 3: overlapping gestures must not let the bubble become touchable mid-gesture.
 *
 * The device shape that produced it: the loop dispatches a tap, the far end of the screen takes a moment, and a
 * second action starts before the first `awaitResult` returns. The old single-timer version removed the first
 * timeout when the second arrived, then the first put-back restored the bubble while the second was down.
 */
class GesturePassThroughTest {

    @Test
    fun oneGestureLetsThroughThenRestores() {
        val gate = GesturePassThrough()
        assertTrue("the first acquire switches the bubble", gate.acquire())
        assertTrue(gate.active)
        assertTrue("the release restores it", gate.release())
        assertFalse(gate.active)
        assertEquals(0, gate.held)
    }

    @Test
    fun twoOverlappingGesturesRestoreOnlyAfterBothReturn() {
        // The measured bug: the first put-back restored the bubble while the second gesture was still down.
        val gate = GesturePassThrough()
        assertTrue(gate.acquire())
        assertFalse("the second acquire changes nothing on screen", gate.acquire())
        assertFalse("the first release must not restore: one holder is left", gate.release())
        assertTrue("the bubble is still out of the way", gate.active)
        assertTrue("the last release restores it", gate.release())
        assertFalse(gate.active)
    }

    @Test
    fun aForgottenReleaseIsClearedByTheTimeout() {
        // A caller that never reaches `awaitResult` (an exception, a cancelled run) leaves a holder behind. The timer
        // is the backstop, and it zeroes the count so the next gesture starts clean.
        val gate = GesturePassThrough()
        gate.acquire()
        gate.acquire()
        assertTrue("the timeout restores what is still held", gate.expire())
        assertFalse(gate.active)
        assertEquals(0, gate.held)
    }

    @Test
    fun aLateReleaseAfterTheTimeoutIsANoOp() {
        // The timeout fired while the gesture was still down; its eventual release must not restore anything (there
        // is nothing to restore) and must not drive the count negative.
        val gate = GesturePassThrough()
        gate.acquire()
        gate.expire()
        assertFalse("nothing left to restore", gate.release())
        assertEquals(0, gate.held)
        // And the next gesture still behaves like the first.
        assertTrue("a fresh acquire switches it again", gate.acquire())
    }

    @Test
    fun aLateReleaseCannotRestoreTheNextGesturesBubble() {
        // The overlap in one test: gesture A times out, gesture B starts, then A's release arrives. A's release
        // carries the generation it acquired in, so it cannot touch B's window.
        val gate = GesturePassThrough()
        val tokenA = gate.token()
        gate.acquire()          // A
        gate.expire()           // A's timer: count 0, bubble restored, generation moves on
        gate.acquire()          // B starts, bubble out of the way again
        assertFalse("A's late release must not restore B's bubble", gate.release(tokenA))
        assertTrue("B still holds it", gate.active)
        assertTrue("and B's own release restores it", gate.release())
    }

    @Test
    fun theTimerWithNothingHeldDoesNotTouchTheWindow() {
        val gate = GesturePassThrough()
        assertFalse("no holder: nothing to restore", gate.expire())
        assertEquals(0, gate.held)
    }

    @Test
    fun manyOverlappingGesturesKeepItOutOfTheWayUntilTheLast() {
        val gate = GesturePassThrough()
        repeat(5) { gate.acquire() }
        repeat(4) { gate.release() }
        assertEquals("one holder left", 1, gate.held)
        assertTrue(gate.active)
        assertTrue(gate.release())
        assertFalse(gate.active)
    }
}
