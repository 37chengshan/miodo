package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Element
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

/**
 * A conversation's stable identity: the app's own route for it, never its display name.
 *
 * M08c: a title string cannot tell two "Mum" chats apart, and an identical-looking title is exactly the case
 * where guessing would send the words to the wrong person. [route] is whatever key the app itself uses for the
 * conversation (a chat id, a deeplink path); [activity] is extra evidence when the backend can resolve it.
 */
data class ConversationRef(val pkg: String, val activity: String?, val route: String)

/** What a screen says about which conversation is in front. */
sealed interface ConversationRead {
    data class Found(val ref: ConversationRef) : ConversationRead

    /** Two distinct conversations can plausibly be the one in front: the screen cannot pick between them. */
    data object Ambiguous : ConversationRead

    /** No conversation identity on this screen (another app, no route marker): nothing to compare. */
    data object Unreadable : ConversationRead
}

/**
 * How the app's own conversation route is read from a screen.
 *
 * The default follows the repository's synthetic convention: a conversation title carries its route in the
 * element ref as `conv:<route>`, and its label is only the display name. A real app's adapter supplies its own —
 * the guard never guesses a route out of a title string.
 */
fun interface ConversationReader {
    fun of(observation: Observation): ConversationRead

    companion object {
        /** Title elements' refs: `conv:<route>`. More than one distinct route means the screen is ambiguous. */
        val ByRef = ConversationReader { observation ->
            val pkg = ObservationFacts.foregroundPackage(observation) ?: return@ConversationReader ConversationRead.Unreadable
            val window = ObservationFacts.foregroundWindow(observation)
            val routes = observation.elements
                .filter { it.pkg == pkg && it.visible && !it.sensitive && it.ref.startsWith(TITLE_ROUTE_PREFIX) }
                .map { it.ref.removePrefix(TITLE_ROUTE_PREFIX) }
                .filter { it.isNotBlank() }
                .distinct()
            when (routes.size) {
                0 -> ConversationRead.Unreadable
                1 -> ConversationRead.Found(ConversationRef(pkg, window?.activity, routes.single()))
                else -> ConversationRead.Ambiguous
            }
        }

        /** The synthetic marker for a conversation's route. */
        const val TITLE_ROUTE_PREFIX = "conv:"
    }
}

/** Whether a bubble is the owner's own message or the other side's. */
enum class BubbleDirection { Outgoing, Inbound, Unknown }

/**
 * How a chat bubble's direction is read.
 *
 * Delivery is proven by *outgoing* bubbles only: an inbound message with the same words is the other person's
 * sentence, and counting it as delivery is the false success M08c exists to rule out. The default follows the
 * synthetic convention (`out:<id>` / `in:<id>`); anything else is Unknown and never counts as delivery.
 */
