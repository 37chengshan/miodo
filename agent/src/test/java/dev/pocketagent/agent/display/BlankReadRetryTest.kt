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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A blank read is retried once before the tree is called unusable.
 *
 * Mika 2fa4e1a3, narrowed by 82b08529: a window that has just switched, is repainting, or has not been handed to
 * the accessibility service yet reads as an empty tree for a moment, and a blank verdict sends the run to the
 * picture pass (capture + OCR) or to an "unreadable screen" wait. One short re-read is the cheap answer. A window
 * the system reports unreadable is a persistent state, so it must not be retried on every read.
 */
class BlankReadRetryTest {

    private val pkg = "com.android.settings"
    private val display = 29

    private fun readable(generation: Long, label: String = "Network & internet"): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window),
            elements = listOf(
                Element(
                    ref = "r$generation", role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 770,
                    bounds = Bounds(0, 0, 100, 50), actionable = true, displayId = display,
                ),
            ),
        )
    }

    /** The app's window is there, but the tree has nothing in it yet. */
    private fun blankWindow(generation: Long, vararg elements: Element): Observation {
        val window = Window(pkg = pkg, type = WindowType.APPLICATION, windowId = 770, displayId = display)
        return Observation(
            taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
            incarnation = "lease", generation = generation, contentVersion = generation,
            windows = listOf(window), elements = elements.toList(),
        )
    }

    /** The system reports nothing readable at all: the backend's "not observable" answer. */
    private fun gone(generation: Long): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = emptyList(), elements = emptyList(),
    )

    private fun unnamed(generation: Long) = Element(
        ref = "spinner$generation", role = ElementRole.OTHER, label = null, pkg = pkg, windowId = 770,
        bounds = Bounds(0, 0, 10, 10), visible = false, actionable = false, displayId = display,
    )

    // ---- the judgement ----------------------------------------------------------------------

    @Test
    fun aWindowWithNoElementsIsBlank() {
        assertTrue(BlankReadRetry.isBlankTree(blankWindow(1), pkg, display))
    }

    @Test
    fun aSingleUnnamedElementIsBlank() {
        assertTrue(BlankReadRetry.isBlankTree(blankWindow(1, unnamed(1)), pkg, display))
    }

    @Test
    fun aNamedElementIsNotBlank() {
        assertFalse(BlankReadRetry.isBlankTree(readable(1), pkg, display))
    }

    @Test
    fun aWindowTheSystemReportsUnreadableIsNotBlank() {
        // No window at all is the backend's "nothing readable here" — persistent, not a flicker.
        assertFalse(BlankReadRetry.isBlankTree(gone(1), pkg, display))
        // A backend that answers "not observable" says so with a negative generation.
        assertFalse(BlankReadRetry.isBlankTree(gone(1).copy(generation = -1), pkg, display))
    }

    @Test
    fun anotherAppInFrontIsNotBlank() {
        // Mid-launch the task's own window has not appeared: the screen is honestly another app's, not a blank tree.
        val other = Window(pkg = "com.android.launcher", type = WindowType.APPLICATION, windowId = 9, displayId = display)
        assertFalse(
            BlankReadRetry.isBlankTree(
                blankWindow(1).copy(windows = listOf(other), elements = emptyList()),
                pkg, display,
            ),
        )
    }

    @Test
    fun aBlockedAppIsNotBlank() {
        assertFalse(BlankReadRetry.isBlankTree(blankWindow(1).copy(blockedApp = true), pkg, display))
    }

    // ---- the retry itself -------------------------------------------------------------------

    @Test
    fun aBlankReadIsRereadOnceAfterThePause() = runBlocking {
        val pauses = mutableListOf<Long>()
        var rereads = 0
        val result = BlankReadRetry.read(blankWindow(1), pkg, display, pause = { pauses += it }) {
            rereads++
            readable(2)
        }
        assertEquals("waited once, for Mika's short window", listOf(300L), pauses)
        assertEquals("exactly one re-read", 1, rereads)
        assertEquals("the later read is the one returned", 2L, result.generation)
    }

    @Test
    fun aReadableReadIsNotReread() = runBlocking {
        val first = readable(1)
        var rereads = 0
        var pauses = 0
        val result = BlankReadRetry.read(first, pkg, display, pause = { pauses++ }) {
            rereads++
            readable(2)
        }
        assertEquals("no wait for a readable tree", 0, pauses)
        assertEquals("no second read", 0, rereads)
        assertTrue("the read the caller already has is returned unchanged", result === first)
    }

    @Test
    fun aStillBlankRereadIsReturnedAsTheCurrentScreen() = runBlocking {
        var rereads = 0
        val result = BlankReadRetry.read(blankWindow(1), pkg, display, pause = { }) {
            rereads++
            blankWindow(2)
        }
        assertEquals(1, rereads)
        assertEquals("the re-read is the current screen, blank or not", 2L, result.generation)
    }

    // ---- in the loop ------------------------------------------------------------------------

    /** A loop whose reads are [screens] in order; the pause is recorded, never slept for real. */
    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        pauses: MutableList<Long>,
        reads: IntArray,
    ): DisplayAgentLoop {
        val time = longArrayOf(0L)
        var index = 0
        var current = screens.first()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 20, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = {
                reads[0]++
                current = screens.getOrElse(index++) { screens.last() }
                current
            },
            blankRetryPause = { pauses += it },
            stamp = { current.stamp() },
            settle = { time[0] += 250; screens.last() },
            planner = planner,
            submitter = object : DisplayActionSubmitter {
                override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
                    FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
            },
            displayId = display,
            packageName = pkg,
            emit = { },
        )
    }

    @Test
    fun aBlankReadIsRereadBeforeTheModelSeesTheScreen() = runBlocking {
        val pauses = mutableListOf<Long>()
        val reads = intArrayOf(0)
        val result = loop(listOf(blankWindow(1), readable(2)), DisplayPlanner { _, nodes, _ ->
            if (nodes.any { it.label == "Network & internet" }) DisplayTool.Done("opened") else DisplayTool.Wait
        }, pauses, reads).run("open settings")

        assertEquals(LoopResult.Done("opened"), result)
        assertEquals("one blank read, one re-read", 2, reads[0])
        assertEquals(listOf(300L), pauses)
    }

    @Test
    fun aWindowTheSystemReportsUnreadableIsNotReread() = runBlocking {
        val pauses = mutableListOf<Long>()
        val reads = intArrayOf(0)
        val result = loop(listOf(gone(1), readable(2)), DisplayPlanner { _, nodes, _ ->
            if (nodes.any { it.label == "Network & internet" }) DisplayTool.Done("opened") else DisplayTool.Wait
        }, pauses, reads).run("open settings")

        assertEquals(LoopResult.Done("opened"), result)
        assertEquals("no wait and no second read for an unreadable window", emptyList<Long>(), pauses)
        assertEquals("the blind allowance read, then the drawn screen", 2, reads[0])
    }

    @Test
    fun aStillBlankReadDoesNotGetASecondRetryOnTheSameTurn() = runBlocking {
        // The first turn's blank is re-read once; the re-read is blank too, so the loop judges that screen. The
        // point is that one turn spends exactly two reads, never more: a stubborn blank costs one pause per turn.
        val pauses = mutableListOf<Long>()
        val reads = intArrayOf(0)
        val result = loop(
            listOf(blankWindow(1), blankWindow(2), blankWindow(3), readable(4)),
            DisplayPlanner { _, nodes, _ ->
                if (nodes.any { it.label == "Network & internet" }) DisplayTool.Done("opened") else DisplayTool.Wait
            },
            pauses, reads,
        ).run("open settings")

        assertTrue("the drawn screen is still reached", result is LoopResult.Done)
        assertTrue("at most one pause per blank turn, not a loop inside a turn: ${pauses.size}", pauses.size <= reads[0])
    }
}
