package dev.pocketagent.agent.trigger

import android.content.Context
import dev.pocketagent.agent.AgentRunService

/**
 * D2: the host a cold process uses. It claims nothing by itself and has no chat UI; it hands each due window to the
 * run service and records the [ColdDispatchEntry] the session later drains, so the window's key, goal, app, and
 * check reach the run that actually executes.
 *
 * [isIdle] is true on purpose: a cold process has no task in front, and an idle-only plan whose alarm fired is
 * exactly a plan that may start now. [deliverReminder] is empty because the runtime posts reminders itself (see
 * `TriggerRuntime.deliverReminder`) — the hand-off here is only the action-run path.
 */
class ColdTriggerHost(
    context: Context,
    private val startRunner: (Context) -> Boolean = { AgentRunService.start(it) !is AgentRunService.StartResult.Rejected },
) : TriggerHost {
    private val app = context.applicationContext

    override fun isIdle(): Boolean = true

    override fun startScheduled(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?): Boolean {
        val entry = ColdDispatchEntry(
            goal = goal,
            windowKey = windowKey,
            checkGoal = checkGoal,
            targetPkg = targetPkg,
            enqueuedAtMs = System.currentTimeMillis(),
        )
        if (!ColdDispatch.append(app, entry)) return false
        val accepted = runCatching { startRunner(app) }.getOrDefault(false)
        if (!accepted) ColdDispatch.remove(app, windowKey)
        return accepted
    }

    override fun deliverReminder(text: String, windowKey: String) = Unit
}
