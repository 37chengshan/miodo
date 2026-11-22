package dev.pocketagent.trigger

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the plan-management door the model tool calls.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/trigger/ScheduleAdmin.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 */

/** This device owner's plan management; the host owns persistence and re-arming the alarm. */
interface ScheduleAdmin {
    fun list(threadId: String): List<TriggerDefinition>
    fun setEnabled(threadId: String, id: String, enabled: Boolean): Boolean
    fun remove(threadId: String, id: String): Boolean
    fun reschedule(threadId: String, id: String, atMs: Long): Boolean
    fun runNow(threadId: String, id: String): Boolean

    /** Saves a complete edited plan of the same identity; the host re-checks ownership and keeps the latest ledger. */
    fun edit(threadId: String, id: String, change: (TriggerDefinition) -> TriggerDefinition): EditedSchedule? = null
}

data class EditedSchedule(val plan: TriggerDefinition, val scheduled: Scheduled)

/**
 * What happened when a plan was stored.
 *
 * [onTime] false means the system did not grant the exact alarm: the plan still runs, possibly late.
 * [userNotified] says whether this run actually told the owner about that (a notice that went out, not a promise
 * to send one). [notificationsOff] is the other permission the owner has to know about: the plan is saved and will
 * run, but a reminder nobody can see is not a reminder — the page shows [dev.pocketagent.agent.TextKey.TriggerNotificationsOff]
 * for it.
 */
data class Scheduled(
    val onTime: Boolean,
    val userNotified: Boolean = false,
    val notificationsOff: Boolean = false,
)
