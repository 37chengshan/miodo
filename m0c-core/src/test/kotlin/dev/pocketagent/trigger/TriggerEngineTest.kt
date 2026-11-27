package dev.pocketagent.trigger

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the tests that pin the trigger engine's rules.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/test/kotlin/com/wangzan101/mika/core/trigger/TriggerEngineTest.kt
 *             core/src/test/kotlin/com/wangzan101/mika/core/trigger/TriggerToggleTest.kt
 *             core/src/test/kotlin/com/wangzan101/mika/core/trigger/UpcomingIntervalTest.kt
 *             core/src/test/kotlin/com/wangzan101/mika/core/trigger/MultiTimePlanTest.kt
 *             core/src/test/kotlin/com/wangzan101/mika/core/trigger/FailureStreakTest.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Ported to JUnit 5 (this module's platform) and merged; the assertions are the originals.
 */

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TriggerEngineTest {
    @Test
    fun delayedAlarmDispatchesOldestDueFirstAndCoalescesRepeats() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("later", "thread", "later reminder", 3_000))
        store.upsert(TriggerDefinition("first-tie", "thread", "repeating reminder", 1_000, intervalMs = 1_000))
        store.upsert(TriggerDefinition("second-tie", "thread", "one-time reminder", 1_000))
        val dispatched = mutableListOf<TriggerWindow>()
        val engine = TriggerEngine(store, {}) { _, window ->
            dispatched += window
            store.mark(window.key, TriggerWindowState.Delivered)
        }

        engine.fire(3_500)
        engine.fire(3_500)

        assertEquals(listOf("first-tie", "second-tie", "later"), dispatched.map { it.triggerId })
        assertEquals(2L, dispatched.first().missedIntervals)
        assertEquals(4_000L, store.get("first-tie")!!.nextAtMs)
    }

    @Test
    fun recentWindowsAreLimitedToTheSelectedPlanAndNewestFirst() {
        val windows = (1L..12L).map { dueAt ->
            TriggerWindow("selected", dueAt, dueAt, state = TriggerWindowState.Delivered)
        }.reversed() + listOf(TriggerWindow("another", 13, 13), TriggerWindow("selected", 0, 14))
        val snapshot = TriggerSnapshot(emptyList(), windows)

        assertEquals(listOf(0L) + (12L downTo 4L), snapshot.recentWindows("selected", 10).map { it.dueAtMs })
        assertTrue(snapshot.recentWindows("never-run", 10).isEmpty())
    }

    @Test
    fun editingPlanInvalidatesOnlyThePendingConditionCheck() {
        val original = TriggerDefinition(
            "check", "t", "old action", 1_000,
            conditionGoal = "old condition", intervalMs = 1_000,
        )
        val store = MemoryTriggerStore()
        store.upsert(original)
        val engine = TriggerEngine(store, {}) { _, _ -> }
        engine.fire(1_000)
        val oldWindow = store.windows().single()
        assertEquals(TriggerWindowState.Dispatched, oldWindow.state)

        assertTrue(store.edit(original.copy(goal = "new action", conditionGoal = "new condition", nextAtMs = 2_000)))
        assertEquals(TriggerWindowState.Skipped, store.windows().single().state)
        assertFalse(store.mark(oldWindow.key, TriggerWindowState.ActionDispatched))

        engine.fire(2_000)
        val next = store.windows().single { it.dueAtMs == 2_000L }
        assertEquals(TriggerWindowState.Dispatched, next.state)
        assertTrue(store.mark(next.key, TriggerWindowState.ActionDispatched))
        assertTrue(store.edit(store.get(original.id)!!.copy(goal = "another action")))
        assertEquals(TriggerWindowState.ActionDispatched, store.windows().single { it.key == next.key }.state)
    }

    @Test
    fun editingOnlyTheScheduleKeepsTheLatestConditionHistory() {
        val original = TriggerDefinition("check", "t", "action", 1_000, conditionGoal = "condition")
        val current = original.copy(lastConditionMet = true, baselineValue = "new value", lastFiredAtMs = 1_000)
        val store = MemoryTriggerStore()
        store.upsert(current)
        assertTrue(store.edit(original.copy(nextAtMs = 2_000)))
        assertEquals(current.copy(nextAtMs = 2_000), store.get(original.id))
    }

    @Test
    fun idleOnlyDueWindowWaitsForWatchdogWithoutBeingClaimed() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("idle", "t", "do", 1_000, idleOnly = true))
        store.upsert(TriggerDefinition("normal", "t", "do", 1_000))
        var idle = false
        var armed: Long? = null
        val sent = mutableListOf<String>()
        val engine = TriggerEngine(store, { armed = it }, isIdle = { idle }, idleRetryMs = 500) { t, _ -> sent += t.id }
        engine.fire(1_000)
        assertEquals(listOf("normal"), sent)
        assertEquals(1_500L, armed)
        assertNull(store.windows().firstOrNull { it.triggerId == "idle" })
        idle = true
        engine.fire(1_500)
        assertEquals(listOf("normal", "idle"), sent)
        assertEquals(1_000L, store.windows().first { it.triggerId == "idle" }.dueAtMs)
    }

    @Test
    fun claimsAndAdvancesBeforeDispatchAndCoalescesMissedIntervals() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("a", "t", "do", 1_000, intervalMs = 1_000))
        val seen = mutableListOf<TriggerWindow>()
        var armed: Long? = null
        val engine = TriggerEngine(store, { armed = it }) { trigger, window ->
            assertEquals("a", trigger.id)
            assertEquals(5_000L, store.get("a")!!.nextAtMs)
            assertEquals(TriggerWindowState.Claimed, store.windows().single().state)
            seen += window
        }
        engine.fire(4_100)
        assertEquals(1, seen.size)
        assertEquals(3L, seen.single().missedIntervals)
        assertEquals(64_100L, armed)
        engine.fire(4_100)
        assertEquals(1, seen.size)
    }

    @Test
    fun oneShotRetiresOnlyAfterConfirmedDelivery() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("once", "t", "do", 100))
        TriggerEngine(store, {}) { _, _ -> }.fire(100)
        assertFalse(store.get("once")!!.enabled)
        store.retireDeliveredOneShots()
        assertTrue(store.get("once") != null)
        store.mark("once:100", TriggerWindowState.Delivered)
        store.retireDeliveredOneShots()
        assertNull(store.get("once"))
    }

    @Test
    fun partialOutcomeAfterDeliveryKeepsOneShotAndStopsRetryAlarm() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("once", "t", "do", 100))
        var armed: Long? = null
        val engine = TriggerEngine(store, { armed = it }) { _, _ -> }

        engine.fire(100)
        assertEquals(TriggerWindowState.Dispatched, store.windows().single().state)
        assertTrue(store.mark("once:100", TriggerWindowState.Failed, "only part completed"))

        engine.rearm(200)
        assertNull(armed)
        assertNotNull(store.get("once"))
    }

    @Test
    fun restartMarksUncertainClaimAndRearmsOverdueWindowOnce() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("a", "t", "do", 500))
        store.claimDue(500)
        var armed: Long? = null
        TriggerEngine(store, { armed = it }) { _, _ -> error("must not dispatch") }.rearm(1_000)
        assertEquals(TriggerWindowState.Unknown, store.windows().single().state)
        assertNull(armed)
        assertTrue(store.claimDue(1_000).isEmpty())
    }

    // A one-shot that already ran (here: failed) cannot be resumed, and even an older file that says it is enabled
    // must not arm an alarm that would fire immediately and claim nothing, forever.
    @Test
    fun oneShotThatAlreadyRanCannotBeResumedAndNeverArmsAnAlarm() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("once", "t", "do", 1_000))
        TriggerEngine(store, {}) { _, _ -> }.fire(1_000)
        val armed = mutableListOf<Long?>()
        val sent = mutableListOf<String>()
        val engine = TriggerEngine(store, { armed += it }, idleRetryMs = 500) { t, _ -> sent += t.id }
        // While its window is still running, the watchdog keeps re-checking.
        store.upsert(store.get("once")!!.copy(enabled = true))
        engine.rearm(2_000)
        assertEquals(2_500L, armed.single())
        store.upsert(store.get("once")!!.copy(enabled = false))
        armed.clear()
        store.mark("once:1000", TriggerWindowState.Failed)
        assertFalse(engine.setEnabled("once", true, 60_000))
        assertFalse(store.get("once")!!.enabled)
        assertTrue(armed.isEmpty())
        store.upsert(store.get("once")!!.copy(enabled = true))
        engine.fire(60_000)
        assertTrue(sent.isEmpty())
        assertEquals(listOf<Long?>(null), armed)
        // Changing the time is a new slot: it arms and runs as usual.
        store.upsert(store.get("once")!!.copy(nextAtMs = 120_000))
        engine.rearm(60_000)
        assertEquals(120_000L, armed.last())
        engine.fire(120_000)
        assertEquals(listOf("once"), sent)
    }

    @Test
    fun setEnabledPausesAndResumesRecurringPlansThatRanAndUnrunOneShotsAndReportsMissingOnes() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("once", "t", "do", 5_000))
        store.upsert(TriggerDefinition("every", "t", "do", 1_000, intervalMs = 1_000))
        var armed: Long? = null
        val engine = TriggerEngine(store, { armed = it }) { _, _ -> }
        engine.fire(1_000)
        store.mark("every:1000", TriggerWindowState.Delivered)
        assertTrue(engine.setEnabled("every", false, 1_500))
        assertEquals(5_000L, armed)
        assertTrue(engine.setEnabled("once", false, 1_500))
        assertNull(armed)
        assertTrue(engine.setEnabled("once", true, 1_500))
        assertEquals(5_000L, armed)
        assertTrue(engine.setEnabled("every", true, 1_500))
        assertEquals(2_000L, armed)
        assertFalse(engine.setEnabled("missing", true, 1_500))
    }

    @Test
    fun dueWindowDoesNotOverlapUnfinishedPriorWindow() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("watch", "thread", "check", 1_000, 1_000))
        val engine = TriggerEngine(store, {}) { _, _ -> }
        engine.fire(1_000)
        engine.fire(2_000)
        assertEquals(1, store.windows().size)
        store.mark("watch:1000", TriggerWindowState.Delivered)
        engine.fire(2_000)
        assertEquals(2, store.windows().size)
    }

    @Test
    fun manualRunKeepsScheduledTime() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("watch", "thread", "check", 10_000, intervalMs = 5_000))
        val manual = store.claimNow("watch", 2_000)
        assertEquals("watch:2000", manual?.key)
        assertEquals(10_000L, store.get("watch")!!.nextAtMs)
        assertNull(store.claimNow("watch", 2_001))
        store.mark(manual!!.key, TriggerWindowState.Delivered)
        store.retireDeliveredOneShots()
        assertEquals(10_000L, store.get("watch")!!.nextAtMs)
    }

    @Test
    fun calendarRepeatKeepsLocalClockAcrossDaylightSavingChange() {
        val before = Instant.parse("2026-03-07T13:00:00Z").toEpochMilli()
        val first = nextCalendarAt("09:00", "America/New_York", emptyList(), before)
        val second = nextCalendarAt("09:00", "America/New_York", emptyList(), first)
        assertEquals("2026-03-07T14:00:00Z", Instant.ofEpochMilli(first).toString())
        assertEquals("2026-03-08T13:00:00Z", Instant.ofEpochMilli(second).toString())
    }

    @Test
    fun rezoneMovesFollowingLocalTimePlansToTheNewZone() {
        val store = MemoryTriggerStore()
        val created = Instant.parse("2026-11-01T01:00:00Z").toEpochMilli()
        store.upsert(
            TriggerDefinition(
                "local", "t", "do",
                nextCalendarAt("09:00", "Asia/Shanghai", emptyList(), created),
                calendarTime = "09:00", calendarZone = "Asia/Shanghai",
            ),
        )
        val now = Instant.parse("2026-11-01T02:00:00Z").toEpochMilli()
        TriggerEngine(store, {}) { _, _ -> }.rezone(now, "Asia/Shanghai", ZoneId.of("America/New_York"))
        val zoned = store.get("local")!!
        assertEquals("America/New_York", zoned.calendarZone)
        assertEquals(
            nextCalendarAt("09:00", "America/New_York", emptyList(), now),
            zoned.nextAtMs,
        )
    }

    @Test
    fun rezoneLeavesPinnedIntervalAndDisabledTriggersAlone() {
        val store = MemoryTriggerStore()
        store.upsert(TriggerDefinition("tokyo", "t", "do", 5_000, calendarTime = "09:00", calendarZone = "Asia/Tokyo"))
        store.upsert(TriggerDefinition("interval", "t", "do", 5_000, intervalMs = 1_000))
        store.upsert(
            TriggerDefinition("disabled", "t", "do", 5_000, calendarTime = "09:00", calendarZone = "Asia/Shanghai", enabled = false),
        )
        TriggerEngine(store, {}) { _, _ -> }.rezone(6_000, "Asia/Shanghai", ZoneId.of("America/New_York"))
        assertEquals("Asia/Tokyo", store.get("tokyo")!!.calendarZone)
        assertEquals(5_000L, store.get("tokyo")!!.nextAtMs)
        assertEquals(5_000L, store.get("interval")!!.nextAtMs)
        assertEquals(5_000L, store.get("disabled")!!.nextAtMs)
    }

    @Test
    fun upcomingChainsCalendarRecurrencesInTheTriggersZone() {
        val created = Instant.parse("2026-11-01T01:00:00Z").toEpochMilli()
        val def = TriggerDefinition(
            "daily", "t", "do",
            nextCalendarAt("09:00", "Asia/Shanghai", emptyList(), created),
            calendarTime = "09:00", calendarZone = "Asia/Shanghai",
        )
        val after = Instant.parse("2026-11-02T02:00:00Z").toEpochMilli()
        val times = upcoming(def, after, 3)
        assertEquals(3, times.size)
        assertEquals(nextCalendarAt("09:00", "Asia/Shanghai", emptyList(), after), times[0])
        assertEquals(nextCalendarAt("09:00", "Asia/Shanghai", emptyList(), times[0]), times[1])
        assertEquals(nextCalendarAt("09:00", "Asia/Shanghai", emptyList(), times[1]), times[2])
    }

    @Test
    fun reschedulingIncludesEditedFirstTimeAndUsesItForCalendarRecurrences() {
        val edited = Instant.parse("2026-11-04T02:30:00Z").toEpochMilli()
        val def = TriggerDefinition(
            "daily", "t", "do", 0,
            calendarTime = "09:00", calendarZone = "Asia/Shanghai", enabled = false,
        ).rescheduledTo(edited)
        assertEquals("10:30", def.calendarTime)
        assertTrue(def.enabled)
        val times = upcoming(def, edited, 3)
        assertEquals(edited, times[0])
        assertEquals(nextCalendarAt("10:30", "Asia/Shanghai", emptyList(), edited), times[1])
        assertEquals(nextCalendarAt("10:30", "Asia/Shanghai", emptyList(), times[1]), times[2])
    }

    @Test
    fun upcomingSkipsMissedIntervalsAndLimitsOneShots() {
        val interval = TriggerDefinition("i", "t", "do", 1_000, intervalMs = 1_000)
        assertEquals(listOf(5_000L, 6_000L, 7_000L), upcoming(interval, 4_500, 3))
        assertEquals(listOf(5_000L, 6_000L, 7_000L), upcoming(interval.copy(nextAtMs = 5_000), 5_000, 3))
        val once = TriggerDefinition("once", "t", "do", 9_000)
        assertEquals(listOf(9_000L), upcoming(once, 8_000, 3))
    }
}

