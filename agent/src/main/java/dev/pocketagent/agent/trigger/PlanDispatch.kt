package dev.pocketagent.agent.trigger

import dev.pocketagent.trigger.TriggerDefinition

/*
 * TOOLS-1124 §3 — handing a due plan to the session, with the app it belongs to.
 *
 * A plan may name an app ([TriggerDefinition.targetPkg]). Carrying it to the run matters because a plan opens its
 * app at a time nobody is watching: "which app" has to come from the plan, not from a sentence the model reads
 * days later.
 *
 * [TriggerHost.startPlanned] is the single place that says *how* a due plan becomes a run, so the three call sites
 * in [TriggerRuntime] (a due slot, a checked slot, an action that fired) cannot disagree about what they pass.
 */
fun TriggerHost.startPlanned(
    trigger: TriggerDefinition,
    windowKey: String,
    checkGoal: String?,
): Boolean = startScheduledFor(trigger.goal, windowKey, checkGoal, trigger.targetPkg)
