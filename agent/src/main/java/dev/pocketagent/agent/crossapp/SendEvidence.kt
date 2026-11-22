package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.RiskCategory
import dev.pocketagent.engine.RiskLabels
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.secrets.KeyValueStore

/**
 * M08a: the evidence a send needs, before and after the tap.
 *
 * Two questions, one file, both pure:
 *
 *  - **before**: is the draft on the screen still the one the owner approved? Same app, same conversation, same
 *    words, same run/epoch/approval. A mismatch is a new card — never a tap on send, and never a spent approval.
 *  - **after**: did it actually go? Only a new bubble carrying the approved words *with the input cleared* is
 *    delivery. The draft disappearing is not: a box can be cleared by a failed send, a redraw or a crash, and
 *    "the draft is gone" has been the shape of every false success this app has had.
 *
 * An unknown outcome is recorded, so a reconnect or a restart cannot send it twice.
 */

/** What the owner approved: which app, which conversation, which words, under which run and epoch. */
data class ApprovedSend(
    val runId: String,
    val approvalId: String?,
    val epoch: Long,
    val pkg: String,
    /** The conversation-title element's ref in that app, so "the same conversation" can be re-read. */
    val recipientRef: String?,
    /** The recipient as the card showed it. */
    val recipient: String,
    /** The exact body as the card showed it. */
    val body: String,
    /**
     * True when any of [body] came from a value read off a screen (a cross-app slot).
     *
     * Those sends always need the owner's card, whatever the approval mode is: the words were chosen by another
     * app's screen, and the automatic mode's promise is "you need not watch every step", not "you need not see
     * what it sends".
     */
    val screenSourced: Boolean = false,
)

/** The verdict of [SendEvidence.verifyDraft]. */
sealed interface SendCheck {
    data object Passed : SendCheck
    data class Refused(val problem: SendProblem) : SendCheck
}

/** What the screen says happened after the tap. */
sealed interface DeliveryResult {
    /**
     * A new bubble carries the approved body **and** the input is empty: the message is on the conversation's
     * screen, and there is nothing left unsent in the box.
     */
    data object Delivered : DeliveryResult

    /** The screen cannot answer (unreadable, another app, no new bubble, the box cleared with nothing sent). */
    data object Unknown : DeliveryResult

    /** The box still holds the words: the tap did not send anything. */
    data object NotSent : DeliveryResult
}

object SendEvidence {

    /**
     * Whether the draft the owner approved is still the draft on the screen.
     *
     * Everything is compared after whitespace folding: a chat box re-wraps text, and "the same words" is about
     * words. The recipient is compared the same way — a title is a title — but the *identity* of the conversation
     * is read through the app's own title ref, never "the first text on screen".
     */
    fun verifyDraft(approved: ApprovedSend, fresh: Observation): SendCheck {
        // The run and epoch are the ticket's own binding: a draft from another task is not this draft.
        if (fresh.taskId != approved.runId || fresh.epoch != approved.epoch) {
            return SendCheck.Refused(SendProblem.StaleApproval)
        }
        val pkg = ObservationFacts.foregroundPackage(fresh) ?: return SendCheck.Refused(SendProblem.Unreadable)
        if (pkg != approved.pkg) return SendCheck.Refused(SendProblem.WrongApp)

        val recipient = ObservationFacts.recipient(fresh, approved.pkg, approved.recipientRef)
            ?: return SendCheck.Refused(SendProblem.Unreadable)
        if (fold(recipient) != fold(approved.recipient)) {
            return SendCheck.Refused(SendProblem.WrongConversation)
        }

        val body = ObservationFacts.body(fresh, approved.pkg)
            ?: return SendCheck.Refused(SendProblem.Unreadable)
        if (fold(body) != fold(approved.body)) return SendCheck.Refused(SendProblem.BodyChanged)

        return SendCheck.Passed
    }

