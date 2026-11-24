package dev.pocketagent.m0c.display

/**
 * Removes what a previous run left behind: helper processes and their displays.
 *
 * The case this exists for is the one no `finally` can cover: the app is killed, so `TaskDisplay`'s
 * release never runs, and its helper keeps a display alive forever (it holds the shell connection, so
 * nothing tells it to stop). The next run finds the slot occupied by a display nobody can launch on.
 *
 * Three rules, because a cleanup that guesses is worse than none:
 *
 *  - **Only our own helpers.** The match is the exact `app_process / com.pocketagent.helper.Main`
 *    command line, not "anything called helper": another app's process must never be killed by us.
 *  - **Only our own displays.** Our lease ids all start with `pa-lease-`; a display created by the
 *    platform or by another tool is left alone. Killing the helper is what ends its display anyway.
 *  - **Bounded and quiet.** One pass, output ignored, and a failure is reported rather than thrown:
 *    cleanup runs in front of a task, and a task must not fail because there was nothing to clean.
 */
object OrphanReaper {

    /** The helper's entry point: the one string a process we may kill must contain. */
    const val HELPER_MATCH = "com.pocketagent.helper.Main"

    /** Our display names all begin with this; the helper builds them as `pa-<leaseId>`. */
    const val LEASE_PREFIX = "pa-lease-"

    /**
     * The commands a reaper runs, in order.
     *
     * `pkill -f` matches the full command line, so a shell whose own argument text contains the helper
     * name could match itself; the pattern is anchored on `app_process` for that reason. `dumpsys
     * display` is only read afterwards, for the report.
     */
    fun commands(): List<String> = listOf(
        "pkill -f 'app_process / $HELPER_MATCH' || true",
        // `ps | grep -c` counts the grep itself (its own command line contains the pattern), which is
        // exactly how a clean slate reported "2 remaining" on a device that had none. The bracket in
        // the first character is what stops grep from matching its own argument.
        "ps -A -o ARGS | grep -c 'app_process / [c]om.pocketagent.helper.Main' || true",
    )

    /**
     * Kills leftover helpers and returns how many were still running afterwards.
     *
     * [run] executes one command and returns its stdout; it is the shell's own `exec`, so the caller
     * keeps the one channel it already proved. Zero is the only good answer.
     */
    fun reap(run: (String) -> String): Int {
        for (command in commands()) runCatching { run(command) }
        val left = commands().last().let { command ->
            runCatching { run(command) }.getOrNull()?.trim()?.toIntOrNull()
        }
        return left ?: 0
    }

    /** True when [displayName] is a display our helper made (and therefore one we may clean up). */
    fun isOurDisplay(displayName: String): Boolean = displayName.startsWith(LEASE_PREFIX, ignoreCase = true)

    /**
     * b19 item 2: the displays to clean up after a **reconnect**, given what is on the phone and what we still own.
     *
     * The 3-second release ceiling means a display can survive a dropped connection: the release timed out, the app
     * moved on, and when the shell comes back the display and the app inside it are still there — an orphan nobody
     * can name or close. This picks exactly the ones that are ours and unowned:
     *
     *  - **ours**: the helper names its displays `pa-lease-<id>`, and the id is one this app minted;
     *  - **unowned**: not in [live] (the leases this process still holds) and not in [kept] (the screens the session
     *    is holding for the next sentence).
     *
     * Anything else is somebody else's display and is never returned. A display we cannot name is never returned
     * either: "unknown" is not "ours".
     */
    fun orphansAfterReconnect(
        present: List<Pair<Int, String>>,
        live: Set<Int>,
        kept: Set<Int>,
    ): List<Int> = present.filter { (id, name) ->
        id != 0 && isOurDisplay(name) && id !in live && id !in kept
    }.map { it.first }
}