/** The editor's "next few" preview: a run that lands exactly on the interval multiple still counts. */
class UpcomingIntervalTest {
    private fun plan() = TriggerDefinition("p", "t", "goal", 1_000, intervalMs = 1_000)

    @Test
    fun aTriggerExactlyAtAfterMsIsTheFirstPreviewedOne() {
        assertEquals(listOf(5_000L, 6_000L, 7_000L), upcoming(plan(), 5_000, 3))
        assertEquals(listOf(2_000L, 3_000L), upcoming(plan(), 2_000, 2))
    }

    @Test
    fun justBeforeAndJustAfterABoundary() {
        assertEquals(listOf(5_000L, 6_000L), upcoming(plan(), 4_500, 2))
        assertEquals(listOf(6_000L, 7_000L), upcoming(plan(), 5_001, 2))
    }

    @Test
    fun aPlanAlreadyInTheFutureStartsAtItsOwnTime() {
        assertEquals(listOf(9_000L, 10_000L), upcoming(plan().copy(nextAtMs = 9_000), 1_000, 2))
        assertEquals(listOf(9_000L), upcoming(plan().copy(intervalMs = null, nextAtMs = 9_000), 1_000, 3))
    }
}

/** Several clocks per day, and the daylight-saving gap that can put two of them on one instant. */
class MultiTimePlanTest {
    private fun at(s: String) = Instant.parse(s).toEpochMilli()

