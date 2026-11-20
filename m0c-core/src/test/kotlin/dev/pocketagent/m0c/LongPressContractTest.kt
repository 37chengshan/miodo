package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionKind
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.kind
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * W5e: the long press added for the self-check does not become a hole in the gate.
 *
 * A hold is a *second* touch primitive, and the invariant this repository holds is that a sensitive act uses exactly
 * one semantic `ACTION_CLICK`. So the cases that matter are the ones where a hold meets something consequential:
 *
 *  - it is classified exactly like a tap on the same element (a row menu can offer delete, so it must be *more*
 *    suspicious, never less);
 *  - with no observation it is `UNKNOWN`, which is the safe answer, rather than the `NONE` a new primitive might
 *    default to;
 *  - it resolves the element under it the same way a tap does.
 */
class LongPressContractTest {

    @Test
    fun aHoldHasItsOwnKindAndIsNotATap() {
        // The kind is what the device layer turns into a duration: a hold reported as a tap would send a 60 ms
        // press and call it a long press.
        assertEquals(ActionKind.LONG_PRESS, ActionParams.LongPress.kind)
        assertNotEquals(ActionKind.TAP, ActionParams.LongPress.kind)
        assertNotEquals(ActionKind.TAP_XY, ActionParams.LongPress.kind)
    }

    @Test
    fun aHoldWithNoObservationIsUnknownRatherThanSafe() {
        // The exact shape of the mistake this guards: a new params type falling into an `else -> NONE`.
        assertEquals(
            SensitivityReason.UNKNOWN,
            SensitivityRules.classify(ActionRequestFixture.hold(), observation = null),
        )
    }

    @Test
    fun aHoldIsClassifiedLikeATapOnTheSameElement() {
        // Both are classified against the same observation; whatever the tap needed approval for, the hold needs too.
        val request = ActionRequestFixture.hold()
        val tap = ActionRequestFixture.tap()
        val observation = ActionRequestFixture.observation()
        assertEquals(
            SensitivityRules.classify(request, observation),
            SensitivityRules.classify(tap, observation),
        )
    }

    @Test
    fun aHoldResolvesTheElementUnderItLikeATapDoes() {
        // The observable-target question is "which element did this act on", and for a coordinate gesture at the
        // element's centre the answer must not depend on whether the finger stayed down.
        val observation = ActionRequestFixture.observation()
        val held = ObservationFacts.observedTarget(ActionRequestFixture.hold(), observation)
        val tapped = ObservationFacts.observedTarget(ActionRequestFixture.tap(), observation)
        assertEquals(tapped?.ref, held?.ref)
        assertTrue(held != null, "the hold names the element it acted on")
    }

    /** The one non-obvious check: an approval-needing label is not waved through by being held. */
    @Test
    fun aHoldOnACommitWordStillNeedsApproval() {
        val observation = ActionRequestFixture.observation(label = "立即购买")
        val reason = SensitivityRules.classify(ActionRequestFixture.hold(label = "立即购买"), observation)
        assertNotEquals(SensitivityReason.NONE, reason)
    }
}

/** Small fixtures, so the four cases above read as one sentence each. */
private object ActionRequestFixture {

    private val display = 4

    fun observation(label: String = "继续") = Observation(
        taskId = "t",
        epoch = 1,
        capturedAt = 0,
        generation = 1,
        contentVersion = 1,
        incarnation = "selfcheck",
        displayId = display,
        windows = listOf(
            dev.pocketagent.contracts.Window(
                "dev.pocketagent.appui.proto",
                dev.pocketagent.contracts.WindowType.APPLICATION,
                windowId = 7,
                displayId = display,
            ),
        ),
        elements = listOf(
            dev.pocketagent.contracts.Element(
                ref = "n1",
                role = dev.pocketagent.contracts.ElementRole.BUTTON,
                label = label,
                pkg = "dev.pocketagent.appui.proto",
                windowId = 7,
                bounds = dev.pocketagent.contracts.Bounds(10, 10, 110, 60),
                actionable = true,
                displayId = display,
            ),
        ),
    )

    private fun request(params: ActionParams, label: String) = dev.pocketagent.contracts.ActionRequest(
        actionId = "a1",
        toolCallId = "a1",
        observationGeneration = 1,
        target = dev.pocketagent.contracts.ActionTarget(
            ref = "n1",
            pkg = "dev.pocketagent.appui.proto",
            windowId = 7,
            windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
            role = dev.pocketagent.contracts.ElementRole.BUTTON,
            label = label,
            displayId = display,
        ),
        params = params,
        deadline = Long.MAX_VALUE,
    )

    fun hold(label: String = "继续") = request(ActionParams.LongPress, label)

    fun tap(label: String = "继续") = request(ActionParams.Tap, label)
}
