package dev.pocketagent.agent.display

import dev.pocketagent.contracts.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c12 requirement 2: one task, one budget — across the segments it is split into.
 *
 * The bug this replaces: a continuation was handed the same immutable [LoopBudget] the first segment had, so "the
 * continuation gets what is left" was false — it got the whole allowance again. The measured consequence is a task
 * that escapes to the owner's screen and then has twice the turns and twice the time to spend.
 */
class BudgetMeterTest {

    private class FakeClock(var now: Long = 1_000L) : Clock {
        override fun now(): Long = now
    }

    private val clock = FakeClock()

    /** The loop wants a stamp peek; one screen, one generation is enough for a turn-count check. */
    private fun dev.pocketagent.contracts.Observation.stampForTest() = dev.pocketagent.contracts.ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private fun meter(limit: LoopBudget = LoopBudget()) = BudgetMeter(limit, clock)

    @Test
    fun theContinuationGetsWhatTheFirstSegmentLeft() {
        // The requirement's own numbers: 40 turns used, so at most 20 remain of 60.
        val meter = meter()
        meter.begin()
        meter.spendTurns(40)

        val next = meter.budgetForNextSegment()

        assertEquals("the continuation may spend the rest, not a fresh 60", 20, next.maxTurns)
    }

    @Test
    fun theWholeTaskIsSixtyTurnsAndTwentyMinutes() {
        val budget = LoopBudget()

        assertEquals(60, budget.maxTurns)
        assertEquals(20 * 60_000L, budget.maxDurationMs)
    }

    @Test
    fun aRunThatSpentEverythingOffersNoMore() {
        val meter = meter()
        meter.begin()
        meter.spendTurns(60)

        assertEquals(0, meter.turnsLeft())
        assertTrue(meter.exhausted())
        assertEquals(0, meter.budgetForNextSegment().maxTurns)
    }

    @Test
    fun waitingForTheOwnerIsNotCharged() {
        // The loop's existing rule, now in the meter: a person answering a question does not spend the task's twenty
        // minutes. Ten minutes of wall time in three waits leave the elapsed time at what the work itself took.
        val meter = meter()
        meter.begin()

        clock.now += 60_000                     // a minute of doing work
        meter.pause()
        clock.now += 10 * 60_000                // ten minutes of "the owner is looking for a code"
        meter.resume()
        clock.now += 30_000                     // half a minute more of work

        assertEquals("only the work counts", 90_000L, meter.elapsedMs())
        assertEquals("so the time left is still nearly the whole task", 20 * 60_000L - 90_000L, meter.timeLeftMs())
    }

    @Test
    fun aWaitThatNestsIsStillOnePause() {
        // An unlock wait can sit inside an owner wait; the inner one ending must not resume the outer one's charge.
        val meter = meter()
        meter.begin()

        meter.pause()
        clock.now += 5_000
        meter.pause()
        clock.now += 5_000
        meter.resume()
        clock.now += 5_000
        meter.resume()

        assertEquals("all fifteen seconds were a wait", 0L, meter.elapsedMs())
    }

    @Test
    fun elapsedTimeSurvivesBetweenSegments() {
        // A segment ends and another starts: the task's clock keeps running from where it was, so a continuation
        // cannot buy more time by being a new loop.
        val meter = meter()
        meter.begin()
        clock.now += 5 * 60_000

        meter.begin()                            // the continuation
        clock.now += 1_000

        assertEquals(5 * 60_000L + 1_000L, meter.elapsedMs())
        assertEquals(20 * 60_000L - 5 * 60_000L - 1_000L, meter.timeLeftMs())
    }

