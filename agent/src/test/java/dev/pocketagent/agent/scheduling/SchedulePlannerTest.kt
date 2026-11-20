package dev.pocketagent.agent.scheduling

import dev.pocketagent.trigger.ConditionNotify
import dev.pocketagent.trigger.PlanValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * W1f: a sentence about *when* becomes a plan the alarm is actually set for.
 *
 * The cases are the four shapes the task names ("每天早上8点", "明天下午3点", "每周一三五", "如果XX降价了") plus the one
 * that matters most for trust: a request with **no** time must ask, not guess. Every assertion here is about the
 * saved `TriggerDefinition`, because that — not the model's reply — is what the alarm will run.
 */
class SchedulePlannerTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 2026-11-20 10:30 Shanghai: a Friday morning, so "tomorrow" and "next Monday" are both unambiguous. */
    private val now: Long = ZonedDateTime.of(2026, 11, 20, 10, 30, 0, 0, zone).toInstant().toEpochMilli()

    private fun plan(
        request: ScheduleRequest,
        at: Long = now,
        threadId: String = "main",
    ) = SchedulePlanner.plan(request, at, zone, threadId, id = "plan-1")

    private fun request(
        goal: String = "check the weather",
        at: String? = null,
        repeatAt: String? = null,
        repeatTimes: List<String> = emptyList(),
        weekdays: List<String> = emptyList(),
        intervalMinutes: Long? = null,
        condition: String? = null,
        notifyWhen: ConditionNotify = ConditionNotify.BecomesMet,
        reminder: String? = null,
        whenIdle: Boolean = false,
    ) = ScheduleRequest(
        goal = goal,
        timing = ScheduleTiming(
            at = at, repeatAt = repeatAt, repeatTimes = repeatTimes, zone = "Asia/Shanghai",
            weekdays = weekdays, intervalMinutes = intervalMinutes,
        ),
        condition = condition, notifyWhen = notifyWhen, reminder = reminder, whenIdle = whenIdle,
    )

    // --- the four shapes --------------------------------------------------------------------------------

    @Test
    fun everyDayAtEightBecomesADailyCalendarPlanAtEightLocal() {
        // "每天早上8点". A calendar clock, not a computed `at`: that is what survives a daylight-saving change.
        val result = plan(request(repeatAt = "08:00"))
        val plan = result.getOrThrow()

        assertEquals(ScheduleConfirmation.Shape.Daily, shapeOf(plan.trigger))
        assertEquals("08:00", plan.trigger.calendarTime)
        assertEquals("Asia/Shanghai", plan.trigger.calendarZone)
        assertTrue("days left empty means every day", plan.trigger.calendarDays.isEmpty())
        assertEquals("the first run is tomorrow 08:00", "2026-11-21T08:00", local(plan.trigger.nextAtMs))
        assertFalse(plan.oneShot)
    }

    @Test
    fun tomorrowAtThreeIsAOneShotAtThatInstant() {
        val result = plan(request(at = ZonedDateTime.of(2026, 11, 21, 15, 0, 0, 0, zone).toInstant().toString()))
        val plan = result.getOrThrow()

        assertEquals(ScheduleConfirmation.Shape.Once, shapeOf(plan.trigger))
        assertNull(plan.trigger.calendarTime)
        assertNull(plan.trigger.intervalMs)
        assertEquals("2026-11-21T15:00", local(plan.trigger.nextAtMs))
        assertTrue(plan.oneShot)
    }

    @Test
    fun monWedFriAtEightIsAWeeklyPlanOnThoseThreeDays() {
        // "每周一三五". The days are the editor's DayOfWeek values; the weekly shape needs them non-empty.
        val result = plan(request(repeatAt = "08:00", weekdays = listOf("MON", "WED", "FRI")))
        val plan = result.getOrThrow()

        assertEquals(ScheduleConfirmation.Shape.Weekly, shapeOf(plan.trigger))
        assertEquals(listOf(1, 3, 5), plan.trigger.calendarDays)
        assertEquals("08:00", plan.trigger.calendarTime)
        // now is Friday 10:30, so the next 08:00 on a listed day is Monday the 23rd.
        assertEquals("2026-11-23T08:00", local(plan.trigger.nextAtMs))
    }

    @Test
    fun severalClocksInOnePlanAreKept() {
        // "早上八点和晚上八点": one plan with two clocks, not two plans to keep in step.
        val result = plan(request(repeatTimes = listOf("20:00", "8:00")))
        val plan = result.getOrThrow()

        // The editor keeps the first clock in `calendarTime` and, with several, the whole sorted list in
        // `calendarTimes`; `calendarClocks()` is the one accessor that answers "all of them" without duplicating.
        assertEquals("08:00", plan.trigger.calendarTime)
        assertEquals(listOf("08:00", "20:00"), plan.trigger.calendarTimes)
        assertEquals(listOf("08:00", "20:00"), plan.trigger.calendarClocks())
    }

    @Test
    fun aConditionIsCarriedWithItsNotifyMode() {
        // "如果降价了告诉我": a condition that fires only on the transition, which is what a price watch means.
        val plan = plan(request(condition = "price below 500", repeatTimes = listOf("09:00"))).getOrThrow()
        assertEquals("price below 500", plan.trigger.conditionGoal)
        assertEquals(ConditionNotify.BecomesMet, plan.trigger.notifyWhen)

        // "每天早上告诉我会不会下雨" is the other mode: every check that finds it true should run.
        val eachTime = plan(
            request(condition = "will it rain today", repeatAt = "08:00", notifyWhen = ConditionNotify.EachTimeMet),
        ).getOrThrow()
        assertEquals(ConditionNotify.EachTimeMet, eachTime.trigger.notifyWhen)
    }

    @Test
    fun aFixedReminderRunsNoModel() {
        // "提醒我买牛奶": the text is what the owner sees, and its presence is what makes it a reminder.
        val plan = plan(request(goal = "buy milk", reminder = "买牛奶", repeatAt = "09:00")).getOrThrow()
        // The editor has one field for both: the text the owner reads is the content, and `reminderText` being set
        // is what makes the due time deliver text instead of starting a task.
        assertEquals("买牛奶", plan.trigger.reminderText)
        assertEquals("买牛奶", plan.trigger.goal)
    }

    // --- the rule that matters most ---------------------------------------------------------------------

    @Test
    fun aRequestWithNoTimeAsksInsteadOfGuessing() {
        // "提醒我买牛奶" with no time at all. Guessing 09:00 tomorrow is the cheerful invention this refuses.
        val failure = plan(request(reminder = "买牛奶")).exceptionOrNull()
        assertTrue(failure is ScheduleAbort)
        assertEquals(ScheduleProblem.NoTime, (failure as ScheduleAbort).problem)
    }

    @Test
    fun aTimeInThePastIsRefusedRatherThanShiftingItselfForward() {
        // A model that computed yesterday means it misread the sentence; silently moving the plan to tomorrow would
        // hide that and run at a time the owner never asked for.
        val failure = plan(request(at = "2026-11-19T09:00:00+08:00")).exceptionOrNull()
        assertEquals(ScheduleProblem.InThePast, (failure as ScheduleAbort).problem)
    }

    @Test
    fun anUnreadableTimeIsReportedWithTheTextThatCouldNotBeRead() {
        val failure = plan(request(at = "tomorrow afternoonish")).exceptionOrNull()
        assertTrue(failure is ScheduleAbort)
        assertEquals(ScheduleProblem.Unreadable("tomorrow afternoonish"), (failure as ScheduleAbort).problem)
    }

    @Test
    fun anUnreadableWeekdayIsReportedRatherThanDropped() {
        // Dropping it would widen a "Mondays only" plan to every day, which is a different promise.
        val failure = plan(request(repeatAt = "08:00", weekdays = listOf("MON", "FUNDAY"))).exceptionOrNull()
        assertTrue(failure is ScheduleAbort)
        assertTrue((failure as ScheduleAbort).problem is ScheduleProblem.Unreadable)
    }

    @Test
    fun anEmptyGoalWithNoReminderIsNotAPlan() {
        // Nothing to do at the due time: the parser refuses this earlier, and the planner refuses it too rather
        // than store an empty plan.
        val failure = plan(request(goal = "  ", repeatAt = "08:00")).exceptionOrNull()
        assertTrue(failure is ScheduleAbort)
        assertEquals(ScheduleProblem.Invalid(PlanValidation.MissingContent), (failure as ScheduleAbort).problem)
    }

    // --- the calendar floor -----------------------------------------------------------------------------

    @Test
    fun aStartTimeWithDailyClocksDoesNotFireBeforeIt() {
        // "明天早上八点开始，每天八点": the first run is tomorrow, not in ten minutes. This is Mika's `floor`.
        val start = ZonedDateTime.of(2026, 11, 21, 8, 0, 0, 0, zone).toInstant().toString()
        val plan = plan(request(at = start, repeatAt = "08:00")).getOrThrow()
        assertEquals("2026-11-21T08:00", local(plan.trigger.nextAtMs))
        assertEquals("08:00", plan.trigger.calendarTime)
    }

    @Test
    fun anIntervalPlanRepeatsFromItsStart() {
        val plan = plan(
            request(at = "2026-11-20T11:00:00+08:00", intervalMinutes = 30),
        ).getOrThrow()
        assertEquals(30 * 60_000L, plan.trigger.intervalMs)
        assertEquals("2026-11-20T11:00", local(plan.trigger.nextAtMs))
        assertEquals(ScheduleConfirmation.Shape.Interval, shapeOf(plan.trigger))
    }

    // --- the preview the confirmation reads -------------------------------------------------------------

    @Test
    fun thePreviewIsThreeFutureRunsInThePlansOwnZone() {
        val plan = plan(request(repeatAt = "08:00")).getOrThrow()
        assertEquals(3, plan.upcoming.size)
        assertEquals("2026-11-21T08:00", local(plan.upcoming[0]))
        assertEquals("2026-11-22T08:00", local(plan.upcoming[1]))
        assertEquals("2026-11-23T08:00", local(plan.upcoming[2]))
        assertTrue("every preview time is in the future", plan.upcoming.all { it > now })
    }

    @Test
    fun thePlansIdAndThreadAreTheOnesTheCallerGave() {
        // The page keys on thread, the ledger keys on id: a plan made from chat must be invisible to another
        // conversation and unique across restarts.
        val plan = SchedulePlanner.plan(request(repeatAt = "08:00"), now, zone, threadId = "chat-7", id = "abc")
            .getOrThrow()
        assertEquals("abc", plan.trigger.id)
        assertEquals("chat-7", plan.trigger.threadId)
    }

    @Test
    fun twoCallsNeverShareAnId() {
        val a = SchedulePlanner.newId()
        val b = SchedulePlanner.newId()
        assertNotNull(a)
        assertTrue(a != b)
    }

    // --- helpers -----------------------------------------------------------------------------------------

    private fun shapeOf(trigger: dev.pocketagent.trigger.TriggerDefinition) = ScheduleConfirmation.shape(trigger)

    /** A zoned instant rendered without seconds, so the expected strings read like the owner's clock. */
    private fun local(atMs: Long): String =
        Instant.ofEpochMilli(atMs).atZone(zone).let { "${it.toLocalDate()}T${it.toLocalTime().toString().take(5)}" }
}
