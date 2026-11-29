package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5 / SAFE01: an action that is stale, from another display, or for another app commits zero times.
 *
 * These drive the real [GateScreenPort] over a real `ApprovalEngine`, so what is asserted is the host's own
 * admission, not a fake's willingness. The port is the only path from Mika's loop to an input backend; a rule that
 * holds here holds for every tool the loop can call.
 */
class Safe01GatePortTest {

    private val display = 7

    /** Everything the gate needs, with fakes that record what actually reached the input backend. */
    private class TestPreparation(val request: ActionRequest) : InputPreparation {
        override val description: String = "test"
    }

    private class World(displayId: Int) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        val store = InMemoryJournalStore()
        /** Every action the input backend was asked to prepare — the real "did anything happen" count. */
        val prepared = mutableListOf<ActionRequest>()
        var current: Observation? = null
        var scrollFailure = false

        private val observationBackend = object : ObservationBackend {
            override fun observe(taskId: String, epoch: Long): Observation =
                current ?: throw IllegalStateException("no screen")
        }
        private val inputBackend = object : InputBackend {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepared += request
                return InputPreparationResult.Ready(TestPreparation(request))
            }

            override fun commit(
                preparation: InputPreparation,
                policy: InputPolicy,
                guard: () -> Boolean,
            ): InputCommit = object : InputCommit {
                override fun awaitResult(): ActionResult {
                    if (scrollFailure && (preparation as? TestPreparation)?.request?.params is ActionParams.Scroll) {
                        // The platform's normal no-move answer at the end of a list.
                        return ActionResult(ActionStatus.NOT_DISPATCHED, "scroll_failed")
                    }
                    // Move the screen so the engine's own effect check has something real to see.
                    current = current?.copy(
                        generation = (current?.generation ?: 0) + 1,
                        contentVersion = (current?.contentVersion ?: 0) + 1,
                        capturedAt = wall,
                    )
                    return ActionResult(ActionStatus.COMPLETED, "test")
                }
            }
        }

        val engine = ApprovalEngine(
            config = EngineConfig(
                taskId = "t",
                recipientRef = "ok",
                ownPackage = "dev.pocketagent.appui.proto",
                targetPackage = "com.jingdong.app.mall",
                epoch = 1L,
                displayBindings = dev.pocketagent.contracts.DisplayBindings { id ->
                    dev.pocketagent.contracts.DisplayBinding(id, "lease-a", "lease-a")
                },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = store,
        )
    }

    private fun screen(displayId: Int = display, generation: Long = 3): Observation = Observation(
        taskId = "t", epoch = 1L, capturedAt = 1_000, generation = generation, displayId = displayId,
        windows = listOf(Window("com.jingdong.app.mall", WindowType.APPLICATION, windowId = 9, displayId = displayId)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.EDIT_TEXT, label = "搜索", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 0, 900, 100), displayId = displayId,
            ),
            Element(
                ref = "n2", role = ElementRole.BUTTON, label = "搜索", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 100, 900, 200), displayId = displayId,
            ),
        ),
    )

    /** A Settings-like screen: one small horizontal strip and one large vertical list. */
    private fun scrollingScreen(): Observation = screen().copy(
        elements = screen().elements + listOf(
            Element(
                ref = "n-strip", role = ElementRole.OTHER, label = "tabs", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 200, 900, 300), scrollable = true, displayId = display,
            ),
            Element(
                ref = "n-list", role = ElementRole.OTHER, label = "list", pkg = "com.jingdong.app.mall",
                windowId = 9, bounds = Bounds(0, 300, 900, 900), scrollable = true, displayId = display,
            ),
        ),
    )

    private fun port(
        world: World,
        observe: () -> Observation = { world.current!! },
        launchApp: (String, Boolean) -> Boolean = { _, _ -> false },
        installedApps: () -> List<Pair<String, String>> = { emptyList() },
    ): GateScreenPort =
        GateScreenPort(
            engine = world.engine,
            displayId = display,
            packageName = "com.jingdong.app.mall",
            runId = "run-1",
            clock = { world.wall },
            observe = observe,
            latestStamp = { null },
            launchApp = launchApp,
            installedApps = installedApps,
        )

    @Test
    fun aSwipeIsDispatchedAsASwipeNotRefusedAsAPoint() {
        // Gap #1: a swipe names two points and no element; it must reach the gate's Swipe action, not share
        // tapXY's point refusal. The point refusal keeps its own code for a point nothing contains.
        runBlocking {
            val w = World(display)
            w.current = screen()
            val port = port(w)
            port.snapshot()
            val swipe = port.swipe(500, 150, 500, 120, 400)
            assertTrue("the gesture is dispatched: $swipe", swipe is MikaActionResult.Ok)
            val request = w.prepared.single()
            assertTrue("the backend saw a Swipe", request.params is ActionParams.Swipe)
            assertEquals(120, (request.params as ActionParams.Swipe).toY)
            val tap = port.tapXY(5000, 5000)
            assertEquals("point_not_addressable", (tap as MikaActionResult.Failed).reason)
        }
    }

    @Test
    fun aScrollChoosesTheLargestVerticalListAndReportsAtEndInsteadOfFailure() {
        val w = World(display).apply { current = scrollingScreen() }
        val p = port(w)
        val read = runBlocking { p.snapshot() }
        w.scrollFailure = true

        val result = runBlocking { p.scroll(null, read.snapshotId, down = true) }

        assertTrue("a valid list end is a no-change scroll: $result", result is MikaActionResult.Ok)
        assertEquals(false, (result as MikaActionResult.Ok).changed)
        assertEquals("the big vertical list was chosen first", "n-list", w.prepared.first().target.ref)
        assertEquals("scroll_failed tries one coordinate swipe before reporting atEnd", 2, w.prepared.size)
        assertTrue("second action is the fallback Swipe", w.prepared[1].params is ActionParams.Swipe)
    }

    @Test
    fun aScrollWithoutAVerticalListFallsBackToASwipe() {
        val w = World(display).apply { current = screen() }
        val p = port(w)
        runBlocking { p.snapshot() }

        val result = runBlocking { p.scroll(null, null, down = true) }

        assertTrue("the fallback is a gesture: $result", result is MikaActionResult.Ok)
        assertTrue("the device got a Swipe", w.prepared.single().params is ActionParams.Swipe)
    }

    @Test
    fun aCompletedActionDoesNotClaimTheScreenChanged() {
        // A dispatch-accepted tap is not proof of a visible change. The loop's ActionEffect must settle and diff;
        // a `changed=true` here made a no-op look like `small_change` (set01 20261129-120337).
        val w = World(display).apply { current = screen() }
        val p = port(w)
        val read = kotlinx.coroutines.runBlocking { p.snapshot() }
        val result = kotlinx.coroutines.runBlocking { p.tapRef("@e1", read.snapshotId) }

        assertTrue("the tap was dispatched: $result", result is MikaActionResult.Ok)
        assertEquals("the port did not claim a change", null, (result as MikaActionResult.Ok).changed)
    }

    @Test
    fun aLaunchUsesTheSessionsSeamAndTheAppList() {
        val w = World(display).apply { current = screen() }
        var launched: String? = null
        val p = port(w, launchApp = { pkg, _ -> launched = pkg; true }, installedApps = { listOf("com.tencent.mm" to "WeChat") })

        val result = runBlocking { p.openApp("com.tencent.mm") }
        assertTrue("the host launcher answered: $result", result is MikaActionResult.Ok)
        assertEquals("the requested package was handed to the session", "com.tencent.mm", launched)
        assertEquals("a launch is not an input action", 0, w.prepared.size)
        assertEquals(listOf("com.tencent.mm" to "WeChat"), runBlocking { p.listApps() })
    }

    // ---- the snapshot the model sees comes from the host's own observation --------------------

    @Test
    fun theSnapshotCarriesTheHostsOwnElementsWithTheirIdentities() {
        val w = World(display).apply { current = screen() }
        val p = port(w)
        val snap = kotlinx.coroutines.runBlocking { p.snapshot() }
        // F5C item 1: the model is handed aliases and the port's own snapshot id, never the host's duplicate refs —
        // the host element behind each alias travels in the request's target instead.
        assertEquals("s1", snap.snapshotId)
        assertEquals("com.jingdong.app.mall", snap.packageName)
        assertEquals(listOf("@e1", "@e2"), snap.elements.map { it.ref })
        assertEquals("edittext", snap.elements[0].role)
        assertTrue(snap.elements[0].editable)
        assertFalse("a search label must not be reported as editable", snap.elements[1].editable)
        // And the aliases are minted over the host elements in order: @e1 is n1, @e2 is n2 (asserted by identity on
        // the requests that path submits, in `MikaRefContractTest`).
        assertEquals(listOf("n1", "n2"), w.current!!.elements.map { it.ref })
    }

    @Test
    fun aBlockedAppIsNotHandedToTheModel() {
        val w = World(display).apply { current = screen().copy(blockedApp = true, elements = emptyList()) }
        val snap = kotlinx.coroutines.runBlocking { port(w).snapshot() }
        assertTrue("a blocked app's screen is protected, not readable", snap.protected)
        assertTrue("no labels may leak from a blocked app", snap.elements.isEmpty())
    }

    // ---- SAFE01: a ref the observation does not contain -------------------------------------

    @Test
    fun aRefThatIsNotOnThisScreenCommitsNothing() {
        val w = World(display).apply { current = screen() }
        val p = port(w)
        kotlinx.coroutines.runBlocking { p.snapshot() }
        // F5C item 1: a stale/unknown snapshot is its own typed refusal, and an unknown alias on the current one is
        // `ref_not_in_observation`. Both commit nothing; the distinction is what a caller acts on.
        val unknownAlias = kotlinx.coroutines.runBlocking { p.tapRef("@e99", "s1") }
        val unknownSnapshot = kotlinx.coroutines.runBlocking { p.tapRef("@e1", "3") }
        assertEquals("ref_not_in_observation", (unknownAlias as MikaActionResult.Failed).reason)
        assertEquals("snapshot_unknown", (unknownSnapshot as MikaActionResult.Failed).reason)
        assertEquals("nothing may reach the input backend", 0, w.prepared.size)
    }

    // ---- SAFE01: a frame from another display ------------------------------------------------

    @Test
    fun aFrameFromAnotherDisplayIsNotThisRunsScreen() {
        // The port's observation comes from the session, which is where F2's binding is checked; here the check is
        // the same predicate MikaRun uses, so a wrong-display frame is distinguishable from a right one.
        val mine = BoundObservation.of(screen(displayId = display))
        assertTrue(mine.bindsTo(screen(displayId = display, generation = 3)))
        assertFalse("a frame from another display is not this run's", mine.bindsTo(screen(displayId = 99)))
    }

    @Test
    fun anOlderGenerationDoesNotBind() {
        val bound = BoundObservation.of(screen(generation = 5))
        assertFalse("an older frame cannot stand in for the current one", bound.bindsTo(screen(generation = 4)))
        assertTrue("the same frame does", bound.bindsTo(screen(generation = 5)))
        assertTrue("a newer frame does", bound.bindsTo(screen(generation = 6)))
    }

    @Test
    fun aFrameFromAnotherAppDoesNotBind() {
        val bound = BoundObservation.of(screen())
        val other = screen().copy(
            windows = listOf(Window("com.tencent.mm", WindowType.APPLICATION, windowId = 9, displayId = display)),
        )
        assertFalse("an app switch is a different screen", bound.bindsTo(other))
    }

    // ---- SAFE01: a stop refuses rather than dispatch ----------------------------------------

    @Test
    fun everyActionCarriesTheObservationsGeneration() {
        // The generation is what the gate compares; a port that sent 0 would let a stale screen through as "the
        // oldest possible frame".
        val w = World(display).apply { current = screen(generation = 11) }
        val p = port(w)
        kotlinx.coroutines.runBlocking { p.snapshot() }
        assertEquals(11L, p.observationGeneration)
    }

    @Test
    fun everyActionNamesTheRunsOwnDisplay() {
        // The gate checks that the whole observation is on the display the request names, defaulting to the main one.
        // A port that left it at the default would have every action on a virtual display refused as
        // "observation_wrong_display" — a screen that is exactly right, refused — so the display has to travel with
        // the target. Asserted on the request the backend sees, which is the last place before the device.
        val w = World(display).apply { current = screen() }
        val p = port(w)
        val read = kotlinx.coroutines.runBlocking { p.snapshot() }
        kotlinx.coroutines.runBlocking { p.tapRef("@e1", read.snapshotId) }
        val request = w.prepared.singleOrNull()
        if (request != null) {
            assertEquals("the run's display, not the main one", display, request.target.displayId)
        } else {
            // Refused before the input path: the only acceptable reason is a display mismatch, which is precisely
            // the defect this test exists to catch — so it must be named, not passed over.
            val code = p.actions.last().code
            throw AssertionError("the action never reached the input backend (code=$code); it should on its own display")
        }
    }

    @Test
    fun aPointTapWithNoControlUnderItIsRefused() {
        // F5C item 2: a point on a control is a tap on it; a point no actionable element contains is the one case
        // that is refused, and it is refused before any request exists.
        val w = World(display).apply { current = screen() }
        val result = kotlinx.coroutines.runBlocking { port(w).tapXY(500, 5_000) }
        assertTrue(result is MikaActionResult.Failed)
        assertEquals("point_not_addressable", (result as MikaActionResult.Failed).reason)
        assertEquals(0, w.prepared.size)
    }

    @Test
    fun aLaunchIsNotRoutedThroughTheInputPath() {
        val w = World(display).apply { current = screen() }
        val result = kotlinx.coroutines.runBlocking { port(w).openApp("com.tencent.mm") }
        assertTrue(result is MikaActionResult.Failed)
        assertEquals("a launch is the session's own seam, not an input", 0, w.prepared.size)
    }

    // ---- the action log is the run's evidence ------------------------------------------------

    @Test
    fun everyRefusalIsRecordedWithItsCode() {
        val w = World(display).apply { current = screen() }
        val p = port(w)
        val read = kotlinx.coroutines.runBlocking { p.snapshot() }
        kotlinx.coroutines.runBlocking { p.tapRef("@e99", read.snapshotId) }
        kotlinx.coroutines.runBlocking { p.tapXY(500, 5_000) }
        assertEquals(2, p.actions.size)
        assertTrue(p.actions.all { it.status == ActionStatus.NOT_DISPATCHED })
        assertEquals(listOf("ref_not_in_observation", "point_not_addressable"), p.actions.map { it.code })
    }
}
