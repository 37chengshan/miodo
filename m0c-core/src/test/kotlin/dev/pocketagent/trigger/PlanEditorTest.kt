package dev.pocketagent.trigger

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the tests that pin the plan editor's rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/test/kotlin/com/wangzan101/mika/core/trigger/PlanEditorTest.kt
 *             core/src/test/kotlin/com/wangzan101/mika/core/trigger/PlanEditorTimeTest.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Ported to JUnit 5 (this module's platform) and merged; the assertions are the originals.
 */

import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanEditorTest {
    private val now = Instant.parse("2026-11-06T00:00:00Z").toEpochMilli()
    private val zone = "Asia/Shanghai"

    private fun draft() = newPlanDraft(now, ZoneId.of(zone)).copy(content = "check the weather")

    private fun edit(original: TriggerDefinition, draft: PlanDraft, at: Long = now) =
        editedTrigger(draft, original, "unused", "unused", at)

    @Test
    fun copyingWeeklyPlanKeepsRulesButStartsPausedWithFreshHistory() {
        val original = TriggerDefinition(
            "plan", "thread", "goal", now, conditionGoal = "condition", idleOnly = true,
            calendarTime = "08:00", calendarTimes = listOf("08:00", "20:00"),
            calendarDays = listOf(1, 5), calendarZone = zone, notifyWhen = ConditionNotify.EachTimeMet,
            cooldownMs = 300_000, lastConditionMet = true, lastValue = "observed", baselineValue = "base",
            baselineAtMs = now, lastFiredAtMs = now, source = TriggerSource.External,
        )
        val copy = editedTrigger(original.toCopyPlanDraft(now), null, "copy", original.threadId, now)

        assertEquals("copy", copy.id)
        assertEquals(original.threadId, copy.threadId)
        assertEquals(original.goal, copy.goal)
        assertEquals(original.conditionGoal, copy.conditionGoal)
        assertEquals(original.calendarClocks(), copy.calendarClocks())
        assertEquals(original.calendarDays, copy.calendarDays)
        assertEquals(original.calendarZone, copy.calendarZone)
        assertEquals(original.notifyWhen, copy.notifyWhen)
        assertEquals(original.cooldownMs, copy.cooldownMs)
        assertEquals(TriggerSource.User, copy.source)
        assertTrue(copy.idleOnly)
        assertFalse(copy.enabled)
        assertNull(copy.lastConditionMet)
        assertNull(copy.lastValue)
        assertNull(copy.baselineValue)
        assertNull(copy.baselineAtMs)
        assertNull(copy.lastFiredAtMs)
    }

    @Test
    fun copyingAnExpiredReminderSuggestsAFutureTime() {
        val original = TriggerDefinition("plan", "thread", "remind me", now - 1, reminderText = "remind me")
        val copy = editedTrigger(original.toCopyPlanDraft(now), null, "copy", original.threadId, now)

        assertTrue(copy.nextAtMs > now)
        assertEquals(original.reminderText, copy.reminderText)
        assertFalse(copy.enabled)
    }

    @Test
    fun copyingAFutureIntervalKeepsItsFirstTimeAndCadence() {
        val original = TriggerDefinition("plan", "thread", "goal", now + 180_000, intervalMs = 900_000)
        val copy = editedTrigger(original.toCopyPlanDraft(now), null, "copy", original.threadId, now)

        assertEquals(original.nextAtMs, copy.nextAtMs)
        assertEquals(original.intervalMs, copy.intervalMs)
        assertFalse(copy.enabled)
    }

    /** Copying shows "first run" as local time; an ISO string must never land in a `yyyy-MM-dd HH:mm` field. */
    @Test
    fun copyingAFutureOncePlanShowsLocalTimeInsteadOfIso() {
        val original = TriggerDefinition("plan", "thread", "goal", now + 600_000)
        val draft = original.toCopyPlanDraft(now)

        assertEquals(formatPlanEditorTime(original.nextAtMs, draft.zone), draft.firstAt)
        assertFalse(draft.firstAt.contains('T'))
        val copy = editedTrigger(draft, null, "copy", original.threadId, now)
        assertEquals(original.nextAtMs, copy.nextAtMs)
    }

    /** A plan with seconds rounds up to the next whole minute, so dropping them cannot land before now. */
    @Test
    fun copyingAPlanWithSecondsRoundsUpToAWholeLocalMinute() {
        val original = TriggerDefinition("plan", "thread", "goal", now + 30_000)
        val draft = original.toCopyPlanDraft(now)
        val copy = editedTrigger(draft, null, "copy", original.threadId, now)

        assertTrue(copy.nextAtMs > now)
        assertTrue(copy.nextAtMs <= now + 90_000)
        assertEquals(formatPlanEditorTime(copy.nextAtMs, draft.zone), draft.firstAt)
        assertFalse(draft.firstAt.contains('T'))
    }

    /** An overdue interval plan starts at its next occurrence, also in local time. */
    @Test
    fun copyingAnExpiredIntervalStartsAtItsNextOccurrenceInLocalTime() {
        val original = TriggerDefinition("plan", "thread", "goal", now - 60_000, intervalMs = 300_000)
        val draft = original.toCopyPlanDraft(now)
        val copy = editedTrigger(draft, null, "copy", original.threadId, now)

        assertEquals(now + 240_000, copy.nextAtMs)
        assertEquals(original.intervalMs, copy.intervalMs)
        assertEquals(formatPlanEditorTime(copy.nextAtMs, draft.zone), draft.firstAt)
        assertFalse(draft.firstAt.contains('T'))
    }

    @Test
    fun createsOneShotWithIndependentIdentityAndMatchingPreview() {
        val input = draft().copy(firstAt = "2026-11-07 08:30")
        val plan = editedTrigger(input, null, "new-plan", "new-thread", now)

        assertEquals("new-plan", plan.id)
        assertEquals("new-thread", plan.threadId)
        assertEquals("check the weather", plan.goal)
        assertEquals(Instant.parse("2026-11-07T00:30:00Z").toEpochMilli(), plan.nextAtMs)
        assertNull(plan.intervalMs)
        assertNull(plan.calendarTime)
        assertTrue(plan.enabled)
        assertEquals(listOf(plan.nextAtMs), upcoming(plan, now, 3))
    }

    @Test
    fun createsIntervalAndCalendarRulesInTheirOwnZone() {
        val interval = editedTrigger(
            draft().copy(
                repeat = PlanRepeat.Interval,
                firstAt = "2026-11-07 08:30",
                intervalMinutes = "90",
            ),
            null, "interval", "thread", now,
        )
        assertEquals(90 * 60_000L, interval.intervalMs)
        assertEquals(
            listOf(interval.nextAtMs, interval.nextAtMs + 90 * 60_000L, interval.nextAtMs + 180 * 60_000L),
            upcoming(interval, now, 3),
        )

        val weekly = editedTrigger(
            draft().copy(
                repeat = PlanRepeat.Weekly,
                clock = "09:15",
                weekdays = setOf(1, 5),
                zone = "America/New_York",
            ),
            null, "weekly", "thread", now,
        )
        assertEquals("09:15", weekly.calendarTime)
        assertEquals("America/New_York", weekly.calendarZone)
        assertEquals(listOf(1, 5), weekly.calendarDays)
        assertEquals(3, upcoming(weekly, now, 3).size)
        assertNull(weekly.intervalMs)
    }

    @Test
    fun editsWithoutChangingOwnershipOrUnrelatedConditionHistory() {
        val original = TriggerDefinition(
            "plan", "thread", "old", now + 60_000,
            conditionGoal = "price is below 10",
            enabled = false,
            idleOnly = true,
            lastConditionMet = false,
            lastValue = "12",
            baselineValue = "11",
            baselineAtMs = 123,
            lastFiredAtMs = 100,
            cooldownMs = 300_000,
        )
        val edited = editedTrigger(
            original.toPlanDraft().copy(
                content = "new goal",
                firstAt = "2026-11-08 10:00",
            ),
            original, "ignored", "ignored", now,
        )

        assertEquals("plan", edited.id)
        assertEquals("thread", edited.threadId)
        assertEquals("new goal", edited.goal)
        assertFalse(edited.enabled)
        assertTrue(edited.idleOnly)
        assertEquals(false, edited.lastConditionMet)
        assertEquals("12", edited.lastValue)
        assertEquals("11", edited.baselineValue)
        assertEquals(123L, edited.baselineAtMs)
        assertEquals(100L, edited.lastFiredAtMs)
    }

    @Test
    fun changedConditionStartsWithFreshComparisonState() {
        val original = TriggerDefinition(
            "plan", "thread", "goal", now + 60_000,
            conditionGoal = "old condition",
            lastConditionMet = true,
            lastValue = "old",
            baselineValue = "base",
            baselineAtMs = 123,
            lastFiredAtMs = 100,
        )
        val edited = editedTrigger(original.toPlanDraft().copy(condition = "new condition"), original, "x", "y", now)

        assertEquals("new condition", edited.conditionGoal)
        assertNull(edited.lastConditionMet)
        assertNull(edited.lastValue)
        assertNull(edited.baselineValue)
        assertNull(edited.baselineAtMs)
        assertNull(edited.lastFiredAtMs)
    }

    @Test
    fun fixedReminderUsesOneTextAndRejectsCondition() {
        val reminder = editedTrigger(
            draft().copy(
                content = "take a break",
                reminder = true,
                firstAt = "2026-11-07 08:30",
            ),
            null, "reminder", "thread", now,
        )
        assertEquals("take a break", reminder.goal)
        assertEquals("take a break", reminder.reminderText)
        assertNull(reminder.conditionGoal)

        assertInvalid(draft().copy(reminder = true, condition = "something changed"), PlanValidation.ReminderWithCondition)
    }

    @Test
    fun rejectsInvalidTimesRangesAndWeekdays() {
        assertInvalid(draft().copy(content = " "), PlanValidation.MissingContent)
        assertInvalid(draft().copy(firstAt = "2026-02-30 08:30"), PlanValidation.InvalidFirstTime)
        assertInvalid(draft().copy(firstAt = "2026-11-05 08:30"), PlanValidation.TimeNotFuture)
        assertInvalid(draft().copy(zone = "not/a zone"), PlanValidation.InvalidZone)
        assertInvalid(draft().copy(repeat = PlanRepeat.Interval, intervalMinutes = "0"), PlanValidation.InvalidInterval)
        assertInvalid(draft().copy(repeat = PlanRepeat.Daily, clock = "25:00"), PlanValidation.InvalidClock)
        assertInvalid(draft().copy(repeat = PlanRepeat.Weekly, weekdays = emptySet()), PlanValidation.InvalidWeekdays)
        assertInvalid(draft().copy(condition = "ready", cooldownMinutes = "-1"), PlanValidation.InvalidCooldown)
    }

    @Test
    fun conditionOptionsAreClearedWithCondition() {
        val original = TriggerDefinition(
            "plan", "thread", "goal", now + 60_000,
            conditionGoal = "ready",
            notifyWhen = ConditionNotify.EachTimeMet,
            cooldownMs = 600_000,
            lastValue = "yes",
        )
        val edited = editedTrigger(original.toPlanDraft().copy(condition = ""), original, "x", "y", now)

        assertNull(edited.conditionGoal)
        assertNull(edited.cooldownMs)
        assertNull(edited.lastValue)
    }

    private fun assertInvalid(input: PlanDraft, expected: PlanValidation) {
        val error = assertFailsWith<PlanValidationException> { editedTrigger(input, null, "id", "thread", now) }
        assertEquals(expected, error.reason)
    }
}

class PlanEditorTimeTest {
    private val now = Instant.parse("2026-11-13T00:00:00Z").toEpochMilli()
    private val due = Instant.parse("2026-11-13T01:30:45.123Z").toEpochMilli()

    private fun plan(intervalMs: Long? = null) = TriggerDefinition(
        "plan", "thread", "old goal", due, intervalMs = intervalMs,
    )

    private fun edit(original: TriggerDefinition, draft: PlanDraft, at: Long = now) =
        editedTrigger(draft, original, "unused", "unused", at)

    @Test
    fun contentEditsPreserveTheExactOneShotAndIntervalTimes() {
        for (interval in listOf(null, 60_000L)) {
            val original = plan(interval)
            val edited = edit(original, original.toPlanDraft().copy(content = "new goal"))

            assertEquals("new goal", edited.goal)
            assertEquals(due, edited.nextAtMs)
            assertEquals(interval, edited.intervalMs)
            assertEquals(due, upcoming(edited, now, 3).first())
        }
    }

    @Test
    fun aFutureTimeInTheCurrentMinuteCanStillBeEdited() {
        val original = plan()
        val edited = edit(original, original.toPlanDraft().copy(content = "new goal"), due - 1_000)

        assertEquals(due, edited.nextAtMs)
    }

    @Test
    fun editingAnOverduePlanKeepsItsExistingTimeAndLedgerWindow() {
        for (interval in listOf(null, 60_000L)) {
            val original = plan(interval).copy(enabled = false)
            val window = TriggerWindow(original.id, due, due, state = TriggerWindowState.Delivered)
            val store = MemoryTriggerStore(TriggerSnapshot(listOf(original), listOf(window)))
            val edited = edit(original, original.toPlanDraft().copy(content = "new goal"), due + 1_000)

            assertTrue(store.edit(edited))
            assertEquals(due, store.get(original.id)!!.nextAtMs)
            assertFalse(store.get(original.id)!!.enabled)
            assertEquals(listOf(window), store.windows())
            assertTrue(store.get(original.id)!!.slotTaken(store.windows()))
        }
    }

    @Test
    fun changingTheLocalTimeUsesTheNewMinute() {
        val original = plan()
        val draft = original.toPlanDraft()
        val newTime = Instant.parse("2026-11-13T02:15:00Z").toEpochMilli()
        val edited = edit(original, draft.copy(firstAt = formatPlanEditorTime(newTime, draft.zone)))

        assertEquals(newTime, edited.nextAtMs)
    }

    @Test
    fun changingTheZoneReinterpretsTheLocalTime() {
        val original = plan()
        val draft = original.toPlanDraft()
        val local = Instant.ofEpochMilli(due).atZone(ZoneId.of(draft.zone)).toLocalDateTime()
            .withSecond(0).withNano(0)
        val zone = if (ZoneId.of(draft.zone).rules == ZoneId.of("UTC").rules) "Asia/Shanghai" else "UTC"
        val edited = edit(original, draft.copy(zone = zone), now - 86_400_000)

        assertEquals(local.atZone(ZoneId.of(zone)).toInstant().toEpochMilli(), edited.nextAtMs)
    }

    @Test
    fun anExplicitIsoTimeCanChangeTheSecondsWithinTheSameMinute() {
        val original = plan()
        val newTime = Instant.parse("2026-11-13T01:30:00Z")
        val edited = edit(original, original.toPlanDraft().copy(firstAt = newTime.toString()))

        assertEquals(newTime.toEpochMilli(), edited.nextAtMs)
    }

    /** A date/time picker reads the field: both local and ISO are understood, and a bad entry answers null. */
    @Test
    fun pickersReadLocalAndIsoEditorTimes() {
        assertEquals(
            LocalDateTime.of(2026, 11, 13, 9, 30),
            parsePlanEditorTime("2026-11-13 09:30", "Asia/Shanghai"),
        )
        assertEquals(
            LocalDateTime.of(2026, 11, 13, 9, 30, 45),
            parsePlanEditorTime("2026-11-13T01:30:45Z", "Asia/Shanghai"),
        )
        assertNull(parsePlanEditorTime("2026-02-30 08:30", "Asia/Shanghai"))
        assertNull(parsePlanEditorTime("", "Asia/Shanghai"))
        assertNull(parsePlanEditorTime("2026-11-13 09:30", "not/a zone"))
    }

    /** A clock chip parses and writes back the same text the save rule uses: sorted, de-duplicated, zero-padded. */
    @Test
    fun clockChipsRoundTripTheSameTextTheEditorSaves() {
        assertEquals(
            listOf(LocalTime.of(8, 0), LocalTime.of(12, 30), LocalTime.of(20, 0)),
            planClockEntries("12:30,08:00,20:00"),
        )
        assertEquals("08:00, 09:30", normalizedClockText(listOf(LocalTime.of(9, 30), LocalTime.of(8, 0), LocalTime.of(9, 30))))
        assertEquals("00:05", normalizedClockText(listOf(LocalTime.of(0, 5))))
        assertNull(planClockEntries("25:00"))
        assertNull(planClockEntries("08:00, later"))
        assertNull(planClockEntries(""))
    }

    @Test
    fun preservingTheTimeDoesNotAllowResumingAnOverduePlan() {
        val original = plan().copy(enabled = false)
        val result = runCatching {
            edit(original, original.toPlanDraft().copy(enabled = true), due + 1_000)
        }

        assertTrue(result.exceptionOrNull() is PlanValidationException)
        assertEquals(PlanValidation.TimeNotFuture, (result.exceptionOrNull() as PlanValidationException).reason)
    }
}
