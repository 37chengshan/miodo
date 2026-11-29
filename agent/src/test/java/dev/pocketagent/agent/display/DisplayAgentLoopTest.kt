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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-MB-S4: the general agent loop, replayed off-device.
 *
 * "脱敏回放" — the observations below are the shapes a real Settings screen produces (a list of labelled
 * rows, one of them actionable), with the labels and refs chosen to reproduce the three ways a model
 * proposal can go stale between "read the screen" and "act on it":
 *
 *  1. it names a ref from an observation that has since been replaced;
 *  2. it names a ref that two elements share, so it cannot be resolved to one of them;
 *  3. it names a ref whose element was relabelled in between ("Wi-Fi" turned into "Wi‑Fi"), so acting on it
 *     would touch something the model did not choose.
 *
 * In all three the loop must refuse to submit anything — a wrong tap here is a tap on a real phone — and it
 * must still hand the task back instead of spinning.
 */
class DisplayAgentLoopTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun element(
        ref: String,
        label: String?,
        role: ElementRole = ElementRole.BUTTON,
        actionable: Boolean = true,
        windowId: Int = 7,
    ) = Element(
        ref = ref,
        role = role,
        label = label,
        pkg = pkg,
        windowId = windowId,
        bounds = Bounds(0, 0, 50, 50),
        actionable = actionable,
        displayId = display,
    )

    private fun snapshot(
        generation: Long,
        elements: List<Element>,
        windows: List<Window> = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        contentVersion: Long = generation,
    ) = Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = generation * 100,
        generation = generation,
        contentVersion = contentVersion,
        incarnation = "lease",
        displayId = display,
        windows = windows,
        elements = elements,
    )

    /** The three-row Settings screen the replay starts from. */
    private fun settings(generation: Long = 1L, wifiLabel: String = "Internet") = snapshot(
        generation,
        listOf(
            element("net", "Network & internet"),
            element("wifi", wifiLabel),
            element("bt", "Bluetooth"),
            element("about", "About phone"),
        ),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        var result = FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return result
        }
    }

    private fun loop(
        observations: List<Observation>,
        planner: DisplayPlanner,
        gate: Gate,
        budget: LoopBudget = LoopBudget(),
        route: List<String>? = null,
        // Before `now` so the existing trailing-lambda call sites keep binding to the clock, not to this.
        observer: LoopObserver = LoopObserver.NONE,
        now: () -> Long = { 0L },
    ): DisplayAgentLoop {
        var index = 0
        var current = observations.first()
        val first = current
        return DisplayAgentLoop(
            budget = budget,
            observer = observer,
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now()
            },
            route = route,
            observe = {
                // Each capture advances the script; the last frame repeats, like a screen that stopped moving.
                current = observations.getOrElse(index++) { observations.last() }
                current
            },
            // A peek at what the backend currently holds — it does not capture anything.
            stamp = { current.stamp() },
            settle = { observations.last() },
            planner = planner,
            submitter = gate,
            displayId = first.displayId,
            packageName = first.windows.single().pkg,
            emit = { },
        )
    }

    // --- the three replays -----------------------------------------------------------------------------

    @Test
    fun aRefFromTheReplacedObservationIsNeverSubmitted() = kotlinx.coroutines.runBlocking {
        // The model read generation 1 and answers "tap net" — by the time the answer arrives the screen has
        // been re-read as generation 2, where a ref minted for generation 1 means nothing.
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Tap("net") }
        val result = loop(listOf(settings(1), settings(2), settings(3)), planner, gate).run("check wifi")

        assertTrue("nothing may be tapped", gate.submissions.isEmpty())
        assertTrue("the run is handed back, not spun", result is LoopResult.HandedBack)
    }

    @Test
    fun aRefTwoElementsShareIsNotActionable() = kotlinx.coroutines.runBlocking {
        // Two rows carry the same accessibility ref (a real ListView reuses ids per row template). The view
        // must not offer either of them, and a proposal that names the shared ref cannot be resolved.
        val duplicated = snapshot(
            1,
            listOf(
                element("row", "Network & internet"),
                element("row", "Bluetooth"),
                element("about", "About phone"),
            ),
        )
        val gate = Gate()
        val planner = DisplayPlanner { _, nodes, _ ->
            // The model can only name a ref it was shown; none of the duplicates has one.
            assertTrue(nodes.none { it.ref != null && it.label == "Network & internet" })
            DisplayTool.Tap("row")
        }
        val result = loop(listOf(duplicated, duplicated, duplicated), planner, gate).run("check wifi")

        assertTrue(gate.submissions.isEmpty())
        assertTrue(result is LoopResult.HandedBack)
    }

    @Test
    fun aRefWhoseElementWasRelabelledIsNotSubmitted() = kotlinx.coroutines.runBlocking {
        // "Wi‑Fi" (the phone's own typography) replaces "Internet" between the moment the model read the
        // screen and the moment it answered. Acting anyway would touch a row the model never saw: the answer
        // is discarded and the screen read again.
        val gate = Gate()
        var current = settings(1, "Internet")
        var named: String? = null
        val planner = DisplayPlanner { _, nodes, _ ->
            // The model reads the row while it is still called "Internet"…
            named = named ?: nodes.firstOrNull { it.label?.startsWith("Internet") == true }?.ref
            // …and the phone relabels it before the answer arrives (a real repaint, not a test artefact).
            current = settings(2, "Wi‑Fi")
            DisplayTool.Tap(checkNotNull(named))
        }
        val run = DisplayAgentLoop(
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 0L
            },
            observe = { current },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
        )
        val result = run.run("check wifi")

        assertTrue("a relabelled node must not be acted on", gate.submissions.isEmpty())
        assertTrue(result is LoopResult.HandedBack)
    }

    // --- the loop itself ---------------------------------------------------------------------------------

    @Test
    fun eachActionAppendsExactlyOneStepAndTheLoopSubmitsOnce() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        var taps = 0
        val events = mutableListOf<dev.pocketagent.agent.StepEvent>()
        val plan = listOf("打开设置", "查看 Wi-Fi")
        var index = 0
        var current = settings(1)
        val frames = listOf(settings(1), settings(2))
        val run = DisplayAgentLoop(
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 0L
            },
            route = plan,
            observe = {
                current = frames.getOrElse(index++) { frames.last() }
                current
            },
            stamp = { current.stamp() },
            settle = { settings(2) },
            // One tap, then the model has its answer: a second tap would be a second real tap on the phone.
            planner = DisplayPlanner { _, nodes, _ ->
                if (taps++ == 0) DisplayTool.Tap(checkNotNull(nodes[1].ref)) else DisplayTool.Done("连的是 AndroidWifi")
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { events += it },
        )
        val result = run.run("打开设置看看连的是哪个 Wi-Fi")

        assertEquals(1, gate.submissions.size)
        assertTrue(result is LoopResult.Done)
        // A known route is planned once; the one action the loop performed is appended once.
        assertEquals(1, events.count { it is dev.pocketagent.agent.StepEvent.Planned })
        assertEquals(1, events.count { it is dev.pocketagent.agent.StepEvent.Appended })
    }

    @Test
    fun theTurnBudgetHandsBackInsteadOfRunningForever() = kotlinx.coroutines.runBlocking {
        // A model that keeps saying "wait" costs a call each time: the budget is what ends it.
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Wait }
        // A screen that changes every turn (a list being scrolled): the only thing that can end this is the budget.
        val frames = (1L..8L).map { settings(it, "Wi-Fi $it") }
        val result = loop(frames, planner, gate, budget = LoopBudget(maxTurns = 3)).run("wait")

        assertTrue(gate.submissions.isEmpty())
        assertTrue(result is LoopResult.HandedBack)
        assertEquals(LoopHandback.TURNS, (result as LoopResult.HandedBack).reason)
    }

    @Test
    fun threeIdenticalObservationsHandBackEarly() = kotlinx.coroutines.runBlocking {
        // The screen stopped changing: waiting longer cannot help, and every further call costs money.
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Wait }
        val result = loop(listOf(settings(1)), planner, gate).run("wait")

        assertEquals(LoopHandback.STRANDED, (result as LoopResult.HandedBack).reason)
    }

    @Test
    fun theDeadlineIsCheckedBeforeEveryTurn() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        var now = 0L
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Wait }
        val frames = (1L..6L).map { settings(it, "Wi-Fi $it") }
        val result = loop(frames, planner, gate, budget = LoopBudget(maxDurationMs = 90_000)) { now }
            .run("wait") { now += 30_000 }
        assertEquals(LoopHandback.TIME, (result as LoopResult.HandedBack).reason)
    }

    @Test
    fun anUnexpectedWindowIsReportedAsAnInsertionAndDoesNotCountAsARouteStep() = kotlinx.coroutines.runBlocking {
        // The Settings screen got a system dialog over it (the classic "rate this app"/permission pop-up).
        // The route's steps still describe the task; the interruption is inserted, not appended.
        val gate = Gate()
        val events = mutableListOf<dev.pocketagent.agent.StepEvent>()
        val dialog = snapshot(
            2,
            listOf(element("ok", "OK", windowId = 9)),
            windows = listOf(
                Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display),
                Window("android", WindowType.SYSTEM, windowId = 9, displayId = display),
            ),
        )
        var index = 0
        val frames = listOf(settings(1), dialog)
        val run = DisplayAgentLoop(
            route = listOf("打开设置", "查看 Wi-Fi"),
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 0L
            },
            observe = { frames.getOrElse(index++) { frames.last() } },
            stamp = { frames.last().stamp() },
            settle = { frames.last() },
            planner = DisplayPlanner { _, _, _ -> DisplayTool.Tap("ok") },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { events += it },
        )
        run.run("打开设置看看连的是哪个 Wi-Fi")

        assertEquals(1, events.count { it is dev.pocketagent.agent.StepEvent.Inserted })
        assertEquals(0, events.count { it is dev.pocketagent.agent.StepEvent.Appended })
    }

    // --- a screen mid-transition --------------------------------------------------------------------------

    @Test
    fun aScreenMidTransitionIsReadAgainInsteadOfEndingTheRun() = kotlinx.coroutines.runBlocking {
        // A tap opened a sub-page: for a moment the page that is sliding out has nothing visible and the new one
        // is not laid out. That read is not a verdict on the task.
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Done("home-wifi") }
        val result = loop(listOf(snapshot(1, emptyList()), settings(2)), planner, gate).run("check wifi")

        assertEquals(LoopResult.Done("home-wifi"), result)
    }

    @Test
    fun aScreenThatStaysUnreadableIsHandedBackAsNoView() = kotlinx.coroutines.runBlocking {
        val gate = Gate()
        val planner = DisplayPlanner { _, _, _ -> DisplayTool.Done("never") }
        val blank = snapshot(1, emptyList())
        // The allowance is time now, so the clock has to move for it to expire; the ceiling still ends a run
        // whose clock does not (see BlindBudgetTest for the time rules themselves).
        var now = 0L
        val result = loop(List(MAX_BLIND_READS_CEILING + 1) { blank }, planner, gate, now = { now += 500; now }).run("check wifi")

        // A window with no nodes at all ends on the cold-start allowance. The reason is EMPTY_TREE: the screen
        // was read, it just has no nodes, which is different from a screen that could not be read.
        assertEquals(LoopResult.HandedBack(LoopHandback.EMPTY_TREE, detail = "empty_window"), result)
        assertTrue(gate.submissions.isEmpty())
    }

    // --- the owner's answer ---------------------------------------------------------------------------------

    @Test
    fun anOwnerWhoSaysNoIsToldSoAndNotThatThePhoneFailed() = kotlinx.coroutines.runBlocking {
        val gate = Gate().apply { result = FlowResult(TaskState.IDLE, ActionResult(ActionStatus.NOT_DISPATCHED, "auth_cancel")) }
        val planner = DisplayPlanner { _, nodes, _ -> DisplayTool.Tap(nodes.first { it.ref != null }.ref!!) }
        val result = loop(listOf(settings(1)), planner, gate).run("check wifi")

        assertEquals(LoopResult.HandedBack(LoopHandback.DECLINED, "auth_cancel"), result)
    }

    @Test
    fun aPhoneWithoutAScreenLockIsNamedAsTheReason() = kotlinx.coroutines.runBlocking {
        val gate = Gate().apply { result = FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, "no_secure_lock")) }
        val planner = DisplayPlanner { _, nodes, _ -> DisplayTool.Tap(nodes.first { it.ref != null }.ref!!) }
        val result = loop(listOf(settings(1)), planner, gate).run("check wifi")

        assertEquals(LoopResult.HandedBack(LoopHandback.NO_LOCK, "no_secure_lock"), result)
    }

    // --- M02: the card says what the run is waiting for ------------------------------------------------------

    @Test
    fun noActionableViewPublishesReasonBeforeExit() = kotlinx.coroutines.runBlocking {
        // The vivo case: a page is plainly there (a window of the task's app) and the tree has no actionable node,
        // so the loop waits. Before M02 the card said nothing for the whole 12/90 s allowance and the owner
        // learned "I cannot read the screen" only at the end.
        val gate = Gate()
        var modelCalls = 0
        val planner = DisplayPlanner { _, _, _ ->
            modelCalls++
            DisplayTool.Wait
        }
        var now = 0L
        val seen = mutableListOf<Pair<Long, RunProgress>>()
        val observer = object : LoopObserver {
            override fun onProgress(progress: RunProgress) {
                seen += now to progress
            }
        }
        val page = snapshot(1, emptyList())
        val result = loop(
            // The page never gains a node: the run ends on the empty-page allowance, exactly as before.
            observations = List(MAX_BLIND_READS_CEILING + 2) { page },
            planner = planner,
            gate = gate,
            now = { now += 500; now },
            observer = observer,
        ).run("check wifi")

        val wait = seen.firstOrNull {
            it.second.phase == RunPhase.WaitingForContent && it.second.reason == WaitReason.ElementsMissing
        }
        assertTrue("the reason must be published before the run exits: $seen", wait != null)
        assertTrue("and within three virtual seconds, not at the final allowance", wait!!.first <= 3_000)
        assertEquals("the budget ends the run once", 1, seen.count { it.second.phase == RunPhase.Finished })
        assertEquals(
            "a page with no usable nodes ends as an empty tree, and names the empty-window case",
            LoopResult.HandedBack(LoopHandback.EMPTY_TREE, detail = "empty_window"),
            result,
        )
        assertEquals("no model call is needed to say the page is loading", 0, modelCalls)
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun sameProgressIsThrottledButReasonChangeIsImmediate() {
        // The reporter is the component that owns the one UI rule: the same phase+reason at most once a second,
        // a reason change immediately. It is tested directly because a loop's phases naturally alternate — the
        // same pair repeating is exactly the case the throttle exists for (a page still loading), and the reason
        // change is the case that must not wait (a capture failed vs the list is still filling in).
        var now = 0L
        val events = mutableListOf<RunProgress>()
        val timers = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job())
        val reporter = RunProgressReporter(
            runId = "run-1",
            app = "Settings",
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now
            },
            timers = timers,
            emit = { events += it },
        )

        reporter.post(RunPhase.WaitingForContent, WaitReason.ElementsMissing)
        assertEquals(1, events.size)

        now = 400
        reporter.post(RunPhase.WaitingForContent, WaitReason.ElementsMissing)
        assertEquals("the same phase+reason within one second is not published twice", 1, events.size)

        now = 1_000
        reporter.post(RunPhase.WaitingForContent, WaitReason.ElementsMissing)
        assertEquals("after the window it is published again", 2, events.size)
        assertEquals("attempt counts the repeats of this pair", 2, events.last().attempt)
        assertEquals("and it remembers when the wait started", 0L, events.last().sinceMs)

        now = 1_100
        reporter.post(RunPhase.WaitingForContent, WaitReason.NoWindow)
        assertEquals("a reason change is immediate, even inside the window", 3, events.size)
        assertEquals(WaitReason.NoWindow, events.last().reason)
        assertEquals("a new reason starts its own attempt count", 1, events.last().attempt)
    }
}