    @Test
    fun previewAndClaimsVisitEveryClockWithoutDuplicateSlots() {
        val now = at("2026-11-10T00:00:00Z")
        val plan = editedTrigger(
            newPlanDraft(now).copy(
                content = "check", repeat = PlanRepeat.Daily,
                clock = "20:00, 08:00, 12:30, 08:00", zone = "Asia/Shanghai",
            ),
            null, "plan", "thread", now,
        )
        assertEquals(listOf("08:00", "12:30", "20:00"), plan.calendarClocks())
        assertEquals(
            listOf(at("2026-11-10T04:30:00Z"), at("2026-11-10T12:00:00Z"), at("2026-11-11T00:00:00Z")),
            upcoming(plan, now, 3),
        )
        val store = MemoryTriggerStore(TriggerSnapshot(listOf(plan), emptyList()))
        val first = store.claimDue(plan.nextAtMs).single()
        assertTrue(store.claimDue(plan.nextAtMs).isEmpty())
        store.mark(first.key, TriggerWindowState.Delivered)
        assertEquals(at("2026-11-10T12:00:00Z"), store.get("plan")!!.nextAtMs)
        assertEquals(1, store.claimDue(at("2026-11-10T12:00:00Z")).size)
    }

    @Test
    fun daylightSavingGapDoesNotDispatchTheSameInstantTwice() {
        val now = at("2026-03-08T06:00:00Z")
        val clocks = listOf("02:30", "03:30")
        val first = nextCalendarAt(clocks, "America/New_York", emptyList(), now)
        assertEquals(at("2026-03-08T07:30:00Z"), first)
        assertEquals(at("2026-03-09T06:30:00Z"), nextCalendarAt(clocks, "America/New_York", emptyList(), first))
    }

