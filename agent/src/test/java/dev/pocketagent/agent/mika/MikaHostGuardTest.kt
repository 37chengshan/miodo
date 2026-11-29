package dev.pocketagent.agent.mika

import dev.pocketagent.agent.display.WaitForOwner
import dev.pocketagent.agent.runui.TaskRunLedger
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
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import dev.pocketagent.m0c.display.TaskMove
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H8/H18 + b16 + VD-1124 §3: the host facts that ended a real vivo task, now checked on the Mika path.
 *
 * The old loop checks its display, the shell's task listing and a screen that never gains a node; the Mika path
 * checked none of them, which is a run that reads nothing until its time budget runs out. These drive the guard
 * directly — clock, listing, mover and reader are all injected — so the rules are asserted with no device.
 */
class MikaHostGuardTest {

    private val pkg = "com.tencent.mm"
    private val app = "微信"
    private val display = 9
    private var nowMs = 0L
    private var displayExists = true
    private var reads = 0
    private var screen = emptyScreen()
    private var actions = mutableListOf<GateScreenPort.GateAction>()
    private var roots: List<TaskMove.RootTask> = emptyList()
    private var move: (Int) -> TaskMove.MoveOutcome? = { null }
    private var handedOver = false

    private fun emptyScreen(elements: List<Element> = emptyList()): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = nowMs, generation = reads.toLong(), displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = elements,
    )

    private fun noWindowScreen(): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = nowMs, generation = reads.toLong(), displayId = display,
        windows = emptyList(), elements = emptyList(),
    )

    private fun guard() = MikaHostGuard(
        displayId = display,
        pkg = pkg,
        displayExists = { displayExists },
        handedOver = { handedOver },
        listTasks = { roots },
        moveTask = move,
        observe = { reads++; screen },
        clock = { nowMs },
        actions = { actions },
        log = {},
    )

    private fun haltOf(block: () -> Unit): MikaHalt {
        val halt = try {
            block()
            null
        } catch (e: MikaHalt) {
            e
        }
        assertTrue("the guard must stop the run", halt != null)
        return halt!!
    }

    @Test
    fun aDisplayThatIsGoneIsCheckedBeforeAnyRead() {
        displayExists = false
        val guard = guard()
        val halt = haltOf { guard.read() }
        assertEquals(MikaHostEnding.DisplayLost, halt.ending)
        assertEquals("nothing was read from a display that does not exist", 0, reads)
    }

    @Test
    fun aDisplayWithNoApplicationWindowIsAppClosedAfterTheOldBlindAllowance() {
        screen = noWindowScreen()
        val guard = guard()
        guard.read()
        nowMs = 12_001
        val halt = haltOf { guard.read() }
        assertEquals(MikaHostEnding.AppClosed, halt.ending)
        assertEquals("app_closed_by_system", halt.detail)
    }

    @Test
    fun aWindowWithNoNodesIsAnEmptyTreeAfterTheOldEmptyPageAllowance() {
        screen = emptyScreen()
        val guard = guard()
        guard.read()
        nowMs = 12_001
        val halt = haltOf { guard.read() }
        assertEquals(MikaHostEnding.EmptyTree, halt.ending)
        assertEquals("empty_tree", halt.detail)
    }

    @Test
    fun aReadableScreenResetsTheEmptyStretch() {
        screen = emptyScreen(
            listOf(
                Element(
                    ref = "n1", role = ElementRole.BUTTON, label = "通讯录", pkg = pkg, windowId = 7,
                    bounds = Bounds(0, 0, 900, 100), displayId = display,
                ),
            ),
        )
        val guard = guard()
        guard.read()
        nowMs = 12_001
        screen = emptyScreen()
        guard.read() // a new empty stretch starts now, not at the old one
        nowMs = 12_002
        guard.read()
        assertNull("a page that was readable is not instantly stuck", runCatching { guard.read() }.exceptionOrNull())
    }

    @Test
    fun threeTapsThatChangedNothingOnTheSameEmptyScreenEndTheRun() {
        screen = emptyScreen()
        val guard = guard()
        guard.read()
        repeat(3) {
            // On an empty tree the port refuses an invented ref before any input; the attempt is still futile.
            actions += GateScreenPort.GateAction("a$it", null, "tap", ActionStatus.NOT_DISPATCHED, "ref_not_in_observation", nowMs)
        }
        // Inside the 12 s allowance: only the taps are evidence here.
        nowMs = 2_000
        val halt = haltOf { guard.read() }
        assertEquals(MikaHostEnding.EmptyTree, halt.ending)
        assertEquals("empty_tree_no_effect", halt.detail)
    }

    @Test
    fun anEscapedTaskIsPulledBackAndTheReadHappensAfterTheMove() {
        roots = listOf(TaskMove.RootTask(41, 0, pkg))
        move = { id ->
            roots = listOf(TaskMove.RootTask(id, display, pkg))
            TaskMove.MoveOutcome(id, display, refused = false, verified = true, error = null)
        }
        val guard = guard()
        val obs = guard.read()
        assertEquals("one move", roots, listOf(TaskMove.RootTask(41, display, pkg)))
        assertEquals("the read belongs to the display the app was brought back to", display, obs.displayId)
        assertEquals("one read", 1, reads)
    }

    @Test
    fun anAppThatKeepsJumpingBackEndsAfterTheOldTwoAttempts() {
        roots = listOf(TaskMove.RootTask(41, 0, pkg))
        var moves = 0
        move = { id -> moves++; TaskMove.MoveOutcome(id, display, refused = true, verified = false, error = "nope") }
        val halt = haltOf { guard().read() }
        assertEquals(MikaHostEnding.EscapedToMain, halt.ending)
        assertEquals("vd-escape", halt.detail)
        assertEquals("the cap counts attempts", 2, moves)
    }

    @Test
    fun aHandedOverTaskIsNeverPulledBack() {
        handedOver = true
        roots = listOf(TaskMove.RootTask(41, 0, pkg))
        var moves = 0
        move = { id -> moves++; TaskMove.MoveOutcome(id, display, refused = false, verified = true, error = null) }
        val guard = guard()
        guard.read()
        assertEquals("the owner took it on purpose", 0, moves)
    }

    @Test
    fun aFrameFromAnotherDisplayIsNotThisRunsScreen() {
        screen = emptyScreen().copy(displayId = 0)
        val guard = guard()
        val halt = haltOf { guard.read() }
        assertEquals(MikaHostEnding.DisplayLost, halt.ending)
        assertEquals("foreign_display", halt.detail)
    }
}
