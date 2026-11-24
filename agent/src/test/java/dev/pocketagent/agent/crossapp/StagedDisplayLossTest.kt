package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.DegradeCause
import dev.pocketagent.agent.RunMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b19 item 1 and 3: a staged task whose display dies gets the same treatment as a single-app task.
 *
 * The two shapes the device has met:
 *  - the display is gone **before stage 0** (this file's [StartDisplayLoss]) — Auto asks, a yes starts on MAIN at
 *    stage 0, VirtualOnly stops and says so;
 *  - the display dies **between stages** (the existing `CrossAppRunTest` cases) — the same question, and the run
 *    resumes from the stage after the last one that finished.
 *
 * The end-to-end shapes below drive the **real** `StagedCrossAppRun` state machine with a fake phone; the session's
 * own wiring (asking, then building the run against MAIN) is a thin call of these rules and is recorded in the
 * report as not covered by a test, because `M0cService` is an `AccessibilityService` subclass.
 */
class StagedDisplayLossTest {

    // ---- the start-of-run shape (item 1) ------------------------------------------------------

    @Test
    fun autoAsksWhenTheDisplayIsAlreadyGone() {
        assertEquals(StartDisplayLoss.Action.Ask, StartDisplayLoss.decide(RunMode.Auto))
    }

    @Test
    fun virtualOnlyStopsAndSaysTheScreenIsGone() {
        assertEquals(
            StartDisplayLoss.Action.Stop(DegradeCause.DISCONNECTED),
            StartDisplayLoss.decide(RunMode.VirtualOnly),
        )
    }

    @Test
    fun anAnswerOfYesStartsTheStagesOnTheOwnersScreen() {
        assertTrue(StartDisplayLoss.continueOnMainInStart(RunMode.Auto, answer = true))
    }

    @Test
    fun aNoOrNoAnswerDoesNot() {
        assertFalse(StartDisplayLoss.continueOnMainInStart(RunMode.Auto, answer = false))
        assertFalse(StartDisplayLoss.continueOnMainInStart(RunMode.Auto, answer = null))
    }

    @Test
    fun onlyAutoCanBeContinuedByAnAnswer() {
        // VirtualOnly and Foreground never ask, so an answer — even a hypothetical yes — means nothing for them.
        assertFalse(StartDisplayLoss.continueOnMainInStart(RunMode.VirtualOnly, answer = true))
        assertFalse(StartDisplayLoss.continueOnMainInStart(RunMode.Foreground, answer = true))
    }

    // ---- the between-stages shape (item 3), on the real state machine --------------------------

    @Test
    fun aDisplayThatDiesBetweenStagesDoesNotReplayTheFinishedStage() = runBlocking {
        // The invariant the continuation must keep: after a between-stages loss and a yes, the run resumes at the
        // stage that had not started. (The full "B finished on MAIN" shape is CrossAppRunTest's continuation case;
        // this one is about the *staged* decision to continue at all.)
        val pkgA = "dev.pocket.a"
        val pkgB = "dev.pocket.b"
        val steps = listOf(
            dev.pocketagent.agent.Subtask(title = "A", app = "A", pkg = pkgA),
            dev.pocketagent.agent.Subtask(title = "B", app = "B", pkg = pkgB),
        )
        val plan = dev.pocketagent.agent.AgentPlan(
            title = "t", app = "A", pkg = pkgA, to = "", body = "", steps = emptyList(), subtasks = steps,
        )
        var displayAlive = true
        var lossArmed = true
        val launches = mutableListOf<String>()
        var reads = 0
        var front: dev.pocketagent.contracts.Observation? = null

        fun screen(pkg: String, d: Int) = dev.pocketagent.contracts.Observation(
            taskId = "t", epoch = 1, capturedAt = 1, displayId = d,
            incarnation = "lease", generation = 1, contentVersion = 1,
            windows = listOf(
                dev.pocketagent.contracts.Window(pkg, dev.pocketagent.contracts.WindowType.APPLICATION, windowId = 7, displayId = d),
            ),
            elements = emptyList(),
        )

        val runner = StagedCrossAppRun(
            runId = "run-b19",
            plan = plan,
            allowed = dev.pocketagent.agent.AllowedApps(setOf(pkgA, pkgB)),
            displayId = 7,
            now = { 0L },
            launch = { d, pkg ->
                // B's first launch is the moment the display is found gone: A finished, B had not started. The
                // continuation's own attempt is not armed, so B really runs there.
                if (pkg == pkgB && lossArmed) { displayAlive = false; lossArmed = false }
                if (!displayAlive) return@StagedCrossAppRun false
                launches += pkg
                front = screen(pkg, d)
                true
            },
            observe = { _ -> if (displayAlive) front else null },
            runStep = { StagedCrossAppRun.StepOutcome.Completed() },
            log = {},
        )

        val first = runner.run()
        assertEquals("only A was launched before the loss", listOf(pkgA), launches)
        assertTrue("the loss is reported, not hidden: $first", first !is StagedCrossAppRun.Result.Completed)

        // A yes: the same run moves on, and the finished stage is not launched again.
        displayAlive = true
        assertTrue(runner.resumeOn(0))
        runner.run()
        assertEquals(
            "A once, then B — A is not replayed: $launches",
            listOf(pkgA, pkgB),
            launches,
        )
    }

    @Test
    fun anUnknownOutcomeNeverContinues() = runBlocking {
        // The rule that must survive every relaxation: something may have been sent.
        val pkgA = "dev.pocket.a"
        val pkgB = "dev.pocket.b"
        val steps = listOf(
            dev.pocketagent.agent.Subtask(title = "A", app = "A", pkg = pkgA),
            dev.pocketagent.agent.Subtask(title = "B", app = "B", pkg = pkgB),
        )
        val plan = dev.pocketagent.agent.AgentPlan(
            title = "t", app = "A", pkg = pkgA, to = "", body = "", steps = emptyList(), subtasks = steps,
        )
        var front: dev.pocketagent.contracts.Observation? = null
        val runner = StagedCrossAppRun(
            runId = "run-b19-2",
            plan = plan,
            allowed = dev.pocketagent.agent.AllowedApps(setOf(pkgA, pkgB)),
            displayId = 7,
            now = { 0L },
            launch = { d, pkg ->
                front = dev.pocketagent.contracts.Observation(
                    taskId = "t", epoch = 1, capturedAt = 1, displayId = d,
                    incarnation = "lease", generation = 1, contentVersion = 1,
                    windows = listOf(
                        dev.pocketagent.contracts.Window(pkg, dev.pocketagent.contracts.WindowType.APPLICATION, windowId = 7, displayId = d),
                    ),
                    elements = emptyList(),
                )
                true
            },
            observe = { front },
            runStep = { _ ->
                StagedCrossAppRun.StepOutcome.Failed(
                    CrossAppProblem.SlotMissing, reconcile = true,
                )
            },
            log = {},
        )

        val result = runner.run()
        val failed = result as StagedCrossAppRun.Result.Failed
        assertTrue("an unknown outcome is not continuable", failed.reconcile)
    }
}
