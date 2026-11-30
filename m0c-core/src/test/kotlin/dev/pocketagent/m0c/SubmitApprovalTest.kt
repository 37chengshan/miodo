package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SubmitEffect
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * CAP-2: a recipient confirmation is a real, observable, owner-gated action.
 *
 * 20261129-095514 (msg01, 3/3 FAIL): Messages' "New conversation" screen has no conversation title and no message
 * body, so the configured recipient/body pair produced no effect digest and the gate handed off
 * `effect_unobservable` before the owner was asked. The fix gives the IME submit its own effect — the field's own
 * words, empty body — and proves the press by what the screen did (a chip, a consumed field, focus moving on).
 *
 * These tests also hold the gate's line: the press still asks the authenticator, a cancellation dispatches nothing,
 * and a *send* still gets the bubble verification instead of the recipient rule.
 */
class SubmitApprovalTest {

    private val pkg = TARGET_PKG
    private val windowId = 10

    private fun screen(
        generation: Long,
        vararg elements: Element,
        capturedAt: Long = 1_000_000L,
    ): Observation = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = capturedAt,
        generation = generation,
        windows = listOf(Window(pkg, WindowType.APPLICATION, ownedByUs = false, windowId = windowId)),
        elements = elements.toList(),
    )

    private fun field(value: String, focused: Boolean = true, ref: String = "to"): Element =
        Element(
            ref = ref,
            role = ElementRole.EDIT_TEXT,
            label = "To",
            value = value,
            sensitive = false,
            pkg = pkg,
            windowId = windowId,
            bounds = Bounds(0, 200, 800, 300),
            actionable = true,
            focused = focused,
        )

    private fun title(text: String): Element =
        Element(
            ref = "conversation-title",
            role = ElementRole.TEXT,
            label = text,
            value = null,
            sensitive = false,
            pkg = pkg,
            windowId = windowId,
            bounds = Bounds(0, 80, 800, 160),
        )

    /** The conversation the recipient confirm lands on: title + empty composer. */
    private fun conversation(generation: Long, recipient: String): Observation = screen(
        generation,
        title(recipient),
        Element(
            ref = "compose",
            role = ElementRole.EDIT_TEXT,
            label = "Text message",
            value = "",
            sensitive = false,
            pkg = pkg,
            windowId = windowId,
            bounds = Bounds(0, 1200, 800, 1400),
            actionable = true,
            focused = true,
        ),
        capturedAt = 1_000_000L,
    )

    private fun enter(ref: String = "to", action: String = "enter"): ActionRequest = ActionRequest(
        actionId = "act-enter",
        toolCallId = "call-enter",
        observationGeneration = 1L,
        target = ActionTarget(ref, pkg, windowId, WindowType.APPLICATION, ElementRole.EDIT_TEXT, "To"),
        params = ActionParams.EditorAction(action),
        deadline = Long.MAX_VALUE,
    )

    /** A guard that calls only `send`-style editor actions a send; `enter` is not one. */
    private fun editorGuard() = object : SendGuard {
        private fun isSendAction(request: ActionRequest): Boolean {
            val params = request.params as? ActionParams.EditorAction ?: return false
            return params.action == "send"
        }
        override fun isSend(request: ActionRequest, observation: Observation): Boolean = isSendAction(request)
        override fun check(request: ActionRequest, fresh: Observation, approval: dev.pocketagent.contracts.Approval?) =
            null
        override fun requiresOwner(request: ActionRequest, observation: Observation): Boolean = isSendAction(request)
    }

    // ---- the pure pieces ---------------------------------------------------------------------

    @Test
    fun theRecipientFieldsWordsAreTheEffectWhenThereIsNoConversationYet() {
        val observation = screen(1, field("5551234"))
        val effect = ObservationFacts.effectFor(enter(), observation, "com.android.messaging:id/title")
        assertEquals("5551234", effect?.recipient)
        assertEquals("", effect?.body)
    }

    @Test
    fun aRealConversationKeepsTheConfiguredRecipientAndBody() {
        // A send-shaped screen: the title ref the engine is configured with exists, so that pair wins.
        val observation = screen(
            1,
            Element("com.android.messaging:id/title", ElementRole.TEXT, "5551234", null, false, pkg, windowId, Bounds(0, 0, 800, 60)),
            field("", focused = true, ref = "input"),
        )
        val effect = ObservationFacts.effectFor(enter("input"), observation, "com.android.messaging:id/title")
        assertEquals("5551234", effect?.recipient)
        assertEquals("", effect?.body)
    }

    @Test
    fun aSubmitOnANonEditorHasNoFallbackEffect() {
        val button = Element("send", ElementRole.BUTTON, "Send", null, false, pkg, windowId, Bounds(0, 0, 100, 100), actionable = true)
        val effect = ObservationFacts.effectFor(enter("send"), screen(1, button), "title")
        assertEquals(null, effect)
    }

    @Test
    fun anEmptyFieldHasNoFallbackEffect() {
        assertEquals(null, ObservationFacts.effectFor(enter(), screen(1, field("")), "title"))
    }

    @Test
    fun aChipOrConsumedFieldOrMovedFocusProvesThePress() {
        val before = screen(1, field("5551234"))
        val effect = EffectDigests.compute("5551234", "")
        // 1. The field was consumed and the conversation title now carries the words.
        assertTrue(SubmitEffect.proved(before, conversation(2, "5551234"), enter(), effect))
        // 2. The field is still there but its text changed (the chip took it).
        assertTrue(SubmitEffect.proved(before, screen(2, field("")), enter(), effect))
        // 3. Focus moved to the message body.
        assertTrue(SubmitEffect.proved(before, screen(2, field("5551234"), field("", ref = "compose")), enter(), effect))
    }

    @Test
    fun anUnchangedScreenProvesNothing() {
        val before = screen(1, field("5551234"))
        val effect = EffectDigests.compute("5551234", "")
        assertFalse(SubmitEffect.proved(before, screen(2, field("5551234")), enter(), effect))
    }

    @Test
    fun aSendShapedEffectIsNeverJudgedByTheRecipientRule() {
        val before = screen(1, field("5551234"))
        assertFalse(SubmitEffect.proved(before, screen(2, field("")), enter(), EffectDigests.compute("5551234", "周五见")))
    }

    // ---- the gate ----------------------------------------------------------------------------

    private fun world(observation: Observation): ScenarioWorld =
        ScenarioWorld("cap2-submit").apply { current = observation }.withSendGuard(editorGuard())

    @Test
    fun aRecipientEnterAsksTheOwnerAndOnlyThenDispatches() {
        val w = world(screen(1, field("5551234")))
        // The screen after the press: the conversation with the number as its title.
        w.onDispatch = {
            w.current = conversation(2, "5551234")
            dev.pocketagent.contracts.ActionResult(ActionStatus.COMPLETED, "fake_key")
        }
        w.onAuth = { AuthResult.SUCCESS }

        val flow = w.engine.submit(enter())

        assertEquals(1, w.authenticator.approvals.size, "the approval is asked before any input")
        val approval = w.authenticator.approvals.single()
        assertEquals(EffectDigests.compute("5551234", ""), approval.effectDigest)
        assertFalse(approval.isSend, "an enter is not a send")
        assertEquals(1, w.inputBackend.physicalInjections)
        assertEquals(ActionParams.EditorAction("enter"), w.inputBackend.prepared.single().params)
        assertEquals("to", w.inputBackend.prepared.single().target.ref)
        assertEquals(
            TaskState.COMPLETED,
            flow.state,
            "${flow.action.reason}; journal=" + w.store.readAll().map { "${it.stage}:${it.detail}" },
        )
    }

    @Test
    fun aRefusedRecipientEnterDispatchesNothing() {
        val w = world(screen(1, field("5551234")))
        w.onAuth = { AuthResult.CANCEL }
        val flow = w.engine.submit(enter())
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections)
        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status)
        assertEquals("auth_cancel", flow.action.reason, "the owner said no; that is the decline code")
        assertEquals(TaskState.IDLE, flow.state)
    }

    /**
     * B3 (11-29 walk, ~95 s): the card ran out unanswered. The engine used to return the same `auth_cancel` as a
     * "no", so the model told the owner they had cancelled a confirmation they never saw. Expiry has its own code
     * and its own state: nothing was refused, the question just ran out of time.
     */
    @Test
    fun anUnansweredApprovalExpiresInsteadOfBeingDeclined() {
        val w = world(screen(1, field("5551234")))
        w.onAuth = { AuthResult.EXPIRED }
        val flow = w.engine.submit(enter())
        assertEquals(1, w.authenticator.approvals.size)
        assertEquals(0, w.inputBackend.physicalInjections, "an expired ticket dispatches nothing")
        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status)
        assertEquals("approval_expired", flow.action.reason)
        assertEquals(TaskState.EXPIRED, flow.state)
        assertTrue(
            w.store.readAll().any {
                it.stage == dev.pocketagent.contracts.Stage.EXPIRED && it.detail["reason"] == "approval_expired"
            },
            "the journal keeps the expiry stage: " + w.store.readAll().map { "${it.stage}:${it.detail}" },
        )
    }

    @Test
    fun aSendStillNeedsTheOwnerAndKeepsTheBubbleRule() {
        // The conversation screen with a draft in the composer; the guard calls a "send" editor action a send.
        val sent = screen(
            1,
            title("5551234"),
            field("周五见", ref = "compose"),
            Element("bubble-0", ElementRole.TEXT, "旧消息", null, false, pkg, windowId, Bounds(0, 900, 800, 1000)),
        )
        val w = ScenarioWorld("cap2-send").apply { current = sent }.withSendGuard(editorGuard())
        w.onAuth = { AuthResult.CANCEL }
        val flow = w.engine.submit(enter("compose", action = "send"))
        assertEquals(1, w.authenticator.approvals.size)
        assertTrue(w.authenticator.approvals.single().isSend)
        assertEquals(0, w.inputBackend.physicalInjections)
        assertEquals(ActionStatus.NOT_DISPATCHED, flow.action.status)
    }
}
