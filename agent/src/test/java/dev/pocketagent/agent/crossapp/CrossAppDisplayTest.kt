package dev.pocketagent.agent.crossapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * b13b H1/H6: the staged path must **read** the display decision, not make a second one.
 *
 * `startTaskDisplay` already asked the owner in Auto, and returns `run = true, fellBackToMain = true, lease = null`
 * when they said yes. The first version of this class answered `Ask` for that shape, `displayFor(Ask)` was null, and
 * the task was refused *after* the owner agreed. The values below are the three real `TaskScreen` shapes.
 */
class CrossAppDisplayTest {

    /** `TaskScreen(run = true, release = …, lease = …)`: a hidden display was made. */
    private fun virtual(displayId: Int = 4) =
        CrossAppDisplay.whereOf(run = true, hasLease = true, virtualDisplayId = displayId)

    /** `TaskScreen(run = true, fellBackToMain = true)`: Auto asked and the owner agreed. */
    private fun fellBack() =
        CrossAppDisplay.whereOf(run = true, hasLease = false, virtualDisplayId = 0, ownerAgreed = true)

    /** `TaskScreen(run = true)` from Foreground mode: the owner's screen by request. */
    private fun foreground() =
        CrossAppDisplay.whereOf(run = true, hasLease = false, virtualDisplayId = 0, foregroundMode = true)

    /** `TaskScreen(run = false)`: nothing may run. */
    private fun refused() = CrossAppDisplay.whereOf(run = false, hasLease = false, virtualDisplayId = 0)

    @Test
    fun anOwnerWhoAgreedRunsOnTheirScreen() {
        // The device failure: this answered "ask" and the task was refused after the answer was already yes.
        assertEquals(CrossAppDisplay.Where.Main, fellBack())
        assertEquals(0, CrossAppDisplay.displayFor(fellBack(), virtualDisplayId = 0))
    }

    @Test
    fun aHiddenDisplayRunsThere() {
        assertEquals(CrossAppDisplay.Where.Virtual, virtual())
        assertEquals(4, CrossAppDisplay.displayFor(virtual(displayId = 4), virtualDisplayId = 4))
    }

    @Test
    fun foregroundRunsOnTheOwnersScreen() {
        assertEquals(CrossAppDisplay.Where.Main, foreground())
        assertEquals(0, CrossAppDisplay.displayFor(foreground(), virtualDisplayId = 0))
    }

    @Test
    fun aRefusedScreenRunsNothing() {
        assertNull(refused())
        assertNull(CrossAppDisplay.displayFor(refused(), virtualDisplayId = 0))
    }

    @Test
    fun aLeaseWhoseTaskLandedOnMainIsLostNotTheOwnersScreen() {
        // b17 item 4: `startTaskDisplay` handing back a lease whose task resolved to MAIN means the hidden display
        // went away — not that the owner agreed to their own screen. It follows the DISPLAY_LOST path instead.
        assertEquals(
            CrossAppDisplay.Where.Lost,
            CrossAppDisplay.whereOf(run = true, hasLease = true, virtualDisplayId = 0),
        )
        assertNull(
            "a 'virtual' answer with no real display has nowhere to run",
            CrossAppDisplay.displayFor(CrossAppDisplay.Where.Virtual, virtualDisplayId = 0),
        )
    }

    @Test
    fun anAppOnTheOwnersScreenIsNotByItselfALostDisplay() {
        // There is always an app in front of the owner (the launcher, our chat); only the stage's own app there means
        // it escaped.
        assertNull(CrossAppDisplay.lossCause(leaseGone = false, stagePkg = "a.b", frontOnMain = "com.android.launcher"))
        assertNull(CrossAppDisplay.lossCause(leaseGone = false, stagePkg = null, frontOnMain = null))
        assertEquals(
            dev.pocketagent.agent.DegradeCause.ESCAPED_TO_MAIN,
            CrossAppDisplay.lossCause(leaseGone = false, stagePkg = "a.b", frontOnMain = "a.b"),
        )
        assertEquals(
            dev.pocketagent.agent.DegradeCause.DISCONNECTED,
            CrossAppDisplay.lossCause(leaseGone = true, stagePkg = "a.b", frontOnMain = "a.b"),
        )
    }
}
