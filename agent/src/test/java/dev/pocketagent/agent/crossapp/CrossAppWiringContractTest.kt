package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.AllowedApps
import dev.pocketagent.agent.Subtask
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * M07b production-path evidence that does not need a device.
 *
 * Two halves: a fake replay proving every stage receives a *fresh* observation of its own package (not one read
 * reused for the whole walk), and source-contract assertions in the same style as the repository's other wiring
 * tests for the parts that live in EngineSession/M0cService (per-stage engine target, display-level verification,
 * and the task row the staged path used to omit).
 */
class CrossAppWiringContractTest {

    private val pkgA = "dev.pocket.a"
    private val pkgB = "dev.pocket.b"

    private fun screen(pkg: String, generation: Long): Observation = Observation(
        taskId = "task",
        epoch = 1L,
        capturedAt = 0L,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(
            Element(
                ref = "input-$generation",
                role = ElementRole.EDIT_TEXT,
                value = "draft",
                pkg = pkg,
                windowId = 7,
                bounds = Bounds(0, 0, 100, 40),
                displayId = 4,
            ),
        ),
    )

    @Test
    fun everyStageObservesItsOwnFreshScreen() = runBlocking {
        val plan = AgentPlan(
            title = "t", app = "A", pkg = pkgA, to = "", body = "", steps = emptyList(),
            subtasks = listOf(
                Subtask("one", "A", pkgA),
                Subtask("two", "A", pkgA),
                Subtask("three", "B", pkgB),
            ),
        )
        var frontPkg = pkgA
        var generation = 0L
        var staleFrontAfterSwitch = false
        val inputs = mutableListOf<StagedCrossAppRun.StepInput>()
        val runner = StagedCrossAppRun(
            runId = "run-1",
            plan = plan,
            allowed = AllowedApps(setOf(pkgA, pkgB)),
            displayId = 4,
            now = { 0L },
            launch = { _, pkg ->
                staleFrontAfterSwitch = pkg != frontPkg
                frontPkg = pkg
                true
            },
            observe = {
                generation++
                if (staleFrontAfterSwitch) {
                    staleFrontAfterSwitch = false
                    screen(pkgA, generation)
                } else {
                    screen(frontPkg, generation)
                }
            },
            runStep = { input ->
                inputs += input
                StagedCrossAppRun.StepOutcome.Completed()
            },
            factsOf = { emptyList() },
        )
        assertTrue(runner.run() is StagedCrossAppRun.Result.Completed)
        assertEquals(3, inputs.size)
        // Each step's proof is its own read: generations increase, and the last stage's screen is the new app's.
        assertTrue(
            "a stage must not reuse the previous stage's observation",
            inputs[1].screen.generation > inputs[0].screen.generation,
        )
        assertEquals(pkgA, inputs[1].screen.windows.single().pkg)
        assertEquals("the switch is verified on a fresh B screen", pkgB, inputs[2].screen.windows.single().pkg)
        assertTrue(inputs[2].screen.generation > inputs[1].screen.generation)
    }

    @Test
    fun theSessionCreatesOneEnginePerStageOnTheVerifiedFront() {
        val session = File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val service = File("../m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt").readText()
        // The staged loop does not keep one fixed-target engine for the whole walk.
        val startAt = session.indexOf("private fun startCrossApp(")
        val runSubtaskAt = session.indexOf("private suspend fun runCrossAppSubtask(")
        assertTrue("startCrossApp exists", startAt >= 0 && runSubtaskAt > startAt)
        assertTrue(
            "the stage creates its own engine with its own package",
            session.substring(runSubtaskAt).contains("targetPackageOverride = input.pkg"),
        )
        assertTrue(
            "the display-level observation verifies the switch",
            session.substring(startAt, runSubtaskAt).contains("observeStageDisplay("),
        )
        assertTrue(
            "the staged entry creates the task row the owner reads",
            session.substring(startAt, runSubtaskAt).contains("Row.Task("),
        )
        assertTrue("M0cService accepts a stage target", "targetPackageOverride" in service)
        val singleAt = session.indexOf("private fun startEngine(")
        assertTrue(
            "a single-app task's engine targets the planned package, not the bundled inbox",
            session.substring(singleAt, startAt).contains("targetPackageOverride = p.pkg"),
        )
        assertTrue("and uses it for the gate and recipient", "stageTarget:id/title" in service)
        assertTrue(
            "and wires stageTarget into recipientRefFor on newEngine",
            "recipientRef = recipientRefFor(stageTarget)" in service,
        )
    }
}