    @Test
    fun weeklyTimesAndRescheduleKeepTheirExplicitSemantics() {
        val now = at("2026-11-10T00:00:00Z")
        val plan = editedTrigger(
            newPlanDraft(now).copy(
                content = "check", repeat = PlanRepeat.Weekly,
                clock = "08:00,20:00", zone = "Asia/Shanghai", weekdays = setOf(1, 5),
            ),
            null, "p", "t", now,
        )
        assertEquals(at("2026-11-13T00:00:00Z"), plan.nextAtMs)
        assertEquals(at("2026-11-13T12:00:00Z"), upcoming(plan, now, 2)[1])
        val rescheduled = plan.rescheduledTo(at("2026-11-13T01:30:00Z"))
        assertEquals(listOf("09:30", "20:00"), rescheduled.calendarClocks())
        assertEquals(
            listOf(
                at("2026-11-13T01:30:00Z"),
                at("2026-11-13T12:00:00Z"),
                at("2026-11-16T01:30:00Z"),
            ),
            upcoming(rescheduled, at("2026-11-13T01:30:00Z"), 3),
        )
    }
}

/** How many times a plan failed in a row, counted backwards over its own ledger. */
class FailureStreakTest {
    private fun w(due: Long, state: TriggerWindowState, plan: String = "plan") =
        TriggerWindow(plan, due, due, state = state)

