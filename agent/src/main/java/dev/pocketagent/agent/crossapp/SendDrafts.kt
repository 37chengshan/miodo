package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.TextKey
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem

/**
 * M08b: the per-run book of drafts, and the wiring that makes the M08a guard part of the app.
 *
 * What was missing after M08a was not a rule but a *record*: the gate could compare a draft with the screen, but
 * nothing told it which draft the owner had approved, and nothing marked whether the words had been read off a
 * screen. Both are here, per run, and both are cleared when the run's epoch ends.
 */

/**
 * A message body the loop is assembling, with the screen-read slots it was built from.
 *
 * [slots] is the provenance, and it is the *mark* rather than the text: a body is screen-sourced because the loop
 * reported that it used a value read from another app — never because the text happens to contain one. That
 * distinction is what stops a body that merely *quotes* a screen value (the owner typed it) from being treated as
 * screen-derived, and the reverse.
 */
data class ComposedDraft(val recipient: String, val body: String, val slots: Set<dev.pocketagent.agent.SlotName> = emptySet()) {
    val screenSourced: Boolean get() = slots.isNotEmpty()
}

/** One run's drafts: what the loop is assembling, and what the owner approved. Thread-safe: the loop and the UI differ. */
class SendDraftBook {
    private val lock = Any()
    private var composed: ComposedDraft? = null
    private var approved: ApprovedSend? = null

    /**
     * The conversation the pending card was built against (M08c).
     *
     * Bound at card time, before the approval exists: the session records its draft when the card is answered, and
     * this is the identity that draft must carry. An epoch change clears it with the rest.
     */
    private var pendingConversation: ConversationRef? = null

    /**
     * The conversation the send stage's pre-check confirmed (VD-1124 a15).
     *
     * Fixed *before* the card exists, from the same screen the pre-check read. The card must bind this identity and
     * nothing else: a conversation reached between the check and the card is a different recipient, and the owner's
     * confirmation would be for words they never saw in that chat.
     */
    private var checkedConversation: ConversationRef? = null
    private var checkedWeChatProof: WeChatIdentityProof? = null

    /** The run this book belongs to; a composition from any other run (or after a stop) is dropped. */
    private var run: String? = null

    /** A new run owns the book: everything the last one left is gone (11-22, OCR). */
    fun begin(runId: String) = synchronized(lock) {
        run = runId
        composed = null
        approved = null
        pendingConversation = null
        checkedConversation = null
        checkedWeChatProof = null
    }

    /**
     * The send stage confirmed this conversation on the screen it read (VD-1124 a15).
     *
     * Returns nothing: whether the card may then be built is [conversationMatches]'s answer, asked at card time.
     */
    fun confirmConversation(
        conversation: ConversationRef,
        runId: String? = null,
        weChatProof: WeChatIdentityProof? = null,
    ) = synchronized(lock) {
        if (runId == null || runId == run) {
            checkedConversation = conversation
            checkedWeChatProof = weChatProof
        }
        Unit
    }

    /** The identity the pre-check confirmed, or null when a stage that had one did not bind it. */
    fun confirmedConversation(): ConversationRef? = synchronized(lock) { checkedConversation }

    /** The strong W1/W2 WeChat proof confirmed at pre-check, or null when absent. */
    fun confirmedWeChatProof(): WeChatIdentityProof? = synchronized(lock) { checkedWeChatProof }

    /**
     * Whether the card's own read agrees with the pre-checked identity.
     *
     * A pre-check that confirmed a conversation and a card whose screen names another one is a refusal, not a
     * rebind: the two screens are different conversations, so the words the owner is about to approve were never
     * shown to them in the chat the check covered.
     */
    fun conversationMatches(cardRead: ConversationRef?): Boolean = synchronized(lock) {
        val want = checkedConversation ?: return true   // a run with no pre-check keeps its old card behaviour
        if (want.pkg == WeChatConversation.PACKAGE) {
            WeChatConversation.sameIdentity(want, cardRead)
        } else {
            want == cardRead
        }
    }

    /**
     * Writes the card's own snapshot as the run's draft (M08c).
     *
     * The guard calls this synchronously at approval time, with the approval and the screen it was read from, so
     * the ticket exists *before* any asynchronous card event can race it: the route, the run, the epoch and the
     * body are the guard's, and the only thing the composition may decide is whether the words came off a screen.
     * A later [approve] for the same ticket changes nothing — the card already made this draft, and the event is
     * a rendering of it.
     */
    fun recordTicket(draft: ApprovedSend): ApprovedSend = synchronized(lock) {
        val screen = composed?.takeIf { it.body == draft.body }?.screenSourced == true
        val ticket = draft.copy(screenSourced = screen)
        approved = ticket
        if (draft.conversation != null) pendingConversation = draft.conversation
        ticket
    }

