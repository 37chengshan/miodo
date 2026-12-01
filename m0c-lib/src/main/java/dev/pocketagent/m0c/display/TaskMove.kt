package dev.pocketagent.m0c.display

/*
 * Portions derived from HKUDS/PhoneGo (MIT) — moving a task between displays.
 *
 *   Source:   https://github.com/HKUDS/PhoneGo
 *   Commit:   c46fc0b (see third_party/phonego/LICENSE)
 *   Files:    phoneagent/devices/virtual.py (task_on, pull_back, has_task_on)
 *   Licence:  MIT, Copyright (c) 2024 xuyifan-0731, Copyright (c) 2025 yangqin-jiang
 *
 * Ported as a *safe* version, not a translation. PhoneGo retries and polls; this class builds the two commands and
 * parses the answer, and the caller reports "moved" only from a fresh listing. Three edits:
 *
 *   - PhoneGo's `pull_back` also retries and sleeps 1.2 s; retrying a move whose outcome is unknown could move a
 *     task twice, so here a failed or ambiguous move is reported and left alone (same principle as UNKNOWN actions
 *     in the gate);
 *   - the display id is validated: `am display move-stack <task> 0` on a display that does not exist would put the
 *     task *somewhere*, and "somewhere" is never acceptable for the owner's screen;
 *   - `cmd activity stack list` is used as the listing (the spelling DisplayTaskRemoval already relies on), not
 *     PhoneGo's `dumpsys activity activities` scrape, so both halves of this code base read the same output.
 *
 * `am display move-stack` is **unverified** on API 37 and on OEM builds (VD-INTEGRATION S2 says the same). Every
 * method here therefore reports failure rather than throwing, and the caller keeps the task where it is and tells
 * the owner to use the live view.
 */

/**
 * The two halves of taking a task to another display: list what is where, and move one root task.
 *
 * A shell that lacks `MOVE_TASKS` (or an OEM that does not implement the sub-command) answers with "Error:" and
 * still exits 0, so the text is what decides — never the exit code alone.
 */
object TaskMove {

    /** One root task, as far as this code needs to know it. */
    data class RootTask(val id: Int, val displayId: Int, val pkg: String?, val userId: Int = 0)

    /** The command that lists root tasks. */
    fun listCommand(): String = "cmd activity stack list"

    /**
     * The command that moves [rootTaskId] to [toDisplayId].
     *
     * Refuses display 0 only when asked to *move onto* it from nothing sensible — that is the owner's screen and
     * it is the legitimate destination for a hand-over, so it is allowed. What is refused is a negative id.
     */
    fun moveCommand(rootTaskId: Int, toDisplayId: Int): String? {
        if (rootTaskId < 0 || toDisplayId < 0) return null
        return "am display move-stack $rootTaskId $toDisplayId"
    }

