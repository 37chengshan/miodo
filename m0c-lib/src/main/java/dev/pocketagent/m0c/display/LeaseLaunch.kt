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

        /**
         * The owner is using this app on their own screen right now.
         *
         * Launching would move or interrupt the screen they are looking at (Mika `inUseOnMainScreen`,
         * ShellService.kt:667). It is a *refusal to act*, not a failure of the app: the caller tells the owner.
         */
        IN_USE_ON_MAIN,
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
        //
        // `am start --display` is the fallback, not the preferred route: it reports "Error:" and exits 0 on some
        // builds, and on vivo a cold launch through it landed on the owner's display. The caller tries
        // `IActivityTaskManager.startActivityAsUser` + `setLaunchDisplayId` first (Mika ShellService.kt:247-283,
        // the route the vivo probe kept on the display) and only uses this command when that API is unavailable.
        return "am start --display $displayId --activity-clear-task -n $pkg/$activity" to null
    }

    /**
     * The atms launch of one activity onto a display, as one shell command.
     *
     * Mika calls the binder from inside its own process (ShellService.kt:271). Our shell runs arbitrary commands,
     * so the same call is scripted through the app_process helper — one line, and the display and component are
     * already shape-checked by [command] above. The helper answers `LAUNCH result=<n>`; anything else is a refusal
     * the caller falls back from.
     */
    fun atmsCommand(
        displayId: Int,
        pkg: String,
        activity: String,
        jarPath: String = probeJarPathFor(""),
        userId: Int? = null,
    ): String {
        require(displayId > 0 && isSafePart(pkg) && isSafePart(activity)) { "unsafe launch component" }
        require(isSafeHelperFile(jarPath.substringAfterLast('/'))) { "unsafe helper path" }
        val userSuffix = userId?.let { " $it" }.orEmpty()
        return "CLASSPATH=$jarPath app_process / com.pocketagent.helper.Launch $displayId $pkg/$activity$userSuffix"
    }

    /**
     * Where the launch helper for this build lives, named by a hash of its own bytes.
     *
     * §2 review: the push used to be skipped when a file of the same *size* was already there, and two builds can
     * produce equal sizes — the app would then keep running the previous dex, which is the bug that survives every
     * test and every reinstall. A content hash in the name cannot collide without colliding in content.
     */
    fun probeJarPathFor(sha256Hex: String): String {
        val tag = sha256Hex.take(12).ifBlank { "unhashed" }
        return "/data/local/tmp/pa-launch-$tag.jar"
    }

    /** The directory the helper lives in; the same one the display helper uses. */
    const val ATMS_PROBE_DIR = "/data/local/tmp"

    /** A package or class name, restricted to what may travel through a shell unquoted. */
    fun isSafePart(value: String): Boolean =
        value.isNotEmpty() && value.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '$' }

    /** Helper jar filename (e.g. `pa-launch-<hash>.jar`), permitting `-` in addition to [isSafePart]. */
    private fun isSafeHelperFile(value: String): Boolean =
        value.isNotEmpty() && value.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '$' || it == '-' }
}
