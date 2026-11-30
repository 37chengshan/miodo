package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test

/** The one adapter Lane C calls; it must delegate to the existing gate, never build a second one. */
class PhoneApprovalContractTest {

    private val pkg = SmsEvidence.PACKAGE
    private val now = 1_700_000_000_000L

    private fun smsTree() = Observation(
        taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1,
        incarnation = "inc", displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 4)),
        elements = listOf(
            Element("com.google.android.apps.messaging:id/recipient_text_view", ElementRole.EDIT_TEXT,
                value = "5551234", pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 1000, 100), displayId = 4),
            Element("com.google.android.apps.messaging:id/compose_message_text", ElementRole.EDIT_TEXT,
                value = "周五见", pkg = pkg, windowId = 10, bounds = Bounds(0, 2000, 1000, 2100), displayId = 4),
            Element("com.google.android.apps.messaging:id/send_message_button", ElementRole.BUTTON,
                label = "Send", pkg = pkg, windowId = 10, bounds = Bounds(900, 2100, 1000, 2200), displayId = 4),
        ),
    )

    private fun target() = ActionTarget(
        "com.google.android.apps.messaging:id/send_message_button", pkg, 10, WindowType.APPLICATION,
        ElementRole.BUTTON, "Send", displayId = 4,
    )

    private fun approval(body: String = "周五见") = Approval(
        approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000,
        action = ActionRequest("a", "c", 1, target(), ActionParams.Tap, deadline = 0L),
        targetDigest = TargetDigest(pkg, 10, target().ref, ElementRole.BUTTON, "Send", "digest", 4),
        effectDigest = EffectDigests.compute("5551234", body), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true,
    )

    @Test fun theSmsCardCannotRebindTheConversationConfirmedByTheCrossAppPrecheck() {
        val book = SendDraftBook().also {
            it.begin("run-1")
            it.confirmConversation(ConversationRef(pkg, null, "sms:5550000"), "run-1")
        }
        val contract = PhoneApprovalContract(book, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        val card = approval()
        assertEquals(dev.pocketagent.engine.SendProblem.WrongConversation,
            contract.sendGuard().onApprovalSnapshot(card.action, SmsEvidence.withEvidence(smsTree()), card))
        assertNull("a rejected recipient must never become the approved ticket", book.current())
    }

    @Test fun theSmsCardCannotSilentlyLoseScreenProvenanceAfterThePrecheck() {
        val book = SendDraftBook().also {
            it.begin("run-1")
            it.compose(ComposedDraft("5551234", "source value", setOf(dev.pocketagent.agent.SlotName("value"))), "run-1")
        }
        val contract = PhoneApprovalContract(book, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        val card = approval()
        assertNotNull("the composed source body changed before approval",
            contract.sendGuard().onApprovalSnapshot(card.action, SmsEvidence.withEvidence(smsTree()), card))
        assertNull(book.current())
    }

    @Test fun aCorrectRawSmsDraftPreservesItsSourceAndFormattedRecipient() {
        val source = ComposedDraft("5551234", "周五见", setOf(dev.pocketagent.agent.SlotName("value")))
        val book = SendDraftBook().also {
            it.begin("run-1")
            it.compose(source, "run-1")
            it.confirmConversation(ConversationRef(pkg, null, "sms:5551234"), "run-1")
        }
        val raw = smsTree().copy(elements = smsTree().elements.map {
            if (it.ref.contains("recipient_text")) it.copy(value = "555-1234") else it
        })
        val contract = PhoneApprovalContract(book, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        val card = approval().copy(effectDigest = EffectDigests.compute("555-1234", "周五见"))
        assertNull(contract.sendGuard().onApprovalSnapshot(card.action, raw, card))
        assertTrue(book.current()!!.screenSourced)
        assertNull(contract.sendGuard().check(card.action, raw, card))
        val plan = dev.pocketagent.agent.AgentPlan("send", "Messages", pkg, "5551234", "", emptyList(),
            subtasks = listOf(dev.pocketagent.agent.Subtask("fill", "Messages", pkg)))
        assertEquals(CrossAppSendStage.Decision.Go(pkg, ConversationRef(pkg, null, "sms:5551234")),
            CrossAppSendStage.decide(plan, source, SmsEvidence.withEvidence(raw)))
    }

    @Test
    fun theContractExposesTheRealSmsGuardAndRecipientRef() {
        val book = SendDraftBook().also { it.begin("run-1") }
        val readonly = PhoneApprovalContract(book)
        assertEquals(SmsEvidence.RECIPIENT_REF, readonly.recipientRef(pkg))
        assertNull("another app has no SMS synthetic ref", readonly.recipientRef("com.example.other"))
        val request = readonly.sms(pkg, target(), "5551234", "周五见").actionRequest("a", "c", 1, 0L)
        assertEquals(ActionParams.Tap, request.params)
        assertTrue(request.target.ref.endsWith("send_message_button"))
    }

    @Test
    fun theSmsGuardRefusesATitleOnlyPageAndAcceptsTheNumberBodyPage() {
        val book = SendDraftBook().also { it.begin("run-1") }
        val owner = PhoneApprovalContract(book, ledger = null, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        val enriched = SmsEvidence.withEvidence(smsTree())
        val approved = ApprovedSend("run-1", "ap-1", 1L, pkg, SmsEvidence.RECIPIENT_REF, "5551234", "周五见", true,
            ConversationRef(pkg, null, "sms:5551234"))
        val approval = Approval(
            approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000,
            action = ActionRequest("a", "c", 1, target(), ActionParams.Tap, deadline = 0L),
            targetDigest = TargetDigest(pkg, 10, "send", ElementRole.BUTTON, "Send", "digest", 4),
            effectDigest = EffectDigests.compute("5551234", "周五见"), authResult = AuthResult.SUCCESS,
            requiresHumanConfirmation = true,
        )
        val problem = owner.sendGuard().onApprovalSnapshot(approval.action, enriched, approval)
        assertNull(problem)
        assertEquals(SmsEvidence.RECIPIENT_REF, book.current()?.recipientRef)
        assertEquals("sms:5551234", book.current()?.conversation?.route)
        assertEquals("5551234", SmsEvidence.recipient(enriched))
    }
}