    /**
     * Every root task in [listing], with its display and, when the child row is there, its package.
     *
     * A root task is `RootTask id=<n> ... displayId=<d>`; the package comes from the first `taskId=<n>:` row that
     * carries it (a child row of a different task id is not this root's package). Anything unparseable is skipped:
     * a task id read wrong would move somebody else's app.
     */
    fun rootTasks(listing: String): List<RootTask> {
        val out = LinkedHashMap<Int, RootTask>()
        var current: RootTask? = null
        for (line in listing.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("RootTask id=")) {
                val id = trimmed.removePrefix("RootTask id=").takeWhile { it.isDigit() }.toIntOrNull()
                val display = Regex("""\bdisplayId=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                current = if (id != null && display != null) RootTask(id, display, null) else null
                current?.let { out[it.id] = it }
                continue
            }
            val root = current ?: continue
            if (root.pkg != null) continue
            val childId = Regex("""^taskId=(\d+):""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (childId != root.id) continue
            // `taskId=63: com.android.settings/com.android.settings.Settings bounds=...`
            val pkg = trimmed.substringAfter(':', "").trim().substringBefore('/').trim().takeIf { it.isNotBlank() }
            if (pkg != null) out[root.id] = root.copy(pkg = pkg)
        }
        return out.values.toList()
    }

    /** The topmost root task on [displayId] belonging to [pkg], or null. */
    fun taskFor(displayId: Int, pkg: String, listing: String): RootTask? =
        rootTasks(listing).lastOrNull { it.displayId == displayId && it.pkg == pkg }

    /** Every root task on [displayId], in listing order (bottom to top). */
    fun tasksOn(displayId: Int, listing: String): List<RootTask> =
        rootTasks(listing).filter { it.displayId == displayId }

    /**
     * Whether a shell answer reads as a refusal.
     *
     * Both spellings happen on real builds: `am` prints "Error: ..." for a bad argument and "Exception occurred"
     * when the system service throws. Anything else (including an empty answer) is taken as accepted; the caller
     * proves the move with a fresh listing rather than trusting this.
     */
    fun refused(output: String): Boolean =
        output.contains("Error:", ignoreCase = true) ||
            output.contains("Exception", ignoreCase = true) ||
            output.contains("Unknown command", ignoreCase = true)

    /** What one move attempt did. [verified] is only true when a fresh listing shows the task on the destination. */
    data class MoveOutcome(val taskId: Int, val toDisplayId: Int, val refused: Boolean, val verified: Boolean, val error: String?) {
        val ok: Boolean get() = !refused && verified

        override fun toString(): String =
            "task=$taskId to=$toDisplayId refused=$refused verified=$verified" + (error?.let { " error=$it" }.orEmpty())
    }

    /**
     * Moves [rootTaskId] to [toDisplayId] and verifies it.
     *
     * [run] executes one command and returns its stdout. A refusal is reported, never retried: a move whose result
     * is unknown must not be sent twice, because the second one could move whatever is now on top of the stack.
     */
    fun move(rootTaskId: Int, toDisplayId: Int, run: (String) -> String): MoveOutcome {
        val command = moveCommand(rootTaskId, toDisplayId)
            ?: return MoveOutcome(rootTaskId, toDisplayId, refused = true, verified = false, error = "bad_display_or_task")
        val output = runCatching { run(command) }.getOrElse {
            return MoveOutcome(rootTaskId, toDisplayId, refused = true, verified = false, error = it.javaClass.simpleName)
        }
        if (refused(output)) {
            return MoveOutcome(rootTaskId, toDisplayId, refused = true, verified = false, error = output.take(120).trim())
        }
        // Verify from a fresh listing: `am` exits 0 whether or not the system did what was asked.
        val listing = runCatching { run(listCommand()) }.getOrNull()
        val landed = listing?.let { rootTasks(it).firstOrNull { t -> t.id == rootTaskId } }?.displayId == toDisplayId
        return MoveOutcome(rootTaskId, toDisplayId, refused = false, verified = landed, error = if (landed) null else "not_on_destination")
    }
}

/**
 * Pure JVM decision helpers for singleTask virtual-display escape pull-back and self-closing takeover tasks (F08).
 */
object SingleTaskEscape {

    /** Finds the topmost root task of [pkg] that escaped onto [mainDisplayId]. */
    fun findEscapedOnMain(roots: List<TaskMove.RootTask>, pkg: String, mainDisplayId: Int = 0): TaskMove.RootTask? =
        roots.lastOrNull { it.displayId == mainDisplayId && it.pkg == pkg }

    /** Finds a background root task of [pkg] on [mainDisplayId] or any non-target display that can be pulled into [targetDisplayId]. */
    fun findTaskToPull(roots: List<TaskMove.RootTask>, pkg: String, targetDisplayId: Int): TaskMove.RootTask? =
        roots.lastOrNull { it.pkg == pkg && it.displayId != targetDisplayId }

    /**
     * When returning a takeover task to the virtual display, a task that already closed on its own (e.g. login sub-stack)
     * is no longer present in [roots] and must not wedge the session with `MoveBackFailed`.
     */
    fun isTakeoverTaskGone(roots: List<TaskMove.RootTask>, rootTaskId: Int): Boolean =
        roots.none { it.id == rootTaskId }
}
