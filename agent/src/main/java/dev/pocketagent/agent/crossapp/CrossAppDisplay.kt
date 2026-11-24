package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.MAIN_DISPLAY_ID

/**
 * b13/b13b: where a **staged** (multi-app) task runs, derived from what the display layer already decided.
 *
 * The first version of this object re-made the decision (`forStart`/`Ask`), and that was the bug the coordinator
 * found in H1: `startTaskDisplay` has already asked the owner in Auto and returns `fellBackToMain = true` when they
 * said yes. A second rule answered "ask again" → `displayFor` null → the task was refused *after* the owner agreed.
 *
 * So there is exactly **one** decision, made by `startTaskDisplay`/`askDegrade`, and this object only *reads* its
 * result. If `run` is true the answer is already in: a lease on another display means the hidden screen, anything
 * else means the owner's screen.
 */
object CrossAppDisplay {

    /** Where the stages run, read off the display layer's own answer. */
    enum class Where {
        /** A hidden display was created (and the task landed on it). */
        Virtual,

        /** The owner's screen: Foreground by request, or an Auto fallback they agreed to. */
        Main,

        /**
         * b17 item 4: the hidden display is gone under the run.
         *
         * This is the shape the old rule got wrong: `hasLease` true with the task on MAIN means the lease no longer
         * resolves to a display — a lease that *was* made and then lost — not "the owner approved their screen". It
         * used to fall through to [Main], which put a VirtualOnly task and an unanswered Auto task on the owner's
         * screen without asking. It is a loss, and follows the same path as b16's DISPLAY_LOST.
         */
        Lost,
    }

    /**
     * The display for a staged run, from the screen the session already has.
     *
     * Deliberately not a decision procedure: [run] false means nothing may run (the caller returns), and a lease is
     * the only evidence of a hidden display. `displayId` is read from the device because a lease that did not resolve
     * is not a hidden screen — `TaskScreen.fellBackToMain` and a null lease both mean MAIN.
     */
    fun whereOf(
        run: Boolean,
        hasLease: Boolean,
        virtualDisplayId: Int,
        mainDisplayId: Int = MAIN_DISPLAY_ID,
        /** True only when the owner was asked and agreed (Auto's fallback), or the mode is Foreground. */
        ownerAgreed: Boolean = false,
        foregroundMode: Boolean = false,
    ): Where? = when {
        !run -> null
        hasLease && virtualDisplayId != mainDisplayId -> Where.Virtual
        // A lease that no longer resolves: the hidden screen is gone, not the owner's screen by consent.
        hasLease -> Where.Lost
        // No lease at all: MAIN only when a mode or an answer says so.
        foregroundMode || ownerAgreed -> Where.Main
        else -> Where.Lost
    }

    /** The display a stage runs on. Null when nothing may run. */
    fun displayFor(where: Where?, virtualDisplayId: Int, mainDisplayId: Int = MAIN_DISPLAY_ID): Int? =
        when (where) {
            Where.Virtual -> virtualDisplayId.takeIf { it != mainDisplayId }
            Where.Main -> mainDisplayId
            // Nothing may run on a display that is gone; the caller ends with DISPLAY_LOST.
            Where.Lost, null -> null
        }

    /**
     * Why the hidden display stopped a stage before it did anything, or null when it did not.
     *
     * Only these two are a question about the owner's screen: the display is gone, or the stage's app came up on the
     * owner's screen instead. [frontOnMain] being *some* app means nothing: there is always one.
     */
    fun lossCause(leaseGone: Boolean, stagePkg: String?, frontOnMain: String?): dev.pocketagent.agent.DegradeCause? = when {
        leaseGone -> dev.pocketagent.agent.DegradeCause.DISCONNECTED
        stagePkg != null && frontOnMain == stagePkg -> dev.pocketagent.agent.DegradeCause.ESCAPED_TO_MAIN
        else -> null
    }
}
