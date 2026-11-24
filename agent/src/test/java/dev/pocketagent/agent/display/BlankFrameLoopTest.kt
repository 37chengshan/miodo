package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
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
 * What the loop does with a display that is drawing nothing — PhoneGo 5283a24 (MIT), adapted.
 *
 * The moment after a task is moved between displays is a black frame. The old loop read it as "a screen with no
 * window", spent its blind allowance on it (3 s mid-run, 12 s on a cold start) and reported that it could not read
 * the screen — on a run that was about to continue on a working display. These replays pin the two halves of the
 * fix: a blank read is never handed to the planner, and it does not spend the allowance that a real blank is for.
 */
class BlankFrameLoopTest {

    private val pkg = "com.example.shop"
    private val display = 6

    private fun readable(generation: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element(
                ref = "row$generation", role = ElementRole.BUTTON, label = "商品页面", pkg = pkg,
                windowId = 7, bounds = Bounds(0, 0, 50, 50), actionable = true, displayId = display,
            ),
        ),
    )

    /** What a virtual display looks like when the app's task has left it: no window, nothing on it. */
    private fun blankDisplay(generation: Long) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100, displayId = display,
        incarnation = "lease", generation = generation, contentVersion = generation,
        windows = emptyList(), elements = emptyList(),
    )

    /** One planner that is both a DisplayPlanner and a TextScreenPlanner, as the production adapter is. */
    private class TextAndTreePlanner(private val next: suspend () -> DisplayTool) :
        DisplayPlanner, TextScreenPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = next()
        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ) = next()
    }

    private class Gate : DisplayActionSubmitter {
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp) =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
    }

    private class Blanks : LoopObserver {
        var blankReads = 0
        override fun onBlank(step: Int) {
            blankReads++
        }
    }

    /**
     * A loop whose clock advances by [perReadMs] on every `settle()` — i.e. every re-read — so "how long it was
     * blank" is the test's number rather than a wall-clock wait.
     */
    private fun loop(
        screens: List<Observation>,
        planner: DisplayPlanner,
        perReadMs: Long,
        observer: LoopObserver = LoopObserver.NONE,
        blankFrame: (Observation) -> Boolean = { it.windows.isEmpty() },
        escape: (() -> EscapedApp.Verdict)? = null,
        turns: Int = 40,
        ocrFallback: ((Observation) -> DisplayPlanningView?)? = null,
        ocrFallbackForPackages: (suspend (Observation, Set<String>) -> DisplayPlanningView?)? = null,
    ): DisplayAgentLoop {
        val time = longArrayOf(0L)
        var current = screens.first()
        var index = 0
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = turns, maxDurationMs = 600_000L),
            observer = observer,
            clock = object : Clock { override fun now(): Long = time[0] },
            route = null,
            observe = { current = screens.getOrElse(index++) { screens.last() }; current },
            stamp = { current.stamp() },
            settle = { time[0] += perReadMs; current },
            planner = planner,
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            blankFrame = blankFrame,
            watchForEscape = escape,
            ocrFallback = ocrFallback,
            ocrFallbackForPackages = ocrFallbackForPackages,
        )
    }

    @Test
    fun `a persistent blank display ends as the protected verdict after the cap`() {
        // The FLAG_SECURE problem: its own capture is black, so a page that stays black must not be waited on
        // forever, and it must not lose the "protected screen" verdict either. Three blank reads is the hard bound.
        val observer = Blanks()
        var planned = 0
        val result = runBlocking {
            loop(
                screens = List(40) { blankDisplay(it + 1L) },
                planner = { _, _, _ -> planned++; DisplayTool.Wait },
                perReadMs = 750,
                observer = observer,
            ).run("open the shop")
        }
        assertEquals(
            "the pre-port verdict for a flat capture is given back",
            LoopHandback.PROTECTED_SCREEN,
            (result as LoopResult.HandedBack).reason,
        )
        assertEquals("the model never saw a frame nobody could read", 0, planned)
        assertEquals("one detection and two re-captures, then the verdict", MAX_BLANK_READS, observer.blankReads)
    }

    @Test
    fun `the blank stretch is bounded by time even when reads are rare`() {
        // A capture can take a while, so the read cap alone does not bound wall time. Five seconds a read: the
        // second blank read is already past the three-second allowance, and the run is handed back there.
        val observer = Blanks()
        val result = runBlocking {
            loop(
                screens = List(40) { blankDisplay(it + 1L) },
                planner = { _, _, _ -> DisplayTool.Wait },
                perReadMs = 5_000,
                observer = observer,
            ).run("open the shop")
        }
        assertEquals(LoopHandback.PROTECTED_SCREEN, (result as LoopResult.HandedBack).reason)
        assertEquals("the time bound fired before the read cap", 2, observer.blankReads)
    }

    @Test
    fun `a short blank stretch recovers and the run continues`() {
        // Two blank reads (1.5 s) is well inside the bound: the display starts drawing again and the model is asked
        // on the recovered screen, not on the black one.
        val screens = listOf(readable(1), blankDisplay(2), blankDisplay(3), readable(9))
        var plans = 0
        val loop = loop(
            screens = screens,
            // The first readable screen is not the answer: the run keeps going and meets the blank stretch.
            planner = { _, _, _ -> if (++plans == 1) DisplayTool.Wait else DisplayTool.Done("opened") },
            perReadMs = 750,
        )
        val result = runBlocking { loop.run("open the shop") }
        assertTrue("the run survived a transient blank: $result", result is LoopResult.Done)
        assertEquals("the model was asked twice, once per readable screen", 2, plans)
    }

    @Test
    fun `a pull that worked drops the screen read before it`() {
        // The app jumped to the owner's screen during an action: the settled read is empty (the display it left),
        // and a guard pulls the task back on the next turn. Everything read before the pull was read from a display
        // the app is no longer on, so the loop must read again instead of planning against it.
        var observed = 0
        var current = readable(1)
        var guardCalls = 0
        val screens = mutableListOf<Observation>()
        var plans = 0
        val planner = DisplayPlanner { _, nodes, _ ->
            if (++plans == 1) {
                current = blankDisplay(2) // the display after the task left it
                DisplayTool.Tap(checkNotNull(nodes.first { it.ref != null }.ref))
            } else {
                DisplayTool.Done("opened")
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 5, maxDurationMs = 600_000L),
            clock = object : Clock { override fun now(): Long = 0L },
            route = null,
            observe = {
                observed++
                current = if (observed == 1) readable(1) else readable(9)
                screens += current
                current
            },
            stamp = { current.stamp() },
            settle = { blankDisplay(3) },
            planner = planner,
            submitter = Gate(),
            displayId = display,
            packageName = pkg,
            emit = { },
            // The first turn has nothing to pull; after the action the guard pulls once. Stated as the mechanism
            // the product uses: EscapedApp judges a listing, the caller moves the task, the loop re-reads.
            watchForEscape = {
                if (++guardCalls == 2) {
                    val guard = EscapedApp(pkg = pkg, ownDisplay = display)
                    val roots = listOf(dev.pocketagent.m0c.display.TaskMove.RootTask(154, 0, pkg))
                    val verdict = guard.judge(roots)
                    check(verdict is EscapedApp.Verdict.PullBack) { "the listing is an escape: $verdict" }
                    current = readable(9)
                    EscapedApp.Verdict.Moved(verdict.taskId)
                } else {
                    EscapedApp.Verdict.Fine
                }
            },
        )
        val result = runBlocking { loop.run("open the shop") }
        assertTrue("the run finished on the pulled-back screen: $result", result is LoopResult.Done)
        assertEquals("read once before the action, once after the pull", 2, observed)
    }

    @Test
    fun `a fallback that returns no view is not asked twice`() {
        // J4: the package-aware fallback returned null (no readable text), and the loop fell through to the
        // single-package one — a second capture and a second OCR pass, whose outcome overwrote the first one's reason.
        var packageCalls = 0
        var singleCalls = 0
        val screens = List(6) { generation ->
            Observation(
                taskId = "t", epoch = 1, capturedAt = generation * 100L, displayId = display,
                incarnation = "lease", generation = generation + 1L, contentVersion = generation + 1L,
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
                elements = emptyList(),   // a window with no tree: the picture route is what would answer
            )
        }
        var index = 0
        var current = screens.first()
        val time = longArrayOf(0L)
        val result = runBlocking {
            DisplayAgentLoop(
                budget = LoopBudget(maxTurns = 6, maxDurationMs = 600_000L),
                clock = object : Clock { override fun now(): Long = time[0] },
                route = null,
                observe = { current = screens.getOrElse(index++) { screens.last() }; current },
                stamp = { current.stamp() },
                settle = { time[0] += 750; current },
                // A planner that is also a TextScreenPlanner: the OCR route is only reachable for one.
                planner = TextAndTreePlanner { DisplayTool.Done("nothing to do") },
                submitter = Gate(),
                displayId = display,
                packageName = pkg,
                emit = { },
                blankFrame = { false },
                // A page the tree cannot describe and the picture cannot read either.
                ocrFallbackForPackages = { _, _ -> packageCalls++; null },
                ocrFallback = { singleCalls++; null },
            ).run("look")
        }
        assertEquals("one capture per read, never two", packageCalls, singleCalls + packageCalls)
        assertTrue("the package-aware fallback ran at least once", packageCalls > 0)
        assertEquals("the single-package fallback is never a second pass", 0, singleCalls)
        assertTrue("and the run still ends honestly: $result", result is LoopResult.Done || result is LoopResult.HandedBack)
    }
}
