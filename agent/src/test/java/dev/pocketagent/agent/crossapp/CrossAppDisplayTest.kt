package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.RunMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * b13: a **staged** (multi-app) task follows the same three-mode display rule as a single-app one.
 *
 * The device failure was `open Clock then Settings…` on 5560: the hidden display could not be made
 * (`no_transport`), and the staged path failed outright — never asking, although a single-app task in Auto asks
 * through the same card. tt's rule is one rule: Auto prefers the hidden display and asks if it cannot be made;
 * VirtualOnly stops and says so; Foreground runs on the owner's screen.
 */
class CrossAppDisplayTest {

    @Test
    fun autoWithAHiddenDisplayRunsThere() {
        assertEquals(CrossAppDisplay.Plan.Virtual, CrossAppDisplay.forStart(RunMode.Auto, virtualMade = true))
        assertEquals(4, CrossAppDisplay.displayFor(CrossAppDisplay.Plan.Virtual, virtualDisplay = 4))
    }

    @Test
    fun autoWithNoHiddenDisplayAsksInsteadOfFailing() {
        // The bug: this answered "fail" without ever showing the question.
        assertEquals(CrossAppDisplay.Plan.Ask, CrossAppDisplay.forStart(RunMode.Auto, virtualMade = false))
        assertNull("nothing runs until the owner answers", CrossAppDisplay.displayFor(CrossAppDisplay.Plan.Ask, 0))
    }

    @Test
    fun autoThatGotAYesRunsOnTheOwnersScreen() {
        assertEquals(0, CrossAppDisplay.displayFor(CrossAppDisplay.Plan.Main, virtualDisplay = 0))
    }

    @Test
    fun virtualOnlyNeverAsksAndNeverTakesTheOwnersScreen() {
        assertEquals(CrossAppDisplay.Plan.Stop, CrossAppDisplay.forStart(RunMode.VirtualOnly, virtualMade = false))
        assertNull(CrossAppDisplay.displayFor(CrossAppDisplay.Plan.Stop, 0))
        // Even mid-run, a degrade stops: this mode exists so a hidden-screen loss cannot become a task in front of
        // someone.
        assertEquals(CrossAppDisplay.Plan.Stop, CrossAppDisplay.forDegrade(RunMode.VirtualOnly))
    }

    @Test
    fun foregroundRunsOnTheOwnersScreenWithoutAsking() {
        assertEquals(CrossAppDisplay.Plan.Main, CrossAppDisplay.forStart(RunMode.Foreground, virtualMade = false))
        assertEquals(CrossAppDisplay.Plan.Main, CrossAppDisplay.forDegrade(RunMode.Foreground))
    }

    @Test
    fun aLeaseThatDidNotResolveIsNotAHiddenDisplay() {
        // `startTaskDisplay` can hand back a lease whose task landed on MAIN; treating that as "virtual made" is how
        // the staged path used to drive a screen it did not own.
        assertEquals(
            CrossAppDisplay.Plan.Ask,
            CrossAppDisplay.forStart(RunMode.Auto, virtualMade = false),
        )
        assertNull(
            "a 'virtual' plan whose display is MAIN has nowhere to run",
            CrossAppDisplay.displayFor(CrossAppDisplay.Plan.Virtual, virtualDisplay = 0),
        )
    }

    @Test
    fun aMidRunDegradeInAutoAsksTheSameQuestionAsAtTheStart() {
        assertEquals(CrossAppDisplay.Plan.Ask, CrossAppDisplay.forDegrade(RunMode.Auto))
    }
}
