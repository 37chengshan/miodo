package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.SlotName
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
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.MemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M08c round 2: the ledger's durable transaction, the content identity across runs, and who answered the card.
 *
 * The cases here are the ways the production wiring could still send twice or claim a delivery it cannot see:
 * a store that could not write, a second tap with the same ticket, a restart that minted a new run id, a new task
 * that may explicitly send the same words again, an automatic approver standing in for the owner, and a settle
 * asked for by an action id rather than by the draft.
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
        taskId: String = "run-1",
    ) = Observation(
        taskId = taskId, epoch = 1L, capturedAt = now, generation = 1, contentVersion = 1, incarnation = "inc",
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
        runId: String = "run-1",
        approvalId: String? = "ap-1",
        body: String = "你好",
        route: String? = "chat-42",
        screenSourced: Boolean = false,
    ) = ApprovedSend(
        runId = runId, approvalId = approvalId, epoch = 1L, pkg = chatPkg,
        recipientRef = if (route == null) "title" else null, // the pre-M08c screen is identified by its title
        recipient = "妈妈", body = body, screenSourced = screenSourced,
        conversation = route?.let { ConversationRef(chatPkg, null, it) },
    )

    private fun sendTap() = ActionRequest(
        actionId = "a-send", toolCallId = "c-send", observationGeneration = 1,
        target = ActionTarget("send", chatPkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null),
        params = ActionParams.Tap, deadline = 0L,
    )

    private fun approval(
        approvalId: String = "ap-1",
        requiresHuman: Boolean = true,
    ) = Approval(
        approvalId = approvalId, taskId = "run-1", epoch = 1L, ttl = now + 60_000, action = sendTap(),
        targetDigest = TargetDigest(chatPkg, 10, "send", ElementRole.BUTTON, null, "digest-of-send"),
        effectDigest = EffectDigests.compute("妈妈", "你好"), authResult = AuthResult.SUCCESS,
        requiresHumanConfirmation = requiresHuman,
    )

    private val store = MemoryKeyValueStore()
    private fun ledger() = SendLedger(store, { now })

    /** A store whose transaction never commits: the write-ahead must notice and refuse, not dispatch unrecorded. */
    private class FailingStore(private val delegate: KeyValueStore = MemoryKeyValueStore()) : KeyValueStore by delegate {
        override fun get(key: String): String? = delegate.get(key)
        override fun put(key: String, value: String): Boolean = delegate.put(key, value)
        override fun putAll(values: Map<String, String>): Boolean = false
    }

    // ---- the durable write-ahead ----

    @Test
    fun theWriteAheadIsOneDurableTransactionAndAFailedStoreRefuses() {
        val draft = approved()
        val failing = SendLedger(FailingStore(), { now })
        val refused = failing.beginDispatch(draft)
        assertTrue("a transaction that did not commit is a refusal", refused is SendLedger.DispatchBegin.Refused)
        assertEquals(SendProblem.LedgerUnavailable, (refused as SendLedger.DispatchBegin.Refused).problem)
        assertNull("and nothing was recorded", failing.state(draft.ledgerKey))

        // The healthy store writes the record and the index together, in one call.
        val ok = ledger().beginDispatch(draft, ApprovalOrigin.Owner)
        assertTrue(ok is SendLedger.DispatchBegin.Recorded)
        assertEquals(SendLedger.State.Dispatching, ledger().state(draft.ledgerKey))
        assertTrue("the index is part of the same transaction", store.get("send.index")!!.contains(draft.ledgerKey))
        assertEquals("the answer is kept with the send", ApprovalOrigin.Owner, ledger().originOf(draft.ledgerKey))
    }

    @Test
    fun aRepeatTicketIsRefusedByItsOwnRecord() {
        val draft = approved()
        val first = ledger().beginDispatch(draft)
        assertTrue(first is SendLedger.DispatchBegin.Recorded)
        val second = ledger().beginDispatch(draft)
        assertEquals(SendProblem.AlreadyPending, (second as SendLedger.DispatchBegin.Refused).problem)
        // A restart is a new object over the same store: the record is the disk's, not the process's.
        assertFalse(SendLedger(store, { now }).mayRetry(draft.ledgerKey))
        assertTrue(SendLedger(store, { now }).unconfirmed().contains(draft.ledgerKey))
    }

    // ---- the content identity, across runs ----

    @Test
    fun anUnresolvedIdenticalSendBlocksANewRunId() {
        val old = approved(runId = "run-0", approvalId = "ap-0")
        ledger().beginDispatch(old)
        // A restart mints a new run id and the retry mints a new approval id — neither is a reason to send twice.
        val restarted = approved(runId = "run-9", approvalId = "ap-9")
        assertTrue(ledger().conflicts(restarted))
        val guard = DraftSendGuard(approved = { restarted }, ledger = ledger(), ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertEquals(
            SendProblem.AlreadyPending,
            guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "你好", taskId = "run-9"), approval("ap-9", requiresHuman = true)),
        )
        // A different body is a different message: the ordinary path is not blocked by someone else's record.
        val other = DraftSendGuard(approved = { approved(runId = "run-9", approvalId = "ap-9", body = "晚安") }, ledger = ledger(), ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertNull(other.check(sendTap(), chat(routes = listOf("chat-42"), body = "晚安", taskId = "run-9"), approval("ap-9", requiresHuman = true)))
    }

    @Test
    fun aDeliveredSendDoesNotBlockANewTaskButTheOldTicketCannotReplay() {
        val old = approved(runId = "run-0", approvalId = "ap-0")
        val first = ledger().beginDispatch(old)
        ledger().record(old.ledgerKey, DeliveryResult.Delivered, old)
        val repeated = approved(runId = "run-0", approvalId = "ap-repeat")
        assertTrue(ledger().conflicts(repeated))
        assertEquals(
            SendProblem.AlreadyPending,
            (ledger().beginDispatch(repeated) as SendLedger.DispatchBegin.Refused).problem,
        )
        // The owner starts a new task and explicitly approves the same words again: that is a new send.
        val fresh = approved(runId = "run-9", approvalId = "ap-9")
        assertFalse("a delivered send is a fact, not a block", ledger().conflicts(fresh))
        val guard = DraftSendGuard(approved = { fresh }, ledger = ledger(), ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertNull(guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "你好", taskId = "run-9"), approval("ap-9", requiresHuman = true)))
        // The *old* ticket, however, is a record that may have gone: it cannot be dispatched again.
        assertEquals(
            SendProblem.AlreadyPending,
            (ledger().beginDispatch(old) as SendLedger.DispatchBegin.Refused).problem,
        )
        assertTrue(first is SendLedger.DispatchBegin.Recorded)
    }

    // ---- who answered the card ----

    @Test
    fun automaticAndUnknownAnswersAreRefusedForASendEvenUnderHandsOff() {
        val draft = approved(screenSourced = true)
        assertTrue(
            "a screen-sourced send is refused when the machine answered",
            DraftSendGuard(approved = { draft }, handsOff = { true }, ownerAuth = OwnerAuth { ApprovalOrigin.Automatic })
                .check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval()) == SendProblem.NotApproved,
        )
        assertEquals(
            SendProblem.NotApproved,
            DraftSendGuard(approved = { draft }, handsOff = { true }, ownerAuth = OwnerAuth.Unknown)
                .check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval()),
        )
        // The owner's own answer is allowed even while hands-off is on: the card was theirs.
        assertNull(
            DraftSendGuard(approved = { draft }, handsOff = { true }, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
                .check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval()),
        )
        // A ticket that demands a human is the same rule for ordinary bodies: this round, every production send.
        val ordinary = approved(screenSourced = false)
        assertEquals(
            SendProblem.NotApproved,
            DraftSendGuard(approved = { ordinary }, handsOff = { true }, ownerAuth = OwnerAuth { ApprovalOrigin.Automatic })
                .check(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval()),
        )
    }

    @Test
    fun theCardSnapshotBindsTheRouteAndRecordsTheAnswer() {
        // The card's screen proves the route; the book keeps it until the approval arrives.
        val book = SendDraftBook()
        book.bindConversation(ConversationRef(chatPkg, null, "chat-42"))
        assertEquals("chat-42", book.approve("run-1", "ap-1", 1L, chatPkg, null, "妈妈", "你好").conversation?.route)

        val ledger = ledger()
        val ticket = ApprovedSend(
            runId = "run-1", approvalId = "ap-1", epoch = 1L, pkg = chatPkg, recipientRef = null,
            recipient = "妈妈", body = "你好", conversation = ConversationRef(chatPkg, null, "chat-42"),
        )
        assertTrue(ledger.approvalSnapshot(ticket, ApprovalOrigin.Automatic))
        assertEquals(ApprovalOrigin.Automatic, ledger.originOf(ticket.ledgerKey))
        // An answered card alone does not block the tap: the record becomes "dispatching" at the barrier.
        assertFalse(ledger.conflicts(ticket))
        assertTrue(ledger.beginDispatch(ticket, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)
        assertEquals(ApprovalOrigin.Owner, ledger.originOf(ticket.ledgerKey))
    }

    @Test
    fun theSnapshotRefusesAConversationItCannotProve() {
        val guard = DraftSendGuard(approved = { approved() }, ownerAuth = OwnerAuth.Unknown)
        assertEquals(
            SendProblem.Unreadable,
            guard.onApprovalSnapshot(sendTap(), chat(body = "你好"), approval()),
        )
        assertEquals(
            SendProblem.AmbiguousConversation,
            guard.onApprovalSnapshot(sendTap(), chat(routes = listOf("chat-42", "chat-43")), approval()),
        )
        // A guard that does not require the proof (a pre-M08c test) sees no objection.
        assertNull(
            DraftSendGuard(approved = { approved() }, requireProvenConversation = false)
                .onApprovalSnapshot(sendTap(), chat(body = "你好"), approval()),
        )
    }

    @Test
    fun theCardSnapshotIsTheDraftAndALaterEventDoesNotOverwriteIt() {
        val book = SendDraftBook()
        book.compose(ComposedDraft(recipient = "妈妈", body = "你好", slots = setOf(SlotName("chat"))))
        val guard = SendWiring.guard(
            book,
            SendWiring.SendGuardOptions(
                handsOff = { true },
                ledger = ledger(),
                conversations = ConversationReader.ByRef,
                ownerAuth = OwnerAuth { ApprovalOrigin.Owner },
            ),
        )
        // The card is built from this screen: the guard writes the complete draft synchronously.
        assertNull(guard.onApprovalSnapshot(sendTap(), chat(routes = listOf("chat-42"), body = "你好"), approval()))
        val ticket = book.current()!!
        assertEquals("ap-1", ticket.approvalId)
        assertEquals("run-1", ticket.runId)
        assertEquals("你好", ticket.body)
        assertEquals("chat-42", ticket.conversation?.route)
        assertTrue("the composition's slot mark is kept", ticket.screenSourced)
        // The asynchronous card event arriving later renders the same ticket; it cannot replace the route.
        val event = book.approve("run-1", "ap-1", 1L, chatPkg, null, "妈妈", "你好")
        assertEquals("chat-42", event.conversation?.route)
        assertEquals(ticket, book.current())
    }

    @Test
    fun aSameNamedConversationAfterTheTapIsNotDelivery() {
        val draft = approved(route = "chat-42")
        val before = chat(routes = listOf("chat-42"), body = "你好", bubbles = listOf("out:1" to "你好"))
        // The tap landed on the *other* "妈妈" — same title, same words in a new outgoing bubble, different route.
        val after = chat(routes = listOf("chat-43"), body = "", bubbles = listOf("out:1" to "你好", "out:2" to "你好"))
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, after, draft))
        assertEquals(
            DeliveryResult.Unknown,
            ledger().let { l ->
                l.beginDispatch(draft)
                l.settle(draft, before, after).result
            },
        )
        assertFalse(
            "what could not be proven is not retried",
            ledger().mayRetry(draft.ledgerKey),
        )
    }

    // ---- the settle API names the draft, never an action id ----

    @Test
    fun settleUsesTheDraftsKeyNeverAnActionId() {
        val draft = approved()
        ledger().beginDispatch(draft)
        val before = chat(routes = listOf("chat-42"), body = "你好", bubbles = listOf("out:1" to "你好"))
        val after = chat(routes = listOf("chat-42"), body = "", bubbles = listOf("out:1" to "你好", "out:2" to "你好"))
        val settlement = ledger().settle(draft, before, after)
        assertEquals(DeliveryResult.Delivered, settlement.result)
        assertEquals(DeliveryResult.Delivered, ledger().outcome(draft.ledgerKey))
        assertNull("an action id is not a ledger key", ledger().outcome("a-send"))
        // The old entry point with an action-id key still lands on the draft's record when a draft is given.
        SendSettlements.settle("a-send", before, after, ledger(), approved = draft)
        assertEquals(DeliveryResult.Delivered, ledger().outcome(draft.ledgerKey))
        assertNull(ledger().outcome("a-send"))
    }

    // ---- the evidence rules from round one, kept ----

    @Test
    fun aSameNamedConversationOnAnotherRouteIsTheWrongConversation() {
        assertEquals(
            SendCheck.Refused(SendProblem.WrongConversation),
            SendEvidence.verifyDraft(approved(route = "chat-42"), chat(routes = listOf("chat-43"))),
        )
    }

    @Test
    fun twoSameNamedConversationsAreHandedBackRatherThanGuessed() {
        val fresh = chat(routes = listOf("chat-42", "chat-43"))
        assertEquals(
            SendCheck.Refused(SendProblem.AmbiguousConversation),
            SendEvidence.verifyDraft(approved(route = "chat-42"), fresh),
        )
        val guard = DraftSendGuard(approved = { approved(route = "chat-42") }, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertEquals(SendProblem.AmbiguousConversation, guard.check(sendTap(), fresh, approval()))
    }

    @Test
    fun anInboundBubbleWithTheSameWordsIsNotDelivery() {
        val before = chat(body = "你好", bubbles = listOf("out:1" to "你好", "in:1" to "你好"))
        val inbound = chat(body = "", bubbles = listOf("out:1" to "你好", "in:1" to "你好", "in:2" to "你好"))
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, inbound))
        val outgoing = chat(body = "", bubbles = listOf("out:1" to "你好", "in:1" to "你好", "in:2" to "你好", "out:2" to "你好"))
        assertEquals(DeliveryResult.Delivered, SendEvidence.classifyPostSend(before, outgoing))
    }

    @Test
    fun aBubbleWhoseDirectionCannotBeReadIsNotDelivery() {
        val before = chat(body = "你好", bubbles = listOf("out:1" to "你好"))
        val after = chat(body = "", bubbles = listOf("out:1" to "你好", "b9" to "你好"))
        assertEquals(DeliveryResult.Unknown, SendEvidence.classifyPostSend(before, after))
    }

    @Test
    fun theReadOnlyReconcileSettlesTheRecordButNeverSends() {
        val ledger = ledger()
        val draft = approved()
        ledger.beginDispatch(draft)
        val before = chat(routes = listOf("chat-42"), body = "你好", bubbles = listOf("out:1" to "你好"))

        assertEquals(
            DeliveryResult.Delivered,
            ledger.reconcile(
                draft.ledgerKey, before,
                after = chat(routes = listOf("chat-42"), body = "", bubbles = listOf("out:1" to "你好", "out:2" to "你好")),
            ),
        )
        assertEquals(DeliveryResult.Delivered, ledger.outcome(draft.ledgerKey))
        // Settled is final: rereading a screen cannot undo what the app already showed.
        assertNull(ledger.reconcile(draft.ledgerKey, before, after = chat(routes = listOf("chat-42"), body = "你好")))

        // A different run: the same body in the same run is now deliberately refused as a duplicate.
        val unknownKey = approved(approvalId = "ap-2", runId = "run-2").also { ledger.beginDispatch(it) }.ledgerKey
        ledger.reconcile(unknownKey, before, after = chat(routes = listOf("chat-42"), body = "", bubbles = listOf("out:1" to "你好")))
        assertEquals(DeliveryResult.Unknown, ledger.outcome(unknownKey))
        assertFalse(ledger.mayRetry(unknownKey))
        // A box that still holds the words and no new outgoing bubble is the one state that may be tried again.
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
        val guard = DraftSendGuard(approved = { approved() }, ledger = ledger, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
        assertEquals(SendProblem.BodyChanged, guard.check(sendTap(), chat(routes = listOf("chat-42"), body = "晚安"), approval()))
        assertNull(ledger.state(approved().ledgerKey))
        assertNull(guard.onDispatchAuthorized(sendTap(), approval()))
        assertEquals(SendLedger.State.Dispatching, ledger.state(approved().ledgerKey))
    }

    @Test
    fun noInputSettlesOnlyTheExactReservedTicket() {
        val ledger = ledger()
        val draft = approved()
        val ticket = approval().copy(isSend = true)
        val fresh = approved(approvalId = "ap-next")
        assertTrue(ledger.beginDispatch(draft, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)
        assertFalse(ledger.recordNoInput(ticket.copy(approvalId = "ap-other")))
        assertTrue(ledger.conflicts(fresh))
        assertTrue(ledger.recordNoInput(ticket))
        assertEquals(DeliveryResult.NotSent, ledger.outcome(draft.ledgerKey))
        assertEquals(SendLedger.ResolutionSource.InputRefusal, ledger.resolutionSourceOf(draft.ledgerKey))
        assertFalse(ledger.conflicts(fresh))
        assertTrue(ledger.beginDispatch(draft) is SendLedger.DispatchBegin.Refused)
        assertTrue(ledger.beginDispatch(fresh) is SendLedger.DispatchBegin.Recorded)
    }

    @Test
    fun theOrdinarySingleAppPathIsUnchanged() {
        // No route markers and no ledger records: the pre-M08c app (one chat window, title-only) still verifies
        // and still sends, so M08c's rules only add refusals where the evidence actually exists.
        val draft = approved(route = null)
        assertNull(
            DraftSendGuard(approved = { draft }, ledger = ledger(), requireProvenConversation = false, ownerAuth = OwnerAuth { ApprovalOrigin.Owner })
                .check(sendTap(), chat(body = "你好"), approval()),
        )
        assertTrue(!ledger().conflicts(draft))
    }

    @Test
    fun emptyBodyKeyBlockingRecordDoesNotDeadlockOtherAppsOrMessages() {
        var fakeNow = now
        val ledger = SendLedger(store, { fakeNow })
        // Simulate legacy/unrecoverable record with empty bodyKey (`record(key, DeliveryResult.Unknown)` without draft).
        assertTrue(ledger.record("legacy-run:ap-legacy", DeliveryResult.Unknown))
        assertTrue(ledger.unconfirmed().contains("legacy-run:ap-legacy"))

        // Other apps and other messages must NOT be globally deadlocked.
        val otherDraft = approved(runId = "run-2", approvalId = "ap-2", body = "正常消息")
        assertFalse(ledger.conflicts(otherDraft))
        assertTrue(ledger.beginDispatch(otherDraft, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)

        // Legacy empty-bodyKey record remains in unconfirmed until resolved by owner.
        assertTrue(ledger.unconfirmed().contains("legacy-run:ap-legacy"))
    }

    @Test
    fun settledRecordsOlderThan30DaysArePrunedWhileBlockingRecordsArePreserved() {
        var fakeNow = now
        val ledger = SendLedger(store, { fakeNow })
        val oldDelivered = approved(runId = "run-old-del", approvalId = "ap-old-del", body = "旧消息1")
        val oldNotSent = approved(runId = "run-old-ns", approvalId = "ap-old-ns", body = "旧消息2")
        val oldUnknown = approved(runId = "run-old-unk", approvalId = "ap-old-unk", body = "未确认旧消息")

        assertTrue(ledger.beginDispatch(oldDelivered) is SendLedger.DispatchBegin.Recorded)
        assertTrue(ledger.record(oldDelivered.ledgerKey, DeliveryResult.Delivered, oldDelivered))
        assertTrue(ledger.beginDispatch(oldNotSent) is SendLedger.DispatchBegin.Recorded)
        assertTrue(ledger.record(oldNotSent.ledgerKey, DeliveryResult.NotSent, oldNotSent))
        assertTrue(ledger.beginDispatch(oldUnknown) is SendLedger.DispatchBegin.Recorded)
        assertTrue(ledger.record(oldUnknown.ledgerKey, DeliveryResult.Unknown, oldUnknown))

        // Advance clock by 31 days.
        fakeNow += 31L * 24 * 60 * 60 * 1000
        val fresh = approved(runId = "run-new", approvalId = "ap-new", body = "新消息")
        assertTrue(ledger.beginDispatch(fresh, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)

        assertNull("delivered >30d should be pruned", ledger.state(oldDelivered.ledgerKey))
        assertNull("not_sent >30d should be pruned", ledger.state(oldNotSent.ledgerKey))
        assertEquals(SendLedger.State.Settled(DeliveryResult.Unknown), ledger.state(oldUnknown.ledgerKey))
        assertTrue(ledger.unconfirmed().contains(oldUnknown.ledgerKey))
    }

    @Test
    fun resolveUnrecoverableFromOwnerUnlocksMissingSnapshotRecordAfterOwnerReview() {
        val ledger = ledger()
        val recovery = PendingSendRecovery(ledger)
        val stuck = approved(runId = "run-stuck", approvalId = "ap-stuck", body = "卡住的消息")
        assertTrue(ledger.beginDispatch(stuck) is SendLedger.DispatchBegin.Recorded)
        assertNull(recovery.snapshot(stuck.ledgerKey))

        // Passing Unknown must not clear a lock.
        assertFalse(recovery.resolveUnrecoverableFromOwner(stuck.ledgerKey, DeliveryResult.Unknown))
        assertTrue(recovery.blocks(stuck.copy(runId = "run-retry", approvalId = "ap-retry")))

        // Owner confirms it was not sent -> unlocks future sends and records OwnerReview source.
        assertTrue(recovery.resolveUnrecoverableFromOwner(stuck.ledgerKey, DeliveryResult.NotSent))
        assertFalse(recovery.blocks(stuck.copy(runId = "run-retry", approvalId = "ap-retry")))
        assertEquals(SendLedger.ResolutionSource.OwnerReview, ledger.resolutionSourceOf(stuck.ledgerKey))
    }

    @Test
    fun unrecoverablePendingListsStuckRecordsRequiresOwnerConfirmationAndPrunesOrphanedApprovingAfter30Days() {
        var fakeNow = now
        val store = MemoryKeyValueStore()
        val ledger = SendLedger(store, clock = { fakeNow })
        val recovery = PendingSendRecovery(ledger)

        val orphanedApproving = approved(runId = "run-appr", approvalId = "ap-appr", body = "未发送的审批")
        assertTrue(ledger.approvalSnapshot(orphanedApproving, ApprovalOrigin.Owner))

        val stuck = approved(runId = "run-stuck-2", approvalId = "ap-stuck-2", body = "待主人确认")
        assertTrue(ledger.beginDispatch(stuck, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)
        val pendingList = recovery.unrecoverablePending()
        assertEquals(1, pendingList.size)
        assertEquals(stuck.ledgerKey, pendingList.single().key)
        assertEquals(SendLedger.State.Dispatching, pendingList.single().state)

        // Missing owner confirmation must refuse unlocking.
        assertFalse(recovery.resolveUnrecoverableFromOwner(stuck.ledgerKey, DeliveryResult.NotSent, ownerConfirmed = false))
        assertTrue(recovery.blocks(stuck.copy(runId = "run-retry-2", approvalId = "ap-retry-2")))

        // Advance >30 days and trigger prune via beginDispatch: orphaned Approving is pruned while blocking Dispatching survives.
        fakeNow += 31L * 24 * 60 * 60 * 1000
        val fresh = approved(runId = "run-fresh", approvalId = "ap-fresh", body = "另一条新消息")
        assertTrue(ledger.beginDispatch(fresh, ApprovalOrigin.Owner) is SendLedger.DispatchBegin.Recorded)
        assertNull("orphaned Approving >30d should be pruned", ledger.state(orphanedApproving.ledgerKey))
        assertEquals(SendLedger.State.Dispatching, ledger.state(stuck.ledgerKey))

        assertTrue(recovery.resolveUnrecoverableFromOwner(stuck.ledgerKey, DeliveryResult.NotSent, ownerConfirmed = true))
        assertTrue(recovery.unrecoverablePending().none { it.key == stuck.ledgerKey })
    }
}
