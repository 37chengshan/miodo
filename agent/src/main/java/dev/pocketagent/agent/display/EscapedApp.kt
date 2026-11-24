package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.TaskMove

/**
 * Watches for the one failure that makes a run useless without looking broken: the app leaving the agent's display.
 *
 * Ported from PhoneGo, commits 6be6d1f and the macro note in `phoneagent/core/agent.py:1251-1273` (MIT; see
 * third_party/phonego/LICENSE and NOTICE). Their finding, kept as the reason this exists: the app's task moved to the
 * phone's own display, the macro's landing check judged a page that was no longer on the agent's screen, and the retry
 * replayed the whole macro — including a force-stop — for another escape.
 *
 * What is ours rather than theirs:
 *
 *  - **the display is read, not guessed.** PhoneGo's `task_on` reads the task's own display id; here that is
 *    `cmd activity stack list`, whose RootTask rows carry `displayId=` directly. `dumpsys activity activities` is
 *    *not* used for this: it lists a task under every display it has ever been on (PhoneGo 5af9477), which answers
 *    "yes, it is on display 0" for an app that never left.
 *  - **the owner's own app is never touched.** Only the run's package is ever moved, and only its task that is on
 *    display 0. A second task of the same app elsewhere, or another app in front of the owner, is not this run's
 *    business.
 *  - **the cap counts attempts.** PhoneGo measured a page pulled six times because a successful pull was undone by
 *    the next keystroke; their fix and ours both count the attempt, not the failure. Two attempts, then the existing
 *    handback — no new UI, no "follow it to the phone".
 *  - **an app that was launched onto the main display by the platform is not "the owner took it".** The distinction
 *    PhoneGo records per package in `spill.json` is the same one here: a task on display 0 that this run did not hand
 *    over is an escape, whatever caused it (WelcomeActivity jumping with NEW_TASK, a deep link, the launcher).
 *
 * This class decides and reports; the session runs the move. That keeps the rule testable with a listing string and
 * leaves the one privileged command where the other task moves already are.
 */
/**
 * Where the escape lines go on a device.
 *
 * `android.util.Log` throws on the JVM, and every rule in this file is tested there; the logger is a plain function
 * so the wiring can pass the platform one and a test can pass a list.
 */
internal fun logEscape(line: String) {
    runCatching { android.util.Log.i("M0C", line) }
}

class EscapedApp(
    /** The package this run drives. */
    private val pkg: String,
    /** The display this run owns. */
    private val ownDisplay: Int,
    /** The display the owner is on. */
    private val mainDisplay: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID,
    /** True while a hand-over is in progress: the app being on the main display is then intended. */
    private val handedOver: () -> Boolean = { false },
    /** Two, like PhoneGo: a successful pull that is undone straight away still spends one. */
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val log: (String) -> Unit = {},
) {

    /** What the caller should do about this read. */
    sealed interface Verdict {
        /** The run's task is on its own display (or nothing of it is anywhere we can see): carry on. */
        data object Fine : Verdict

        /**
         * The run's task is on the owner's screen and must be brought back.
         *
         * [taskId] is the root task to move; [attempt] is 1-based and already counted.
         */
        data class PullBack(val taskId: Int, val attempt: Int) : Verdict

        /**
         * The task was moved home and verified.
         *
         * Its own verdict rather than [Fine] because the caller must not reuse the screen it read before the move:
         * that observation describes the display the app had left, and acting on it is how a tap lands on the wrong
         * page (the §1 review's severe finding). The caller re-reads and judges again.
         */
        data class Moved(val taskId: Int) : Verdict

        /**
         * The task escaped and the attempt budget is spent.
         *
         * The caller hands the run back with the cause, rather than following the app onto the owner's screen.
         */
        data object GaveUp : Verdict
    }

    /** Attempts made so far, whether or not the move landed. One instance per run. */
    var attempts: Int = 0
        private set

    private var cappedLogged = false

    /**
     * Judges one task listing.
     *
     * [listing] is whatever the shell printed; a listing that cannot be read is [Verdict.Fine] — a shell that dropped
     * one command is not evidence about the app, and the next read will answer.
     */
    fun judge(listing: String): Verdict = judge(TaskMove.rootTasks(listing))

    fun judge(roots: List<TaskMove.RootTask>): Verdict {
        if (pkg.isBlank() || ownDisplay == mainDisplay) return Verdict.Fine
        if (handedOver()) return Verdict.Fine
        // Already home: a task of the same app elsewhere (a second window, a background page) is not a loss.
        if (roots.any { it.displayId == ownDisplay && it.pkg == pkg }) return Verdict.Fine
        val escaped = roots.lastOrNull { it.displayId == mainDisplay && it.pkg == pkg } ?: return Verdict.Fine
        if (attempts >= maxAttempts) {
            if (!cappedLogged) {
                cappedLogged = true
                log("vd-escape pkg=$pkg attempt=${attempts + 1} outcome=capped task=${escaped.id}")
            }
            return Verdict.GaveUp
        }
        attempts += 1
        log("vd-escape pkg=$pkg attempt=$attempts outcome=pull task=${escaped.id}")
        return Verdict.PullBack(escaped.id, attempts)
    }

    /**
     * Records how a pull ended. A refused move is still an attempt (it was made), and a move that landed is
     * recorded as such so the log and the per-package history can tell the two apart.
     */
    fun moved(taskId: Int, outcome: TaskMove.MoveOutcome) {
        log("vd-escape pkg=$pkg attempt=$attempts outcome=$outcome task=$taskId")
    }

    /** A pull attempt that never reached the shell (no lease shell any more). */
    fun couldNotMove(taskId: Int, why: String) {
        log("vd-escape pkg=$pkg attempt=$attempts outcome=$why task=$taskId")
    }

    companion object {
        /** PhoneGo 6be6d1f: two attempts, whether or not earlier ones worked. */
        const val MAX_ATTEMPTS = 2
    }
}
