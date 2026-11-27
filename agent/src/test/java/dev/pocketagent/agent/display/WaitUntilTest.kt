package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `wait_until` has to actually wait.
 *
 * It used to return `Refresh` — the loop re-read the screen once and asked the model again. On a page that fills
 * in after a second (a list loading, a button that appears once the app has talked to the server) that spends a
 * turn per read, and on a slow page it spends the whole budget on "is it there yet". The tool exists to spend
 * *wall time* instead: read, look, wait a little, read again, until the text is there or the deadline passes.
 *
 * The waiting is measured on an injected clock, so it is tested without real time passing.
 */
class WaitUntilTest {

    private val pkg = "com.android.settings"
    private val display = 43

    @Test
    fun `wait_until returns as soon as the text appears`() {
        // Read 1: not there. Read 2: there. It must stop at 2, not wait out its timeout.
        val reads = mutableListOf<Observation>()
        // Two rows per screen: a page with a single actionable node reads as "nothing actionable yet" (a list
        // still filling in), which is a different verdict from "the text is not there".
        reads += screen(1, "Loading", "Cancel")
        reads += screen(2, "AndroidWifi", "Forget")
        var index = 0
        var now = 1_000L
        val step = DisplayAgentStep(
            planner = { _, _, _ -> DisplayTool.Wait },
            submitter = NoGate(),
            readScreen = { reads.getOrElse(index++) { reads.last() } },
            clock = object : Clock { override fun now(): Long = now },
            // A tick advances the clock and is the only "time" that passes here.
            tick = { now += 250 },
        )
        val result = runBlocking {
            step.waitUntil(
                text = "AndroidWifi",
                gone = false,
                timeoutMs = 10_000,
                view = viewOf(reads.first()),
            )
        }
        assertTrue("it found the text: $result", result is WaitUntilResult.Found)
        assertEquals("two reads, not a timeout", 2, index)
    }

    @Test
    fun `a wait_until that found its text is a finished wait, not a stale read`() {
        // 5f9282f0 review P2-5: as Refresh, four successful waits in a row ended the run as STRANDED.
        val reads = listOf(screen(1, "Loading", "Cancel"), screen(2, "AndroidWifi", "Forget"))
        var index = 0
        var now = 1_000L
        val view = viewOf(reads.first())
        val step = DisplayAgentStep(
            planner = { _, _, _ -> DisplayTool.WaitUntil("AndroidWifi") },
            submitter = NoGate(),
            readScreen = { reads.getOrElse(index++) { reads.last() } },
            clock = object : Clock { override fun now(): Long = now },
            tick = { now += 250 },
        )
        val result = runBlocking {
            step.run(userText = "wait", view = view, actionId = "a1", deadline = now + 60_000, latestStamp = { view.stamp })
        }
        assertEquals(DisplayStepResult.WaitSatisfied, result)
    }

    @Test
    fun `wait_until gives up at its deadline and says so`() {
        var now = 1_000L
        var reads = 0
        val step = DisplayAgentStep(
            planner = { _, _, _ -> DisplayTool.Wait },
            submitter = NoGate(),
            readScreen = { reads++; screen(1, "Loading", "Cancel") },
            clock = object : Clock { override fun now(): Long = now },
            tick = { now += 250 },
        )
        val result = runBlocking {
            step.waitUntil(text = "AndroidWifi", gone = false, timeoutMs = 2_000, view = viewOf(screen(1, "Loading")))
        }
        assertTrue("it timed out rather than hung: $result", result is WaitUntilResult.TimedOut)
        // 2 s at 250 ms a tick is eight reads plus the first look.
        assertTrue("it kept looking: $reads", reads >= 8)
    }

    @Test
    fun `wait_until can wait for something to go away`() {
        var now = 1_000L
        val reads = listOf(screen(1, "Connecting…", "Cancel"), screen(2, "Connected", "Forget"))
        var index = 0
        val step = DisplayAgentStep(
            planner = { _, _, _ -> DisplayTool.Wait },
            submitter = NoGate(),
            readScreen = { reads.getOrElse(index++) { reads.last() } },
            clock = object : Clock { override fun now(): Long = now },
            tick = { now += 250 },
        )
        val result = runBlocking {
            step.waitUntil(text = "Connecting…", gone = true, timeoutMs = 10_000, view = viewOf(reads.first()))
        }
        assertTrue("gone is satisfied when it stops being there: $result", result is WaitUntilResult.Found)
    }

    @Test
    fun `wait_until does not treat a blank display as the text being gone`() {
        // PhoneGo 5283a24 (MIT): after a task is moved between displays, the display is black for a moment. A `gone`
        // wait that answered "gone" there would report a screenshotable success on a screen nobody can read — and
        // the loop would act on it. It keeps looking instead.
        var now = 1_000L
        var reads = 0
        val step = DisplayAgentStep(
            planner = { _, _, _ -> DisplayTool.Wait },
            submitter = NoGate(),
            readScreen = { reads++; screen(1, "Connecting…", "Cancel") },
            clock = object : Clock { override fun now(): Long = now },
            tick = { now += 250 },
            blankRead = { true },
        )
        val result = runBlocking {
            step.waitUntil(text = "Connecting…", gone = true, timeoutMs = 2_000, view = viewOf(screen(1, "Connecting…")))
        }
        assertTrue("a blank frame is not evidence: $result", result is WaitUntilResult.TimedOut)
        assertTrue("it kept looking: $reads", reads >= 8)
    }

    // ---- fixtures ------------------------------------------------------------------------------------------

    private fun screen(generation: Long, vararg labels: String): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 920, displayId = display)
        val elements = labels.mapIndexed { i, label ->
            Element(
                ref = "r$i-$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 920,
                bounds = Bounds(0, i * 80, 600, i * 80 + 60), actionable = true, displayId = display,
            )
        }
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = elements,
        )
    }

    private fun viewOf(observation: Observation): DisplayPlanningView {
        val built = DisplayPlanningView.from(observation, display, pkg)
        // These screens have TEXT rows only, which are not actionable; the wait needs a view, so give it one
        // readable node by adding a button to the same observation.
        if (built != null) return built
        val withButton = observation.copy(
            elements = observation.elements + Element(
                ref = "ok-${observation.generation}", role = ElementRole.BUTTON, label = "Continue",
                pkg = pkg, windowId = 920, bounds = Bounds(0, 900, 600, 980), actionable = true,
                displayId = display,
            ),
        )
        return DisplayPlanningView.from(withButton, display, pkg)!!
    }

    private class NoGate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }
}
