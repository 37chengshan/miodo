package dev.pocketagent.m0c.display

/**
 * Whether a virtual-display launch may proceed, decided without touching the platform.
 *
 * The rules exist because a launch onto another display is the one action that cannot be undone or
 * verified from inside the app: the app has no permission to start an activity there, and a launch
 * that silently happens on the main display instead looks, from every later observation, like the
 * observation layer is broken. Keeping the decision here — pure, with no Service, no lease object
 * and no shell — is what lets the refusals be tested instead of reasoned about.
 */
object LeaseLaunch {

    /** Why a launch was refused; the caller records this rather than inventing its own wording. */
    enum class Refusal {
        /** No lease is registered for the display the task is bound to. */
        NO_LEASE,

        /** The lease registered for that display is not the one the task was created under. */
        BINDING_CHANGED,

        /**
         * The display has no shell.
         *
         * Not a fallback case: without a shell nothing may be launched, because the alternative is
         * starting on the main display and leaving the task observing the wrong screen.
         */
        NO_TRANSPORT,

        /** The component is outside the set a scripted task is allowed to open. */
        COMPONENT_NOT_ALLOWED,

        /** The shell ran the command but reported a failure. */
        SHELL_REFUSED,
    }

    /**
     * Every component a plan may open.
     *
     * This channel is general on purpose: the loop launches whatever the plan names, so a scripted run
     * and the real one take the same path. "Only our own inbox" is a rule about *what a script may
     * name*, and it lives in the script layer where the plan is built — not here, where it would make
     * the general loop a special case.
     *
     * What is still enforced here is shape, not policy: a component is a package plus a class, both
     * made only of the characters a class name can have, so nothing can become a second shell argument.
     */
    private fun isLaunchable(pkg: String): Boolean = isSafePart(pkg)

    /**
     * The command a launch runs, or null when it must not run.
     *
     * [pkg] and [activity] were chosen by the plan, never by a model, but they are still checked:
     * a malformed one must not reach the shell, where it would be a second argument.
     */
    fun command(
        displayId: Int,
        mainDisplayId: Int,
        leaseDisplayId: Int?,
        hasTransport: Boolean,
        pkg: String,
        activity: String,
        ownPackage: String,
    ): Pair<String, Refusal?> {
        if (displayId == mainDisplayId) {
            // A foreground launch, not a virtual-display one; the caller starts it itself.
            return "" to Refusal.NO_LEASE
        }
        if (leaseDisplayId == null) return "" to Refusal.NO_LEASE
        if (leaseDisplayId != displayId) return "" to Refusal.BINDING_CHANGED
        if (!hasTransport) return "" to Refusal.NO_TRANSPORT
        if (!isLaunchable(pkg) || !isSafePart(activity)) return "" to Refusal.COMPONENT_NOT_ALLOWED
        // Nothing from the model reaches this string: every part was checked above, and the display
        // comes from our own lease.
        return "am start --display $displayId --activity-clear-task -n $pkg/$activity" to null
    }

    /** A package or class name, restricted to what may travel through a shell unquoted. */
    fun isSafePart(value: String): Boolean =
        value.isNotEmpty() && value.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '$' }
}
