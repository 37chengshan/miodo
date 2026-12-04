package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Observation

/**
 * M08a: the question the gate asks immediately before a send.
 *
 * Defined here rather than in the agent module because the gate lives here, and the answer needs what only the app
 * layer knows (what a draft's conversation is, and where its body came from). [NONE] keeps every host that has no
 * send path exactly as it was.
 *
 * The split matters: the *decision* ([SendEvidence.verifyDraft] in the agent module) is pure and replayable, and
 * this interface is only the wire between it and the commit path.
 */
enum class SendProblem(val wire: String) {
    /** The screen is a different app from the one the draft was approved in. */
    WrongApp("send_wrong_app"),

    /** Same app, different conversation: the message would go to someone the owner did not confirm. */
    WrongConversation("send_wrong_conversation"),

    /** The input no longer holds the approved words (or holds something else entirely). */
    BodyChanged("send_body_changed"),

    /** The draft, the run/epoch or the approval it was confirmed under is no longer the one in force. */
    StaleApproval("send_stale_approval"),

    /** Nothing readable to compare: no input box, no conversation title, the screen could not be read. */
    Unreadable("send_unreadable"),

    /** This draft may not go without the owner's card (a screen-sourced body), and there is no such approval. */
    NotApproved("send_not_approved"),

    /**
     * More than one conversation on screen can plausibly be the one the draft belongs to.
     *
     * Same-named chats are a real thing, and a title string cannot tell two of them apart: when the screen offers
     * two distinct conversation routes, the run hands back instead of guessing which one the message would go to.
     */
    AmbiguousConversation("send_ambiguous_conversation"),

    /**
     * A send with these exact words to this conversation may already have gone.
     *
     * The record is written before the physical tap; an unconfirmed one is never sent again — not under a new
     * action id, not by an automatic continuation, not by a resume flow.
     */
    AlreadyPending("send_already_pending"),

    /**
     * The send record could not be made durable, so the send was refused rather than made unrecorded.
     *
     * An unrecorded send is one a restart cannot see: it could be repeated as a first attempt. Refusing is the
     * only answer that keeps "never send twice" true.
     */
    LedgerUnavailable("send_ledger_unavailable"),

    /**
     * A sensitive tap where only a send belongs, on a control the send rules do not recognise as one.
     *
     * The cross-app send stage exists to press Send once. A press the rules cannot class as a send would get the
     * owner's card but no write-ahead record, so a retry after an unclear outcome could send twice; it is refused
     * before the card (11-22).
     */
    UnrecognisedControl("send_unrecognised_control"),

    /**
     * WeChat's chat page has no readable tree, so neither its title nor its draft can be confirmed.
     *
     * Its own code so the card can say "turn on WeChat's accessibility mode" rather than "I cannot read the
     * screen", which sends the owner to our accessibility toggle — the wrong switch.
     */
    WeChatUnreadable("send_wechat_unreadable"),
}

interface SendGuard {

    /**
     * Whether this action is the one that turns a draft into a sent message.
     *
     * Typing into the box is [dev.pocketagent.contracts.ActionParams.SetText], which is not a send; the check is
     * for the press that makes it real.
     */
    fun isSend(request: ActionRequest, observation: Observation): Boolean

    /** The refusal, or null when the screen still shows the draft the owner approved. */
    fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem?

    /**
     * Called once the send is authorised and is about to reach the input layer.
     *
     * This is the write-ahead point: a guard with a ledger records "this may have executed" here, *before* any
     * physical input, so a crash between the two leaves a record that says so rather than a silent gap. A guard
     * with no ledger does nothing.
     *
     * A non-null answer is **executed**: the gate refuses the barrier and nothing reaches the screen. It is only
     * asked after every other check and after the one-shot token is spent, so an answer here is the last word
     * (a store that could not make the record durable is a refusal, not a pass with no record).
     */
    fun onDispatchAuthorized(request: ActionRequest, approval: Approval?): SendProblem? = null

    /** The final revalidated screen, for durable recovery evidence in the same write-ahead transaction. */
    fun onDispatchAuthorized(request: ActionRequest, approval: Approval?, fresh: Observation): SendProblem? =
        onDispatchAuthorized(request, approval)

    /** Settle this ticket only when the backend proved it never submitted the approved input. */
    fun onDispatchNotPerformed(approval: Approval?) = Unit

    /**
     * Called with the approval and the screen the approval was issued against, before the token is spent.
     *
     * A send whose conversation has no stable route on the approved screen has no identity to verify later, and
     * this is the last place to say so without spending the owner's card: a non-null answer refuses the send
     * before consumption and before dispatch. A guard that does not prove conversations answers null.
     */
    fun onApprovalSnapshot(request: ActionRequest, observation: Observation, approval: Approval?): SendProblem? = null

    /**
     * Whether a person must answer this sensitive action's card, hands-off or not.
     *
     * Every send does. A guard may widen it: in a cross-app run any sensitive tap may be the one that sends words
     * read from another app — a send control the send rules do not recognise is still flagged sensitive — and
     * hands-off would otherwise approve that tap itself (11-22, OCR).
     */
    fun requiresOwner(request: ActionRequest, observation: Observation): Boolean = isSend(request, observation)

    companion object {
        /** A host with no send path: nothing is a send, so nothing is checked. */
        val NONE: SendGuard = object : SendGuard {
            override fun isSend(request: ActionRequest, observation: Observation): Boolean = false
            override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
        }
    }
}
