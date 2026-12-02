package dev.pocketagent.agent

/**
 * What actually happened when a task's target was asked to come forward.
 *
 * b11 D2b: `launchTargetFromForeground` used to return nothing and swallow every failure inside a `runCatching`,
 * so its caller's `isSuccess` was always true — `open_app` told the model "opened" whether or not anything moved.
 * Every early return and every refusal is one of these values now, and a caller that needs to know has to look.
 */
sealed interface LaunchAttempt {
    /** Started, and the screen was asked to confirm it. [verified] is false when nothing could be checked. */
    data class Launched(override val pkg: String, val displayId: Int, val verified: Boolean) : LaunchAttempt

    /** Nothing was started, for this reason. */
    data class Refused(override val pkg: String, val reason: Cause, val detail: String? = null) : LaunchAttempt

    enum class Cause {
        /** The app is on the blocklist. */
        BLOCKED,

        /** Not installed, or it has no launcher entry. */
        NOT_LAUNCHABLE,

        /** A lease owns the task, but the shell could not open the target on it. */
        LEASE_REFUSED,

        /**
         * V-04 / H17: both the app's `ActivityOptions` way and the lease shell's `am start` failed (or the task
         * landed on display 0), so the system refused to put the app on the task's display.
         *
         * Its own cause so the card can say which ending happened instead of "the phone would not do this step", and
         * so the run never pretends a main-screen start was the task's screen.
         */
        LAUNCH_BLOCKED_BY_SYSTEM,

        /** A lease exists and the task did not resolve to a display: opening would move a task that is somewhere. */
        DISPLAY_UNRESOLVED,

        /** The app itself is in front on the owner's screen: the platform will not move it to a hidden display. */
        IN_USE_ON_MAIN,

        /** The app may be on the owner's display, but there is no proof that moving it is safe. */
        MAIN_LANDING_UNVERIFIED,

        /** Our own launch mechanism threw. */
        LAUNCH_FAILED,
    }

    val pkg: String
}
