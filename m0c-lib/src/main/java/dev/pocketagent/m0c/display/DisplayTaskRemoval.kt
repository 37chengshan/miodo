package dev.pocketagent.m0c.display

/**
 * Takes a virtual display's tasks away *before* the display goes, so the platform never moves them.
 *
 * The bug this exists for: when a virtual display is released, `ActivityTaskManager` migrates the
 * tasks still on it to display 0 — the owner's screen. A finished Settings task then appeared on top of
 * whatever the person was reading, which is the one thing a hidden task must never do.
 *
 * The helper asks the platform not to do that at all
 * (`VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL`), and that is the primary defence because it also
 * works when nothing of ours is left to run a command — a killed app, a broken heartbeat. This class is
 * the second defence, for builds that ignore the flag: remove the tasks while the display still exists,
 * through the shell that was already proved, and only then release.
 *
 * Kept pure so the parsing can be tested: the device's `cmd activity stack list` output is the input,
 * and a wrong parse here would either remove the wrong task or silently remove none.
 */
object DisplayTaskRemoval {

    /**
     * Every root task that is currently on [displayId], from `cmd activity stack list` output.
     *
     * Only root tasks can be removed; a child `taskId=` line repeats the parent's id and is skipped so
     * the same id is never removed twice. Anything unparseable is ignored rather than guessed: a
     * display id read wrong would remove somebody else's task.
     */
    fun rootTasksOn(displayId: Int, listing: String): List<Int> {
        if (displayId < 0) return emptyList()
        val ids = LinkedHashSet<Int>()
        for (line in listing.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("RootTask id=")) continue
            val id = trimmed.removePrefix("RootTask id=").takeWhile { it.isDigit() }.toIntOrNull() ?: continue
            val onDisplay = Regex("""\bdisplayId=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (onDisplay == displayId) ids += id
        }
        return ids.toList()
    }

    /** The one shell command that lists root tasks; `cmd activity stack list` is the stable spelling. */
    fun listCommand(): String = "cmd activity stack list"

    /** The one shell command that removes a root task. */
    fun removeCommand(rootTaskId: Int): String = "cmd activity stack remove $rootTaskId"

    /**
     * Removes every task on [displayId] and returns what it did, for the log.
     *
     * [run] executes one command and returns its stdout. A failure is reported, never thrown: this runs
     * inside a release that must complete, and a display that cannot be cleaned is still a display that
     * must be given back.
     */
    fun removeAllOn(displayId: Int, run: (String) -> String): Result {
        // Display 0 is the owner's own screen. "Clean up after a task" must never be able to mean
        // "remove whatever the person is looking at", so the guard lives in the acting function, not
        // in the parser (which is also used by tests to read a real listing).
        if (displayId <= 0) return Result(displayId, removed = emptyList(), error = "refused_main_display")
        val listing = runCatching { run(listCommand()) }.getOrNull()
            ?: return Result(displayId, removed = emptyList(), error = "list_failed")
        val tasks = rootTasksOn(displayId, listing)
        if (tasks.isEmpty()) return Result(displayId, removed = emptyList(), error = null)
        val removed = mutableListOf<Int>()
        for (id in tasks) {
            val output = runCatching { run(removeCommand(id)) }.getOrNull() ?: continue
            // The shell answers "Error: ..." (and still exits 0) when a task vanished between the list
            // and the removal; only a removal without that text counts.
            if (!output.contains("Error", ignoreCase = true)) removed += id
        }
        return Result(displayId, removed, error = null)
    }

    /** What a cleanup did: the display it looked at, the tasks it removed, and any failure. */
    data class Result(val displayId: Int, val removed: List<Int>, val error: String?) {
        val ok: Boolean get() = error == null
        override fun toString(): String =
            "display=$displayId removed=${removed.size}${removed.takeIf { it.isNotEmpty() }?.let { " tasks=$it" }.orEmpty()}" +
                (error?.let { " error=$it" }.orEmpty())
    }
}
