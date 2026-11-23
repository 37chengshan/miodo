package dev.pocketagent.agent.display

import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.m0c.display.TaskMove

/*
 * Ported from PhoneGo, commit 6be6d1f (MIT), phoneagent/core/agent.py (`_on_the_phone` / `pull_back`).
 *
 *   Source:   https://github.com/HKUDS/PhoneGo
 *   Licence:  MIT, Copyright (c) 2024 xuyifan-0731, Copyright (c) 2025 yangqin-jiang
 *
 * What changed: PhoneGo follows the app after two *failed* pulls, counts that per package across the task, and
 * records the outcome in `spill.json`. Here the attempt budget is per run (the caller owns it), the mode is
 * pull-then-the-existing-fallback rather than following the app onto the owner's screen, and "which display holds
 * the task" is read from `cmd activity stack list` through TaskMove — PhoneGo's commit 5af9477 found that
 * `dumpsys activity activities` lists a task under every display it has ever been on, which answers "yes" for an
 * app that never left.
 */

/**
 * Pulls a task that jumped to the owner's screen back onto the run's display — at most [maxAttempts] times.
 *
 * What it deliberately does not do:
 *  - it never moves anything but this run's package: the owner's own app is the one thing a task must not touch;
 *  - it does nothing while a hand-over is in progress: the owner is looking at that task on purpose, and moving it
 *    mid-hand-over would take the screen away from them;
 *  - it never retries a move whose outcome is unknown: [TaskMove.move] reports success only from a fresh listing,
 *    and a second command could move whatever is on top of the stack by now. The next read decides again.
 *
 * The cap counts *attempts*, not failures (PhoneGo measured a page pulled six times because a successful pull was
 * undone by the app's next keystroke and the counter was reset). A pull that worked and was undone costs one too.
 * After the cap the caller keeps its existing behaviour — the run reports it cannot read the screen, or the owner is
 * asked — and no new UI is invented here.
 */
class VdEscapeGuard(
    /** The package this run drives. Anything else on the owner's screen is theirs. */
    private val pkg: String,
    /** The display the run was given; [MAIN_DISPLAY_ID] means the run is legitimately on the owner's screen. */
    private val ownDisplay: Int,
    /** `cmd activity stack list` through the lease shell, or null when there is no shell to ask. */
    private val listTasks: () -> List<TaskMove.RootTask>?,
    /** `am display move-stack <task> <display>`, verified from a fresh listing by [TaskMove.move]. */
    private val moveTask: (rootTaskId: Int, toDisplayId: Int) -> TaskMove.MoveOutcome?,
    /** True while the owner has the task on their screen for a hand-over: the one time it must not be moved. */
    private val handedOver: () -> Boolean = { false },
    private val maxAttempts: Int = MAX_ATTEMPTS,
    /** One line per attempt, in the form the owner's logs already use: `vd-escape pkg=… attempt=n outcome=…`. */
    private val log: (String) -> Unit = {},
) {

    /** Pulls attempted by this guard. One guard per run, so this is the run's count. */
    var attempts: Int = 0
        private set

    private var cappedLogged = false

    /**
     * Looks once, and pulls if this run's package has left its display for the owner's.
     *
     * Returns true when the task was moved *and* the fresh listing proved it: the caller then re-reads the screen,
     * because everything it held was read from a display the app is no longer on.
     */
    fun check(): Boolean {
        if (pkg.isBlank() || ownDisplay == MAIN_DISPLAY_ID) return false
        if (handedOver()) return false
        val roots = runCatching { listTasks() }.getOrNull() ?: return false
        // Already on our display: a task of the same app elsewhere (a second window, a background page) does not
        // mean the run lost its screen.
        if (roots.any { it.displayId == ownDisplay && it.pkg == pkg }) return false
        val escaped = roots.lastOrNull { it.displayId == MAIN_DISPLAY_ID && it.pkg == pkg } ?: return false
        if (attempts >= maxAttempts) {
            if (!cappedLogged) {
                cappedLogged = true
                log("vd-escape pkg=$pkg attempt=${attempts + 1} outcome=capped task=${escaped.id}")
            }
            return false
        }
        attempts += 1
        val outcome = runCatching { moveTask(escaped.id, ownDisplay) }.getOrNull()
        val result = when {
            outcome == null -> "no_lease_shell"
            outcome.ok -> "pulled"
            outcome.refused -> "refused"
            else -> "not_on_destination"
        }
        log("vd-escape pkg=$pkg attempt=$attempts outcome=$result task=${escaped.id}")
        return outcome?.ok == true
    }

    companion object {
        /** PhoneGo 6be6d1f: two attempts, whether or not earlier ones worked. */
        const val MAX_ATTEMPTS = 2
    }
}