fun interface BubbleReader {
    fun of(element: Element): BubbleDirection

    companion object {
        val ByRef = BubbleReader { element ->
            when {
                element.ref.startsWith("out:") -> BubbleDirection.Outgoing
                element.ref.startsWith("in:") -> BubbleDirection.Inbound
                else -> BubbleDirection.Unknown
            }
        }
    }
}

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
    /** The stable route of the conversation, when the app supplied one (M08c). */
    val conversation: ConversationRef? = null,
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
    fun verifyDraft(
        approved: ApprovedSend,
        fresh: Observation,
        conversations: ConversationReader = ConversationReader.ByRef,
    ): SendCheck {
        // The run and epoch are the ticket's own binding: a draft from another task is not this draft.
        if (fresh.taskId != approved.runId || fresh.epoch != approved.epoch) {
            return SendCheck.Refused(SendProblem.StaleApproval)
        }
        val pkg = ObservationFacts.foregroundPackage(fresh) ?: return SendCheck.Refused(SendProblem.Unreadable)
        if (pkg != approved.pkg) return SendCheck.Refused(SendProblem.WrongApp)

        // M08c: the conversation is identified by the app's own route, not by its title. Two same-named chats are
        // exactly the case a title cannot answer, so the screen's ambiguity is a handback rather than a guess.
        when (val read = conversations.of(fresh)) {
            ConversationRead.Ambiguous -> return SendCheck.Refused(SendProblem.AmbiguousConversation)
            ConversationRead.Unreadable -> {
                // A route is required when the ticket holds one: an unreadable screen cannot confirm it.
                if (approved.conversation != null) return SendCheck.Refused(SendProblem.Unreadable)
            }
            is ConversationRead.Found -> {
                val want = approved.conversation
                if (want != null) {
                    if (want.pkg != read.ref.pkg || want.route != read.ref.route) {
                        return SendCheck.Refused(SendProblem.WrongConversation)
                    }
                    if (want.activity != null && read.ref.activity != null && want.activity != read.ref.activity) {
                        return SendCheck.Refused(SendProblem.WrongConversation)
                    }
                }
            }
        }

        val recipient = ObservationFacts.recipient(fresh, approved.pkg, approved.recipientRef)
        if (recipient == null) {
            // The route already proved the conversation; a title the card never recorded is not required.
            if (approved.conversation == null) return SendCheck.Refused(SendProblem.Unreadable)
        } else if (fold(recipient) != fold(approved.recipient)) {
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
    fun classifyPostSend(
        before: Observation,
        after: Observation,
        approved: ApprovedSend? = null,
        bubbles: BubbleReader = BubbleReader.ByRef,
    ): DeliveryResult {
        val pkg = ObservationFacts.foregroundPackage(after)
            ?: return DeliveryResult.Unknown
        // The app changed under the tap: nothing about the new screen says what happened to this send.
        if (pkg != ObservationFacts.foregroundPackage(before)) return DeliveryResult.Unknown
        if (approved != null) {
            if (verifyDraft(approved, before) != SendCheck.Passed ||
                after.taskId != approved.runId || after.epoch != approved.epoch ||
                (approved.recipientRef != null &&
                    ObservationFacts.recipient(after, pkg, approved.recipientRef)?.let(::fold) != fold(approved.recipient)) ||
                ObservationFacts.inputElement(after, pkg) == null
            ) return DeliveryResult.Unknown
        }
        val words = ObservationFacts.body(before, pkg)?.takeIf { it.isNotBlank() }
            ?: return DeliveryResult.Unknown

        val shown = SendEvidence.bubblesBetween(before, after, pkg, words, bubbles)

        // "Nothing was sent" is the words still in the box **and** no new outgoing bubble: a box can keep its text
        // after a failed send, and a bubble that appeared means something did go, whatever the box shows.
        val stillTyped = shown.remaining != null && fold(shown.remaining) == fold(words)
        if (stillTyped && shown.newOutgoing == 0) return DeliveryResult.NotSent
        // Delivery needs both halves: a *new outgoing* bubble with these words, and nothing left in the box. An
        // inbound bubble carrying the same words is the other person's sentence, not this send.
        if (shown.newOutgoing > 0 && shown.remaining.isNullOrBlank()) return DeliveryResult.Delivered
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

    /**
     * The bubble evidence one screen pair carries for these words (M08c).
     *
     * [newOutgoing] is the only positive proof there is: an outgoing bubble that was not there before. A bubble
     * with the same words but an inbound or unknown direction proves nothing — the other person can write the
     * same sentence, and a backend that cannot say which side a bubble is on cannot say a send happened.
     */
    data class BubbleEvidence(
        val outgoingBefore: Int,
        val outgoingAfter: Int,
        val sameTextBubbles: Int,
        val directionUnknownSameText: Int,
        val remaining: String?,
    ) {
        /** Outgoing bubbles that were not on the earlier screen. */
        val newOutgoing: Int get() = (outgoingAfter - outgoingBefore).coerceAtLeast(0)

        /** True when the screen shows the words but none of them is provably the owner's own. */
        val onlySameTextNotOurs: Boolean get() = sameTextBubbles > 0 && newOutgoing == 0
    }

    fun bubblesBetween(
        before: Observation,
        after: Observation,
        pkg: String,
        words: String,
        bubbles: BubbleReader = BubbleReader.ByRef,
    ): BubbleEvidence {
        fun count(observation: Observation, direction: BubbleDirection): Int =
            observation.elements.count {
                it.pkg == pkg && it.role == dev.pocketagent.contracts.ElementRole.TEXT && it.visible && !it.sensitive &&
                    fold(it.label.orEmpty()) == fold(words) && bubbles.of(it) == direction
            }
        val sameText = after.elements.count {
            it.pkg == pkg && it.role == dev.pocketagent.contracts.ElementRole.TEXT && it.visible && !it.sensitive &&
                fold(it.label.orEmpty()) == fold(words)
        }
        return BubbleEvidence(
            outgoingBefore = count(before, BubbleDirection.Outgoing),
            outgoingAfter = count(after, BubbleDirection.Outgoing),
            sameTextBubbles = sameText,
            directionUnknownSameText = count(after, BubbleDirection.Unknown),
            remaining = ObservationFacts.body(after, pkg),
        )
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
    private val ledger: SendLedger? = null,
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
        val verdict = when (val check = SendEvidence.verifyDraft(draft, fresh)) {
            SendCheck.Passed -> null
            is SendCheck.Refused -> check.problem
        }
        if (verdict != null) return verdict
        // M08c: the words to this conversation may already have gone under another action id, an automatic
        // continuation or a resume. The question is asked of the content, not of the ticket that asks it.
        return if (ledger?.conflicts(draft, keyOf(draft)) == true) SendProblem.AlreadyPending else null
    }

    override fun onDispatchAuthorized(request: ActionRequest, approval: Approval?) {
        val ledger = ledger ?: return
        val draft = approved() ?: return
        // The gate calls this after every check, right before the input layer: from here on a crash leaves a
        // record that says the message may have gone.
        ledger.willDispatch(keyOf(draft), draft)
    }

    /** The record's key: the run plus the approval it was confirmed under; the body identifies it otherwise. */
    private fun keyOf(draft: ApprovedSend): String =
        draft.runId + ":" + (draft.approvalId ?: "body:" + draft.body.hashCode())
}

/**
 * The sends whose outcome is unknown, on disk.
 *
 * A record is what makes "never replay an unconfirmed send" survive a reconnect: the process that tapped send may
 * be gone before anything readable came back, and the next one must not treat its own retry as a first attempt.
 * Only [DeliveryResult.NotSent] may be retried — Delivered is finished, and Unknown is the state that must be
 * shown to the owner instead of repeated.
 */
class SendLedger(
    private val store: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** A send's persisted state: either it may have reached the screen, or it has an outcome. */
    sealed interface State {
        /** Written before the physical input: the message may have gone, and nothing here can prove it did not. */
        data object Dispatching : State
        data class Settled(val result: DeliveryResult) : State
    }

    /**
     * Records that [key] is about to reach the screen (M08c write-ahead).
     *
     * Returns false when a record already exists: a second attempt with the same ticket is a repeat, not a first
     * try, and the caller must not prepare anything for it.
     */
    fun willDispatch(key: String, draft: ApprovedSend): Boolean {
        if (store.get(prefix + key) != null) return false
        store.put(prefix + key, "dispatching@${fingerprint(draft)}@${clock()}")
        indexAdd(key)
        return true
    }

    /** The persisted state, or null when this send has no record at all. */
    fun state(key: String): State? {
        val record = store.get(prefix + key) ?: return null
        return when (record.substringBefore('@')) {
            "dispatching" -> State.Dispatching
            "delivered" -> State.Settled(DeliveryResult.Delivered)
            "not_sent" -> State.Settled(DeliveryResult.NotSent)
            "unknown" -> State.Settled(DeliveryResult.Unknown)
            else -> null
        }
    }

    /**
     * Whether a draft with these exact words to this exact conversation has a record that is not "did not go".
     *
     * This is the answer to "a new action id, an automatic continuation, or a resume must not send it again":
     * the question is asked of the *content* (app, conversation route, folded body) and the run it belongs to,
     * not of an action id the retry can mint afresh. [exceptKey] is the send's own key, so its record does not
     * block itself.
     */
    fun conflicts(draft: ApprovedSend, exceptKey: String? = null): Boolean =
        records().any { record ->
            record.key != exceptKey &&
                record.fingerprint == fingerprint(draft) &&
                record.state != State.Settled(DeliveryResult.NotSent) &&
                record.runId == draft.runId
        }

    /**
     * Settles a send from read-only evidence after a crash or a reconnect (M08c).
     *
     * This never sends anything: it reads the two screens and the bubble directions, and either settles the record
     * (the outgoing bubble proves it went; the box still holding the words proves it did not) or leaves it
     * `Dispatching`/`Unknown` — which is also the answer that forbids a replay. A record that is already settled
     * is not rewritten: post-crash evidence cannot undo a delivery the app already showed.
     */
    fun reconcile(
        key: String,
        before: Observation,
        after: Observation,
        approved: ApprovedSend? = null,
        bubbles: BubbleReader = BubbleReader.ByRef,
    ): DeliveryResult? {
        val current = state(key)
        if (current !is State.Dispatching && current != State.Settled(DeliveryResult.Unknown)) return null
        val result = SendEvidence.classifyPostSend(before, after, approved, bubbles)
        record(key, result)
        return result
    }

    /** Records an outcome for [key] (a runId + approvalId pair). */
    fun record(key: String, result: DeliveryResult, draft: ApprovedSend? = null) {
        val wire = when (result) {
            DeliveryResult.Delivered -> "delivered"
            DeliveryResult.NotSent -> "not_sent"
            DeliveryResult.Unknown -> "unknown"
        }
        // The fingerprint is preserved across a settle so a later attempt's content check sees the same draft.
        val existing = store.get(prefix + key)?.split('@')?.getOrNull(1)?.takeIf { it.contains('') }
        val fp = existing ?: draft?.let(::fingerprint).orEmpty()
        store.put(prefix + key, "$wire@${fp}@${clock()}")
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
        ?.filter { state(it) == SendLedger.State.Dispatching || outcome(it) == DeliveryResult.Unknown }
        ?.toList().orEmpty()

    private data class Record(val key: String, val state: SendLedger.State, val fingerprint: String, val runId: String)

    private fun records(): List<Record> = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }
        ?.mapNotNull { key ->
            val raw = store.get(prefix + key) ?: return@mapNotNull null
            val parts = raw.split('@')
            val state = state(key) ?: return@mapNotNull null
            val fingerprint = if (parts.size >= 3) parts[1] else ""
            val runId = fingerprint.substringBefore('\u0001')
            Record(key, state, fingerprint, runId)
        }.orEmpty()

    private fun indexAdd(key: String) {
        val index = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
        if (index.add(key)) store.put(KEY_INDEX, index.joinToString("\n"))
    }

    private companion object {
        const val prefix = "send."

        /** [prefix] holds the other end of the key: an index, because the store cannot list its own keys. */
        const val KEY_INDEX = "send.index"

        /**
         * The content identity of a draft: app, conversation route, folded body.
         *
         * A hash rather than the body itself so the ledger does not persist message text: the outcome is what has
         * to survive a restart, and the words are already on the owner's screen.
         */
        fun fingerprint(draft: ApprovedSend): String {
            val folded = draft.body.trim().replace(Regex("\\s+"), " ")
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(folded.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return draft.runId + "\u0001" + draft.pkg + "\u0001" + (draft.conversation?.route ?: "") + "\u0001" + digest
        }
    }
}
