package dev.pocketagent.agent.mika.capabilities

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.SystemAction
import com.wangzan101.mika.core.uistate.SystemActionResult
import dev.pocketagent.sysintent.SystemIntent

/**
 * Lane C1: Mika's system actions, mapped to the host's one system-intent path.
 *
 * The tools (`phone_set_alarm`, `phone_set_timer`, `phone_show_alarms`, `phone_add_calendar_event`) already exist
 * upstream, but [ScreenPort.supportsSystemActions] is false on the product port and no adapter mapped Mika's
 * [SystemAction] to a host [SystemIntent]. This object is that mapping; the host supplies the actual submit and its
 * real result, and this layer refuses the results that would otherwise claim something the phone did not do:
 *
 *  - **calendar** — the old host path ended by handing the editor to the owner's main screen. A single add-event
 *    is the editor tool: a result without `showing = true` did not open that editor on the task's display, so it
 *    is a typed failure here rather than a success sentence. (The provider-direct batch tool has its own receipts;
 *    this adapter does not map it.)
 *  - **alarm list** — `phone_show_alarms` is only done when the clock's list is actually showing on this display.
 *  - **alarm/timer** — the host's `alarmReadable`/`nextAlarmAfter` are passed through untouched, so the tool's own
 *    `AlarmCheck` says "unconfirmed" when the system did not report the new alarm; this layer never turns that into
 *    a verified success.
 *
 * The actual submission stays the host's `ApprovalEngine` path: this adapter builds no request and talks to no
 * device/backend.
 */
class MikaSystemActions(
    /** The host's one system-intent submit, already gated and bound to the run's display. */
    private val dispatch: suspend (SystemIntent) -> SystemActionResult,
) {

    suspend fun run(action: SystemAction): SystemActionResult {
        val intent = when (action) {
            is SystemAction.SetAlarm -> SystemIntent.SetAlarm(
                hour = action.hour,
                minute = action.minute,
                label = action.label,
                days = action.days,
                vibrate = action.vibrate ?: false,
                targetDate = action.date,
            )
            is SystemAction.SetTimer -> SystemIntent.SetTimer(action.seconds, action.label)
            is SystemAction.AddCalendarEvent -> SystemIntent.AddEvent(
                title = action.title,
                beginMs = action.beginMs,
                endMs = action.endMs,
                allDay = action.allDay,
                location = action.location,
                description = action.description,
            )
            SystemAction.ShowAlarms -> SystemIntent.ShowAlarms
        }
        return verify(action, dispatch(intent))
    }

    private fun verify(action: SystemAction, result: SystemActionResult): SystemActionResult {
        // A host that says it failed is taken as failed, with its own code. Only successes need the lane's extra
        // proof of where the UI landed.
        if (result.result !is ActionResult.Ok) return result
        return when (action) {
            // The calendar editor must be on the task's display, not handed over to the owner's screen. The old
            // host behaviour reported "opened" while the owner had to save it on the main screen.
            is SystemAction.AddCalendarEvent -> if (result.showing) {
                result
            } else {
                failed(
                    "calendar_not_on_task_display",
                    "The calendar editor did not open on this task's display.",
                )
            }
            // The alarm list is a screen, not a silent intent: without `showing` nothing was drawn for the model.
            SystemAction.ShowAlarms -> if (result.showing) {
                result
            } else {
                failed("alarm_list_not_shown", "The clock app's alarm list did not open on this task's display.")
            }
            // Alarm/timer successes keep the host's verification fields; the tool's AlarmCheck is the reader of
            // alarmReadable/nextAlarmAfter, and this adapter never upgrades them.
            is SystemAction.SetAlarm, is SystemAction.SetTimer -> result
        }
    }

    private fun failed(code: String, hint: String): SystemActionResult =
        SystemActionResult(ActionResult.Failed(code, hint))
}

/**
 * The decorator M0 installs around the product [ScreenPort]: it keeps `supportsSystemActions = true` only because
 * [systemAction] is now really backed by [MikaSystemActions], and delegates every other method untouched.
 */
class SystemActionScreenPort(
    private val delegate: ScreenPort,
    private val actions: MikaSystemActions,
) : ScreenPort by delegate {

    override val supportsSystemActions: Boolean get() = true

    override suspend fun systemAction(action: SystemAction): SystemActionResult = actions.run(action)
}
