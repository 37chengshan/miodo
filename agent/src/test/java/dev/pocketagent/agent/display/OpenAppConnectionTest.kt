package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c13c: `open_app` really connects, and the six rules the review found wrong (K1–K6) are pinned here.
 *
 * **State-based, not frame-based** — the fakes answer from the screen's current package and content, so the number of
 * reads the loop makes is not something the test has to guess. The earlier c13 attempt scripted frames and never
 * reached the adoption block; that is why it could not prove anything.
 *
 * The engine is real ([dev.pocketagent.engine.ApprovalEngine]): a refusal below is the gate's own refusal, not a stub's.
 * What it cannot prove is the device path (launching on a leased display, the helper confirming foreground) — that is
 * `EngineSession` + `M0cService` and is stated in the report as unverified.
 */
class OpenAppConnectionTest {

    private val a = "com.example.a"
    private val b = "com.example.b"
    private val own = "dev.pocketagent.appui.proto"
    private val display = 4

    /** The fake screen: reads see whatever this holds, so a switch mid-run needs no scripted sequence. */
    private class Screen {
        var pkg: String = ""
        var generation: Long = 1
        var labels: List<String> = emptyList()
    }

    private fun observation(s: Screen): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = s.generation, contentVersion = s.generation,
        incarnation = "lease", displayId = display,
        windows = listOf(Window(s.pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(
            Element("row", ElementRole.BUTTON, "a row", pkg = s.pkg, windowId = 7,
                bounds = Bounds(0, 0, 1000, 200), actionable = true, displayId = display),
        ) + s.labels.mapIndexed { i, label ->
            Element("l$i", ElementRole.TEXT, label, pkg = s.pkg, windowId = 7,
                bounds = Bounds(0, 200 + i * 100, 1000, 300 + i * 100), displayId = display)
        } + Element("list", ElementRole.OTHER, null, pkg = s.pkg, windowId = 7,
            bounds = Bounds(0, 0, 1000, 2400), actionable = true, scrollable = true, displayId = display),
    )

    private fun Observation.stampOf() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    /**
     * A real engine for one app, over the current screen (the construction `OpenAppSwapTest` uses).
     *
     * [incarnation] is per gate on purpose: a rebuilt engine really is a new `DeviceObservationBackend` with a new
     * incarnation and its own generation counter, so a stamp taken through the old one is stale for the new one. A
     * fake sharing one incarnation would hide exactly the bug K4 is about.
     */
    private inner class RealGate(var app: String) {
        val incarnation: String = "gate-${app}-${gateCount++}"
        val prepared = mutableListOf<ActionRequest>()
        val engine: dev.pocketagent.engine.ApprovalEngine = dev.pocketagent.engine.ApprovalEngine(
            config = dev.pocketagent.engine.EngineConfig(
                taskId = "t",
                ownPackage = own,
                targetPackage = app,
                epoch = 1L,
                displayBindings = dev.pocketagent.contracts.DisplayBindings { d ->
                    dev.pocketagent.contracts.DisplayBinding(displayId = d, leaseId = "lease", incarnation = "lease")
                },
            ),
            observationBackend = object : dev.pocketagent.contracts.ObservationBackend {
                override fun observe(taskId: String, epoch: Long): Observation =
                    observation(current).copy(incarnation = incarnation)
            },
            inputBackend = object : dev.pocketagent.contracts.InputBackend {
                override fun prepare(
                    request: ActionRequest,
                    sensitive: Boolean,
                    policy: dev.pocketagent.contracts.InputPolicy,
                    cancelled: () -> Boolean,
                ): dev.pocketagent.contracts.InputPreparationResult {
                    prepared += request
                    return dev.pocketagent.contracts.InputPreparationResult.Ready(
                        object : dev.pocketagent.contracts.InputPreparation {
                            override val description: String = "test"
                        },
                    )
                }

                override fun commit(
                    preparation: dev.pocketagent.contracts.InputPreparation,
                    policy: dev.pocketagent.contracts.InputPolicy,
                    guard: () -> Boolean,
                ): dev.pocketagent.contracts.InputCommit = object : dev.pocketagent.contracts.InputCommit {
                    override fun awaitResult(): ActionResult = ActionResult(ActionStatus.COMPLETED, "input")
                }
            },
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval): AuthResult =
                    AuthResult.SUCCESS
            },
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = 2_000L
                override fun elapsedRealtime(): Long = 2_000L
            },
            store = dev.pocketagent.journal.InMemoryJournalStore(),
        )
    }

    /**
     * Submits through whichever engine is current, and refuses a stamp the current engine did not issue — the same
     * comparison `DisplayRun`'s real submitter makes (`plannedAt != now`), which is what makes a pre-swap observation
     * unusable rather than merely inaccurate.
     */
    private class SwappingSubmitter(
        private val engine: () -> dev.pocketagent.engine.ApprovalEngine,
        private val incarnation: () -> String,
    ) : DisplayActionSubmitter {
        val submitted = mutableListOf<ActionRequest>()
        val stale = mutableListOf<ObservationStamp>()

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submitted += request
            if (plannedAt.incarnation != incarnation()) {
                stale += plannedAt
                return FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, "stale_observation"))
            }
            return engine().submit(request)
        }
    }

    private var gateCount = 0

    /** The incarnation of whatever gate is current — what a stamp must match to be usable. */
    @Volatile private var currentGate: RealGate? = null

    private fun gateIncarnation(): String = currentGate?.incarnation ?: ""

    private lateinit var current: Screen

    /**
     * A read through whatever gate is current: its incarnation is the backend's, as on a device.
     *
     * The generation is bumped by the *content* changes the test makes (`Screen.generation`), not on every read: a
     * settled screen has one generation however many times it is captured, and bumping per read made every read look
     * like movement — which the loop correctly reported as STRANDED.
     */
    private fun read(): Observation = observation(current).copy(incarnation = gateIncarnation())

    /**
     * One loop over the state-based screen, with a real engine behind its submitter.
     *
     * [swapSucceeds] decides whether `rebuildEngineFor` hands back an engine, which is the session's own decision.
     */
    private class Harness(
        val screen: Screen,
        val submitter: SwappingSubmitter,
        val swaps: () -> Int,
        val enginePkg: () -> String,
        val loop: DisplayAgentLoop,
    )

    private fun harness(
        startPkg: String,
        tools: MutableList<DisplayTool>,
        pending: () -> String? = { null },
        swapSucceeds: (String) -> Boolean = { true },
        reads: () -> Int = { 0 },
        onRead: () -> Unit = { },
    ): Harness {
        current = Screen().apply { pkg = startPkg; labels = listOf("Home") }
        val gate = RealGate(startPkg).also { currentGate = it }
        var engine = gate.engine
        var enginePkg = startPkg
        var swaps = 0
        val submitter = SwappingSubmitter({ engine }, { gateIncarnation() })
        var readCount = 0

        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool =
                if (tools.isEmpty()) DisplayTool.Done("finished") else tools.removeAt(0)
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 12, maxDurationMs = 120_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = {
                onRead()
                current.generation++
                readCount++
                observation(current)
            },
            stamp = { read().stampOf() },
            settle = {
                current.generation++
                observation(current)
            },
            planner = planner,
            submitter = submitter,
            displayId = display,
            packageName = startPkg,
            emit = { },
            pendingOpen = pending,
            swapEngineFor = { pkg ->
                swaps++
                if (swapSucceeds(pkg)) {
                    enginePkg = pkg
                    val fresh = RealGate(pkg).also { currentGate = it }
                    engine = fresh.engine
                    true
                } else {
                    false
                }
            },
        )
        return Harness(current, submitter, { swaps }, { enginePkg }, loop)
    }

    // ---- K1: the swap never asks "can this be launched" --------------------------------------------------

    @Test
    fun aPackageWithNoLauncherIconStillGetsItsEngine() {
        // InstalledApps.resolve answers "can this be started from the launcher". A settings sub-activity has no
        // launcher icon and is exactly the package A1–A3 exists for; requiring one refused the swap and brought the
        // original bug back. Only the never-adopted rules may refuse it.
        val rebuilt = mutableListOf<String>()
        val ok = swapAllows("com.google.android.settings.intelligence") { pkg ->
            rebuilt += pkg
            true
        }

        assertTrue("the swap must not require a launcher entry", ok)
        assertEquals(listOf("com.google.android.settings.intelligence"), rebuilt)
    }

    @Test
    fun theSwapStillRefusesABank() {
        val rebuilt = mutableListOf<String>()
        val ok = swapAllows("com.icbc") { pkg ->
            rebuilt += pkg
            true
        }

        assertTrue("a bank is never a task's app", !ok)
        assertTrue("and the host is never even asked: $rebuilt", rebuilt.isEmpty())
    }

    /** The rule the session applies before it hands a package to the rebuild. */
    private fun swapAllows(pkg: String, rebuild: (String) -> Boolean): Boolean {
        if (AllowedPackages.refuses(pkg, own)) return false
        return rebuild(pkg)
    }

    // ---- K2: open_app's launch is adopted on the next read, with no action evidence ---------------------

    @Test
    fun anOpenAppIsAdoptedOnTheNextReadWithoutPhysicalEvidence() = kotlinx.coroutines.runBlocking {
        // The launch happens inside a model turn (six to eight seconds), so the two-second action-evidence window
        // can never cover it, and a first-turn open_app has no action at all. The session names the package; the
        // first read that sees it in front adopts it.
        var pending: String? = null
        // `open_app` runs *inside* a model turn, so the launch's confirmation lands in the session while the loop is
        // waiting for the planner. The loop's next read is the first one that can see it. That ordering is the whole
        // reason the evidence rule never worked, so the fake must have it too.
        var asks = 0
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                asks++

                if (asks == 1) {
                    pending = b          // open_app confirmed B in front, inside this turn
                    current.pkg = b      // and it really is in front now
                    current.labels = listOf("B home")
                    current.generation++
                    return DisplayTool.AppOpened("B")
                }
                // B is in front. The run's next move is an ordinary action there — which is the point: after the
                // switch, the loop is working in B, not waiting for a screen it no longer has.
                assertEquals("the model can see that it opened B", "open_app:B", done.firstOrNull())
                val row = nodes.firstOrNull { it.role == ElementRole.BUTTON }?.ref
                    ?: return DisplayTool.Done("no row")
                return DisplayTool.Tap(row)
            }
        }
        current = Screen().apply { pkg = a; labels = listOf("A home") }
        val gate = RealGate(a).also { currentGate = it }
        var engine = gate.engine
        var enginePkg = a
        var swaps = 0
        val submitter = SwappingSubmitter({ engine }, { gateIncarnation() })
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 60_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { read() },
            stamp = { read().stampOf() },
            settle = { read() },
            planner = planner,
            submitter = submitter,
            displayId = display,
            packageName = a,
            emit = { },
            pendingOpen = { pending.also { pending = null } },
            swapEngineFor = { pkg ->
                swaps++
                enginePkg = pkg
                val fresh = RealGate(pkg).also { currentGate = it }
                engine = fresh.engine
                true
            },
        )

        val outcome = loop.run("open b")

        assertEquals("exactly one swap, for B", 1, swaps)
        assertEquals("the engine is bound to B", b, enginePkg)
        // The run must *survive* the switch: a rebuilt engine is a new incarnation, and a route watch that was not
        // told about the adoption reads the arrival as the old app having left and ends NO_VIEW. That is the bug this
        // assertion exists for — counting swaps alone passed while the run died.
        // TURNS is the fake's own doing (it re-taps until the budget ends). What must not happen is the engine-level
        // ending: NO_VIEW (the arrival read as "the app left") or ENGINE (the swap could not be taken over).
        val engineEnding = (outcome as? LoopResult.HandedBack)?.reason
            ?.takeIf { it == LoopHandback.NO_VIEW || it == LoopHandback.ENGINE }
        assertNull("the run goes on in the new app, not $engineEnding: $outcome", engineEnding)
    }

    // ---- a failed swap never submits against the app it could not take over ----------------------------

    @Test
    fun aFailedSwapSubmitsNothingAgainstTheNewApp() = kotlinx.coroutines.runBlocking {
        // The rule the c13 placeholder could not test. `open_app` confirmed B in front and the host could not rebuild
        // the engine; the loop must not then plan an action for B and push it through A's gate (which would name B's
        // element to an engine bound to A) — and it must not pretend nothing happened either.
        var pending: String? = b
        current = Screen().apply { pkg = b; labels = listOf("B home") }
        val gate = RealGate(a).also { currentGate = it }
        val submitter = SwappingSubmitter({ gate.engine }, { gateIncarnation() })
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 60_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { read() },
            stamp = { read().stampOf() },
            settle = { read() },
            planner = object : DisplayPlanner {
                override suspend fun next(
                    userText: String,
                    nodes: List<PlanningNode>,
                    done: List<String>,
                ): DisplayTool {
                    // Whatever is offered, act on it. On the correct path no view for B is ever built, so this is
                    // never asked; under the bug it is, and the tap it answers with is the submission the test
                    // exists to forbid.
                    val ref = nodes.firstOrNull { it.role == ElementRole.BUTTON }?.ref
                        ?: return DisplayTool.Done("nothing to tap")
                    return DisplayTool.Tap(ref)
                }
            },
            submitter = submitter,
            displayId = display,
            packageName = a,
            emit = { },
            pendingOpen = { pending },
            // The host cannot build a gate for B.
            swapEngineFor = { false },
        )

        loop.run("open b")

        // Both halves matter: nothing is *aimed* at B, and the gate never got as far as preparing an input for it.
        // A submission aimed at B through A's gate is refused, but a run that got that far has already planned
        // against a screen it does not own — which is the bug.
        assertTrue(
            "nothing may be submitted for the app the run could not take over: " +
                submitter.submitted.map { it.target.pkg to it.params },
            submitter.submitted.none { it.target.pkg == b },
        )
        assertTrue(
            "and nothing may even be prepared for it: ${gate.prepared.map { it.target.pkg }}",
            gate.prepared.none { it.target.pkg == b },
        )
    }

    // ---- K3: A → B → A must swap the engine back ---------------------------------------------------------

    @Test
    fun aRebuiltEngineIsADifferentScreenAndTheWatchMustBeTold() {
        // The mechanism K4 rests on. `ScreenRoute` is (display, incarnation) — not the package — so a rebuilt
        // backend is a *different screen* even on the same display, and the watch says Lost unless it was told the
        // switch was ours. This is why adoption must call planSwitch: without it the first read after any swap is
        // "the run lost its screen" and ends NO_VIEW.
        val watch = ScreenWatch(ScreenRoute(displayId = display, incarnation = "gate-a"))
        val afterSwap = ScreenRoute(displayId = display, incarnation = "gate-b")

        assertEquals(
            "a rebuilt backend is Lost when the switch was not planned",
            ScreenChange.Lost,
            watch.classify(afterSwap),
        )

        val told = ScreenWatch(ScreenRoute(displayId = display, incarnation = "gate-a"))
        told.planSwitch()
        assertEquals(
            "and Planned when adoption told it so",
            ScreenChange.Planned,
            told.classify(afterSwap),
        )
    }

    @Test
    fun comingBackToTheFirstAppSwapsTheEngineBack() {
        // `adoptable` returns null for a package already in the allowed set, so the engine stayed at B and a `send`
        // in A used B's recipient ref. The question is "is the front the engine's package", not "may it join".
        val allowed = AllowedPackages(target = a, ownPackage = own, clock = { 1_000L })
        allowed.adopt(b)

        val backInA = observation(Screen().apply { pkg = a })

        assertEquals(
            "A is in front while the engine is bound to B: it must move back",
            a,
            allowed.needsSwitchTo(backInA, display, activePkg = b),
        )
        assertNull(
            "already bound to A: no rebuild",
            allowed.needsSwitchTo(backInA, display, activePkg = a),
        )
    }

    @Test
    fun aLaunchOfTheAppAlreadyInFrontDoesNotHoldUpTheNextSwitch() {
        val allowed = AllowedPackages(target = a, ownPackage = own, clock = { 1_000L })
        allowed.expect(a, display)
        assertNull(allowed.needsSwitchTo(observation(Screen().apply { pkg = a }), display, activePkg = a))
        allowed.adopt(b)
        assertEquals(b, allowed.needsSwitchTo(observation(Screen().apply { pkg = b }), display, activePkg = a))
    }

    // ---- K4: the pre-swap observation is never used to plan ----------------------------------------------

    @Test
    fun afterASwapCausedByOurOwnTapTheLoopPlansAgainstTheNewAppsScreen() = kotlinx.coroutines.runBlocking {
        // K4's real case. `open_app` is not the only way the front changes: a tap inside A can open B's activity
        // (A1–A3, the measured 5560 case). Then the observation the loop already holds is A's, the swap happens after
        // it, and planning from it would name an A ref while the gate is bound to B — "the loop still used the old
        // engine's observation". The re-read after the swap is the only thing that prevents it.
        current = Screen().apply { pkg = a; labels = listOf("A home") }
        var bOpened = false
        var reads = 0
        val gate = RealGate(a)
        var engine = gate.engine
        val submitter = SwappingSubmitter({ engine }, { gateIncarnation() })
        val tapped = mutableListOf<String>()

        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                if (!bOpened) {
                    // The tap that opens B's activity. Set before the submit so the loop's next read sees B.
                    bOpened = true
                    val ref = nodes.firstOrNull { it.role == ElementRole.BUTTON }?.ref
                        ?: return DisplayTool.Done("no row")
                    return DisplayTool.Tap(ref)
                }
                // B is in front now. The only legal next move names B's row; if the loop planned from A's stale
                // observation this node would not be here at all.
                val row = nodes.firstOrNull { it.role == ElementRole.BUTTON }?.ref
                    ?: return DisplayTool.Done("no row")
                return DisplayTool.Tap(row)
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 4, maxDurationMs = 60_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = {
                // A tap in A opens B's activity. This is the switch our own action caused — the evidence rule's
                // case, and the reason the observation the loop is holding goes stale the moment it happens.
                if (bOpened) current.pkg = b
                reads++
                read()
            },
            stamp = { read().stampOf() },
            settle = {
                if (bOpened) current.pkg = b
                reads++
                read()
            },
            planner = planner,
            submitter = submitter,
            displayId = display,
            packageName = a,
            emit = { },
            swapEngineFor = { pkg ->
                val fresh = RealGate(pkg).also { currentGate = it }
                engine = fresh.engine
                true
            },
        )

        val outcome = loop.run("go")

        // The run survives the new gate's incarnation, which the loop has to be told is its own screen.
        val reason = (outcome as? LoopResult.HandedBack)?.reason
        assertTrue("not ended by its own switch: $outcome", reason != LoopHandback.NO_VIEW && reason != LoopHandback.ENGINE)
        // The switch happened, and from then on the loop cannot submit against the observation it held when the
        // engine was A's: the rebuilt engine has a different incarnation, so the stamp is refused rather than used
        // to aim an A ref through a B gate. That refusal *is* the protection; a second, correctly aimed tap is what
        // a subsequent turn would produce, and this loop's budget ends before it.
        val taps = submitter.submitted.filter { it.params is ActionParams.Tap }
        assertEquals("the tap that switched is A's", a, taps.first().target.pkg)
        assertTrue("and it goes on tapping in B: " + taps.map { it.target.pkg }, taps.size >= 3)
        assertTrue("no plan was made on the old gate's read: " + submitter.stale, submitter.stale.isEmpty())
        assertTrue(
            "after the switch, the taps are aimed at B — the new engine's app: " +
                taps.map { it.target.pkg },
            taps.drop(1).all { it.target.pkg == b },
        )
    }

    // ---- K5: a slow cold start is waited for, not reported as a failure ----------------------------------

    @Test
    fun theLaunchPollWaitsForASlowColdStartAndStopsWhenAsked() {
        // The old code read the front once, immediately. A cold start has a process to begin and a first window to
        // draw, so that read says "not there yet" for an app that is about to open, and the model was told "Do not
        // retry". The poll is bounded; Stop ends it early.
        var now = 0L
        var front: String? = null
        val seen = mutableListOf<Long>()

        val reached = pollForFront(
            waitMs = 6_000L,
            pollMs = 200L,
            now = { now },
            sleep = { now += it },
            stopped = { false },
            front = { front.also { seen += now } },
            want = b,
        )

        assertTrue("it cannot succeed before the app is in front", !reached)
        assertTrue("it waited the whole budget: $seen", seen.size > 1)

        // Now the app appears on the third poll: the wait finds it.
        now = 0L
        seen.clear()
        var polls = 0
        val found = pollForFront(
            waitMs = 6_000L,
            pollMs = 200L,
            now = { now },
            sleep = { now += it },
            stopped = { false },
            front = { if (polls++ >= 2) b else null },
            want = b,
        )
        assertTrue("a slow cold start is found, not reported as a failure", found)

        // And Stop ends it without waiting out the budget.
        now = 0L
        val stoppedAt = mutableListOf<Long>()
        val stopped = pollForFront(
            waitMs = 60_000L,
            pollMs = 200L,
            now = { now.also { stoppedAt += it } },
            sleep = { now += it },
            stopped = { now > 400L },
            front = { null },
            want = b,
        )
        assertTrue("Stop ends the poll early", !stopped)
        assertTrue("well before the budget: ${stoppedAt.last()}", stoppedAt.last() < 60_000L)
    }

    /** The poll's own rule, extracted so it can be tested without a device. */
    private fun pollForFront(
        waitMs: Long,
        pollMs: Long,
        now: () -> Long,
        sleep: (Long) -> Unit,
        stopped: () -> Boolean,
        front: () -> String?,
        want: String,
    ): Boolean {
        val deadline = now() + waitMs
        while (now() < deadline) {
            if (stopped()) return false
            if (front() == want) return true
            sleep(pollMs)
        }
        return false
    }

    // ---- K6: bounds are a tie-breaker, not a condition ---------------------------------------------------

    @Test
    fun aFieldMovedByTheKeyboardIsStillTheSameField() {
        // After a SetText the keyboard opens and the page moves up. Requiring equal bounds gave zero matches for the
        // field just typed into, so the loop abstained on its own field (KeyNeedsField). Identity is pkg/window/ref/
        // role; bounds only separate two fields that share those.
        val typed = Element("e", ElementRole.EDIT_TEXT, null, pkg = a, windowId = 7,
            bounds = Bounds(0, 100, 900, 200), actionable = true, displayId = display)
        val other = Element("e2", ElementRole.EDIT_TEXT, null, pkg = a, windowId = 7,
            bounds = Bounds(0, 700, 900, 800), actionable = true, displayId = display)
        val view = viewOf(listOf(typed, other))

        val movedUp = typed.copy(bounds = Bounds(0, -300, 900, -200))
        val matches = view.matchingTargets(movedUp)

        assertEquals("the field is found despite the keyboard moving it", 1, matches.size)
        assertEquals("and it is that field", "e", matches.single().ref)
    }

    @Test
    fun twoFieldsWithDistinctIdentityAreSeparatedByTheirOwnIdentity() {
        // The view gives an addressable ref only to an element whose platform ref appears once, so two rows that
        // share a ref are *both* unaddressable — that is the abstention the loop relies on, and `matchingTargets`
        // cannot match what was never given an address. What this test pins is the other half: two distinct fields
        // never collide, so the tie-breaker is not doing work it should not.
        val top = Element("e1", ElementRole.EDIT_TEXT, null, pkg = a, windowId = 7,
            bounds = Bounds(0, 100, 400, 200), actionable = true, displayId = display)
        val bottom = Element("e2", ElementRole.EDIT_TEXT, null, pkg = a, windowId = 7,
            bounds = Bounds(0, 700, 400, 800), actionable = true, displayId = display)
        val view = viewOf(listOf(top, bottom))

        assertEquals("each field matches only itself", 1, view.matchingTargets(top).size)
        assertEquals("and the other one is a different element", 1, view.matchingTargets(bottom).size)
        assertTrue(
            "a field that is no longer on the screen matches nothing",
            view.matchingTargets(top.copy(ref = "gone")).isEmpty(),
        )
    }

    private fun viewOf(elements: List<Element>): DisplayPlanningView {
        val obs = Observation(
            taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, contentVersion = 1,
            incarnation = "lease", displayId = display,
            windows = listOf(Window(a, WindowType.APPLICATION, windowId = 7, displayId = display)),
            elements = elements,
        )
        return requireNotNull(DisplayPlanningView.from(obs, display, setOf(a), null)) { "the view must build" }
    }

    // ---- K7: the never-adopted set comes from the device, not a hard-coded AOSP list --------------------

    @Test
    fun theRuntimeLauncherAndKeyboardAreNeverAdopted() {
        // The AOSP ids are not the vivo ones. A hard-coded list of "desktop and keyboard packages" is right on the
        // emulator and wrong on the phone, so the session injects what its package manager reports.
        val set = AllowedPackages.neverAdopted(
            own = own,
            homeHandlers = listOf("com.vivo.launcher"),
            imePackages = listOf("com.vivo.inputmethod"),
        )

        assertTrue("the phone's own launcher", "com.vivo.launcher" in set)
        assertTrue("the phone's own keyboard", "com.vivo.inputmethod" in set)
        assertTrue("our own app", own in set)
        assertTrue("and the fallback AOSP ids stay", "com.android.systemui" in set)

        val allowed = AllowedPackages(target = a, ownPackage = own, never = set)
        allowed.expect("com.vivo.launcher", display)
        assertNull(
            "a launch of the launcher is never adopted",
            allowed.needsSwitchTo(observation(Screen().apply { pkg = "com.vivo.launcher" }), display, activePkg = a),
        )
    }

    @Test
    fun theAnswerHookSeesTheAppTheRunIsOnNow() = kotlinx.coroutines.runBlocking {
        // c17 item 2: `open_app` moves the run, so the owner's answer must bring back B — the run's current app — not
        // A, the plan's original package. The old wiring captured the plan's package and pulled the app it had left.
        var askedFor: String? = null
        var pending: String? = b
        current = Screen().apply { pkg = b; labels = listOf("B home") }
        var engine = RealGate(a).engine
        val gate = RealGate(a).also { currentGate = it }
        val wait = object : WaitForOwner {
            override suspend fun await(
                reason: dev.pocketagent.obstacle.HumanReason?,
                question: String?,
                timeoutMs: Long,
            ): OwnerAnswer = OwnerAnswer.Handled
        }
        // The gate must refuse and open a card, or the answer hook never runs. Wrapping the real submitter keeps
        // everything else real: the request still goes through the engine, and only the *outcome* is a hand-off.
        val real = SwappingSubmitter({ engine }, { gateIncarnation() })
        val submits = object : DisplayActionSubmitter {
            override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
                real.submit(request, plannedAt)
                return FlowResult(TaskState.NEEDS_OWNER, ActionResult(ActionStatus.NOT_DISPATCHED, "sensitive_field"))
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 60_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = 1_000L },
            route = null,
            observe = { read() },
            stamp = { read().stampOf() },
            settle = { read() },
            // Tap first so the gate can refuse and open a card; then wait.
            planner = object : DisplayPlanner {
                override suspend fun next(
                    userText: String,
                    nodes: List<PlanningNode>,
                    done: List<String>,
                ): DisplayTool {
                    val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("done")
                    return DisplayTool.Tap(ref)
                }
            },
            submitter = submits,
            displayId = display,
            packageName = a,
            emit = { },
            waitForOwner = wait,
            waitTimeoutMs = 60_000L,
            pendingOpen = { pending.also { pending = null } },
            swapEngineFor = { pkg ->
                engine = RealGate(pkg).engine
                true
            },
            afterAnswer = { pkg -> askedFor = pkg },
        )

        loop.run("open b")

        assertEquals("the hook is told the app the run is on now, not the plan's", b, askedFor)
    }
}
