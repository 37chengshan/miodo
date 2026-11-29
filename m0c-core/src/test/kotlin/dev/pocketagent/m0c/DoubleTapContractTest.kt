package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionKind
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.kind
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * G4 (Gap #10): double-tap contract in `m0c-core` — verifies [ActionParams.DoubleTap] cannot bypass the approval gate.
 *
 * Without these changes:
 * - [ActionParams.DoubleTap] and [ActionKind.DOUBLE_TAP] did not exist (callers got `double_tap_unsupported`).
 * - A new [ActionParams] variant not listed in [SensitivityRules.classify] would fall into `else -> NONE` and skip
 *   owner approval on sensitive targets (or when observation is null).
 * - [ObservationFacts.observedTarget] would not explicitly match [ActionParams.DoubleTap] alongside [ActionParams.Tap].
 */
class DoubleTapContractTest {

    @Test
    fun doubleTapHasItsOwnKindDistinctFromSingleTap() {
        assertEquals(ActionKind.DOUBLE_TAP, ActionParams.DoubleTap.kind)
        assertNotEquals(ActionKind.TAP, ActionParams.DoubleTap.kind)
        assertNotEquals(ActionKind.TAP_XY, ActionParams.DoubleTap.kind)
        assertNotEquals(ActionKind.LONG_PRESS, ActionParams.DoubleTap.kind)
    }

    @Test
    fun doubleTapWithNoObservationIsUnknownNotSafe() {
        // Without the null-observation branch in SensitivityRules.classify, this would return NONE.
        assertEquals(
            SensitivityReason.UNKNOWN,
            SensitivityRules.classify(fixtureRequest(), observation = null),
        )
    }

    @Test
    fun doubleTapIsClassifiedIdenticallyToTapOnSameElement() {
        val obs = fixtureObservation(label = "放大图片")
        assertEquals(
            SensitivityRules.classify(fixtureRequest(ActionParams.Tap, "放大图片"), obs),
            SensitivityRules.classify(fixtureRequest(ActionParams.DoubleTap, "放大图片"), obs),
        )
    }

    @Test
    fun doubleTapOnSensitiveLabelStillRequiresApproval() {
        // Without classifyElementTap handling ActionParams.DoubleTap, a double-tap on "立即购买" would return NONE
        // and bypass owner approval.
        val obs = fixtureObservation(label = "立即购买")
        val reason = SensitivityRules.classify(fixtureRequest(ActionParams.DoubleTap, "立即购买"), obs)
        assertNotEquals(SensitivityReason.NONE, reason)
    }

    @Test
    fun doubleTapResolvesObservedTargetLikeTap() {
        val obs = fixtureObservation(label = "放大图片")
        val dt = ObservationFacts.observedTarget(fixtureRequest(ActionParams.DoubleTap, "放大图片"), obs)
        val single = ObservationFacts.observedTarget(fixtureRequest(ActionParams.Tap, "放大图片"), obs)
        assertTrue(dt != null, "double-tap must resolve its observed target element")
        assertEquals(single?.ref, dt?.ref)
    }

    private fun fixtureObservation(label: String): Observation = Observation(
        taskId = "t",
        epoch = 1,
        capturedAt = 0,
        generation = 1,
        contentVersion = 1,
        incarnation = "g4",
        displayId = 4,
        windows = listOf(
            Window("com.example.gallery", WindowType.APPLICATION, windowId = 9, displayId = 4),
        ),
        elements = listOf(
            Element(
                ref = "img1",
                role = ElementRole.IMAGE,
                label = label,
                pkg = "com.example.gallery",
                windowId = 9,
                bounds = Bounds(100, 200, 900, 1200),
                actionable = true,
                displayId = 4,
            ),
        ),
    )

    private fun fixtureRequest(
        params: ActionParams = ActionParams.DoubleTap,
        label: String = "放大图片",
    ): ActionRequest = ActionRequest(
        actionId = "dt1",
        toolCallId = "dt1",
        observationGeneration = 1,
        target = ActionTarget(
            ref = "img1",
            pkg = "com.example.gallery",
            windowId = 9,
            windowType = WindowType.APPLICATION,
            role = ElementRole.IMAGE,
            label = label,
            displayId = 4,
        ),
        params = params,
        deadline = Long.MAX_VALUE,
    )
}
