package dev.pocketagent.agent.display

/**
 * How many mechanical refusals one run may absorb (TOOLS-1124 c11 requirement 2).
 *
 * Two bounds, both needed:
 *  - **three on one screen**, because that is the measured shape: the same dead scroll on the same page, three times,
 *    means the model is repeating itself and the screen is not going to offer anything new;
 *  - **six in one run**, because a run that walks through new screens would otherwise reset the first counter forever
 *    and spend the whole turn budget on refusals instead of on the task.
 *
 * Not thread-safe on purpose: a run's loop is one thread, and a refusal happens between two of its turns — the same
 * reasoning as [ScreenWatch].
 */
class MechanicalBudget {

    /** What the budget says about the refusal just recorded. */
    sealed interface Verdict {
        /** Room left: the loop re-reads and continues. */
        data object Continue : Verdict

        /** Enough: the run hands back, naming the reason that exhausted the budget. */
        data class Stuck(val reason: String) : Verdict
    }

    private var runCount = 0
    private var streakScreen: String? = null
    private var streakCount = 0

    /**
     * Records one mechanical refusal and answers whether the loop may go on.
     *
     * [screen] is the loop's own signature of what it was looking at (foreground window and visible labels, never the
     * refs — those are minted per read, so comparing them would make every read a new screen and the counter useless).
     * [runName] is not used for counting; it exists so a caller that reuses one budget across runs cannot do so by
     * accident without noticing.
     */
    fun record(reason: String, screen: String, runName: String, turn: Int): Verdict {
        runCount++
        if (screen == streakScreen) {
            streakCount++
        } else {
            streakScreen = screen
            streakCount = 1
        }
        if (streakCount >= PER_SCREEN || runCount >= PER_RUN) return Verdict.Stuck(reason)
        return Verdict.Continue
    }

    /** A turn that acted on this screen: the streak of refusals is broken, the run total is not. */
    fun recordSuccess(screen: String) {
        if (screen == streakScreen) streakCount = 0
    }

    /** How many mechanical refusals this run has absorbed, for a log line or a test. */
    fun runTotal(): Int = runCount

    companion object {
        /** Same reason, same screen, this many times: the loop stops. The requirement's number. */
        const val PER_SCREEN = 3

        /** This many in one run, whatever the screens: the loop stops. The requirement's number. */
        const val PER_RUN = 6
    }
}
