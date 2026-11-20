package dev.pocketagent.agent.scheduling

import dev.pocketagent.agent.Texts
import dev.pocketagent.agent.TextKey
import dev.pocketagent.trigger.ConditionNotify
import dev.pocketagent.trigger.TriggerDefinition
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * The sentence the chat says when a plan was saved.
 *
 * This is the half of W1f that the owner actually reads, so it is a pure function over the saved plan: the same
 * plan must always produce the same words, and a test can pin both languages without a context. Mika's
 * `schedule_task` returns JSON (`nextAt`, `upcoming`) and lets its conversation agent phrase the reply; this app's
 * planner is a one-shot call, so the reply has to be composed here — from the plan the store actually holds, so
 * the sentence cannot claim a time the alarm is not set for.
 */

/**
 * How the plan's time reads in the confirmation.
 *
 * [clock] is the local `HH:mm` (or the several clocks joined) the plan repeats at, [next] the upcoming time in the
 * owner's words. Both are produced here rather than by the model: a model paraphrase of "08:00 tomorrow" is how a
 * confirmation ends up disagreeing with the alarm.
 */
object ScheduleConfirmation {

    /**
     * The confirmation for [plan] as of [nowMs], in the language [texts] speaks.
     *
     * A reminder says "I will remind you" and a task says "I will do"; a condition adds its clause; the exact-alarm
     * warning is appended when the phone refused the permission, because Mika's tool contract is explicit that the
     * owner must be told plainly ("Do not claim that a future task is arranged" until it is saved, and say so when
     * it may be late).
     */
    fun text(
        plan: ScheduledPlan,
        texts: Texts,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        exactAlarms: Boolean = true,
    ): String {
        val trigger = plan.trigger
        val clock = clockText(trigger) ?: timeOfDay(trigger.nextAtMs, zone)
        val goal = trigger.reminderText ?: trigger.goal
        val next = nextText(trigger.nextAtMs, nowMs, zone, texts)
        val body = when (shape(trigger)) {
            // A one-shot's own time *is* its next run, so it names the day: "定好了，15:00" for tomorrow afternoon
            // would be a promise about today.
            Shape.Once -> texts.text(
                if (trigger.reminderText != null) TextKey.ScheduleReminderOnce else TextKey.ScheduleOnce,
                next, goal,
            )
            Shape.Interval -> texts.text(
                if (trigger.reminderText != null) TextKey.ScheduleReminderInterval else TextKey.ScheduleInterval,
                spanText(trigger.intervalMs ?: 0), goal, next,
            )
            Shape.Daily -> texts.text(
                if (trigger.reminderText != null) TextKey.ScheduleReminderDaily else TextKey.ScheduleDaily,
                clock, goal, next,
            )
            Shape.Weekly -> texts.text(
                if (trigger.reminderText != null) TextKey.ScheduleReminderWeekly else TextKey.ScheduleWeekly,
                daysText(trigger.calendarDays), clock, goal, next,
            )
        }
        val condition = trigger.conditionGoal?.takeIf { it.isNotBlank() }?.let {
            texts.text(
                if (trigger.notifyWhen == ConditionNotify.EachTimeMet) TextKey.ScheduleConditionEachTime
                else TextKey.ScheduleConditionOnChange,
            )
        }
        val late = if (exactAlarms) null else texts.text(TextKey.ScheduleAlarmLate)
        return listOfNotNull(body, condition, late).joinToString(" ")
    }

    /** Which sentence shape the plan has. The plan's own fields decide; nothing is inferred from the request. */
    enum class Shape { Once, Interval, Daily, Weekly }

    fun shape(trigger: TriggerDefinition): Shape = when {
        trigger.calendarTime != null && trigger.calendarDays.isEmpty() -> Shape.Daily
        trigger.calendarTime != null -> Shape.Weekly
        (trigger.intervalMs ?: 0) > 0 -> Shape.Interval
        else -> Shape.Once
    }

    /**
     * The plan's own clocks, `08:00` or `08:00, 20:00`. Null when it does not repeat on a clock.
     *
     * `calendarClocks()` rather than `calendarTime + calendarTimes`: with several clocks the editor stores *all* of
     * them in `calendarTimes` (and the first again in `calendarTime`), so adding the two would name `08:00` twice.
     */
    fun clockText(trigger: TriggerDefinition): String? =
        trigger.calendarClocks().filter { it.isNotBlank() }.joinToString(", ").takeIf { it.isNotEmpty() }

    /** The plan's days as `MON, WED, FRI`; the plan's own vocabulary, which the confirmation echoes back. */
    fun daysText(days: List<Int>): String = days.sorted()
        .mapNotNull { day -> runCatching { java.time.DayOfWeek.of(day).name.take(3) }.getOrNull() }
        .joinToString(", ")

    /**
     * A duration as a person says it: `30 minutes`, `2 hours`, `1 day`.
     *
     * Whole hours and whole days are named as such because "every 1440 minutes" is not a sentence anybody writes.
     */
    fun spanText(intervalMs: Long): String {
        val minutes = intervalMs / 60_000L
        return when {
            minutes % (24 * 60) == 0L && minutes > 0 -> "${minutes / (24 * 60)}d"
            minutes % 60 == 0L && minutes > 0 -> "${minutes / 60}h"
            else -> "${minutes}m"
        }
    }

    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    private fun timeOfDay(atMs: Long, zone: ZoneId): String =
        CLOCK.format(Instant.ofEpochMilli(atMs).atZone(zone))

    /**
     * When the plan next runs, in the owner's words.
     *
     * Relative for today and tomorrow ("tomorrow 08:00", "in 20 minutes"), and a date for anything further: a
     * person planning "every Monday" needs the date, not the weekday they just said.
     */
    fun nextText(
        atMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        texts: Texts,
    ): String {
        val at = Instant.ofEpochMilli(atMs).atZone(zone)
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val minutes = (atMs - nowMs) / 60_000L
        return when {
            // Under an hour: a relative phrase reads better than a clock time the owner has to do arithmetic on.
            minutes in 0..59 -> texts.text(TextKey.ScheduleInMinutes, minutes.coerceAtLeast(1))
            minutes in 60..(24 * 60 - 1) && at.toLocalDate() == now.toLocalDate() -> CLOCK.format(at)
            at.toLocalDate() == now.toLocalDate() -> CLOCK.format(at)
            // The next day: "tomorrow 08:00" rather than a date the owner has to map back.
            at.toLocalDate() == now.toLocalDate().plusDays(1) -> texts.text(TextKey.ScheduleTomorrow, CLOCK.format(at))
            minutes < 0 -> CLOCK.format(at)
            else -> "${at.monthValue}/${at.dayOfMonth} " + CLOCK.format(at)
        }
    }
}
