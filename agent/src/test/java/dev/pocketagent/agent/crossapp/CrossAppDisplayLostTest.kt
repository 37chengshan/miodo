package dev.pocketagent.agent.crossapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * b17 item 4: a lease that no longer resolves to a display is a **loss**, not the owner's consent.
 *
 * The old rule answered `Main` whenever `hasLease` was true but the display id was MAIN. That is exactly the shape of
 * "the hidden display was made and then went away under the run", and it put a VirtualOnly task — and an Auto task
 * nobody had asked — on the owner's screen without a question.
 */
class CrossAppDisplayLostTest {

    @Test
    fun aLeaseThatNoLongerResolvesIsLostNotMain() {
        assertEquals(
            CrossAppDisplay.Where.Lost,
            CrossAppDisplay.whereOf(run = true, hasLease = true, virtualDisplayId = 0),
        )
        assertNull(
            "and nothing may run on it",
            CrossAppDisplay.displayFor(CrossAppDisplay.Where.Lost, virtualDisplayId = 0),
        )
    }

    @Test
    fun aPairedHiddenDisplayRunsThere() {
        assertEquals(
            CrossAppDisplay.Where.Virtual,
            CrossAppDisplay.whereOf(run = true, hasLease = true, virtualDisplayId = 9),
        )
    }

    @Test
    fun theOwnersScreenNeedsAModeOrAnAnswer() {
        // Foreground by request.
        assertEquals(
            CrossAppDisplay.Where.Main,
            CrossAppDisplay.whereOf(run = true, hasLease = false, virtualDisplayId = 0, foregroundMode = true),
        )
        // Auto where the owner agreed to the fallback.
        assertEquals(
            CrossAppDisplay.Where.Main,
            CrossAppDisplay.whereOf(run = true, hasLease = false, virtualDisplayId = 0, ownerAgreed = true),
        )
        // Neither: no consent, so nothing runs there.
        assertEquals(
            CrossAppDisplay.Where.Lost,
            CrossAppDisplay.whereOf(run = true, hasLease = false, virtualDisplayId = 0),
        )
    }

    @Test
    fun aRefusedScreenStillRunsNothing() {
        assertNull(CrossAppDisplay.whereOf(run = false, hasLease = false, virtualDisplayId = 0, ownerAgreed = true))
    }
}