    @Test
    fun theDetectorsAreNotRestrictedByTheMeter() {
        // The requirement says the stall/identical/refresh/mechanical brakes must NOT be relaxed. They are per segment
        // and unchanged; the meter only moves the two spend limits.
        val meter = meter()
        meter.begin()
        meter.spendTurns(10)

        val next = meter.budgetForNextSegment()

        assertEquals(LoopBudget.DEFAULT_IDENTICAL, next.maxIdenticalObservations)
        assertEquals(LoopBudget.DEFAULT_REFRESHES, next.maxRefreshes)
    }

    @Test
    fun aHintCannotExceedWhatIsLeft() {
        // A caller may want a smaller segment (a single stage); it must never get a larger one than the task has.
        val meter = meter()
        meter.begin()
        meter.spendTurns(55)

        assertEquals(5, meter.budgetForNextSegment(remainingTurnsHint = 100).maxTurns)
    }

    @Test
    fun aRealLoopReportsItsTurnsIntoTheMeter() {
        // The wiring, not just the arithmetic: a loop built with a meter must leave the turns it spent visible, or the
        // continuation would still receive a full allowance while every unit test above passed.
        val meter = meter()
        meter.begin()
        val frames = listOf(
            dev.pocketagent.contracts.Observation(
                taskId = "t", epoch = 1, capturedAt = 1, generation = 1, contentVersion = 1,
                incarnation = "lease", displayId = 4,
                windows = listOf(
                    dev.pocketagent.contracts.Window(
                        "com.android.settings", dev.pocketagent.contracts.WindowType.APPLICATION,
                        windowId = 7, displayId = 4,
                    ),
                ),
                elements = listOf(
                    dev.pocketagent.contracts.Element(
                        "r", dev.pocketagent.contracts.ElementRole.BUTTON, "Wi-Fi",
                        pkg = "com.android.settings", windowId = 7,
                        bounds = dev.pocketagent.contracts.Bounds(0, 0, 100, 50),
                        actionable = true, displayId = 4,
                    ),
                ),
            ),
        )
        val loop = DisplayAgentLoop(
            budget = meter.budgetForNextSegment(),
            // A budget of three turns so the run ends by itself and the count is exact.
            clock = clock,
            route = null,
            observe = { frames.first() },
            stamp = { frames.first().stampForTest() },
            settle = { frames.first() },
            planner = object : DisplayPlanner {
                override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
                    DisplayTool.Wait
            },
            submitter = DisplayActionSubmitter { _, _ -> throw AssertionError("a wait submits nothing") },
            displayId = 4,
            packageName = "com.android.settings",
            emit = { },
            budgetMeter = meter,
        )

        kotlinx.coroutines.runBlocking { loop.run("look at the screen") }

        assertTrue("the loop must report the turns it spent: ${meter.turns()}", meter.turns() > 0)
        assertTrue(
            "and the continuation must see fewer than the task's whole allowance",
            meter.budgetForNextSegment().maxTurns < LoopBudget.DEFAULT_TURNS,
        )
    }

    @Test
    fun theOwnersThinkingTimeDuringADegradeQuestionIsNotCharged() {
        // c13b R5: `askDegrade` is a session method, so the run publishes its meter for the duration. The pause is the
        // same one the loop uses for every other wait for a person; what this pins is that a degrade question pauses
        // it. (The wiring is `activeMeter?.pause()` around the wait in EngineSession; here the meter's own arithmetic
        // is what is asserted, since `withTimeoutOrNull` is not something a unit test can advance.)
        val meter = meter()
        meter.begin()
        clock.now += 60_000

        meter.pause()
        clock.now += 10 * 60_000        // the owner deciding whether the agent may use their screen
        meter.resume()

        assertEquals("the ten minutes are not the task's", 60_000L, meter.elapsedMs())
        assertEquals(
            "so the continuation still has nearly the whole task",
            20 * 60_000L - 60_000L,
            meter.timeLeftMs(),
        )
    }

    @Test
    fun nothingIsExhaustedBeforeItBegins() {
        val meter = meter()

        assertFalse(meter.exhausted())
        assertEquals(0L, meter.elapsedMs())
    }
}
