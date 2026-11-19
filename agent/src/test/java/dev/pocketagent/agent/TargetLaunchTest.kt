package dev.pocketagent.agent

import dev.pocketagent.engine.ScreenTarget
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VD-MC-WIRE §3: there is exactly one launch source, and it is the task's display.
 *
 * Both cases below are regressions that shipped twice and were diagnosed only from device logs:
 *
 *  - a bound task was opened with `startActivity` on the main display, which moved the running task off the
 *    virtual screen (logcat: `result code=2`, same root task, `displayId=0`);
 *  - the foreground check asked the owner's screen, so a target that was plainly running on the virtual
 *    display read as blocked and the task was handed back before a single action ran.
 */
class TargetLaunchTest {

    private val main = 0

    @Test
    fun aBoundTaskIsOpenedOnItsLeaseDisplay() {
        // The launch must name the lease's display, never 0: a foregound start from the app would drag the
        // task back to the owner's screen.
        assertEquals(
            TargetLaunch.Decision.OnLeaseDisplay(4),
            TargetLaunch.decide(taskDisplay = 4, anyLease = true, mainDisplay = main),
        )
    }

    @Test
    fun aRegisteredDisplayThatDidNotResolveIsRefusedNotFallenBackToMain() {
        // This is the shape that produced `display=0 anyVd=true`: a lease exists, the session resolved 0, and
        // the old code launched on the main display.
        assertEquals(
            TargetLaunch.Decision.Refused(TargetLaunch.Reason.DISPLAY_UNRESOLVED),
            TargetLaunch.decide(taskDisplay = 0, anyLease = true, mainDisplay = main),
        )
    }

    @Test
    fun withNoLeaseTheOwnerScreenIsUsed() {
        assertEquals(
            TargetLaunch.Decision.Foreground,
            TargetLaunch.decide(taskDisplay = 0, anyLease = false, mainDisplay = main),
        )
    }

    @Test
    fun everyNonMainDisplayIsOpenedOnTheLease() {
        // A lease id is not always 4: the helper mints a new display each time it starts.
        listOf(2, 3, 4, 9).forEach { display ->
            assertEquals(
                "display $display must be opened through its lease",
                TargetLaunch.Decision.OnLeaseDisplay(display),
                TargetLaunch.decide(taskDisplay = display, anyLease = true, mainDisplay = main),
            )
        }
    }

    // ---- the foreground check must ask the task's own screen ----

    private fun win(pkg: String, display: Int, active: Boolean = false) =
        ScreenTarget.Window(pkg = pkg, displayId = display, active = active)

    @Test
    fun theForegroundCheckReadsTheTasksDisplayNotTheOwnerScreen() {
        // The owner's screen shows Miodo; the virtual display shows Settings. Asking display 0 (the old
        // behaviour) says "Miodo", so a Settings task reads as not-in-front and is handed back.
        val windows = listOf(
            win("dev.pocketagent.appui.proto", 0, active = true),
            win("com.android.settings", 4, active = true),
        )
        assertEquals("com.android.settings", TargetLaunch.appInFront(displayId = 4, windows = windows))
    }

    @Test
    fun askingTheMainDisplayStillAnswersForTheMainDisplay() {
        val windows = listOf(
            win("dev.pocketagent.appui.proto", 0, active = true),
            win("com.android.settings", 4, active = true),
        )
        assertEquals("dev.pocketagent.appui.proto", TargetLaunch.appInFront(displayId = 0, windows = windows))
    }

    @Test
    fun aDisplayWithNothingOnItHasNothingInFront() {
        val windows = listOf(win("dev.pocketagent.appui.proto", 0, active = true))
        assertEquals(null, TargetLaunch.appInFront(displayId = 4, windows = windows))
    }

    @Test
    fun theTopmostWindowAnswersWhenNoneIsMarkedActive() {
        // captureAppWindowsOn returns bottom-to-top, so the last one is what the owner sees there.
        val windows = listOf(win("com.android.settings", 4), win("com.android.settings.Settings\$Wifi", 4))
        assertEquals("com.android.settings.Settings\$Wifi", TargetLaunch.appInFront(displayId = 4, windows = windows))
    }
}
