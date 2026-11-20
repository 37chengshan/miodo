package dev.pocketagent.agent.scheduling

import dev.pocketagent.agent.FixedTexts
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.Texts
import dev.pocketagent.trigger.ConditionNotify
import dev.pocketagent.trigger.TriggerDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * W1f: the sentence the chat answers with after saving a plan.
 *
 * A confirmation is a promise about a clock, so the tests are about *agreement*: the words must name the time the
 * stored plan actually runs at, the reminder form must not promise an app, and a phone without exact alarms must
 * say the plan may be late (Mika's tool contract is explicit that the owner must be told plainly).
 */
class ScheduleConfirmationTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val now: Long = ZonedDateTime.of(2026, 11, 20, 10, 30, 0, 0, zone).toInstant().toEpochMilli()

    private fun texts(zh: Boolean): Texts = if (zh) ChineseTexts else FixedTexts

    /** Chinese copy for the keys this file reads, with no Android runtime: the test asserts composition, not i18n. */
    private object ChineseTexts : Texts {
        override fun text(key: TextKey, vararg args: Any?): String = when (key) {
            TextKey.ScheduleOnce -> "定好了，${args[0]}：${args[1]}。"
            TextKey.ScheduleDaily -> "定好了，每天 ${args[0]}：${args[1]}。下一次：${args[2]}。"
            TextKey.ScheduleWeekly -> "定好了，每周 ${args[0]} ${args[1]}：${args[2]}。下一次：${args[3]}。"
            TextKey.ScheduleInterval -> "定好了，每 ${args[0]}：${args[1]}。下一次：${args[2]}。"
            TextKey.ScheduleReminderOnce -> "好，${args[0]} 提醒你：${args[1]}。"
            TextKey.ScheduleReminderDaily -> "好，每天 ${args[0]} 提醒你：${args[1]}。"
            TextKey.ScheduleReminderWeekly -> "好，每周 ${args[0]} ${args[1]} 提醒你：${args[2]}。"
            TextKey.ScheduleReminderInterval -> "好，每 ${args[0]} 提醒你一次：${args[1]}。"
            TextKey.ScheduleConditionEachTime -> "每次检查时，只要条件成立我就做。"
            TextKey.ScheduleConditionOnChange -> "有变化的时候我告诉你。"
            TextKey.ScheduleAlarmLate -> "存好了——但这台手机没允许精确闹钟，可能会晚一点开始。"
            TextKey.ScheduleTomorrow -> "明天 ${args[0]}"
            TextKey.ScheduleInMinutes -> "${args[0]} 分钟后"
            TextKey.ScheduleInHours -> "${args[0]} 小时后"
            else -> FixedTexts.text(key, *args)
        }
    }

    private fun daily(goal: String = "check the weather", reminder: String? = null, clock: String = "08:00", days: List<Int> = emptyList()) =
        TriggerDefinition(
            id = "p1", threadId = "main", goal = reminder ?: goal,
            nextAtMs = ZonedDateTime.of(2026, 11, 21, 8, 0, 0, 0, zone).toInstant().toEpochMilli(),
            reminderText = reminder, calendarTime = clock, calendarZone = zone.id, calendarDays = days,
        )

    private fun plan(trigger: TriggerDefinition) = ScheduledPlan(trigger, listOf(trigger.nextAtMs))

    @Test
    fun aDailyPlanSaysTheClockAndTheNextRun() {
        val line = ScheduleConfirmation.text(plan(daily()), texts(zh = true), now, zone)
        assertTrue("the clock the alarm repeats at: $line", line.contains("每天 08:00"))
        assertTrue("what it will do: $line", line.contains("check the weather"))
        assertTrue("when it first runs: $line", line.contains("明天 08:00"))
    }

    @Test
    fun aWeeklyPlanNamesTheDaysItWasGiven() {
        // 一三五, as the plan stores them: the sentence must echo the days, not "every day".
        val line = ScheduleConfirmation.text(plan(daily(days = listOf(1, 3, 5))), texts(zh = true), now, zone)
        assertTrue(line, line.contains("每周 MON, WED, FRI 08:00"))
    }

    @Test
    fun aReminderSaysItWillRemindAndNotThatItWillDoTheWork() {
        // "提醒我买牛奶" must not read like a task that opens an app.
        val line = ScheduleConfirmation.text(plan(daily(reminder = "买牛奶")), texts(zh = true), now, zone)
        assertTrue(line, line.contains("提醒你"))
        assertTrue(line, line.contains("买牛奶"))
        assertFalse("a reminder does not 'do' the goal", line.contains("check the weather"))
    }

    @Test
    fun aConditionAddsTheClauseItsNotifyModeImplies() {
        val onChange = daily().copy(conditionGoal = "price below 500")
        assertTrue(
            ScheduleConfirmation.text(plan(onChange), texts(zh = true), now, zone).contains("有变化"),
        )
        val eachTime = onChange.copy(notifyWhen = ConditionNotify.EachTimeMet)
        assertTrue(
            ScheduleConfirmation.text(plan(eachTime), texts(zh = true), now, zone).contains("每次检查"),
        )
    }

    @Test
    fun aPhoneWithoutExactAlarmsSaysThePlanMayBeLate() {
        // Mika's rule, and the honest one: a plan that may not start on time must not be described as arranged.
        val late = ScheduleConfirmation.text(plan(daily()), texts(zh = true), now, zone, exactAlarms = false)
        assertTrue(late, late.contains("晚一点"))
        val onTime = ScheduleConfirmation.text(plan(daily()), texts(zh = true), now, zone, exactAlarms = true)
        assertFalse("no warning when the phone allows it", onTime.contains("晚一点"))
    }

    @Test
    fun theSameShapeReadsInEnglishToo() {
        val line = ScheduleConfirmation.text(plan(daily()), texts(zh = false), now, zone)
        assertTrue(line, line.contains("every day at 08:00"))
        assertTrue(line, line.contains("check the weather"))
        // And no Chinese leaks into the English sentence: a Chinese clause with English words around it is the
        // exact bug the locale gate exists for.
        assertFalse("English copy must not carry Han characters: $line", line.any { it.code in 0x4E00..0x9FFF })
        assertFalse("and not the awkward 'Next at in 1m': $line", line.contains("at in "))
    }

    @Test
    fun anIntervalReadsAsADurationNotAsMinutes() {
        // "every 1440 minutes" is not a sentence anybody writes; "every 1d" is.
        val trigger = TriggerDefinition(
            id = "p2", threadId = "main", goal = "stretch", nextAtMs = now + 60_000,
            intervalMs = 24 * 60 * 60_000L,
        )
        val line = ScheduleConfirmation.text(plan(trigger), texts(zh = false), now, zone)
        assertTrue(line, line.contains("every 1d"))
        assertTrue("a start a minute away is relative, not a clock time: $line", line.contains("in 1m"))
    }

    @Test
    fun aOneShotTomorrowSaysTomorrowRatherThanADate() {
        val trigger = TriggerDefinition(
            id = "p3", threadId = "main", goal = "call mum",
            nextAtMs = ZonedDateTime.of(2026, 11, 21, 15, 0, 0, 0, zone).toInstant().toEpochMilli(),
        )
        val line = ScheduleConfirmation.text(plan(trigger), texts(zh = true), now, zone)
        assertTrue("a one-shot names the day as well as the clock: $line", line.contains("明天 15:00"))
        assertEquals(ScheduleConfirmation.Shape.Once, ScheduleConfirmation.shape(trigger))
    }

    @Test
    fun theNextRunOfATimeUnderAnHourIsMinutes() {
        assertEquals("20 分钟后", ScheduleConfirmation.nextText(now + 20 * 60_000, now, zone, texts(zh = true)))
        // Two hours out is still today, so the clock time is the clearer answer than "2 小时后"; both are correct,
        // and what matters is that the value is not a date the owner has to map back.
        assertEquals("12:30", ScheduleConfirmation.nextText(now + 2 * 60 * 60_000, now, zone, texts(zh = true)))
    }

    @Test
    fun theShapeComesFromTheSavedPlanNotFromWhatWasAsked() {
        // A plan saved as an interval says "every N", even if the request also carried a clock the editor dropped:
        // the sentence must describe what the alarm will do.
        val interval = TriggerDefinition(id = "p4", threadId = "main", goal = "x", nextAtMs = now, intervalMs = 60_000)
        assertEquals(ScheduleConfirmation.Shape.Interval, ScheduleConfirmation.shape(interval))
        val once = TriggerDefinition(id = "p5", threadId = "main", goal = "x", nextAtMs = now)
        assertEquals(ScheduleConfirmation.Shape.Once, ScheduleConfirmation.shape(once))
    }

    @Test
    fun aPlanWithTwoClocksNamesBothAndNotTheFirstTwice() {
        val trigger = daily().copy(calendarTimes = listOf("08:00", "20:00"))
        assertEquals("08:00, 20:00", ScheduleConfirmation.clockText(trigger))
        val line = ScheduleConfirmation.text(plan(trigger), texts(zh = false), now, zone)
        // 08:00 twice is right: once as the plan's clock and once as the next run. Three would mean the clock was
        // counted twice in `clockText`, which is the bug `calendarClocks()` removes.
        assertEquals("the first clock is not duplicated in the clock list: $line", 2, Regex("08:00").findAll(line).count())
    }
}
