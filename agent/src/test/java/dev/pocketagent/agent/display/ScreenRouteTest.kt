package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W5A §3.2, the two interfaces a cross-app run depends on. Both are pure, so both are pinned without a device.
 *
 * 1. **Ownership is the screen, not the front package.** Two apps opened in turn on one virtual display are the
 *    same screen; a rebuilt observation backend is not, even when the display id is identical (the platform
 *    reuses numbers).
 * 2. **A planned switch is not a stall.** The reads a launch takes look identical on purpose, and counting them
 *    would end a legitimate cross-app run with STRANDED.
 */
class ScreenRouteTest {

    private val settings = ScreenRoute(displayId = 7, incarnation = "backend-a")

    @Test
    fun theSameDisplayAndBackendIsTheSameScreenWhateverIsInFront() {
        // Settings → Network → Wi-Fi: three windows, three packages, one screen.
        assertEquals(ScreenChange.Progress, ScreenWatch(settings).classify(settings.copy(incarnation = "backend-a")))
    }

    @Test
    fun aReusedDisplayIdWithARebuiltBackendIsADifferentScreen() {
        // The lease went away and the platform handed display 7 to someone else: same number, different screen.
        val watch = ScreenWatch(settings)
        assertEquals(
            ScreenChange.Lost,
            watch.classify(ScreenRoute(displayId = 7, incarnation = "backend-b")),
        )
    }

    @Test
    fun anotherDisplayIsADifferentScreen() {
        val watch = ScreenWatch(settings)
        assertEquals(ScreenChange.Lost, watch.classify(ScreenRoute(displayId = 8, incarnation = "backend-a")))
        assertEquals(
            "the owner's own screen is not the task's screen either",
            ScreenChange.Lost,
            watch.classify(ScreenRoute.OwnerScreen),
        )
    }

    @Test
    fun aPlannedSwitchCoversTheArrivalAndIsNotALoss() {
        val watch = ScreenWatch(settings)
        watch.planSwitch()
        assertEquals("the first read after the switch belongs to it", ScreenChange.Planned,
            watch.classify(ScreenRoute(displayId = 7, incarnation = "backend-a")))
        assertEquals("and the new screen becomes the run's own", settings, watch.route())
        assertEquals(1, watch.switches)
    }

    @Test
    fun aPlannedSwitchCoversTwoReadsAndThenCountsAgain() {
        // Two reads: the animation still showing the old screen, then the new app painting. A third identical read
        // is a genuine stall, and must be classified as one so the loop's own limit still works.
        val watch = ScreenWatch(settings)
        watch.planSwitch()
        val other = ScreenRoute(displayId = 7, incarnation = "backend-a")
        assertEquals(ScreenChange.Planned, watch.classify(other))
        assertEquals(ScreenChange.Planned, watch.classify(other))
        assertEquals("the third read is ordinary again", ScreenChange.Progress, watch.classify(other))
    }

    @Test
    fun aPlannedSwitchDoesNotHideARealDisappearance() {
        // The plan covers the arrival, not everything after it: once both reads of the launch are spent, a move
        // to a screen nobody asked for is a real loss again.
        val watch = ScreenWatch(settings)
        watch.planSwitch()
        val arrived = ScreenRoute(displayId = 9, incarnation = "backend-a")
        assertEquals(ScreenChange.Planned, watch.classify(arrived))
        assertEquals(ScreenChange.Planned, watch.classify(arrived))
        assertEquals(
            "after the plan is spent, a further move is a real loss",
            ScreenChange.Lost,
            watch.classify(settings),
        )
    }

    @Test
    fun theOwnerScreenHasNoBackendToCompare() {
        val owner = ScreenRoute.OwnerScreen
        assertEquals(ScreenChange.Progress, ScreenWatch(owner).classify(ScreenRoute(0, null)))
        assertEquals(ScreenChange.Lost, ScreenWatch(owner).classify(ScreenRoute(0, "backend-a")))
    }
}
