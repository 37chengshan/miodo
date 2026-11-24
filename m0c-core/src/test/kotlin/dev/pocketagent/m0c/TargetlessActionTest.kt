package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Back, swipe and press_key through the **real** engine.
 *
 * The loop sends these with an empty ref: they name no element. Measured on 5560 (2026-11-23, real planner, 3 of 3
 * runs): the engine demanded one anyway, answered `target_unobservable`, and the run stopped with "this step needs
 * you" — so three of the model's tools had never worked. Every other test of them used a fake submitter that answers
 * COMPLETED, which is why none of them noticed. One real-gate test per tool, so it cannot happen again quietly.
 */
class TargetlessActionTest {

    /** A list row with words on it, and a clickable row whose words live in a child — the shape Settings really has. */
    private val row = Element(
        "row", ElementRole.LIST_ITEM, "关于手机", null, false, TARGET_PKG, 10, Bounds(0, 700, 800, 800), actionable = true,
    )
    private val blankRow = Element(
        "blank", ElementRole.OTHER, null, null, false, TARGET_PKG, 10, Bounds(0, 900, 800, 1000), actionable = true,
    )

    private fun world() = ScenarioWorld("targetless").apply {
        current = inboxObservation(extraElements = listOf(row, blankRow))
    }

    private fun request(params: ActionParams, pkg: String = TARGET_PKG) = ActionRequest(
        actionId = "act-1",
        toolCallId = "call-1",
        observationGeneration = 1L,
        target = ActionTarget(ref = "", pkg = pkg, windowId = 10, windowType = WindowType.APPLICATION),
        params = params,
        deadline = Long.MAX_VALUE,
    )

    private fun up(x: Int, y: Int) = ActionParams.Swipe(x, y, x, y - 400)

    private fun ScenarioWorld.run(params: ActionParams) = engine.submit(request(params))

    @Test
    fun backIsDispatched() {
        val w = world()
        val flow = w.run(ActionParams.Back)
        assertEquals(TaskState.COMPLETED, flow.state, flow.action.reason)
        assertEquals(1, w.inputBackend.physicalInjections)
    }

    @Test
    fun everyKeyThatSubmitsNothingIsDispatched() {
        KeySpec.entries.filterNot { it.submits }.forEach { key ->
            val w = world()
            val flow = w.run(ActionParams.Key(key.keyCode))
            assertEquals(TaskState.COMPLETED, flow.state, "${key.wire}: ${flow.action.reason}")
        }
    }

    @Test
    fun aKeyThatSubmitsIsNeverSentWithoutAnElementToApprove() {
        KeySpec.entries.filter { it.submits }.forEach { key ->
            val w = world()
            val flow = w.run(ActionParams.Key(key.keyCode))
            assertEquals(0, w.inputBackend.physicalInjections, key.wire)
            assertEquals("key_submit_needs_field", flow.action.reason, key.wire)
        }
    }

    @Test
    fun aSwipeOnAReadableRowIsDispatchedWithoutAsking() {
        val w = world()
        val flow = w.run(up(400, 750))
        assertEquals(TaskState.COMPLETED, flow.state, flow.action.reason)
        assertEquals(0, w.authenticator.approvals.size)
    }

    @Test
    fun aVerticalSwipeOverARowWithoutWordsIsDispatchedWithoutAsking() {
        val w = world()
        val flow = w.run(up(400, 950))
        assertEquals(TaskState.COMPLETED, flow.state, flow.action.reason)
        assertEquals(0, w.authenticator.approvals.size)
    }

    @Test
    fun aSidewaysSwipeOverARowWithoutWordsStillAsks() {
        // Swipe-to-delete and slide-to-pay are sideways; what the row is, nobody can read.
        val w = world()
        w.onAuth = { AuthResult.CANCEL }
        w.run(ActionParams.Swipe(700, 950, 100, 950))
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun aDiagonalSwipeThatIsMostlySidewaysStillAsks() {
        val w = world()
        w.onAuth = { AuthResult.CANCEL }
        w.run(ActionParams.Swipe(700, 950, 100, 700))
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun aShortVerticalDragOverARowWithoutWordsStillAsks() {
        val w = world()
        w.onAuth = { AuthResult.CANCEL }
        w.run(ActionParams.Swipe(400, 950, 400, 940))
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun aSwipeThatBeginsOnSendAsksAndIsBoundToThatControl() {
        val w = world()
        w.onAuth = { AuthResult.CANCEL }
        w.run(up(750, 460))
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals("send", w.authenticator.approvals.single().action.target.ref)
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun aVerticalSwipeThatBeginsOnSensitiveWordsStillAsks() {
        val w = world()
        w.current = w.inboxObservation(
            extraElements = listOf(
                Element("pay", ElementRole.TEXT, "立即支付", null, false, TARGET_PKG, 10, Bounds(0, 1200, 800, 1300), actionable = false),
            ),
        )
        w.onAuth = { AuthResult.CANCEL }
        w.run(up(400, 1_250))
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun aSwipeThatBeginsOnNothingIsRefused() {
        val w = world()
        val flow = w.run(up(400, 2_000))
        assertEquals(0, w.inputBackend.physicalInjections)
        assertEquals("target_unobservable", flow.action.reason)
    }

    @Test
    fun aSwipeThatBeginsOnAnotherAppsElementIsRefused() {
        val w = world()
        w.current = w.inboxObservation(
            extraElements = listOf(row.copy(ref = "theirs", pkg = "com.example.other", bounds = Bounds(0, 1200, 800, 1300))),
        )
        w.run(up(400, 1_250))
        assertEquals(0, w.inputBackend.physicalInjections)
    }

    @Test
    fun noneOfThemActsWhenAnotherAppIsInFront() {
        listOf(ActionParams.Back, ActionParams.Key(KeySpec.TAB.keyCode), up(400, 750)).forEach { params ->
            val w = world()
            w.current = w.inboxObservation(foregroundPkg = "com.example.other", extraElements = listOf(row))
            val flow = w.run(params)
            assertEquals(0, w.inputBackend.physicalInjections, "$params")
            assertTrue(flow.action.status != ActionStatus.COMPLETED, "$params")
        }
    }
}
