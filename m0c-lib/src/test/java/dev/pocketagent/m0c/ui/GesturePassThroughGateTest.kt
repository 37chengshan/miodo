package dev.pocketagent.m0c.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 E3: the flag and the hold change together, so no interleaving can leave one without the other.
 *
 * The gate is the whole sequence the service runs on Main; this test drives it as the service does (one call = one
 * Main task) and states the interleaving that used to lose.
 */
class GesturePassThroughGateTest {

    /** Records every flag change, which is also the evidence for "how many times did it switch". */
    private val switches = mutableListOf<Boolean>()
    private var cardUp = false

    private fun gate() = GesturePassThroughGate(setFlag = { on ->
        if (on && cardUp) false else { switches += on; true }
    })

    @Test
    fun oneGestureSwitchesOnAndBackOff() {
        val subject = gate()
        val opened = subject.switchOn() as GesturePassThroughGate.Opened.Held
        assertEquals("switched on once", listOf(true), switches)
        subject.close(opened.token)
        assertEquals("and back off", listOf(true, false), switches)
    }

    @Test
    fun theInterleavingThatUsedToLoseNowCannot() {
        // The reported sequence, stated explicitly. With the gate, B's switchOn is what takes the hold, and A's
        // close cannot run "between the flag and the hold" because there is no between.
        val subject = gate()
        val a = subject.switchOn() as GesturePassThroughGate.Opened.Held   // A
        val b = subject.switchOn() as GesturePassThroughGate.Opened.Held   // B joins

        subject.close(a.token)   // A's put-back
        assertTrue("B still holds it", subject.active)
        assertTrue("and the flag was never switched off", switches == listOf(true))

        subject.close(b.token)
        assertFalse("B's release restores it", subject.active)
        assertEquals(listOf(true, false), switches)
    }

    @Test
    fun aSecondGestureDoesNotSwitchTheFlagAgain() {
        val subject = gate()
        subject.switchOn()
        subject.switchOn()
        assertEquals("one switch on, not two", 1, switches.count { it })
    }

    @Test
    fun aReviewCardRefusesWithoutTakingAHold() {
        cardUp = true
        val subject = gate()
        assertEquals(GesturePassThroughGate.Opened.Refused, subject.switchOn())
        assertEquals("no hold was taken", 0, subject.held)
        assertTrue("and the flag was never switched", switches.isEmpty())
    }

    @Test
    fun aTimeoutRestoresAndTheNextGestureIsClean() {
        val subject = gate()
        val token = (subject.switchOn() as GesturePassThroughGate.Opened.Held).token
        subject.expire()
        assertEquals("timer restored it", listOf(true, false), switches)
        subject.close(token)   // the gesture's late put-back
        assertEquals("and did not switch anything again", listOf(true, false), switches)
        assertFalse(subject.active)
    }

    @Test
    fun aTokenFromAnExpiredStretchCannotCloseTheNextOne() {
        val subject = gate()
        val stale = (subject.switchOn() as GesturePassThroughGate.Opened.Held).token
        subject.expire()
        val fresh = (subject.switchOn() as GesturePassThroughGate.Opened.Held).token
        subject.close(stale)
        assertTrue("the stale release is ignored while the new gesture holds it", subject.active)
        subject.close(fresh)
        assertFalse(subject.active)
    }

    @Test
    fun theSwitchAndTheHoldAreOneTaskNotTwo() {
        // The E3 rule is about *task boundaries*, not about call order inside one task: a timer can only run between
        // two main tasks. So the gate exposes one entry point that does both, and the service calls it once. This
        // asserts the property the service relies on: after switchOn returns, flag-on and held>0 are both true, and
        // no flag change happened without a holder.
        val subject = gate()
        val opened = subject.switchOn() as GesturePassThroughGate.Opened.Held
        assertTrue("the flag is on", switches.last() == true)
        assertTrue("and someone holds it — in the same call", subject.active)
        assertEquals("the token identifies this hold", subject.held, 1)
        subject.close(opened.token)
        assertFalse(subject.active)
    }

    @Test
    fun aTimerCannotRunBetweenTheFlagAndTheHoldBecauseTheyShareOneEntryPoint() {
        // Stated as the invariant the old shape violated: at no observable moment is the flag on with nothing held.
        // `switchOn` is the only place that turns the flag on, and it acquires before it returns.
        val subject = gate()
        for (i in 1..5) {
            val opened = subject.switchOn() as GesturePassThroughGate.Opened.Held
            assertTrue("round $i: flag on implies held", subject.active)
            assertEquals("round $i: exactly one holder per open call on an idle gate", 1, subject.held)
            subject.close(opened.token)
            assertEquals("round $i: nothing held after close", 0, subject.held)
        }
    }
}
