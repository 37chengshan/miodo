package dev.pocketagent.m0c

import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.WindowType
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * VD-MB-S3: a non-zero display is no longer refused outright — it is allowed exactly when a
 * [dev.pocketagent.contracts.DisplayObservationBackend] is bound to that display, and refused otherwise.
 *
 * These are the JVM counter-examples from the v1 M-B list that concern the *binding*: the old rule
 * (`displayId != MAIN_DISPLAY_ID -> refuse`) has to become `requested display == the bound one`, without
 * ever letting a request in that no backend can observe.
 */
class DisplayBindingTest {

    @Test
    fun aNonZeroDisplayIsRefusedWhileNoBackendIsBound() {
        val world = ScenarioWorld("vd-unbound")
        val request = world.sendTap().let { it.copy(target = it.target.copy(displayId = 4)) }

        assertEquals("display_not_bound", world.engine.submit(request).action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty(), "nothing is prepared for an unobservable display")
    }

    @Test
    fun aRequestOnTheBoundDisplayIsNoLongerRefusedForItsDisplay() {
        val world = ScenarioWorld("vd-bound").withVirtualDisplay(displayId = 4)
        val request = world.sendTapOnDisplay(4)

        val reason = world.engine.submit(request).action.reason
        assertTrue(reason != "display_not_bound", "a bound display must not be refused for being bound; got $reason")
    }

    @Test
    fun aRequestOnAnotherDisplayIsStillRefusedWhenOnlyOneIsBound() {
        val world = ScenarioWorld("vd-other").withVirtualDisplay(displayId = 4)
        val request = world.sendTapOnDisplay(5)

        assertEquals("display_not_bound", world.engine.submit(request).action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty())
    }

    @Test
    fun theMainDisplayKeepsWorkingAlongsideABoundBackend() {
        val world = ScenarioWorld("vd-main-too").withVirtualDisplay(displayId = 4)
        val reason = world.engine.submit(world.sendTap()).action.reason
        assertTrue(reason != "display_not_bound", "the hands-off path on display 0 must keep working; got $reason")
    }

    @Test
    fun losingTheLeaseRefusesTheNextActionOnThatDisplay() {
        val world = ScenarioWorld("vd-lease-lost").withVirtualDisplay(displayId = 4)
        world.releaseVirtualDisplay()

        assertEquals("display_not_bound", world.engine.submit(world.sendTapOnDisplay(4)).action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty(), "a lost lease prepares nothing")
    }

    @Test
    fun anObservationWithoutAStampIsNotUsableOnABoundDisplay() {
        // The backend contract says currentStamp() is null after invalidation. An observation captured while the
        // stamp was null must not be accepted just because the display is bound.
        val world = ScenarioWorld("vd-null-stamp").withVirtualDisplay(displayId = 4)
        world.invalidateVirtualDisplayStamp()

        val reason = world.engine.submit(world.sendTapOnDisplay(4)).action.reason
        assertTrue(reason != null, "an unstamped observation cannot authorise an action; got $reason")
        assertTrue(world.inputBackend.physicalInjections == 0)
    }

    @Test
    fun anElementOnAnotherDisplayNeverAnswersARefLookup() {
        // `ref` is only unique within a display. A target asked for on display 4 must not be satisfied by an
        // element that happens to share the ref on display 0.
        val world = ScenarioWorld("vd-same-ref-other-display")
        val element = world.current.elements.first { it.ref == "send" }
        val foreign = element.copy(displayId = 4, windowId = 99)
        val observation = world.current.copy(elements = world.current.elements + foreign)
        val request = world.sendTap()   // displayId = 0, ref = "send"
        val resolved = dev.pocketagent.engine.ObservationFacts.observedTarget(request, observation)
        assertTrue(resolved == null || resolved.displayId == 0, "a display-4 element must not answer a display-0 lookup")
    }

    @Test
    fun aTapAtOnOneDisplayDoesNotMatchAnElementOnAnother() {
        val world = ScenarioWorld("vd-tapat")
        val element = world.current.elements.first()
        val observation = world.current.copy(
            elements = listOf(element.copy(displayId = 4)),
            displayId = 0,
        )
        val request = world.sendTap().copy(
            params = dev.pocketagent.contracts.ActionParams.TapAt(
                x = element.bounds.left + 1, y = element.bounds.top + 1,
            ),
            target = world.sendTap().target.copy(displayId = 0),
        )
        val resolved = dev.pocketagent.engine.ObservationFacts.observedTarget(request, observation)
        assertNull(resolved, "a coordinate on display 0 must not resolve to a display-4 element")
    }

    @Test
    fun approvingOnABoundDisplayIsNotRefusedAsTheWrongDisplay() {
        // The production wiring the task is about: the approval path used to demand MAIN_DISPLAY_ID outright, so
        // every virtual-display approval died with `observation_wrong_display` before it could be dispatched.
        val world = ScenarioWorld("vd-approve").withVirtualDisplay(displayId = 4)
        val result = world.engine.submit(world.sendTapOnDisplay(4))
        assertTrue(
            result.action.reason != "observation_wrong_display",
            "a bound display must be approvable; got ${result.action.reason}",
        )
        assertEquals(1, world.authenticator.approvals.size, "the owner is asked once")
    }

    @Test
    fun anUnboundDisplayIsStillRefusedAsTheWrongDisplay() {
        val world = ScenarioWorld("vd-approve-unbound")
        val straddling = world.current.copy(
            displayId = 4,
            windows = world.current.windows.map { it.copy(displayId = 4) },
            elements = world.current.elements.map { it.copy(displayId = 4) },
        )
        world.current = straddling
        val result = world.engine.submit(world.sendTapOnDisplay(4))
        assertTrue(result.action.reason != null, "no backend, no approval; got ${result.action.reason}")
        assertEquals(0, world.authenticator.approvals.size, "and nobody is asked")
    }

    @Test
    fun aReconnectKeepsTheDisplayBoundButChangesTheIncarnation() {
        // v1 M-B "重连": same display id, new backend incarnation. A request prepared against the old incarnation
        // must not be dispatched after the reconnect.
        val world = ScenarioWorld("vd-reconnect").withVirtualDisplay(displayId = 4)
        val first = world.sendTapOnDisplay(4)
        world.reconnectVirtualDisplay()

        val second = world.sendTapOnDisplay(4)
        val r1 = world.engine.submit(first).action.reason
        val r2 = world.engine.submit(second).action.reason
        assertTrue(r1 != null || r2 != null, "one of the two must be refused across an incarnation change")
    }

    @Test
    fun injectedActionCannotHitOwnApprovalOverlay() {
        // The card's own "Allow" button lives in our package's overlay window. A tap the model proposed that lands
        // on it would be the model answering its own question, so `own_ui` refuses it — and a bound display does not
        // change that: the binding decides *which* screen, never *whose* window.
        val world = ScenarioWorld("vd-own-overlay").withVirtualDisplay(displayId = 4)
        val overlay = world.ownUiRequest().let { it.copy(target = it.target.copy(displayId = 4)) }

        assertEquals("own_ui", world.engine.submit(overlay).action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty(), "nothing is prepared for our own overlay")
        assertEquals(0, world.inputBackend.physicalInjections, "and nothing is injected into it")
    }
}
