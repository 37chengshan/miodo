package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-1124 a15: the recipient a send stage confirmed is fixed before the card exists.
 *
 * The hole the review found: `CrossAppSendStage.decide` checked that the open conversation's title was the planned
 * person, but nothing carried that *identity* forward. The card then bound whatever conversation its own screen said
 * (`DraftSendGuard.onApprovalSnapshot`), and the dispatch compared against that — so a chat reached between the check
 * and the card became the approved recipient, with the same typed words verified against the wrong conversation.
 *
 * Three moments, each its own test:
 *  1. the check confirms A, the screen moves to B, the card is built → no card, no approval;
 *  2. the card is built for A, the screen moves to B before the tap → the guard refuses at dispatch;
 *  3. the same conversation, reordered on screen (different element order and generation) → still accepted.
 *
 * Everything here is the production guard and the production book, not a stand-in.
 */
class SendConversationBindingTest {

    private val chatPkg = "com.example.chat"
    private val SLOT = dev.pocketagent.agent.SlotName("text")
    private val now = 1_700_000_000_000L

    private fun element(
        ref: String,
        role: ElementRole,
        label: String = "",
        value: String? = null,
        chatEvidence: String? = null,
    ) = Element(
        ref = ref, role = role, label = label, value = value, pkg = chatPkg, windowId = 10,
        bounds = Bounds(0, 0, 700, 100), chatEvidence = chatEvidence,
    )

    /** One screen of the chat app; the conversation's own route is the title element's chat evidence. */
    private fun chat(
        route: String,
        body: String? = "你好",
        recipient: String = "妈妈",
        generation: Long = 1,
        /** Reordering the same conversation: the elements come in another order, nothing about the chat changes. */
        reversed: Boolean = false,
    ): Observation {
        val elements = buildList {
            // Production reads the route from `chatEvidence` (the app's own field); `ref` is the synthetic form.
            add(element("conv:$route", ElementRole.TEXT, label = recipient, chatEvidence = "conv:$route"))
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body))
            add(element("send", ElementRole.BUTTON, label = "发送"))
        }
        return Observation(
            taskId = "run-1", epoch = 1L, capturedAt = now, generation = generation, contentVersion = generation,
            incarnation = "inc",
            windows = listOf(Window(chatPkg, WindowType.APPLICATION, windowId = 10)),
            elements = if (reversed) elements.reversed() else elements,
        )
    }

    private fun book() = SendDraftBook().also { it.begin("run-1") }

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", chatPkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval() = Approval(
        approvalId = "ap-1", taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute("妈妈", "你好"), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = true,
    )

    /** The production guard, reading the same book the session uses. */
    private fun guard(drafts: SendDraftBook) = SendWiring.guard(
        drafts,
        SendWiring.SendGuardOptions(
            handsOff = { false },
            conversations = ConversationReader.byEvidence { it.chatEvidence },
            ownerAuth = OwnerAuth { dev.pocketagent.agent.crossapp.ApprovalOrigin.Owner },
            requireProvenConversation = true,
            conversationMatches = { cardRead -> drafts.conversationMatches(cardRead) },
        ),
    )

    /** The plan shape the real stage expects: one slot produced by an earlier stage, consumed by the last. */
    private fun plan(to: String = "妈妈") = dev.pocketagent.agent.AgentPlan(
        title = "t", app = "chat", pkg = chatPkg, to = to, body = "", steps = emptyList(),
        subtasks = listOf(
            dev.pocketagent.agent.Subtask("read", "A", "com.example.other", produces = SLOT),
            dev.pocketagent.agent.Subtask(
                "write", "chat", chatPkg,
                needs = listOf(dev.pocketagent.agent.SlotNeed(SLOT, dev.pocketagent.agent.SlotShape.TEXT)),
            ),
        ),
    )

    /** The composed draft the fill stage would leave: screen-sourced, for this recipient, with these words. */
    private fun composed() = ComposedDraft("妈妈", "你好", setOf(SLOT))

    /**
     * What the session does after `CrossAppSendStage.decide` says Go: the decision itself names the conversation,
     * and the session fixes exactly that.
     */
    private fun preCheckConfirms(drafts: SendDraftBook, route: String) {
        val decision = CrossAppSendStage.decide(plan(), composed(), chat(route))
        assertEquals(
            "the decision carries the conversation it read",
            CrossAppSendStage.Decision.Go(chatPkg, ConversationRef(chatPkg, null, route)),
            decision,
        )
        drafts.confirmConversation((decision as CrossAppSendStage.Decision.Go).conversation!!, "run-1")
    }

    @Test
    fun aConversationReachedBeforeTheCardIsNotApproved() {
        val drafts = book()
        // The pre-check confirmed chat-42 on the screen it read.
        preCheckConfirms(drafts, "chat-42")
        // By card time the app is on chat-43, with the same words typed (a draft visible in both chats).
        val problem = guard(drafts).onApprovalSnapshot(sendTap(), chat("chat-43"), approval())
        assertEquals("no card for a conversation the check never covered", SendProblem.WrongConversation, problem)
        assertNull("and nothing was approved", drafts.current())
    }

    @Test
    fun theConversationConfirmedIsTheOneTheCardBinds() {
        val drafts = book()
        preCheckConfirms(drafts, "chat-42")
        assertNull("the confirmed conversation is a card", guard(drafts).onApprovalSnapshot(sendTap(), chat("chat-42"), approval()))
        assertEquals("and it is the ticket's identity", "chat-42", drafts.current()?.conversation?.route)
    }

    @Test
    fun aConversationReachedAfterTheCardIsNotDispatched() {
        val drafts = book()
        preCheckConfirms(drafts, "chat-42")
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), chat("chat-42"), approval()))
        // The card was answered for chat-42; before the tap the app moved to chat-43 (same words visible).
        val problem = guard(drafts).check(sendTap(), chat("chat-43"), approval())
        assertEquals("a spent card is never a send to another chat", SendProblem.WrongConversation, problem)
    }

    @Test
    fun theSameConversationReorderedIsStillAccepted() {
        val drafts = book()
        preCheckConfirms(drafts, "chat-42")
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), chat("chat-42", generation = 1), approval()))
        // Same route, elements in a different order, a newer generation: still the confirmed conversation.
        assertNull(
            "a reorder is not a different recipient",
            guard(drafts).check(sendTap(), chat("chat-42", generation = 7, reversed = true), approval()),
        )
    }

    @Test
    fun aRunWithNoPreCheckKeepsItsOldCardBehaviour() {
        // Single-app runs never confirm a conversation; their card must still bind what its own screen says.
        val drafts = book()
        assertNull(guard(drafts).onApprovalSnapshot(sendTap(), chat("chat-99"), approval()))
        assertEquals("chat-99", drafts.current()?.conversation?.route)
    }

    @Test
    fun theBooksIdentityIsClearedByAnEpochChange() {
        val drafts = book()
        drafts.confirmConversation(ConversationRef(chatPkg, null, "chat-42"), "run-1")
        drafts.begin("run-2")
        assertNull("a new run inherits nothing", drafts.confirmedConversation())
        assertTrue("and no card is refused for a stale identity", drafts.conversationMatches(ConversationRef(chatPkg, null, "chat-7")))
    }
}
