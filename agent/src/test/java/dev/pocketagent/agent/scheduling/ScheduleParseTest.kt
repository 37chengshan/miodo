package dev.pocketagent.agent.scheduling

import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.PlannerJson
import dev.pocketagent.agent.PlannerUnavailable
import dev.pocketagent.llm.StopReason
import dev.pocketagent.trigger.ConditionNotify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * W1f: the `schedule` object in the planner's reply.
 *
 * Three things can go wrong when a model is asked for an optional nested object, and this file pins all three:
 * it can **omit** the key (an ordinary task, must keep working), it can send **nothing useful** (`{}`, `null` — also
 * an ordinary task), and it can send **something broken** (a schedule with no goal, a name instead of an object).
 * Only the third is a failure, because silently treating it as "run now" does exactly the opposite of what the
 * owner asked.
 */
class ScheduleParseTest {

    private fun plan(json: String) = PlannerJson.parse(json, StopReason.EndTurn, PlanContext())

    private val base = """"title":"Weather","app":"Weather","pkg":"com.example.weather","steps":["open Weather"]"""

    @Test
    fun aPlanWithoutTheKeyIsAnOrdinaryTask() {
        // Every plan that existed before W1f: no schedule, run it now.
        val plan = plan("{$base}")
        assertNull("no schedule means run now", plan.schedule)
    }

    @Test
    fun aNullOrEmptyScheduleIsAlsoAnOrdinaryTask() {
        // A model that has read the schema but has nothing to schedule should not create an empty plan; it should
        // get the run it asked for.
        assertNull(plan("{$base,\"schedule\":null}").schedule)
        assertNull("an empty object has nothing to do", plan("{$base,\"schedule\":{}}").schedule)
        assertNull("a blank goal is nothing to do", plan("{$base,\"schedule\":{\"goal\":\"   \"}}").schedule)
    }

    @Test
    fun aDailyClockAndGoalAreReadFromTheObject() {
        val plan = plan(
            "{$base,\"schedule\":{\"goal\":\"check the weather\",\"repeatAt\":\"08:00\"," +
                """"zone":"Asia/Shanghai"}}""",
        )
        val schedule = checkNotNull(plan.schedule) { "a schedule was asked for" }
        assertEquals("check the weather", schedule.goal)
        assertEquals("08:00", schedule.timing.repeatAt)
        assertEquals("Asia/Shanghai", schedule.timing.zone)
    }

    @Test
    fun weekdaysClocksIntervalAndAConditionAllSurviveTheParse() {
        val plan = plan(
            "{$base,\"schedule\":{\"goal\":\"look for a price drop\",\"repeatTimes\":[\"08:00\",\"20:00\"]," +
                "\"weekdays\":[\"MON\",\"FRI\"],\"condition\":\"price below 500\"," +
                "\"notifyWhen\":\"each_time_met\",\"intervalMinutes\":90," +
                "\"cooldownMinutes\":120,\"whenIdle\":true}}",
        )
        val s = checkNotNull(plan.schedule)
        assertEquals(listOf("08:00", "20:00"), s.timing.repeatTimes)
        assertEquals(listOf("MON", "FRI"), s.timing.weekdays)
        assertEquals(90L, s.timing.intervalMinutes)
        assertEquals("price below 500", s.condition)
        assertEquals(ConditionNotify.EachTimeMet, s.notifyWhen)
        assertEquals(120L, s.cooldownMinutes)
        assertTrue(s.whenIdle)
    }

    @Test
    fun aReminderCarriesItsTextAndNeedsNoGoal() {
        // "提醒我买牛奶": the reminder is the thing to show; a model that omits a separate goal is not wrong.
        val plan = plan("{$base,\"schedule\":{\"reminder\":\"买牛奶\",\"repeatAt\":\"09:00\"}}")
        val s = checkNotNull(plan.schedule)
        assertEquals("买牛奶", s.reminder)
        assertEquals("the goal falls back to the reminder text", "买牛奶", s.goal)
    }

    @Test
    fun aScheduleThatIsNotAnObjectIsRefusedRatherThanIgnored() {
        // "every day at 8" as a string cannot be read here without guessing what it means.
        try {
            plan("{$base,\"schedule\":\"every day at 8\"}")
            fail("a schedule of the wrong type must be refused")
        } catch (expected: PlannerUnavailable) {
            assertTrue(expected.message!!.contains("schedule"))
        }
    }

    @Test
    fun anUnreadableClockIsLeftForTheEditorToRefuse() {
        // The parser does not validate times; the editor does, and its refusal has a sentence. Dropping the clock
        // here would silently turn "每天 25:99" into a one-shot.
        val plan = plan("{$base,\"schedule\":{\"goal\":\"x\",\"repeatAt\":\"25:99\"}}")
        val s = checkNotNull(plan.schedule)
        assertNull("25:99 is not a clock, so it is not passed on as one", s.timing.repeatAt)
    }

    @Test
    fun theOrdinaryFieldsStillParseAlongsideASchedule() {
        // A scheduled task still names the app to open when its time comes, so those fields must not be lost.
        val plan = plan(
            """{"title":"Weather","app":"Weather","pkg":"com.example.weather","to":"","body":"",""" +
                """"steps":["open Weather","read"],"schedule":{"goal":"check","repeatAt":"08:00"}}""",
        )
        assertEquals("com.example.weather", plan.pkg)
        assertEquals(listOf("open Weather", "read"), plan.steps)
        assertTrue("the schedule travels with the ordinary fields", plan.schedule != null)
    }
}