    @Test
    fun countsFailuresRightBeforeThisOne() {
        val now = w(50, TriggerWindowState.ActionDispatched)
        val windows = listOf(
            w(10, TriggerWindowState.Delivered), w(20, TriggerWindowState.Failed),
            w(30, TriggerWindowState.Skipped), w(40, TriggerWindowState.Failed), now,
        )
        // 40 and 20 failed; 30 was a condition-not-met skip, which neither counts nor breaks the streak;
        // 10 was delivered, which stops it.
        assertEquals(2, failureStreakBefore(windows, now.key))
    }

    @Test
    fun successOrUnknownResultEndsTheStreak() {
        val now = w(40, TriggerWindowState.ActionDispatched)
        assertEquals(
            0,
            failureStreakBefore(listOf(w(10, TriggerWindowState.Failed), w(30, TriggerWindowState.Delivered), now), now.key),
        )
        assertEquals(
            1,
            failureStreakBefore(
                listOf(w(10, TriggerWindowState.Failed), w(20, TriggerWindowState.Unknown), w(30, TriggerWindowState.Failed), now),
                now.key,
            ),
        )
    }

    @Test
    fun onlyThisPlanAndOnlyEarlierRuns() {
        val now = w(30, TriggerWindowState.ActionDispatched)
        val windows = listOf(w(10, TriggerWindowState.Failed), w(20, TriggerWindowState.Failed, plan = "other"), now, w(40, TriggerWindowState.Failed))
        assertEquals(1, failureStreakBefore(windows, now.key))
        assertEquals(0, failureStreakBefore(windows, "missing:1"))
    }
}

