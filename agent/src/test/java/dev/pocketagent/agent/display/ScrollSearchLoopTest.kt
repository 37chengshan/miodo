package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c14: `scroll_to` really scrolls until it sees the thing — inside **one** model turn.
 *
 * The measured problem: the tool's description promised "scroll until it is visible, reading after every swipe", and
 * the implementation swiped **once** and returned, ignoring `max_swipes`. Every swipe therefore cost a model call
 * (about eight seconds each), and a search that did not find anything was still recorded as a completed step.
 *
 * The shape now is [ScreenSearch.scrollTo]'s own: read → found? → swipe → settle → read, bounded by `max_swipes` and by
 * the screen no longer moving. Each swipe still goes through the same submitter (and so the same gate), each iteration
 * still runs the device gate and Stop, and a popup or a package change ends the search and hands the turn back.
 */
class ScrollSearchLoopTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun element(ref: String, label: String, role: ElementRole = ElementRole.LIST_ITEM) = Element(
        ref = ref, role = role, label = label, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = display,
    )

    /** One screen: a scrollable container and whatever rows it shows. */
    private fun screen(
        generation: Long,
        labels: List<String>,
        pkgOverride: String? = null,
        /** A dialog of another package drawn over the app (a permission prompt), when set. */
        overlayPkg: String? = null,
    ) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = display,
        windows = listOf(
            Window(pkgOverride ?: pkg, WindowType.APPLICATION, windowId = 7, displayId = display),
        ) + listOfNotNull(
            overlayPkg?.let { Window(it, WindowType.SYSTEM, windowId = 8, displayId = display) },
        ),
        elements = listOf(
            // The container: scrollable, and the biggest thing on the screen.
            Element(
                "list", ElementRole.OTHER, null, pkg = pkgOverride ?: pkg, windowId = 7,
                bounds = Bounds(0, 0, 1000, 2000), actionable = true, displayId = display, scrollable = true,
            ),
        ) + labels.mapIndexed { i, label ->
            element("r$i", label)
        } + listOfNotNull(
            overlayPkg?.let {
                Element("ok", ElementRole.BUTTON, "Allow", pkg = it, windowId = 8,
                    bounds = Bounds(0, 100, 500, 200), actionable = true, displayId = display)
            },
        ),
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        var state: TaskState = TaskState.COMPLETED

        /** From this submission on, the gate refuses with this reason. */
        var refuseFrom: Pair<Int, String>? = null

        /** Only the accessibility scroll is refused; a finger still moves the page. */
        var scrollOnly = false

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            refuseFrom?.let { (from, reason) ->
                if (submissions.size >= from && (!scrollOnly || request.params is ActionParams.Scroll)) {
                    return FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, reason))
                }
            }
            return FlowResult(state, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private fun search(
        frames: List<Observation>,
        maxSwipes: Int = 6,
        direction: ScrollDirection = ScrollDirection.FORWARD,
        answer: DisplayTool = DisplayTool.ScrollTo("Needle", maxSwipes, direction),
        gate: Gate = Gate(),
        blank: (Observation) -> Boolean = { false },
    ): SearchRun {
        var capture = 0
        var current = frames.first()
        var answered = false
        var plannerCalls = 0
        val steps = mutableListOf<String>()
        val told = mutableListOf<String>()
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                plannerCalls++
                told += userText
                if (answered) return DisplayTool.Done("finished")
                answered = true
                return answer
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 10, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { current = frames.getOrElse(capture++) { frames.last() }; current },
            stamp = { current.stamp() },
            settle = { current = frames.getOrElse(capture++) { frames.last() }; current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            blankFrame = blank,
            emit = { event ->
                if (event is dev.pocketagent.agent.StepEvent.Appended) steps += event.text
            },
        )
        return SearchRun(loop, gate, { plannerCalls }, steps, told)
    }

    private class SearchRun(
        val loop: DisplayAgentLoop,
        val gate: Gate,
        val plannerCalls: () -> Int,
        val steps: MutableList<String>,
        val told: List<String>,
    )

    // ---- 1. it keeps swiping until the text appears, in one model turn -----------------------------------

    @Test
    fun itScrollsUntilTheTextAppearsWithoutAskingTheModelAgain() = kotlinx.coroutines.runBlocking {
        // Three screens: the needle is on the third. The model is asked exactly once, and the loop swipes twice.
        val frames = listOf(
            screen(1, listOf("Alpha", "Beta")),
            screen(2, listOf("Gamma", "Delta")),
            screen(3, listOf("Epsilon", "Needle")),
        )
        val run = search(frames)

        val result = run.loop.run("find the needle")

        assertEquals("one model call, not one per swipe", 2, run.plannerCalls())
        assertEquals("two swipes", 2, run.gate.submissions.size)
        assertTrue("each swipe is a scroll in the asked direction",
            run.gate.submissions.all { (it.params as? ActionParams.Scroll)?.direction == "forward" })
        // Found: the run goes on, and the step is recorded — the only case that earns a completed step.
        assertTrue("it does not hand back: $result", result !is LoopResult.HandedBack)
    }

    @Test
    fun itStopsWhenTheScreenStopsMovingAndSaysItReachedTheEnd() = kotlinx.coroutines.runBlocking {
        // The needle never appears and the screen repeats: that is the end of the list, and more swipes are pointless.
        val frames = listOf(
            screen(1, listOf("Alpha")),
            screen(2, listOf("Beta")),
            screen(3, listOf("Beta")),
            screen(4, listOf("Beta")),
        )
        val run = search(frames, maxSwipes = 12)

        val result = run.loop.run("find the needle")

        assertTrue("it stops well short of max_swipes", run.gate.submissions.size < 12)
        // The model is told, so the next turn differs from this one.
        assertTrue("the run goes on with an answer to the model", result !is LoopResult.HandedBack)
    }

    @Test
    fun itStopsAtMaxSwipes() = kotlinx.coroutines.runBlocking {
        // A list that keeps producing new rows forever: bounded by the tool's own max_swipes.
        val frames = (1..20L).map { screen(it, listOf("row$it")) }
        val run = search(frames, maxSwipes = 3)

        run.loop.run("find the needle")

        assertEquals("exactly the budget", 3, run.gate.submissions.size)
    }

    @Test
    fun aBackwardSearchScrollsBackward() = kotlinx.coroutines.runBlocking {
        val frames = (1..6L).map { screen(it, listOf("row$it")) }
        val run = search(frames, maxSwipes = 2, direction = ScrollDirection.BACKWARD)

        run.loop.run("look up")

        assertTrue(run.gate.submissions.isNotEmpty())
        assertTrue(
            "the direction reaches the gate: ${run.gate.submissions.map { it.params }}",
            run.gate.submissions.all { (it.params as? ActionParams.Scroll)?.direction == "backward" },
        )
    }

    // ---- 2. every swipe still goes through the gate ------------------------------------------------------

    @Test
    fun aRefusedSwipeStopsTheSearchInsteadOfRetrying() = kotlinx.coroutines.runBlocking {
        // The gate refuses the scroll (a torn-down display, a stale node). Retrying it blindly would be the "keep
        // swiping a screen nothing will move" loop; the search stops and hands the turn back.
        val gate = Gate().apply { state = TaskState.HANDOFF }
        val frames = (1..8L).map { screen(it, listOf("row$it")) }
        val run = search(frames, gate = gate)

        run.loop.run("find the needle")

        assertEquals("one attempt, then stop", 1, gate.submissions.size)
    }

    // ---- 3. a package change ends the search ------------------------------------------------------------

    @Test
    fun aDifferentAppInFrontEndsTheSearchRatherThanScrollingIt() = kotlinx.coroutines.runBlocking {
        // Mid-search the front becomes another app. Scrolling it would move a screen this task may not touch; the
        // loop's own refusal (OTHER_APP_IN_FRONT) is what must happen, not more swipes.
        val frames = listOf(
            screen(1, listOf("Alpha")),
            screen(2, listOf("Beta")),
            screen(3, listOf("Foreign"), pkgOverride = "com.example.other"),
            screen(4, listOf("Foreign"), pkgOverride = "com.example.other"),
        )
        val run = search(frames, maxSwipes = 8)

        val result = run.loop.run("find the needle")

        // Two swipes, not one: the change is invisible until the read after the second gesture, which is exactly the
        // "read after you move" rule. What must hold is that it stops *there* rather than spending the budget on a
        // screen this task may not touch.
        assertTrue("it stops at the change, not at the budget: ${run.gate.submissions.size}",
            run.gate.submissions.size < 8)
        assertEquals(
            "and the run reports the other app, not a failed search",
            LoopHandback.OTHER_APP_IN_FRONT,
            (result as LoopResult.HandedBack).reason,
        )
    }

    // ---- 4. only finding it earns a step ----------------------------------------------------------------

    @Test
    fun findingItAppendsExactlyOneStepHoweverManySwipesItTook() = kotlinx.coroutines.runBlocking {
        // The spec's rule, and the reason the old code was wrong: ten swipes are ten gestures, not ten completed
        // steps. The owner reads one line for the search, and it is the one that succeeded.
        val frames = (1..4L).map { screen(it, listOf("row$it")) } + screen(5, listOf("Needle"))
        val run = search(frames, maxSwipes = 8)

        run.loop.run("find the needle")

        assertEquals("four swipes before the fifth screen had it", 4, run.gate.submissions.size)
        assertEquals("one step, not one per swipe: ${run.steps}", 1, run.steps.size)
        assertTrue("and it is the search that found it: ${run.steps}", run.steps.single().contains("Needle"))
    }

    @Test
    fun aSearchThatFindsNothingAppendsNoStep() = kotlinx.coroutines.runBlocking {
        // A search that found nothing is not progress. It used to be recorded as a completed step, which told the
        // owner and the model that something had been achieved on a screen nothing had happened to.
        val frames = listOf(screen(1, listOf("Alpha")), screen(2, listOf("Alpha")))
        val run = search(frames, maxSwipes = 8)

        run.loop.run("find the needle")

        assertTrue("no step for a search that failed: ${run.steps}", run.steps.isEmpty())
    }

    // ---- 5. a popup mid-search hands back instead of swiping it ------------------------------------------

    @Test
    fun aPopupOverTheSearchStopsItRatherThanSwipingThePopup() = kotlinx.coroutines.runBlocking {
        // A dialog of another package is drawn over the app. Swiping it would act on a window this run may not
        // touch; the search stops and the loop decides (its own refusal path is what says so).
        val frames = listOf(
            screen(1, listOf("Alpha")),
            screen(2, listOf("Beta")),
            screen(3, listOf("Allow?"), overlayPkg = "com.android.permissioncontroller"),
        )
        val run = search(frames, maxSwipes = 8)

        run.loop.run("find the needle")

        assertTrue("it stops instead of swiping the popup: ${run.gate.submissions.size}",
            run.gate.submissions.size < 8)
        // Every swipe that did happen was aimed at the app's own window, never the popup's.
        assertTrue(
            "no swipe is aimed at the overlay: ${run.gate.submissions.map { it.target.pkg }}",
            run.gate.submissions.all { it.target.pkg == pkg },
        )
    }

    // ---- 6. max_swipes bounds the gestures, not the model's turns ---------------------------------------

    @Test
    fun manySwipesAreStillOneModelTurn() = kotlinx.coroutines.runBlocking {
        // The measured complaint: every swipe used to be a model call (about eight seconds). The search spends its
        // swipes inside one turn, so a long list costs gestures and wall time, not calls.
        val frames = (1..10L).map { screen(it, listOf("row$it")) }
        val run = search(frames, maxSwipes = 6)

        run.loop.run("find the needle")

        assertEquals("six gestures", 6, run.gate.submissions.size)
        assertEquals("and one decision: the first call is the search, the second is the loop asking again after it",
            2, run.plannerCalls())
    }

    // ---- 7. what must not be mistaken for the end of the list ------------------------------------------

    @Test
    fun aPageStillSlidingIsNotTheEndOfTheList() = kotlinx.coroutines.runBlocking {
        val frames = listOf(
            screen(1, listOf("Alpha")), screen(2, listOf("Alpha")), screen(3, listOf("Alpha")), screen(4, listOf("Needle")),
        )
        val run = search(frames)
        run.loop.run("find the needle")
        assertEquals("one swipe, read until it moved", 1, run.gate.submissions.size)
        assertEquals("and found: " + run.steps, 1, run.steps.size)
    }

    @Test
    fun aBlankFrameBetweenTwoPagesIsNotTheEndOfTheList() = kotlinx.coroutines.runBlocking {
        val frames = listOf(screen(1, listOf("Alpha")), screen(2, listOf("dark")), screen(3, listOf("Needle")))
        val run = search(frames, blank = { it.generation == 2L })
        run.loop.run("find the needle")
        assertEquals("found after the blank frame: " + run.steps, 1, run.steps.size)
        assertEquals("and nothing was swiped on the strength of a dark frame", 1, run.gate.submissions.size)
    }

    @Test
    fun aRefusalThatIsNotAboutScrollingEndsTheRunAsItDoesForAnyAction() = kotlinx.coroutines.runBlocking {
        val gate = Gate().apply { refuseFrom = 2 to "stale_epoch" }
        val run = search((1..8L).map { screen(it, listOf("row$it")) }, gate = gate)
        val result = run.loop.run("find the needle")
        assertEquals("nothing is tried after it", 2, gate.submissions.size)
        assertTrue("the run stops, it is not told to try something else: $result", result is LoopResult.HandedBack)
    }

    @Test
    fun aListThatRefusesTheScrollIsMovedByFinger() = kotlinx.coroutines.runBlocking {
        val gate = Gate().apply { refuseFrom = 2 to "scroll_failed"; scrollOnly = true }
        val frames = (1..4L).map { screen(it, listOf("row$it")) } + screen(5, listOf("Needle"))
        val run = search(frames, gate = gate)
        run.loop.run("find the needle")
        assertEquals("found: " + run.steps, 1, run.steps.size)
        val kinds = gate.submissions.map { it.params::class.simpleName }
        assertEquals("a refused scroll is not asked for again", listOf("Scroll", "Scroll"), kinds.filter { it == "Scroll" })
        assertTrue("the finger goes on: $kinds", kinds.last() == "Swipe")
        val down = gate.submissions.last().params as ActionParams.Swipe
        assertTrue("further down the page: $down", down.fromY > down.toY)
    }

    @Test
    fun aFingerThatMovesNothingIsTheEndOfTheList() = kotlinx.coroutines.runBlocking {
        val gate = Gate().apply { refuseFrom = 2 to "scroll_failed"; scrollOnly = true }
        val frames = listOf(screen(1, listOf("Alpha"))) + (2..40L).map { screen(it, listOf("Last")) }
        val run = search(frames, gate = gate)
        val result = run.loop.run("find the needle")
        assertTrue("not handed to the owner: $result", result is LoopResult.Done)
        assertTrue("the model is told the list ended: " + run.told.last(), run.told.last().contains("the list has ended"))
        assertEquals("one finger swipe was enough to know", 1, gate.submissions.count { it.params is ActionParams.Swipe })
    }
}
