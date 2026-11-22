package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08a: a send is the approval, the recipient and the words — all three, at the moment of the tap — and the
 * evidence afterwards says "delivered", "not sent", or "I cannot tell you".
 *
 * The cases here are the ways a message goes to the wrong place or the app claims a success it does not have.
 */
class SendEvidenceTest {

    private val chatPkg = "com.tencent.mm"
    private val therapistPkg = "com.eg.therapy"
    private val now = 1_700_000_000_000L

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null, pkg: String = chatPkg) =
        Element(
            ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10,
            bounds = Bounds(0, 0, 700, 100),
        )

    private fun chat(
        recipient: String = "妈妈",
        body: String? = "明天 18°C 多云，记得带伞",
        bubbles: List<String> = emptyList(),
        pkg: String = chatPkg,
        taskId: String = "run-1",
        epoch: Long = 1L,
    ): Observation = Observation(
        taskId = taskId,
        epoch = epoch,
        capturedAt = now,
        generation = 1,
        contentVersion = 1,
        incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 0)),
        elements = buildList {
            add(element("title", ElementRole.TEXT, label = recipient, pkg = pkg))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body, pkg = pkg))
            // M08c: bubbles carry their direction; only outgoing ones are this send's proof.
            bubbles.forEachIndexed { i, text -> add(element("out:$i", ElementRole.TEXT, label = text, pkg = pkg)) }
            // The send button exists in every screen: the guard classifies it from this label.
            add(element("send", ElementRole.BUTTON, label = "发送", pkg = pkg))
        },
    )

    private fun approved(
        recipient: String = "妈妈",
        body: String = "明天 18°C 多云，记得带伞",
        pkg: String = chatPkg,
        runId: String = "run-1",
        approvalId: String? = "ap-1",
        epoch: Long = 1L,
        screenSourced: Boolean = false,
    ) = ApprovedSend(
        runId = runId, approvalId = approvalId, epoch = epoch, pkg = pkg, recipientRef = "title",
        recipient = recipient, body = body, screenSourced = screenSourced,
    )

    @Test
    fun sameDisplayDifferentConversationConsumesNoApproval() {
        // The same app, the same screen, the same words — and the conversation was switched behind the approval.
        // A tap on send here would post the private draft into someone else's chat.
        val draft = approved(recipient = "妈妈")
        val elsewhere = chat(recipient = "爸爸")

        val verdict = SendEvidence.verifyDraft(draft, elsewhere)
        assertTrue(verdict is SendCheck.Refused)
        assertEquals(SendProblem.WrongConversation, (verdict as SendCheck.Refused).problem)

        // "Consumes no approval": the check is a comparison, not a ticket. The very same draft still passes on
        // its own conversation, so a refused attempt has spent nothing.
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draft, chat(recipient = "妈妈")))
    }

    @Test
    fun bodyChangedNeedsNewApproval() {
        val draft = approved()
        // One character is enough: the owner approved the words, and these are not the words.
        val edited = chat(body = "明天 25°C 晴，记得带伞")
        val verdict = SendEvidence.verifyDraft(draft, edited)
        assertEquals(SendProblem.BodyChanged, (verdict as SendCheck.Refused).problem)

        // Whitespace folding is allowed (a box re-wraps text), the words are not.
        assertEquals(SendCheck.Passed, SendEvidence.verifyDraft(draft, chat(body = "明天  18°C 多云，记得带伞 ")))
    }

    @Test
    fun aDraftFromAnotherRunOrAppIsStaleOrWrong() {
        val draft = approved()
        assertEquals(
            SendProblem.StaleApproval,
            (SendEvidence.verifyDraft(draft, chat(taskId = "run-2")) as SendCheck.Refused).problem,
        )
        assertEquals(
            SendProblem.StaleApproval,
            (SendEvidence.verifyDraft(draft, chat(epoch = 2)) as SendCheck.Refused).problem,
        )
        assertEquals(
            SendProblem.WrongApp,
            (SendEvidence.verifyDraft(draft, chat(pkg = therapistPkg)) as SendCheck.Refused).problem,
        )
        // No input box at all: nothing to compare, so nothing may be sent.
        assertEquals(
            SendProblem.Unreadable,
            (SendEvidence.verifyDraft(draft, chat(body = null)) as SendCheck.Refused).problem,
        )
    }

    @Test
    fun draftDisappearingIsNotDelivery() {
        // The tap happened, the box is empty, and no new bubble carries the words: this is the exact shape of a
        // failed send, a redraw or a crash. Calling it delivered would tell the owner a message they cannot see.
        val before = chat()
        val after = chat(body = null)
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, after))

        // A new bubble *and* an empty box is delivery.
        assertEquals(
            DeliveryResult.Delivered,
            SendEvidence.classifyPostSend(before, chat(body = null, bubbles = listOf("hi", "明天 18°C 多云，记得带伞"))),
        )
        // A new bubble but the box still holds the words: something was sent, but not necessarily this draft.
        assertEquals(
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(before, chat(bubbles = listOf("明天 18°C 多云，记得带伞"))),
        )
        // The box still holds the words and nothing new appeared: the tap did not send.
        assertEquals(DeliveryResult.NotSent, SendEvidence.classifyPostSend(before, chat()))
        // The app changed under the tap: nothing on the new screen says what happened.
        assertEquals(
            DeliveryResult.Unknown,
            SendEvidence.classifyPostSend(before, chat(pkg = therapistPkg)),
        )
    }

    @Test
    fun outcomeUnknownNeverReplaysAfterReconnect() {
        val store = MemoryKeyValueStore()
        val key = "run-1:act-send"
        // The tap was made and the screen could not answer.
        val result = SendEvidence.classifyPostSend(chat(), chat(body = null))
        assertEquals(DeliveryResult.Unknown, result)

        SendLedger(store) { now }.record(key, result)
        // A reconnect is a new process with the same store: the unconfirmed send must not be retried.
        val afterReconnect = SendLedger(store) { now }
        assertEquals(DeliveryResult.Unknown, afterReconnect.outcome(key))
        assertFalse("an unknown send is never replayed", afterReconnect.mayRetry(key))
        assertEquals(listOf(key), afterReconnect.unconfirmed())

        // The one outcome that may be retried is the one that says nothing went.
        afterReconnect.record(key, DeliveryResult.NotSent)
        assertTrue("a send that did not happen may be tried once more", afterReconnect.mayRetry(key))
        assertEquals(emptyList<String>(), afterReconnect.unconfirmed())
    }

    @Test
    fun screenSourcedDraftAlwaysRequiresApprovalInHandsOff() {
        // Hands-off may approve an ordinary draft — that is what the mode is for.
        assertFalse(SendEvidence.requiresOwnerCard(approved(screenSourced = false), handsOff = true))
        // A draft assembled from another app's screen is never auto-approved: the owner sees it once, whatever
        // the mode is. The automatic mode's promise is "you need not watch every step", not "you need not see
        // what it sends".
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = true), handsOff = true))
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = true), handsOff = false))
        assertTrue(SendEvidence.requiresOwnerCard(approved(screenSourced = false), handsOff = false))
    }

    @Test
    fun theSendClassIsThePressAndNeverTheTyping() {
        val tapSend = dev.pocketagent.contracts.ActionRequest(
            actionId = "a1", toolCallId = "c1", observationGeneration = 1,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "send", pkg = chatPkg, windowId = 10, windowType = WindowType.APPLICATION,
                role = ElementRole.BUTTON, label = null,
            ),
            params = dev.pocketagent.contracts.ActionParams.Tap,
            deadline = 0L,
        )
        assertTrue("a tap on the send button is a send", SendEvidence.isSendClass(tapSend, chat()))
        // Typing into the box is not a send, and neither is an editor action that searches.
        assertFalse(
            SendEvidence.isSendClass(
                tapSend.copy(params = dev.pocketagent.contracts.ActionParams.SetText("hi"), target = tapSend.target.copy(ref = "box")),
                chat(),
            ),
        )
        assertFalse(
            SendEvidence.isSendClass(tapSend.copy(params = dev.pocketagent.contracts.ActionParams.EditorAction("search")), chat()),
        )
        assertTrue(
            SendEvidence.isSendClass(tapSend.copy(params = dev.pocketagent.contracts.ActionParams.EditorAction("send")), chat()),
        )
    }

    @Test
    fun theGuardsHandsOffRuleRefusesAScreenSourcedSendWithoutACard() {
        // `requiresOwnerCard` is the rule; this is the mechanism that enforces it at the send. A screen-sourced
        // draft and an *automatic* approval (no owner's SUCCESS) must not go.
        val draft = approved(screenSourced = true)
        val guard = DraftSendGuard({ draft }, handsOff = { true })
        val request = dev.pocketagent.contracts.ActionRequest(
            actionId = "a1", toolCallId = "c1", observationGeneration = 1,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "send", pkg = chatPkg, windowId = 10, windowType = WindowType.APPLICATION,
                role = ElementRole.BUTTON, label = null,
            ),
            params = dev.pocketagent.contracts.ActionParams.Tap, deadline = 0L,
        )
        val auto = dev.pocketagent.contracts.Approval(
            approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000,
            action = request,
            targetDigest = dev.pocketagent.contracts.TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "x"),
            effectDigest = dev.pocketagent.contracts.EffectDigests.compute("妈妈", draft.body),
            authResult = null,
        )
        assertEquals(
            SendProblem.NotApproved,
            guard.check(request, chat(), auto),
        )
        // M08b: even a SUCCESS in hands-off is the *automatic* approver's, not the owner's — the mode skipped the
        // card — so the screen-sourced draft is still refused. That is the difference this fix makes: the auto path
        // can never carry words the owner has not seen.
        assertEquals(
            SendProblem.NotApproved,
            guard.check(request, chat(), auto.copy(authResult = dev.pocketagent.contracts.AuthResult.SUCCESS)),
        )
        // An ordinary (non-screen-sourced) draft is what hands-off is for.
        val ordinary = DraftSendGuard({ approved(screenSourced = false) }, handsOff = { true })
        assertEquals(null, ordinary.check(request, chat(), auto))
    }
}
