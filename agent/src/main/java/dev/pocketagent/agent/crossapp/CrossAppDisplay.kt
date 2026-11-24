package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.RunMode

/**
 * b13: which display a **staged** (multi-app) task runs on, by the same three-mode rule as a single-app task.
 *
 * The device run on 5560 was `open Clock then Settings…`: the hidden display could not be made (`no_transport`), and
 * the staged path failed outright with `CrossAppRequiresVirtual` — it never asked, although a single-app task in Auto
 * asks through the same degrade card. tt's rule is one rule for both kinds of task:
 *
 *  - **Auto**: hidden display first; if it cannot be made, **ask**; a yes runs the stages on the owner's screen, a no
 *    (or no answer) ends the task. A hidden display that breaks *during* the run asks the same question.
 *  - **VirtualOnly**: no hidden display means the task stops and says so. It never takes the owner's screen.
 *  - **Foreground**: the owner's screen from the start; nothing to ask.
 *
 * This object is the decision only; the asking is the session's existing `askDegrade`, so there is one card, one set
 * of sentences and one Stop semantics.
 */
object CrossAppDisplay {

    /** Where the stages run. */
    enum class Plan {
        /** A hidden display that was made successfully. */
        Virtual,

        /** The owner's screen, because the mode says so or because they agreed. */
        Main,

        /** Nothing may run: ask (Auto) or stop with the reason (VirtualOnly). */
        Ask,
        Stop,
    }

    /**
     * The plan for starting a staged task.
     *
     * [virtualMade] is false both when the display could not be created and when it was created but the task did not
     * land on it (the `no_transport` / unresolved shapes `startTaskDisplay` already distinguishes).
     */
    fun forStart(mode: RunMode, virtualMade: Boolean): Plan = when {
        virtualMade -> Plan.Virtual
        mode == RunMode.VirtualOnly -> Plan.Stop
        mode == RunMode.Foreground -> Plan.Main
        else -> Plan.Ask
    }

    /**
     * The plan when the hidden display breaks **while** stages are running.
     *
     * Same rule, so the owner is not asked a different question mid-run than at the start. [stagesDone] is not used
     * to change the answer: finished stages are never replayed either way (that is the caller's rule), and the
     * question is about where the *rest* runs.
     */
    fun forDegrade(mode: RunMode): Plan = when (mode) {
        RunMode.VirtualOnly -> Plan.Stop
        RunMode.Foreground -> Plan.Main
        RunMode.Auto -> Plan.Ask
    }

    /** The display a stage runs on, given [plan] and the display the session holds. */
    fun displayFor(plan: Plan, virtualDisplay: Int, mainDisplay: Int = 0): Int? = when (plan) {
        Plan.Virtual -> if (virtualDisplay == mainDisplay) null else virtualDisplay
        Plan.Main -> mainDisplay
        Plan.Ask, Plan.Stop -> null
    }
}
