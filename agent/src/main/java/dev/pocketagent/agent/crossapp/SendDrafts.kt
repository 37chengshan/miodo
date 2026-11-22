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

    /** The loop reports the body it has assembled and the slots it used. */
    fun compose(draft: ComposedDraft) = synchronized(lock) {
        composed = draft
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
        }
        val screen = composed?.takeIf { it.body == body }?.screenSourced == true
        ApprovedSend(runId, approvalId, epoch, pkg, recipientRef, recipient, body, screen, conversation)
            .also { approved = it }
    }

    /** The draft the guard compares against, or null when there is nothing approved in this run. */
    fun current(): ApprovedSend? = synchronized(lock) { approved }

    /** New epoch, a cancelled approval, a finished run: nothing is approved any more. */
    fun clear() = synchronized(lock) {
        composed = null
        approved = null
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
    fun guard(drafts: SendDraftBook, ledger: SendLedger? = null, handsOff: () -> Boolean): SendGuard =
        DraftSendGuard(approved = { drafts.current() }, handsOff = handsOff, ledger = ledger)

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
    ): SendSettlement {
        val result = SendEvidence.classifyPostSend(before, after, approved)
        ledger.record(key, result, approved)
        return SendSettlement(result, SendEvidence.outcomeKey(result), ledger.mayRetry(key))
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
    }
}
