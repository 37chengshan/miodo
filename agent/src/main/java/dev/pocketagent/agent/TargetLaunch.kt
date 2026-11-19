package dev.pocketagent.agent

import dev.pocketagent.engine.ScreenTarget

/**
 * Where — and whether — a task's target may be opened.
 *
 * This exists because two launches used to happen for one task: the session opened the target on the task's
 * display through the lease shell, and then something else started it again with REORDER_TO_FRONT on the main
 * display, which dragged the running task back to the owner's screen. From the engine's side that looked like
 * an observation failure, so the bug was blamed on the wrong layer twice.
 *
 * Keeping the decision here — no `Intent`, no `Service`, no display objects — is what makes both refusals
 * testable instead of argued about:
 *
 *  - **A bound display is opened only through the lease shell.** The app cannot start an activity on another
 *    display (`ActivityOptions.setLaunchDisplayId` throws SecurityException, and `am start` from the app's
 *    uid is refused), so a bound display with no shell is a refusal, never a fallback to the main screen.
 *  - **A registered display that did not resolve is also a refusal.** If a lease exists but the session read
 *    display 0, launching on the main screen would move a task that is already on the virtual one.
 */
object TargetLaunch {

    /**
     * The display our own UI belongs on, re-exported for UI modules.
     *
     * The rule itself lives in `m0c-core` (`OwnUiDisplay`) so it is testable without Android; `appui` depends on
     * `agent` and not on `m0c-core` directly, so this is the handle it uses rather than a second constant.
     */
    const val OWN_UI_DISPLAY = dev.pocketagent.engine.OwnUiDisplay.OWNER

    /** What the session should do about opening the target. */
    sealed interface Decision {
        /** No lease: an ordinary foreground launch on the owner's screen. */
        data object Foreground : Decision

        /** A lease owns the task; only its shell may open anything. */
        data class OnLeaseDisplay(val displayId: Int) : Decision

        /** Nothing may be opened. [reason] is what the owner and the journal are told. */
        data class Refused(val reason: Reason) : Decision
    }

    enum class Reason {
        /** A virtual display is registered but the task did not resolve to it. */
        DISPLAY_UNRESOLVED,

        /** The bound display's lease could not open the target. */
        LEASE_REFUSED,
    }

    /**
     * @param taskDisplay the display the task resolved to (0 = the owner's screen)
     * @param anyLease whether *any* virtual display is registered
     */
    fun decide(taskDisplay: Int, anyLease: Boolean, mainDisplay: Int = 0): Decision = when {
        taskDisplay != mainDisplay -> Decision.OnLeaseDisplay(taskDisplay)
        anyLease -> Decision.Refused(Reason.DISPLAY_UNRESOLVED)
        else -> Decision.Foreground
    }

    /** The windows belonging to the task's screen; delegates to the engine's rule so there is one implementation. */
    fun windowsOf(displayId: Int, windows: List<ScreenTarget.Window>, mainDisplay: Int = 0): List<ScreenTarget.Window> =
        ScreenTarget.windowsOf(displayId, windows, mainDisplay)

    /** The app in front on the task's screen; see [ScreenTarget.appInFront]. */
    fun appInFront(displayId: Int, windows: List<ScreenTarget.Window>, mainDisplay: Int = 0): String? =
        ScreenTarget.appInFront(displayId, windows, mainDisplay)
}
