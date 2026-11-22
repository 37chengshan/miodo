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
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08c: a send is proven by a stable conversation route and a *new outgoing* bubble, and it is written down
 * before the tap so an unconfirmed one is never sent twice.
 *
 * The cases here are the four ways M08b's seam could still send twice or claim a delivery it cannot see:
 * two same-named conversations, an inbound bubble with the same words, a backend that cannot say which side a
 * bubble is on, and a restart (or a new action id) that forgets what the previous process already did.
 */
class SendLedgerTest {

    private val chatPkg = "com.tencent.mm"
    private val now = 1_700_000_000_000L

    private fun element(ref: String, role: ElementRole, label: String? = null, value: String? = null, pkg: String = chatPkg) =
        Element(ref = ref, role = role, label = label, value = value, pkg = pkg, windowId = 10, bounds = Bounds(0, 0, 700, 100))

    /**
     * One screen of the synthetic chat app.
     *
     * [routes] are the conversation routes the app itself reports (`conv:<route>` title elements): two of them is
     * the same-named-chats case, none of them is the pre-M08c title-only screen. [bubbles] carry their direction
     * in the ref (`out:` / `in:` / anything else is a backend that cannot tell).
     */
    private fun chat(
        recipient: String = "妈妈",
        body: String? = null,
        bubbles: List<Pair<String, String>> = emptyList(),
        routes: List<String> = emptyList(),
        pkg: String = chatPkg,
    ) = Observation(
        taskId = "run-1", epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10)),
        elements = buildList {
            if (routes.isEmpty()) add(element("title", ElementRole.TEXT, label = recipient))
            else routes.forEach { route -> add(element("conv:$route", ElementRole.TEXT, label = recipient)) }
            if (body != null) add(element("box", ElementRole.EDIT_TEXT, value = body))
            bubbles.forEach { (ref, text) -> add(element(ref, ElementRole.TEXT, label = text)) }
            add(element("send", ElementRole.BUTTON, label = "发送"))
        },
    )

    private fun approved(
        approvalId: String? = "ap-1",
        body: String = "你好",
        route: String? = "chat-42",
        screenSourced: Boolean = false,
    ) = ApprovedSend(
        runId = "run-1", approvalId = approvalId, epoch = 1L, pkg = chatPkg,
        recipientRef = if (route == null) "title" else null, // the pre-M08c screen is identified by its title
        recipient = "妈妈", body = body, screenSourced = screenSourced,
        conversation = route?.let { ConversationRef(chatPkg, null, it) },
    )

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", chatPkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(approvalId: String = "ap-1") = Approval(
        approvalId = approvalId, taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute("妈妈", "你好"), authResult = AuthResult.SUCCESS,
    )

    private val store = MemoryKeyValueStore()
    private fun ledger() = SendLedger(store, { now })

    // ---- the conversation is the route, not the title ----

    @Test
    fun aSameNamedConversationOnAnotherRouteIsTheWrongConversation() {
        // The title says "妈妈" on both screens — the only thing that tells the two chats apart is the app's route.
        val check = SendEvidence.verifyDraft(approved(route = "chat-42"), chat(routes = listOf("chat-43")))
        assertEquals(SendCheck.Refused(SendProblem.WrongConversation), check)
    }

    @Test
    fun twoSameNamedConversationsAreHandedBackRatherThanGuessed() {
        val fresh = chat(routes = listOf("chat-42", "chat-43"))
        assertEquals(
            SendCheck.Refused(SendProblem.AmbiguousConversation),
            SendEvidence.verifyDraft(approved(route = "chat-42"), fresh),
        )
        // And the guard the app builds says the same thing: the tap never reaches the input layer.
        val guard = DraftSendGuard(approved = { approved(route = "chat-42") })
        assertEquals(SendProblem.AmbiguousConversation, guard.check(sendTap(), fresh, approval()))
    }

    // ---- delivery is a new *outgoing* bubble ----

    @Test
    fun anInboundBubbleWithTheSameWordsIsNotDelivery() {
        val before = chat(body = "你好", bubbles = listOf("out:1" to "你好", "in:1" to "你好"))
        // The other person writes the same sentence back: a new bubble, the same words, not our send.
        val inbound = chat(body = null, bubbles = listOf("out:1" to "你好", "in:1" to "你好", "in:2" to "你好"))
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, inbound))
        // The same screen plus one outgoing bubble with the words *is* delivery.
        val outgoing = chat(body = null, bubbles = listOf("out:1" to "你好", "in:1" to "你好", "in:2" to "你好", "out:2" to "你好"))
        assertEquals(DeliveryResult.Delivered, SendEvidence.classifyPostSend(before, outgoing))
    }

    @Test
    fun aBubbleWhoseDirectionCannotBeReadIsNotDelivery() {
        // A backend that cannot say which side a bubble is on cannot say the tap sent anything.
        val before = chat(body = "你好", bubbles = listOf("out:1" to "你好"))
        val after = chat(body = null, bubbles = listOf("out:1" to "你好", "b9" to "你好"))
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, after))
    }

    // ---- the write-ahead record, and what a restart does with it ----

    @Test
    fun theWriteAheadSurvivesARestartAndARepeatTapIsNotPrepared() {
        val ledger = ledger()
        assertTrue("the first prepare of this ticket is recorded", ledger.willDispatch("run-1:ap-1", approved()))
        // Same key again: the record already says this ticket may have gone, so nothing new is prepared.
        assertFalse(ledger.willDispatch("run-1:ap-1", approved()))

        // A restart is a new object over the same store: the state is the disk's, not the process's.
        val restarted = ledger()
        assertEquals(SendLedger.State.Dispatching, restarted.state("run-1:ap-1"))
        assertFalse("a record written before the tap never allows a retry", restarted.mayRetry("run-1:ap-1"))
        assertTrue("and it is what the card lists as unconfirmed", restarted.unconfirmed().contains("run-1:ap-1"))
    }

    @Test
    fun anIdenticalDraftUnderANewActionIdIsRefused() {
        val draft = approved(approvalId = "ap-2")
        ledger().willDispatch("run-1:ap-1", approved())
        val guard = DraftSendGuard(approved = { draft }, ledger = ledger())
        // Same app, same conversation, same words — a different action id and approval id. Not a first attempt.
        assertEquals(SendProblem.AlreadyPending, guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval("ap-2")))
        // A different body is a different message: the ordinary path is not blocked by someone else's record.
        val other = DraftSendGuard(approved = { approved(approvalId = "ap-2", body = "晚安") }, ledger = ledger())
        assertNull(other.check(sendTap(), chat(routes = listOf("chat-42"), body = "晚安"), approval("ap-2")))
        // Once the pending send settles as NotSent, the same words may be attempted again.
        ledger().record("run-1:ap-1", DeliveryResult.NotSent, approved())
        assertNull(guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval("ap-2")))
    }

    @Test
    fun theReadOnlyReconcileSettlesTheRecordButNeverSends() {
        val ledger = ledger()
        val draft = approved()
        ledger.willDispatch("run-1:ap-1", draft)
        val before = chat(routes = listOf("chat-42"), body = "你好", bubbles = listOf("out:1" to "你好"))

        // The post-crash screen has the words in an outgoing bubble: the send did go, and that settles it.
        val delivered = SendEvidence.classifyPostSend(before, chat(routes = listOf("chat-42"), body = null, bubbles = listOf("out:1" to "你好", "out:2" to "你好")))
        assertEquals(DeliveryResult.Delivered, delivered)
        assertEquals(DeliveryResult.Delivered, ledger.reconcile("run-1:ap-1", before, after = chat(routes = listOf("chat-42"), body = null, bubbles = listOf("out:1" to "你好", "out:2" to "你好"))))
        assertEquals(DeliveryResult.Delivered, ledger.state("run-1:ap-1")?.let { (it as? SendLedger.State.Settled)?.result })
        // Settled is final: rereading a screen cannot undo what the app already showed.
        assertNull(ledger.reconcile("run-1:ap-1", before, after = chat(routes = listOf("chat-42"), body = "你好")))

        // The unrung side: no new outgoing bubble leaves it unknown, and unknown never retries.
        val unknownKey = "run-1:ap-2"
        ledger.willDispatch(unknownKey, approved(approvalId = "ap-2"))
        ledger.reconcile(unknownKey, before, after = chat(routes = listOf("chat-42"), body = null, bubbles = listOf("out:1" to "你好")))
        assertEquals(DeliveryResult.Unknown, ledger.outcome(unknownKey))
        assertFalse(ledger.mayRetry(unknownKey))
        // A box that still holds the words and no new bubble is the one state that may be tried again.
        assertEquals(
            DeliveryResult.NotSent,
            ledger.reconcile(unknownKey, before, after = chat(routes = listOf("chat-42"), body = "你好", bubbles = listOf("out:1" to "你好"))),
        )
        assertTrue(ledger.mayRetry(unknownKey))
    }

    @Test
    fun theGuardWritesTheRecordOnlyWhenTheGateAuthorisedTheTap() {
        // `onDispatchAuthorized` is the gate's hook: nothing here is written by `check`, so a refused send does
        // not leave a record that would block the owner's next confirmation.
        val ledger = ledger()
        val guard = DraftSendGuard(approved = { approved() }, ledger = ledger)
        assertEquals(SendProblem.BodyChanged, guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "晚安"), approval()))
        assertNull(ledger.state("run-1:ap-1"))
        guard.onDispatchAuthorized(sendTap(), approval())
        assertEquals(SendLedger.State.Dispatching, ledger.state("run-1:ap-1"))
    }

    @Test
    fun theOrdinarySingleAppPathIsUnchanged() {
        // No route markers and no ledger records: the pre-M08c app (one chat window, title-only) still verifies
        // and still sends, so M08c's rules only add refusals where the evidence actually exists.
        val draft = approved(route = null)
        assertNull(DraftSendGuard(approved = { draft }, ledger = ledger()).check(sendTap(), chat(body = "你好"), approval()))
        assertTrue("and the ledger sees nothing to block", !ledger().conflicts(draft))
    }
}
