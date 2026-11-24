/*
 * Ported from Poki, native/ios-app/Poki/Chat/PiLoop.swift (StallWatch, stallSteps = 6, stallPairs = 4).
 * Project: poki-latest. The algorithm is Poki's; the reaction differs on purpose — Poki ends the run the first
 * time the watch fires, and the owner here asked for one change of approach before that.
 */
package dev.pocketagent.agent.display

/**
 * A run that keeps doing the same thing on the same screen is stuck.
 *
 * Our old rule counted identical screens only, which misses the two ways a model actually gets stuck: pressing
 * the same button on a page that never changes, and alternating between two calls on a page that never changes.
 * This counts all three, in Poki's shapes:
 *
 *  - the **same call on the same screen** six times in a row (Poki's `stallSteps`);
 *  - the same **screen** across four **pairs** of alternating calls — a,b,a,b,… (Poki's `stallPairs`).
 *
 * Waiting is not a stall. `wait` and `ask_user` are the loop being patient (and the owner being asked), and
 * counting them would punish the behaviour we want.
 *
 * The watch only reports; what to do about a report is [StallPolicy].
 */
class StallWatch(
    private val steps: Int = SAME_CALL_STEPS,
    private val pairs: Int = ALTERNATING_PAIRS,
) {
    private data class Step(val call: String, val screen: String)

    private val recent = ArrayDeque<Step>()

    fun reset() = recent.clear()

    /**
     * Records one turn and reports whether it completed a stall.
     *
     * [call] is the tool call with its arguments (so `tap n0-1` and `tap n0-2` are different calls), and [screen]
     * is a signature of what was on screen — never the refs, which change every observation.
     *
     * [blank] marks a screen that was a display drawing nothing (PhoneGo 5283a24, MIT). That is not a screen the
     * model failed to change, so it neither extends nor completes a stall: the history is cleared and the next
     * real call starts fresh.
     */
    fun record(call: String, screen: String, blank: Boolean = false): StallVerdict {
        // A blank frame is a display that is not drawing, not a page that would not move.
        if (blank) {
            reset()
            return StallVerdict.Continue
        }
        // Patience is not a stall, and neither is having nothing to do: a page that is loading while the loop
        // waits, or a question the owner is answering, is not a loop that cannot get anywhere.
        if (call in PATIENT_CALLS) {
            reset()
            return StallVerdict.Continue
        }
        recent.addLast(Step(call, screen))
        val pairSteps = pairs * 2
        val capacity = maxOf(steps, pairSteps)
        while (recent.size > capacity) recent.removeFirst()

        if (recent.size >= steps) {
            val tail = recent.toList().takeLast(steps)
            if (tail.all { it.call == call && it.screen == screen }) {
                return StallVerdict.Stalled(StallKind.SAME_CALL)
            }
        }
        if (recent.size >= pairSteps) {
            val tail = recent.toList().takeLast(pairSteps)
            // Same screen throughout, and every second call repeats the one two before it: a,b,a,b,…
            val sameScreen = tail.all { it.screen == screen }
            val alternates = tail.zipWithNext().all { (a, b) -> a.call != b.call } &&
                tail.drop(2).zip(tail).all { (later, earlier) -> later.call == earlier.call }
            if (sameScreen && alternates) return StallVerdict.Stalled(StallKind.ALTERNATING)
        }
        return StallVerdict.Continue
    }

    companion object {
        /** Poki: `stallSteps = 6`. */
        const val SAME_CALL_STEPS = 6

        /** Poki: `stallPairs = 4`, counted in pairs. */
        const val ALTERNATING_PAIRS = 4

        /** Calls that mean "I am being patient", which cannot be a stall. */
        private val PATIENT_CALLS = setOf("wait", "ask_user", "wait_until", "scroll_to")
    }
}

sealed interface StallVerdict {
    data object Continue : StallVerdict
    data class Stalled(val kind: StallKind) : StallVerdict
}

enum class StallKind {
    /** The same call on the same screen, over and over. */
    SAME_CALL,

    /** Two calls taking turns on a screen that never changes. */
    ALTERNATING,
}

/**
 * What the loop does with a stall verdict.
 *
 * The owner's rule (2026-11-19): tell the model to try something else **once**, and end the run if it happens
 * again. Poki ends it immediately; a model told "this is not working" fairly often finds the way out, and the
 * first sign of trouble is a bad moment to take that away.
 */
class StallPolicy {
    private var nudged = false

    /** True once a nudge has been given, which is what makes the second stall final. */
    val hasNudged: Boolean get() = nudged

    fun onStall(kind: StallKind): StallAction =
        if (!nudged) {
            nudged = true
            StallAction.NUDGE
        } else {
            StallAction.GIVE_UP
        }

    fun reset() {
        nudged = false
    }
}

enum class StallAction {
    /** Say so once, with a line that names what is repeating, and let the model choose differently. */
    NUDGE,

    /** The same thing happened again after being told: hand the run back. */
    GIVE_UP,
}