    /**
     * Binds the conversation read from the card's own screen (M08c).
     *
     * Used by callers that only have the route (an earlier wiring); [recordTicket] also binds it.
     */
    fun bindConversation(conversation: ConversationRef) = synchronized(lock) {
        pendingConversation = conversation
        Unit
    }

    /**
     * The loop reports the body it has assembled and the slots it used.
     *
     * With [runId], the write counts only while that run owns the book: a fill stage that finishes its blocking
     * read after a Stop cleared the book, or after the next run began, must not leave its words for a later send
     * stage to check against. Without it (a single-run caller) the write is unconditional.
     */
    fun compose(draft: ComposedDraft, runId: String? = null) = synchronized(lock) {
        if (runId == null || runId == run) composed = draft
        Unit
    }

    /**
     * The owner (or the automatic approver) approved this run's message: record the ticket the gate will compare.
     *
     * The body is the one that was on the card, and its provenance is the composition's — only when the approved
     * body is the body that was marked. A body that changed between composing and approving has no mark, and a
     * send with no mark is an ordinary typed draft (the card has already been shown for it).
     */
    fun approve(
        runId: String,
        approvalId: String?,
        epoch: Long,
        pkg: String,
        recipientRef: String?,
        recipient: String,
        body: String,
        conversation: ConversationRef? = null,
    ): ApprovedSend = synchronized(lock) {
        // A different epoch is a different run: the previous draft and its composition belong to a task that is
        // over, and comparing them with this run's screen would be comparing two conversations.
        if (approved != null && approved?.epoch != epoch) {
            composed = null
            approved = null
            pendingConversation = null
        }
        // The card's snapshot is the ticket (M08c): an event that arrives later must not overwrite the route or
        // the provenance the guard wrote from the screen the owner saw.
        approved?.takeIf { it.approvalId == approvalId && it.approvalId != null && it.epoch == epoch }?.let { return it }
        val screen = composed?.takeIf { it.body == body }?.screenSourced == true
        ApprovedSend(runId, approvalId, epoch, pkg, recipientRef, recipient, body, screen, conversation ?: pendingConversation)
            .also { approved = it }
    }

    /** M08d: what the loop composed in this run, for the cross-app send stage's own pre-check. */
    fun composition(): ComposedDraft? = synchronized(lock) { composed }

    /** The draft the guard compares against, or null when there is nothing approved in this run. */
    fun current(): ApprovedSend? = synchronized(lock) { approved }

    /** New epoch, a cancelled approval, a finished run: nothing is approved any more. */
    fun clear() = synchronized(lock) {
        run = null
        composed = null
        approved = null
        pendingConversation = null
        checkedConversation = null
        checkedWeChatProof = null
    }
}

/** The one place the app builds its send guard, so a replay and production cannot use different ones. */
object SendWiring {

    /**
     * The guard for one run: the draft book that holds the approval, and the approval mode read live.
     *
     * [handsOff] is a lambda on purpose: the owner can switch the mode mid-run, and a cached answer would send a
     * screen-sourced body that became "hands-off" a second ago.
     */
    /**
     * Everything the production guard reads, as one value.
     *
     * The session supplies [handsOff], [ledger] and [ownerAuth] (the authenticator's ticket-level answer); the app
     * adapter supplies [conversations] and [bubbles] (`ConversationReader.byEvidence { it.chatEvidence }` and the
     * same for bubbles). [requireProvenConversation] is the fail-closed default.
     */
    data class SendGuardOptions(
        val handsOff: () -> Boolean,
        val ledger: SendLedger? = null,
        val conversations: ConversationReader = ConversationReader.ByRef,
        val bubbles: BubbleReader = BubbleReader.ByRef,
        val ownerAuth: OwnerAuth = OwnerAuth.Unknown,
        val requireProvenConversation: Boolean = true,
        /**
         * Whether the card's conversation is the one a send stage's pre-check confirmed (VD-1124 a15).
         *
         * Null for a single-app run: there is no pre-check, and the card binds what its own screen says.
         */
        val conversationMatches: ((ConversationRef?) -> Boolean)? = null,
        val weChatIdentity: ((Observation) -> WeChatBoundIdentity?)? = null,
        val requireStrongWeChatIdentity: Boolean = false,
    )