/** Whether the plan page offers the pause switch; the engine's own answer must agree. */
class TriggerToggleTest {
    private val now = 1_000_000L

    private fun plan(enabled: Boolean = false) =
        TriggerDefinition("plan", "thread", "goal", now + 60_000, enabled = enabled)

    private fun window(dueAtMs: Long, state: TriggerWindowState = TriggerWindowState.Delivered) =
        TriggerWindow("plan", dueAtMs, dueAtMs, state = state)

    private fun engine(plan: TriggerDefinition, window: TriggerWindow?): TriggerEngine {
        val store = MemoryTriggerStore(TriggerSnapshot(listOf(plan), listOfNotNull(window)))
        return TriggerEngine(store, {}, dispatch = { _, _ -> })
    }

    /** A manual run is recorded at "now", not against the plan's own slot, so a paused one can still be resumed. */
    @Test
    fun manualRunDoesNotBlockResumingAOneShot() {
        val plan = plan()
        val manual = window(now)

        assertTrue(plan.canToggle(listOf(manual)))
        assertTrue(engine(plan, manual).setEnabled(plan.id, true, now))
    }

    /** A one-shot that ran at its own time cannot be re-enabled: reschedule or run it now instead. */
    @Test
    fun aOneShotThatUsedItsOwnSlotCannotBeResumed() {
        val plan = plan()
        val used = window(plan.nextAtMs)

        assertFalse(plan.canToggle(listOf(used)))
        assertFalse(engine(plan, used).setEnabled(plan.id, true, now))
    }

    @Test
    fun enabledPlansCanAlwaysBePaused() {
        val plan = plan(enabled = true)
        assertTrue(plan.canToggle(listOf(window(plan.nextAtMs))))
    }

    @Test
    fun repeatingPlansStayToggleable() {
        val plan = plan().copy(intervalMs = 60_000)

        assertTrue(plan.canToggle(emptyList()))
        assertTrue(engine(plan, null).setEnabled(plan.id, true, now))
    }
}
