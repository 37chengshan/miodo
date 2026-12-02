package dev.pocketagent.agent

/**
 * V-04 / H17: how a Mika run opens the target on its virtual display on OriginOS.
 *
 * The measured failure is the one launch route that looked successful and was not: a background start through
 * `ActivityOptions.setLaunchDisplayId` was refused, or the task landed on display 0, and the run then read a screen
 * the app was not on. The order this encodes is the fix:
 *
 *  1. **`app_options`** — the app starts the resolved LAUNCHER component with `setLaunchDisplayId(displayId)`;
 *  2. **`shell_am_start`** — the display's own shell runs `am start --display <id> -n <component>`;
 *  3. neither — the caller reports `launch_blocked_by_system`. Never a fallback to the owner's screen.
 *
 * Pure on purpose: the two ways are injected booleans, so the order, the short-circuit and the one-log-line-per-
 * attempt are asserted without a device. Each way's boolean already includes its own landing proof; a start that
 * returned but left the task on display 0 must answer false here.
 */
object LaunchWays {

    /** A launch route, in the order this task tries them. */
    enum class Way(val wire: String) {
        /** `ActivityOptions.setLaunchDisplayId` from the app, with the resolved LAUNCHER component. */
        AppOptions("app_options"),

        /** The display lease's shell: `am start --display <id> -n <component>`. */
        ShellAmStart("shell_am_start"),
    }

    data class Attempt(val way: Way, val ok: Boolean, val detail: String? = null)

    data class Outcome(val launched: Boolean, val attempts: List<Attempt>) {
        /** True when no way opened the task: the caller's specific ending is `launch_blocked_by_system`. */
        val blockedBySystem: Boolean get() = !launched

        val successfulWay: Way? get() = attempts.lastOrNull { it.ok }?.way
    }

    /**
     * Tries the two ways and returns what happened.
     *
     * [log] receives exactly one line per attempt, as `way=<wire> display=<id> result=<ok|refused>`, so the vivo
     * log can be grepped for `MiodoLaunch` and read in order. An attempt that throws is a failed attempt, not a
     * crash: the next way still gets its chance.
     */
    fun run(
        displayId: Int,
        appOptions: () -> Boolean,
        shellAmStart: () -> Boolean,
        mayTryShell: () -> Boolean = { true },
        log: (String) -> Unit,
    ): Outcome {
        val first = attempt(Way.AppOptions, displayId, appOptions, log)
        if (first.ok) return Outcome(true, listOf(first))
        if (!mayTryShell()) return Outcome(false, listOf(first))
        val second = attempt(Way.ShellAmStart, displayId, shellAmStart, log)
        return Outcome(second.ok, listOf(first, second))
    }

    private fun attempt(
        way: Way,
        displayId: Int,
        block: () -> Boolean,
        log: (String) -> Unit,
    ): Attempt {
        var detail: String? = null
        val ok = runCatching { block() }.getOrElse { e ->
            detail = e.javaClass.simpleName
            false
        }
        log(
            "way=${way.wire} display=$displayId result=${if (ok) "ok" else "refused"}" +
                (detail?.let { " detail=$it" } ?: ""),
        )
        return Attempt(way, ok, detail)
    }
}