    fun guard(drafts: SendDraftBook, options: SendGuardOptions): SendGuard {
        val effectiveConversations = if (options.weChatIdentity != null || options.requireStrongWeChatIdentity) {
            val weChatReader = WeChatConversation.conversationReader(
                identityProvider = options.weChatIdentity ?: { null },
                requireStrongProof = options.requireStrongWeChatIdentity,
            )
            ConversationReader { observation ->
                if (dev.pocketagent.engine.ObservationFacts.foregroundPackage(observation) == WeChatConversation.PACKAGE) {
                    weChatReader.of(observation)
                } else {
                    options.conversations.of(observation)
                }
            }
        } else {
            options.conversations
        }
        return DraftSendGuard(
            approved = { drafts.current() },
            handsOff = options.handsOff,
            ledger = options.ledger,
            conversations = effectiveConversations,
            bubbles = options.bubbles,
            ownerAuth = options.ownerAuth,
            requireProvenConversation = options.requireProvenConversation,
            record = drafts::recordTicket,
            conversationMatches = options.conversationMatches,
            weChatIdentity = options.weChatIdentity,
            requireStrongWeChatIdentity = options.requireStrongWeChatIdentity,
        )
    }

    fun guard(drafts: SendDraftBook, ledger: SendLedger? = null, handsOff: () -> Boolean): SendGuard =
        guard(drafts, SendGuardOptions(handsOff = handsOff, ledger = ledger))

    /**
     * Whether this approval needs the owner's own card, even under hands-off (M08c).
     *
     * The coordinator wires this into the approval path: ask it *before* letting the automatic approver answer,
     * and a screen-sourced send shows the card instead. Until that branch exists, [DraftSendGuard] keeps refusing
     * such a send ([SendProblem.NotApproved]) — the fail-closed side of the same rule.
     */
    fun requiresOwnerCard(approval: Approval, drafts: SendDraftBook): Boolean {
        val draft = drafts.current() ?: return false
        if (draft.approvalId != null && draft.approvalId != approval.approvalId) return false
        return draft.screenSourced
    }
}

/** What a settled send tells the caller: the outcome, the receipt to show, and whether a retry is allowed. */
data class SendSettlement(val result: DeliveryResult, val receipt: TextKey, val mayRetry: Boolean)

object SendSettlements {

    /**
     * Classifies a send, records it, and answers with everything the caller needs.
     *
     * The recording happens here rather than at the call site so "it was classified but never written down" cannot
     * be a bug: an Unknown outcome that is not on disk is an Unknown outcome that a reconnect will treat as a first
     * attempt.
     */
    fun settle(
        key: String,
        before: Observation,
        after: Observation,
        ledger: SendLedger,
        approved: ApprovedSend? = null,
        bubbles: BubbleReader = BubbleReader.ByRef,
        conversations: ConversationReader = ConversationReader.ByRef,
    ): SendSettlement {
        // M08c: the explicit settle path is the draft's — key and classification both come from it, so a caller
        // cannot settle an action id that a retry minted afresh.
        if (approved != null) return ledger.settle(approved, before, after, bubbles, conversations)
        val result = SendEvidence.classifyPostSend(before, after, approved, bubbles, conversations)
        val durable = if (ledger.record(key, result, approved)) result else DeliveryResult.Unknown
        return SendSettlement(durable, SendEvidence.outcomeKey(durable), durable == DeliveryResult.NotSent)
    }
}

/** The sentence for one send refusal: why the tap did not happen, and what the owner has to do. */
object SendProblemCopy {

    fun refusalKey(wire: String?): TextKey? = SendProblem.entries.firstOrNull { it.wire == wire }?.let(::key)

    fun key(problem: SendProblem): TextKey = when (problem) {
        SendProblem.WrongApp -> TextKey.SendRefusedWrongApp
        SendProblem.WrongConversation -> TextKey.SendRefusedWrongConversation
        SendProblem.BodyChanged -> TextKey.SendRefusedBodyChanged
        SendProblem.StaleApproval -> TextKey.SendRefusedStale
        SendProblem.Unreadable -> TextKey.SendRefusedUnreadable
        SendProblem.NotApproved -> TextKey.SendRefusedNotApproved
        SendProblem.AmbiguousConversation -> TextKey.SendRefusedAmbiguousConversation
        SendProblem.AlreadyPending -> TextKey.SendRefusedAlreadyPending
        SendProblem.LedgerUnavailable -> TextKey.SendRefusedLedgerUnavailable
        SendProblem.UnrecognisedControl -> TextKey.SendRefusedUnrecognisedControl
        SendProblem.WeChatUnreadable -> TextKey.SendRefusedWeChatUnreadable
    }
}