    /**
     * Whether a send must show the owner a card, given the approval mode.
     *
     * A body that came off a screen always needs the card — every mode, including hands-off. An ordinary body
     * follows the mode: hands-off may approve it, everything else already asks.
     */
    fun requiresOwnerCard(approved: ApprovedSend, handsOff: Boolean): Boolean = approved.screenSourced || !handsOff

    /**
     * What the screen says happened.
     *
     * The approved words are read from [before]'s own input box, so the classifier never trusts a value the caller
     * remembered. Delivered needs both halves: a *new* bubble with the words, and an empty box. Anything less is
     * Unknown, and a box that still holds the words is NotSent.
     */
    fun classifyPostSend(before: Observation, after: Observation, approved: ApprovedSend? = null): DeliveryResult {
        val pkg = ObservationFacts.foregroundPackage(after)
            ?: return DeliveryResult.Unknown
        // The app changed under the tap: nothing about the new screen says what happened to this send.
        if (pkg != ObservationFacts.foregroundPackage(before)) return DeliveryResult.Unknown
        if (approved != null) {
            if (verifyDraft(approved, before) != SendCheck.Passed ||
                after.taskId != approved.runId || after.epoch != approved.epoch ||
                ObservationFacts.recipient(after, pkg, approved.recipientRef)?.let(::fold) != fold(approved.recipient) ||
                ObservationFacts.inputElement(after, pkg) == null
            ) return DeliveryResult.Unknown
        }
        val words = ObservationFacts.body(before, pkg)?.takeIf { it.isNotBlank() }
            ?: return DeliveryResult.Unknown

        val remaining = ObservationFacts.body(after, pkg)
        val bubblesBefore = ObservationFacts.bubbleCount(before, pkg, words)
        val bubblesAfter = ObservationFacts.bubbleCount(after, pkg, words)

        // "Nothing was sent" is the words still in the box **and** no new bubble: a box can keep its text after a
        // failed send, and a bubble that appeared means something did go, whatever the box shows.
        val stillTyped = remaining != null && fold(remaining) == fold(words)
        if (stillTyped && bubblesAfter == bubblesBefore) return DeliveryResult.NotSent
        // Delivery needs both halves: a new bubble with these words, and nothing left in the box.
        if (bubblesAfter > bubblesBefore && remaining.isNullOrBlank()) return DeliveryResult.Delivered
        return DeliveryResult.Unknown
    }

    /**
     * Whether this action is the press that makes a message real.
     *
     * Two forms, both decided from the observation: an editor action that is a send, and a tap on an element whose
     * label is the repository's own send vocabulary ([RiskLabels] `SEND` — the same words that make the engine ask
     * for an approval). Typing into the box ([ActionParams.SetText]) is never a send.
     */
    fun isSendClass(request: ActionRequest, observation: Observation): Boolean {
        val params = request.params
        if (params is ActionParams.EditorAction) {
            return params.action.trim().lowercase() in SEND_ACTIONS
        }
        // A tap resolves through the same fact reader the gate uses, so the guard and the risk classifier agree
        // about which element the press hits.
        val target = ObservationFacts.observedTarget(request, observation) ?: return false
        if (target.role == dev.pocketagent.contracts.ElementRole.EDIT_TEXT) return false
        val label = target.label ?: return false
        return RiskLabels.find(label)?.category == RiskCategory.SEND
    }

    /**
     * The sentence the card shows for one outcome: copy lives in `res/values`, and this is the one mapping.
     *
     * [DeliveryResult.Delivered] takes the recipient; the other two are sentences of their own.
     */
    fun outcomeKey(result: DeliveryResult): dev.pocketagent.agent.TextKey = when (result) {
        DeliveryResult.Delivered -> dev.pocketagent.agent.TextKey.SendDelivered
        DeliveryResult.Unknown -> dev.pocketagent.agent.TextKey.SendUnknown
        DeliveryResult.NotSent -> dev.pocketagent.agent.TextKey.SendNotSent
    }

    /** `send` and the IME's own submit actions. A `search` action commits a query, not a message. */
    val SEND_ACTIONS = setOf("send", "send_message", "ime_action_send", "submit")

