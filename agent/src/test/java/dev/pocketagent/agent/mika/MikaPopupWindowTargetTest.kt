package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparation
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 (11-29 walk, emulator-5558): a same-app window above the page has to be *actionable*, not merely readable.
 *
 * Clock's "Set a consistent bedtime" tooltip (window 313, 3 nodes incl. Dismiss) sat over its + button. The page
 * stayed "the screen", only its 26 nodes reached the model, and every tap on + was refused as `occluded_by_window`
 * — the model was told to dismiss a window it had never been shown, and the guard ended the run after 5 refusals.
 * `ActiveWindowChoice.sameAppAbove` now reads that window's elements with the page's
 * (`DeviceBackends.observation`, `DisplayObservationBackendImpl`); this test drives the read through the real
 * [GateScreenPort] and a real [ApprovalEngine], because "the model can see it" is only worth anything if the tap
 * that follows is admitted and reaches the input backend bound to *that* window.
 *
 * Red before the fix: the tip's elements were absent from `Observation.elements`, so the port minted no alias for
 * Dismiss and `tapRef` refused (`ref_not_in_observation`) — the model literally could not point at it.
 */
class MikaPopupWindowTargetTest {

    private val display = 7
    private val pkg = "com.google.android.deskclock"
    private val pageWindow = 312
    private val tipWindow = 313

    /** Everything the gate needs, with fakes that record what actually reached the input backend. */
    private class TestPreparation(val request: ActionRequest) : InputPreparation {
        override val description: String = "test"
    }

    private class World(displayId: Int, private val pkg: String) {
        var wall = 2_000L
        val clock = object : Clock {
            override fun now(): Long = wall
            override fun elapsedRealtime(): Long = wall
        }
        /** Every action the input backend was asked to prepare — the real "did anything happen" record. */
        val prepared = mutableListOf<ActionRequest>()
        var current: Observation? = null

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
                    // The screen moved, as a real dismissal does: the engine's effect check needs to see it.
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
                targetPackage = pkg,
                epoch = 1L,
                displayBindings = DisplayBindings { id -> DisplayBinding(id, "lease-a", "lease-a") },
            ),
            observationBackend = observationBackend,
            inputBackend = inputBackend,
            authenticator = object : dev.pocketagent.contracts.Authenticator {
                override fun requestAuth(approval: dev.pocketagent.contracts.Approval) =
                    dev.pocketagent.contracts.AuthResult.SUCCESS
            },
            clock = clock,
            store = InMemoryJournalStore(),
        )
    }

    /**
     * The walk's screen, exactly as the main-display backend now assembles it: `chosenInFront` puts the page last
     * (it stays "the screen"), and the window above it is listed before it — its elements read with the page's.
     */
    private fun clockWithBedtimeTip(): Observation = Observation(
        taskId = "t",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = 1L,
        displayId = display,
        windows = listOf(
            Window(pkg, WindowType.APPLICATION, windowId = tipWindow, displayId = display),
            Window(pkg, WindowType.APPLICATION, windowId = pageWindow, displayId = display),
        ),
        elements = listOf(
            // The page's + button, the control the tip covers.
            Element(
                ref = "com.google.android.deskclock:id/add_alarm",
                role = ElementRole.BUTTON,
                label = "Add alarm",
                pkg = pkg,
                windowId = pageWindow,
                bounds = Bounds(0, 100, 300, 200),
                actionable = true,
                displayId = display,
            ),
            // The tip's own words and its only control.
            Element(
                ref = "path:$tipWindow:0.0",
                role = ElementRole.TEXT,
                label = "Set a consistent bedtime",
                pkg = pkg,
                windowId = tipWindow,
                bounds = Bounds(0, 80, 900, 260),
                displayId = display,
            ),
            Element(
                ref = "path:$tipWindow:0.1",
                role = ElementRole.BUTTON,
                label = "Dismiss",
                pkg = pkg,
                windowId = tipWindow,
                bounds = Bounds(700, 180, 880, 250),
                actionable = true,
                displayId = display,
            ),
        ),
    )

    private fun port(world: World): GateScreenPort = GateScreenPort(
        engine = world.engine,
        displayId = display,
        packageName = pkg,
        runId = "run-tip",
        clock = { world.wall },
        observe = { world.current!! },
        latestStamp = { null },
    )

    @Test
    fun aControlInTheSameAppsWindowAboveThePageIsReadAndTappable() {
        runBlocking {
            val w = World(display, pkg).apply { current = clockWithBedtimeTip() }
            val p = port(w)
            val snap = p.snapshot()

            val tip = snap.elements.firstOrNull { it.name == "Dismiss" }
            assertTrue("the covering window's own control must be on the screen the model reads: ${snap.elements.map { it.name }}", tip != null)
            assertTrue("and it is a real alias of this read", tip!!.ref.startsWith("@e"))

            val result = p.tapRef(tip.ref, snap.snapshotId)
            assertTrue("Dismiss is admitted and dispatched: $result", result is MikaActionResult.Ok)
            val request = w.prepared.single()
            assertEquals("the tap names the tip's own window, not the page's", tipWindow, request.target.windowId)
            assertEquals("and the element that was read", "path:$tipWindow:0.1", request.target.ref)
            assertTrue("it is an element tap, not a guessed point", request.params is ActionParams.Tap)
        }
    }

    /**
     * The other half of the walk: the page's own + button under the tip is still a different window, so an action
     * that names it keeps naming it. Nothing about reading the covering window may rebind the page's controls to it.
     */
    @Test
    fun thePagesCoveredControlStillBelongsToThePage() {
        runBlocking {
            val w = World(display, pkg).apply { current = clockWithBedtimeTip() }
            val p = port(w)
            val snap = p.snapshot()
            val add = snap.elements.first { it.name == "Add alarm" }

            val result = p.tapRef(add.ref, snap.snapshotId)
            assertTrue("the gate itself does not refuse the named element: $result", result is MikaActionResult.Ok)
            assertEquals("bound to the page, where it was read", pageWindow, w.prepared.single().target.windowId)
        }
    }
}
