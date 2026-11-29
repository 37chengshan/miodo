package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.engine.SendGuard

/**
 * The one adapter Lane C calls for a phone-originated approval: SMS uses the real send guard and evidence; a
 * dial/share action is submitted through the same `ApprovalEngine` with its own target and parameters.
 *
 * It intentionally does not create a second gate. The caller submits [request] through the existing
 * `ApprovalEngine`; this object only gives that submission the right request, guard, conversation reader and
 * recipient ref. A contract that built its own approver would be the second path this repo keeps removing.
 */
class PhoneApprovalContract(
    private val drafts: SendDraftBook,
    private val ledger: SendLedger? = null,
    private val ownerAuth: OwnerAuth = OwnerAuth.Unknown,
    private val handsOff: () -> Boolean = { false },
) {
    enum class Channel { SMS, PHONE, SHARE }

    data class Request(
        val channel: Channel,
        val pkg: String,
        val target: ActionTarget,
        val params: ActionParams,
        /** The number/contact the card must show, for SMS and dial. */
        val recipient: String?,
        val body: String? = null,
        val recipientRef: String? = null,
    ) {
        fun actionRequest(actionId: String, toolCallId: String, generation: Long, deadline: Long) =
            ActionRequest(
                actionId = actionId,
                toolCallId = toolCallId,
                observationGeneration = generation,
                target = target,
                params = params,
                deadline = deadline,
            )
    }

    /** The production send guard for Lane C's SMS stage. Phone/share use the engine's own gate. */
    fun sendGuard(): SendGuard = DraftSendGuard(
        approved = { drafts.current() },
        handsOff = handsOff,
        ledger = ledger,
        conversations = SmsEvidence.conversations(),
        bubbles = SmsEvidence.bubbles(),
        ownerAuth = ownerAuth,
        record = { drafts.recordTicket(it) },
    )

    fun conversations(): ConversationReader = SmsEvidence.conversations()

    fun bubbles(): BubbleReader = SmsEvidence.bubbles()

    /** `EngineConfig.recipientRef` for the stage target; only Messages needs a synthetic recipient ref. */
    fun recipientRef(pkg: String): String? = SmsEvidence.RECIPIENT_REF.takeIf { pkg == SmsEvidence.PACKAGE }

    /** Build the SMS send request; the target is the real send control from the observed tree. */
    fun sms(
        pkg: String,
        target: ActionTarget,
        recipient: String,
        body: String,
        recipientRef: String = SmsEvidence.RECIPIENT_REF,
    ): Request = Request(Channel.SMS, pkg, target, ActionParams.Tap, recipient, body, recipientRef)

    /** A dial/share request uses the same shape; the caller supplies the engine's target/parameters. */
    fun other(
        channel: Channel,
        pkg: String,
        target: ActionTarget,
        params: ActionParams,
        recipient: String? = null,
        body: String? = null,
    ): Request = Request(channel, pkg, target, params, recipient, body, recipientRef = null)
}