    private fun fold(text: String): String = text.trim().replace(Regex("\\s+"), " ")
}

/**
 * The device-side answer the gate asks for: an [SendGuard] over [SendEvidence].
 *
 * [approved] is read at check time (the session knows which draft is in force); [handsOff] says whether the
 * approval mode would otherwise skip the owner. A screen-sourced body is refused without an owner's card, so the
 * automatic mode cannot send words it never showed.
 */
class DraftSendGuard(
    private val approved: () -> ApprovedSend?,
    private val handsOff: () -> Boolean = { false },
) : SendGuard {

    override fun isSend(request: ActionRequest, observation: Observation): Boolean =
        SendEvidence.isSendClass(request, observation)

    override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? {
        if (!isSend(request, fresh)) return SendProblem.Unreadable
        val draft = approved() ?: return SendProblem.StaleApproval
        // The approval the gate holds must be the ticket the draft was confirmed under; another one is a stale
        // draft, not a new approval.
        if (approval != null && draft.approvalId != null && approval.approvalId != draft.approvalId) {
            return SendProblem.StaleApproval
        }
        // A body that came off a screen must be seen by the owner once. In hands-off mode the approval at this
        // point *is* the automatic one (the mode skips the card before the gate ever sees it), so a SUCCESS there
        // is the machine's and not the owner's: refused rather than sent.
        if (draft.screenSourced && handsOff()) return SendProblem.NotApproved
        if (SendEvidence.requiresOwnerCard(draft, handsOff()) &&
            approval?.authResult != dev.pocketagent.contracts.AuthResult.SUCCESS
        ) {
            return SendProblem.NotApproved
        }
        return when (val verdict = SendEvidence.verifyDraft(draft, fresh)) {
            SendCheck.Passed -> null
            is SendCheck.Refused -> verdict.problem
        }
    }
}

/**
 * The sends whose outcome is unknown, on disk.
 *
 * A record is what makes "never replay an unconfirmed send" survive a reconnect: the process that tapped send may
 * be gone before anything readable came back, and the next one must not treat its own retry as a first attempt.
 * Only [DeliveryResult.NotSent] may be retried — Delivered is finished, and Unknown is the state that must be
 * shown to the owner instead of repeated.
 */
class SendLedger(private val store: KeyValueStore, private val clock: () -> Long = { System.currentTimeMillis() }) {

    /** Records an outcome for [key] (a runId + actionId pair). */
    fun record(key: String, result: DeliveryResult) {
        val wire = when (result) {
            DeliveryResult.Delivered -> "delivered"
            DeliveryResult.NotSent -> "not_sent"
            DeliveryResult.Unknown -> "unknown"
        }
        store.put(prefix + key, "$wire@${clock()}")
        // The store cannot list its keys, so the ledger keeps its own index: without it a restart could not
        // answer "which sends are still unknown".
        val index = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
        if (index.add(key)) store.put(KEY_INDEX, index.joinToString("\n"))
    }

    /** The recorded outcome, or null when this send was never recorded. */
    fun outcome(key: String): DeliveryResult? = when (store.get(prefix + key)?.substringBefore('@')) {
        "delivered" -> DeliveryResult.Delivered
        "not_sent" -> DeliveryResult.NotSent
        "unknown" -> DeliveryResult.Unknown
        else -> null
    }

    /**
     * Whether this exact send may be attempted again.
     *
     * Only a recorded [DeliveryResult.NotSent] may: it is the one outcome that says the message did not go.
     */
    fun mayRetry(key: String): Boolean = outcome(key) == DeliveryResult.NotSent

    /** Sends still waiting for evidence, for the card's "I tapped send and could not confirm" line. */
    fun unconfirmed(): List<String> = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }
        ?.filter { outcome(it) == DeliveryResult.Unknown }
        ?.toList().orEmpty()

    private companion object {
        const val prefix = "send."
        const val KEY_INDEX = "send.index"
    }
}
