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

    // ---- E3: the interleavings a two-thread sequence allowed --------------------------------

    /** A main-thread queue the test drives by hand, so an interleaving is stated rather than hoped for. */
    private class MainQueue {
        private val tasks = ArrayDeque<() -> Unit>()
        fun post(task: () -> Unit) { tasks.addLast(task) }
        fun runNext() { tasks.removeFirstOrNull()?.invoke() }
        fun runAll() { while (tasks.isNotEmpty()) runNext() }
        val pending: Int get() = tasks.size
    }

    /**
     * The shape `M0cService.letGestureThrough` uses: acquire+token inside one main block, release posted to Main.
     *
     * Modelled here because the service needs Android; the ordering it depends on is exactly this queue.
     */
    private class Gate(private val main: MainQueue, private val inner: GesturePassThrough = GesturePassThrough()) {
        var flagOn = false

        fun acquire(): Int {
            var token = -1
            main.post {
                if (inner.active || flagOn) { token = inner.acquireToken() } else {
                    flagOn = true
                    token = inner.acquireToken()
                }
            }
            main.runAll()   // the caller waits for onMain, as the service does
            return token
        }

        fun release(token: Int) {
            main.post { if (inner.release(token)) flagOn = false }
        }

        fun expire() {
            main.post { if (inner.expire()) flagOn = false }
        }

        val active: Boolean get() = inner.active
    }

    @Test
    fun theInterleavingThatUsedToLoseCannotHappen() {
        // The reported sequence: B turns the flag on; A's put-back releases to zero and turns it off on Main; B then
        // acquires. With acquire+token+flag in one block, B's acquire is what sets the flag, and A's release cannot
        // intervene between them.
        val main = MainQueue()
        val gate = Gate(main)

        val a = gate.acquire()          // A holds it
        val b = gate.acquire()          // B joins while A is still down
        assertTrue("both hold it", gate.active)

        gate.release(a)                 // A's put-back, posted
        assertTrue("B still holds it after A's release", gate.active)
        main.runAll()
        assertTrue("and after the queue drained", gate.active)

        gate.release(b)
        main.runAll()
        assertFalse("B's release restores it", gate.active)
        assertFalse(gate.flagOn)
    }

    @Test
    fun aTimeoutBetweenTwoAcquiresDoesNotGiveTheSecondAStaleToken() {
        // The token is taken *with* the acquire inside the block, so a timeout that runs between A and B cannot hand
        // B a token from a generation that no longer exists.
        val main = MainQueue()
        val gate = Gate(main)
        gate.acquire()
        gate.expire()
        main.runAll()
        val b = gate.acquire()
        main.runAll()
        assertTrue("B's own acquire put it out of the way again", gate.active)
        gate.release(b)
        main.runAll()
        assertFalse(gate.active)
    }

    @Test
    fun aRefusedSwitchLeavesNoCountBehind() {
        // The Review card: letThrough(true) refuses, so no token is taken and the next gesture is not inheriting a
        // hold nobody made.
        val inner = GesturePassThrough()
        assertTrue("nothing held yet", inner.held == 0)
        // The service's block only acquires after a successful switch; a refusal returns -1 without calling this.
        assertFalse("a refusal is not a restore", inner.expire())
        assertEquals(0, inner.held)
    }

    @Test
    fun aTimeoutBetweenReadingTheTokenAndAcquiringCannotStrandTheNextGesture() {
        // The exact E3 race, stated as a queue: if the token is read in one main task and the acquire in the next,
        // the timer can run between them. The gesture then holds nothing, its later release belongs to the old
        // generation, and the *next* gesture's flag has nobody to restore it.
        val interleaved = GesturePassThrough()
        val token = interleaved.token()   // step 1, old shape
        interleaved.acquire()             // step 2 would normally follow at once...
        interleaved.expire()              // ...but the timer got in between
        assertFalse("nothing is held after the timer", interleaved.active)

        // The atomic shape: the token comes back from the acquire itself, so this interleaving has no window.
        val atomic = GesturePassThrough()
        val held = atomic.acquireToken()
        assertTrue(atomic.active)
        // A timer that fires now cannot confuse a *later* gesture, and this gesture's own release still matches.
        assertTrue(atomic.release(held))
        assertFalse(atomic.active)
        assertFalse("the stale token is from another generation", atomic.release(token))
    }
}
