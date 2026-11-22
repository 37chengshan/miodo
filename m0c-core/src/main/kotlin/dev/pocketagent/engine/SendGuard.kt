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

    companion object {
        /** A host with no send path: nothing is a send, so nothing is checked. */
        val NONE: SendGuard = object : SendGuard {
            override fun isSend(request: ActionRequest, observation: Observation): Boolean = false
            override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
        }
    }
}
