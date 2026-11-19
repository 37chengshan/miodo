package dev.pocketagent.m0c

import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.displayProblem
import dev.pocketagent.contracts.observedElement
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * VD-MB-S3 round 2: the display binding is **live**, not a set copied into the config.
 *
 * A virtual display can vanish or be replaced while the owner is looking at an approval card: the helper exits, the
 * USB/Wi-Fi link drops, or Android reuses the display id for a brand-new screen. Checking only at precheck let an
 * approval captured against the old screen dispatch onto the new one. The binding is therefore re-read at
 * precheck, when authentication returns, and immediately before the commit, and an approval remembers the
 * `leaseId`+`incarnation` it was granted against.
 */
class DisplayLeaseBindingTest {

    private fun ScenarioWorld.bind(lease: String, incarnation: String = "vd-1") =
        this.withVirtualDisplay(displayId = 4, leaseId = lease, incarnation = incarnation)

    @Test
    fun theSameDisplayIdUnderANewLeaseIsNotTheSameScreen() {
        // "同号新屏": display 4 is gone and a fresh one got the same id. The approval belonged to the old screen.
        val world = ScenarioWorld("lease-swapped").bind(lease = "lease-A")
        world.onAuth = {
            world.rebindVirtualDisplay(leaseId = "lease-B", incarnation = "vd-2", displayId = 4)
            AuthResult.SUCCESS
        }

        val result = world.engine.submit(world.sendTapOnDisplay(4))

        assertTrue(result.action.reason != null, "a new screen under the same id must not inherit the approval")
        assertEquals(0, world.inputBackend.physicalInjections, "nothing may reach the device")
    }

    @Test
    fun theHelperExitingDuringApprovalCancelsTheAction() {
        val world = ScenarioWorld("lease-gone").bind(lease = "lease-A")
        world.onAuth = {
            world.releaseVirtualDisplay()      // helper died: the binding is gone
            AuthResult.SUCCESS
        }

        val result = world.engine.submit(world.sendTapOnDisplay(4))

        assertTrue(result.action.reason != null, "a vanished display cannot receive the action")
        assertEquals(0, world.inputBackend.physicalInjections)
        // And it is the *binding* check that caught it, not the earlier precheck: the request was already past
        // precheck when the helper died.
        assertEquals(1, world.authenticator.approvals.size, "the owner had already been asked")
    }

    @Test
    fun aDisconnectDuringApprovalAlsoCancels() {
        val world = ScenarioWorld("lease-disconnect").bind(lease = "lease-A")
        world.onAuth = {
            world.disconnectVirtualDisplay()   // link dropped, same display still listed
            AuthResult.SUCCESS
        }

        val result = world.engine.submit(world.sendTapOnDisplay(4))
        assertTrue(result.action.reason != null, "a disconnected backend is not a bound one")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun theIncarnationChangingUnderTheSameLeaseCancelsToo() {
        val world = ScenarioWorld("lease-incarnation").bind(lease = "lease-A", incarnation = "vd-1")
        world.onAuth = {
            world.rebindVirtualDisplay(leaseId = "lease-A", incarnation = "vd-2", displayId = 4)
            AuthResult.SUCCESS
        }

        val result = world.engine.submit(world.sendTapOnDisplay(4))
        assertTrue(result.action.reason != null, "the same lease with a new backend incarnation is a new screen")
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun anUnchangedLeaseStillDispatchesExactlyOnce() {
        val world = ScenarioWorld("lease-stable").bind(lease = "lease-A")
        val result = world.engine.submit(world.sendTapOnDisplay(4))
        assertTrue(result.action.reason != "display_not_bound", "a stable lease is fine")
        assertEquals(1, world.inputBackend.physicalInjections, "and exactly once")
    }

    // ---- the bound backend's own coherence (VD-MB-S3 r2 item 2) ----

    @Test
    fun aDisplayWithNoWindowsIsNotObservable() {
        val empty = ScenarioWorld("coherent-empty").current.copy(
            displayId = 4, windows = emptyList(), elements = emptyList(),
        )
        assertEquals("no_windows", empty.displayProblem(4))
    }

    @Test
    fun aReadThatStraddlesTwoDisplaysIsNotObservable() {
        val world = ScenarioWorld("coherent-straddle")
        val mixed = world.current.copy(
            displayId = 4,
            windows = world.current.windows.map { it.copy(displayId = 4) } +
                world.current.windows.first().copy(displayId = 0),
            elements = world.current.elements.map { it.copy(displayId = 4) },
        )
        assertEquals("window_on_other_display", mixed.displayProblem(4))

        // One element left behind on the main display: the read was not scoped to d4.
        val mixedElements = world.current.copy(
            displayId = 4,
            windows = world.current.windows.map { it.copy(displayId = 4) },
            elements = world.current.elements.drop(1).map { it.copy(displayId = 4) } +
                world.current.elements.first().copy(displayId = 0),
        )
        assertEquals("element_on_other_display", mixedElements.displayProblem(4))
    }

    @Test
    fun anObservationOfAnotherDisplayIsNotObservableForThisOne() {
        val world = ScenarioWorld("coherent-wrong")
        assertEquals("wrong_display", world.current.displayProblem(4))
        assertEquals(null, world.current.displayProblem(0), "the main display is coherent with itself")
        assertEquals(null, world.current.copy().displayProblem(0))
    }

    // ---- SetText read-back must not read another screen (r2 item 2) ----

    @Test
    fun theSetTextReadBackOnlySeesTheTargetsOwnDisplay() {
        val world = ScenarioWorld("readback-display")
        val element = world.current.elements.first { it.ref == "send" }
        val target = dev.pocketagent.contracts.ActionTarget(
            ref = "send", pkg = element.pkg, windowId = element.windowId,
            windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
            role = element.role, label = element.label, displayId = 0,
        )

        // The same ref exists on display 0 and on display 4. A read-back for display 0 must return display 0's.
        val foreign = element.copy(displayId = 4, value = "别的屏上的文字")
        val observation = world.current.copy(elements = world.current.elements + foreign)

        val read = observation.observedElement(target)
        assertNotNull(read, "the element on the target's display is found")
        assertEquals(0, read!!.displayId, "and it is the display-0 one")
        assertTrue(read.value != "别的屏上的文字", "the other screen's text is never read back")
    }

    @Test
    fun aReadBackForAVirtualDisplayDoesNotFallThroughToTheMainOne() {
        val world = ScenarioWorld("readback-vd")
        val element = world.current.elements.first { it.ref == "send" }
        val onVirtual = dev.pocketagent.contracts.ActionTarget(
            ref = "send", pkg = element.pkg, windowId = element.windowId,
            windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
            role = element.role, label = element.label, displayId = 4,
        )
        // Only the main-display element exists.
        assertNull(world.current.observedElement(onVirtual), "no fallback to another display")
    }

    @Test
    fun theBindingIsReadLiveNotCopiedIntoTheConfig() {
        // Binding after the engine was built must work: the config holds a source, not a snapshot.
        val world = ScenarioWorld("lease-live")
        world.bind(lease = "lease-A")
        val reason = world.engine.submit(world.sendTapOnDisplay(4)).action.reason
        assertTrue(reason != "display_not_bound", "a binding made after construction is honoured; got $reason")
    }
}
