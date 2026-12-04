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
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.engine.SmsObservationEvidence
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
        val ByRef: ConversationReader = byEvidence { it.ref }

        /**
         * The same rules over an accessor that is not [Element.ref].
         *
         * Production reads its own Inbox's `chatEvidence` field through this: `byEvidence { it.chatEvidence }`.
         * Ambiguity, unreadability and the prefix are decided here once, so the two readers cannot drift.
         */
        fun byEvidence(accessor: (Element) -> String?): ConversationReader = ConversationReader { observation ->
            val pkg = ObservationFacts.foregroundPackage(observation) ?: return@ConversationReader ConversationRead.Unreadable
            val window = ObservationFacts.foregroundWindow(observation)
            val routes = observation.elements
                .filter { it.pkg == pkg && it.visible && !it.sensitive }
                .mapNotNull { accessor(it)?.takeIf { evidence -> evidence.startsWith(TITLE_ROUTE_PREFIX) } }
                .map { it.removePrefix(TITLE_ROUTE_PREFIX) }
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
        val ByRef: BubbleReader = byEvidence { it.ref }

        /** The same direction rule over another evidence source: production reads `chatEvidence` through it. */
        fun byEvidence(accessor: (Element) -> String?): BubbleReader = BubbleReader { element ->
            when {
                accessor(element)?.startsWith("out:") == true -> BubbleDirection.Outgoing
                accessor(element)?.startsWith("in:") == true -> BubbleDirection.Inbound
                else -> BubbleDirection.Unknown
            }
        }
    }
}

/**
 * Who answered the approval card.
 *
 * The one fact that separates the owner's own confirmation from the automatic approver's, and the fact a crash
 * left in no record at all before M08c. The authenticator decides this — it is the only code that knows which
 * path it took — and hands it over as an [OwnerAuth]; the ledger keeps it next to the send.
 */
enum class ApprovalOrigin { Owner, Automatic, Unknown }

/** How the approval path reports which way a card was answered. */
fun interface OwnerAuth {
    fun origin(approval: Approval): ApprovalOrigin

    companion object {
        /** When no one can say (a caller that does not know which path answered): unknown, never Owner. */
        val Unknown: OwnerAuth = OwnerAuth { ApprovalOrigin.Unknown }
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
) {
    /**
     * The ledger key of this draft: the run and the ticket it was approved under.
     *
     * This is what a settle or a write-ahead names — never an action id, which a retry can mint afresh and which
     * would make the same message look like a different send.
     */
    val ledgerKey: String
        get() = runId + ":" + (approvalId ?: "body:" + body.trim().hashCode())
}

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
    ): SendCheck = verifyDraftInternal(
        approved = approved,
        fresh = fresh,
        conversations = conversations,
        identity = null,
        requireStrongWeChat = false,
    )

    /**
     * W3 strong-identity draft verification.
     *
     * Never silently downgrades a strong `wechat-id:v1:` route to `wechat-title:`, never upgrades a weak ticket
     * to a strong route, and when [requireStrongWeChat] is true refuses any WeChat send without a matching
     * [WeChatBoundIdentity].
     */
    fun verifyDraft(
        approved: ApprovedSend,
        fresh: Observation,
        conversations: ConversationReader,
        identity: WeChatBoundIdentity?,
        requireStrongWeChat: Boolean = false,
    ): SendCheck = verifyDraftInternal(
        approved = approved,
        fresh = fresh,
        conversations = conversations,
        identity = identity,
        requireStrongWeChat = requireStrongWeChat,
    )

    private fun verifyDraftInternal(
        approved: ApprovedSend,
        fresh: Observation,
        conversations: ConversationReader,
        identity: WeChatBoundIdentity?,
        requireStrongWeChat: Boolean,
    ): SendCheck {
        // The run and epoch are the ticket's own binding: a draft from another task is not this draft.
        if (fresh.taskId != approved.runId || fresh.epoch != approved.epoch) {
            return SendCheck.Refused(SendProblem.StaleApproval)
        }
        val pkg = ObservationFacts.foregroundPackage(fresh) ?: return SendCheck.Refused(SendProblem.Unreadable)
        if (pkg != approved.pkg) return SendCheck.Refused(SendProblem.WrongApp)

        val effectiveReader = if (approved.pkg == WeChatConversation.PACKAGE &&
            (identity != null || requireStrongWeChat) &&
            conversations === ConversationReader.ByRef
        ) {
            WeChatConversation.conversationReader(
                identityProvider = { identity },
                requireStrongProof = requireStrongWeChat,
            )
        } else {
            conversations
        }

        // M08c: the conversation is identified by the app's own route, not by its title. Two same-named chats are
        // exactly the case a title cannot answer, so the screen's ambiguity is a handback rather than a guess.
        when (val read = effectiveReader.of(fresh)) {
            ConversationRead.Ambiguous -> return SendCheck.Refused(SendProblem.AmbiguousConversation)
            ConversationRead.Unreadable -> {
                // A route is required when the ticket holds one: an unreadable screen cannot confirm it.
                if (approved.conversation != null) return SendCheck.Refused(SendProblem.Unreadable)
                if (approved.pkg == WeChatConversation.PACKAGE && requireStrongWeChat) {
                    return SendCheck.Refused(SendProblem.Unreadable)
                }
            }
            is ConversationRead.Found -> {
                val want = approved.conversation
                if (approved.pkg == WeChatConversation.PACKAGE) {
                    if (requireStrongWeChat && (want == null || !WeChatConversation.isStrongRoute(want) || !WeChatConversation.isStrongRoute(read.ref))) {
                        return SendCheck.Refused(SendProblem.Unreadable)
                    }
                    if (want != null) {
                        if (WeChatConversation.isStrongRoute(want) && !WeChatConversation.isStrongRoute(read.ref)) {
                            return SendCheck.Refused(SendProblem.Unreadable)
                        }
                        if (!WeChatConversation.sameIdentity(want, read.ref)) {
                            return SendCheck.Refused(SendProblem.WrongConversation)
                        }
                    }
                    if (identity != null && effectiveReader === conversations) {
                        val titlePresent = WeChatConversation.titleElement(fresh) != null
                        val strongRoute = identity.proof.strongRoute(titlePresent = titlePresent, currentFrame = identity.frame)
                            ?: return SendCheck.Refused(SendProblem.Unreadable)
                        if (WeChatConversation.isStrongRoute(read.ref) && read.ref.route != strongRoute) {
                            return SendCheck.Refused(SendProblem.WrongConversation)
                        }
                    }
                } else if (want != null) {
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
        conversations: ConversationReader = ConversationReader.ByRef,
    ): DeliveryResult {
        val pkg = ObservationFacts.foregroundPackage(after)
            ?: return DeliveryResult.Unknown
        // The app changed under the tap: nothing about the new screen says what happened to this send.
        if (pkg != ObservationFacts.foregroundPackage(before)) return DeliveryResult.Unknown
        if (before.displayId != after.displayId || after.capturedAt < before.capturedAt) return DeliveryResult.Unknown
        if (approved != null) {
            // M08c: the proof is about *this* conversation, on both screens. A card bound to chat A whose tap
            // landed on same-named chat B shows no proof of delivery, whatever the new bubble says.
            when (val read = conversations.of(after)) {
                ConversationRead.Ambiguous -> return DeliveryResult.Unknown
                ConversationRead.Unreadable -> if (approved.conversation != null) return DeliveryResult.Unknown
                is ConversationRead.Found -> approved.conversation?.let { want ->
                    if (want.pkg != read.ref.pkg || want.route != read.ref.route ||
                        (want.activity != null && read.ref.activity != null && want.activity != read.ref.activity)
                    ) {
                        return DeliveryResult.Unknown
                    }
                }
            }
            if (verifyDraft(approved, before, conversations) != SendCheck.Passed ||
                after.taskId != approved.runId || after.epoch != approved.epoch ||
                (approved.recipientRef != null &&
                    ObservationFacts.recipient(after, pkg, approved.recipientRef)?.let(::fold) != fold(approved.recipient)) ||
                (ObservationFacts.inputElement(after, pkg) == null &&
                    after.channel != dev.pocketagent.agent.mika.OcrObservation.CHANNEL &&
                    !SmsEvidence.isSms(after))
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
            val action = params.action.trim().lowercase()
            if (action in SEND_ACTIONS) return true
            if (action != "enter" && action != "search") return false
            val field = dev.pocketagent.engine.SensitivityRules.targetElement(request, observation) ?: return false
            // Enter in the recipient/search field commits navigation; Enter in a message composer may send.
            if (SmsEvidence.isSms(observation)) {
                return dev.pocketagent.engine.SmsObservationEvidence.isComposerElement(field)
            }
            if (field.pkg == WeChatConversation.PACKAGE) {
                return WeChatConversation.inputElement(observation)?.ref == field.ref
            }
            return isGenericChatComposerEnter(field, observation)
        }
        // A tap resolves through the same fact reader the gate uses, so the guard and the risk classifier agree
        // about which element the press hits.
        if (params !is ActionParams.Tap && params !is ActionParams.TapAt && params !is ActionParams.LongPress &&
            params !is ActionParams.DoubleTap && params !is ActionParams.Swipe) return false
        val target = ObservationFacts.observedTarget(request, observation) ?: return false
        return isSendControlElement(target, observation)
    }

    internal fun isSendControlElement(target: Element, observation: Observation): Boolean {
        if (target.role == dev.pocketagent.contracts.ElementRole.EDIT_TEXT) return false
        if (SmsObservationEvidence.isRecipientChoice(target, observation)) return false
        val label = target.label
        if (!label.isNullOrBlank() && isSendText(label)) {
            // "Send to 555-1234" is Messages' recipient-suggestion row, not the send control. RiskLabels sees the
            // verb "Send" and would otherwise put an owner card on merely choosing who the conversation is with.
            return true
        }
        val clueTexts = listOfNotNull(
            target.hint?.takeIf { it.isNotBlank() },
            target.stateDescription?.takeIf { it.isNotBlank() },
        )
        if (clueTexts.any { isSendText(it) }) {
            return true
        }
        val idPart = target.ref.substringAfter(":id/", missingDelimiterValue = "").lowercase()
        if (idPart.isEmpty() || NON_SEND_RESOURCE_ID_TOKENS.any { idPart.contains(it) }) return false
        return idPart == "send" || SEND_RESOURCE_ID_TOKENS.any { token -> idPart.contains(token) }
    }

    /**
     * Codex P0: classifies `EditorAction("enter")` inside third-party chat composers (such as `dev.pocketagent.benchchat`,
     * whose single-line `EditText` maps `IME_ACTION_SEND` / Enter directly to `doSend()`) as a send so it never
     * bypasses `ApprovalContract.Send`, `DraftSendGuard`, `requiresHumanConfirmation`, or `SendLedger`, while
     * keeping search bars, browser URL/omnibox fields, and multi-field forms out of the send class.
     */
    private fun isGenericChatComposerEnter(field: Element, observation: Observation): Boolean {
        if (field.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT || field.searchField || field.sensitiveField) {
            return false
        }
        if (field.pkg in KNOWN_BROWSER_PACKAGES || looksLikeNonChatInput(field)) {
            return false
        }
        val sameWindowVisible = observation.elements.filter {
            it.visible && !it.sensitive && it.pkg == field.pkg && it.windowId == field.windowId
        }
        // A chat composer is the bottom-most editor in its window; if another EditText sits below it (e.g. a
        // recipient/subject row or login username field), Enter advances/navigates rather than sending a message.
        val hasLowerEditor = sameWindowVisible.any {
            it !== field && it.role == dev.pocketagent.contracts.ElementRole.EDIT_TEXT &&
                it.bounds.top >= field.bounds.bottom
        }
        if (hasLowerEditor) return false
        if (sameWindowVisible.any { it !== field && isSendControlElement(it, observation) }) {
            return true
        }
        // Trusted synthetic chat fixtures (`conv:` title route) and OCR/tree chat pages whose Send icon only
        // materializes after focus or sits behind a `+`/mic toggle.
        val hasTrustedConvRoute = sameWindowVisible.any {
            it.ref.startsWith(ConversationReader.TITLE_ROUTE_PREFIX) ||
                it.chatEvidence?.startsWith(ConversationReader.TITLE_ROUTE_PREFIX) == true
        }
        val hasGenericConversation = hasTrustedConvRoute ||
            GenericChatEvidence.conversation(observation) is ConversationRead.Found
        if (!hasGenericConversation) return false
        if (looksLikeComposerHint(field)) return true
        val minTop = sameWindowVisible.minOfOrNull { it.bounds.top } ?: 0
        val maxBottom = sameWindowVisible.maxOfOrNull { it.bounds.bottom } ?: 0
        val span = (maxBottom - minTop).coerceAtLeast(1)
        val inLowerHalf = span < 200 || field.bounds.bottom >= minTop + (span * 45) / 100
        val hasAdjacentComposerButton = sameWindowVisible.any { other ->
            other !== field && other.actionable && other.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT &&
                minOf(other.bounds.bottom, field.bounds.bottom) > maxOf(other.bounds.top, field.bounds.top)
        }
        return inLowerHalf && hasAdjacentComposerButton
    }

    private fun looksLikeNonChatInput(field: Element): Boolean {
        val id = field.ref.substringAfter(":id/", missingDelimiterValue = "").lowercase()
        if (id.isNotEmpty() && NON_CHAT_INPUT_ID_TOKENS.any { id.contains(it) }) return true
        val clue = listOfNotNull(field.hint, field.label).joinToString(" ").lowercase()
        return NON_CHAT_INPUT_HINTS.any { clue.contains(it) }
    }

    private fun looksLikeComposerHint(field: Element): Boolean {
        val id = field.ref.substringAfter(":id/", missingDelimiterValue = "").lowercase()
        if (id in setOf("input", "chat_input", "msg_input", "message_input", "et_sendmessage", "composer")) return true
        val clue = listOfNotNull(field.hint, field.label).joinToString(" ").lowercase()
        return CHAT_COMPOSER_HINTS.any { clue.contains(it) }
    }

    private fun isSendText(text: String): Boolean {
        if (RECIPIENT_SUGGESTION.containsMatchIn(text)) return false
        if (SensitivityRules.matchesSendRoot(text)) return true
        val riskHit = RiskLabels.find(text)
        if (riskHit?.category == RiskCategory.SEND) return true
        if (riskHit != null && riskHit.category != RiskCategory.OTHER) return false
        return false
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

    private val NON_SEND_RESOURCE_ID_TOKENS = listOf(
        "send_to",
        "recipient",
        "sender",
        "send_code",
    )

    private val SEND_RESOURCE_ID_TOKENS = listOf(
        "send_btn",
        "btn_send",
        "send_message",
        "button_send",
        "tv_send",
        "send_button",
        "iv_send",
        "img_send",
        "ib_send",
        "fab_send",
        "action_send",
        "send_icon",
        "send_msg",
        "msg_send",
    )

    /** Messages labels the recipient result "Send to 555-1234"; that row only chooses the conversation. */
    private val RECIPIENT_SUGGESTION = Regex("^send\\s+to\\b", RegexOption.IGNORE_CASE)

    private val KNOWN_BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "org.mozilla.firefox",
        "com.microsoft.emmx",
        "com.brave.browser",
        "com.opera.browser",
        "mark.via",
        "mark.via.gp",
        "com.UCMobile",
        "com.tencent.mtt",
        "com.vivo.browser",
        "com.heytap.browser",
        "com.android.browser",
    )

    private val NON_CHAT_INPUT_ID_TOKENS = listOf(
        "url", "omnibox", "search", "address_bar", "location_bar", "recipient", "send_to",
        "username", "account", "phone", "email", "subject",
    )

    private val NON_CHAT_INPUT_HINTS = listOf(
        "搜索", "查找", "输入网址", "搜索或输入网址", "收件人", "search", "url", "web address", "recipient", // i18n-allow: matched owner or screen vocabulary, never shown
    )

    private val CHAT_COMPOSER_HINTS = listOf(
        "发消息", "发送消息", "输入消息", "说点什么", "发条消息", "聊点什么", // i18n-allow: matched owner or screen vocabulary, never shown
        "message", "write a message", "type a message", "send a message",
    )

    private fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF) ||
            (code in 0x2010..0x2015) ||
            (code in 0x2018..0x201F) ||
            code == 0x2022 ||
            code == 0x2026 ||
            code == 0x00B7 ||
            (code in 0xFE30..0xFE4F)
    }

    private fun isAsciiWordChar(ch: Char): Boolean =
        (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9')

    private fun isCollapsibleAsciiPunct(ch: Char): Boolean =
        ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == ':' || ch == '-' || ch == '/' || ch == '%'

    private fun isGeneralAsciiPunct(ch: Char): Boolean =
        ch.code in 0x21..0x7E && !isAsciiWordChar(ch)

    internal fun fold(text: String): String {
        val collapsed = text.trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return collapsed
        val sb = StringBuilder(collapsed.length)
        for (i in collapsed.indices) {
            val ch = collapsed[i]
            if (ch == ' ' && i > 0 && i + 1 < collapsed.length) {
                val prev = collapsed[i - 1]
                val next = collapsed[i + 1]
                val dropSpace = (isCjkChar(prev) && isCjkChar(next)) ||
                    (isCjkChar(prev) && isAsciiWordChar(next)) ||
                    (isAsciiWordChar(prev) && isCjkChar(next)) ||
                    (isCjkChar(prev) && isGeneralAsciiPunct(next)) ||
                    (isGeneralAsciiPunct(prev) && isCjkChar(next)) ||
                    (isCollapsibleAsciiPunct(prev) && (isAsciiWordChar(next) || isCollapsibleAsciiPunct(next))) ||
                    ((isAsciiWordChar(prev) || isCollapsibleAsciiPunct(prev)) && isCollapsibleAsciiPunct(next))
                if (dropSpace) continue
            }
            sb.append(ch)
        }
        return sb.toString()
    }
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
    private val conversations: ConversationReader = ConversationReader.ByRef,
    private val ownerAuth: OwnerAuth = OwnerAuth.Unknown,
    /**
     * A send whose conversation cannot be read on the card's own screen has no identity to verify later.
     *
     * When true (the production setting), such a send is refused at card time — before the token exists — instead
     * of being guessed at the tap. Tests that predate this rule leave it off and keep the title-only screen.
     */
    private val requireProvenConversation: Boolean = true,
    /** How a bubble's direction is read for this app (ledger settles use the same one). */
    private val bubbles: BubbleReader = BubbleReader.ByRef,
    /**
     * Where the card's own snapshot is written: the book keeps the complete draft, so the approval that arrives
     * later renders it instead of replacing it.
     */
    private val record: (ApprovedSend) -> Unit = {},
    /**
     * Whether the card's conversation is the one a send stage's pre-check confirmed (VD-1124 a15).
     *
     * Null for every single-app run and every test that has no pre-check: the card then binds whatever its own
     * screen says, as before. When a send stage checked a screen, the card must agree with it — a different
     * conversation between the check and the card is refused rather than rebound.
     */
    private val conversationMatches: ((ConversationRef?) -> Boolean)? = null,
    private val weChatIdentity: ((Observation) -> WeChatBoundIdentity?)? = null,
    private val requireStrongWeChatIdentity: Boolean = false,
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
        // M08c: the owner's own confirmation, whatever the mode. A send that the ticket says needs a human, or
        // whose words came off a screen, is sent only when the answer is provably the owner's: an automatic or
        // unknown answer is refused even while hands-off is on.
        val demandsOwner = draft.screenSourced || approval?.requiresHumanConfirmation == true
        if (demandsOwner) {
            if (approval?.authResult != dev.pocketagent.contracts.AuthResult.SUCCESS) return SendProblem.NotApproved
            if (ownerAuth.origin(approval) != ApprovalOrigin.Owner) return SendProblem.NotApproved
        } else if (handsOff() && draft.screenSourced) {
            // Unreachable while `demandsOwner` covers screen-sourced drafts; kept honest for any future split.
            return SendProblem.NotApproved
        } else if (!handsOff() && approval?.authResult != dev.pocketagent.contracts.AuthResult.SUCCESS) {
            return SendProblem.NotApproved
        }
        val identity = if (draft.pkg == WeChatConversation.PACKAGE) weChatIdentity?.invoke(fresh) else null
        val verdict = when (val check = SendEvidence.verifyDraft(draft, fresh, conversations, identity, requireStrongWeChatIdentity)) {
            SendCheck.Passed -> null
            is SendCheck.Refused -> check.problem
        }
        if (verdict != null) {
            // A WeChat page with no tree is its own switch, not our accessibility service: the card must name the
            // setting inside WeChat. Other pages keep the general "cannot read the screen" sentence.
            return if (verdict == SendProblem.Unreadable && draft.pkg == WeChatConversation.PACKAGE &&
            fresh.channel == dev.pocketagent.agent.mika.OcrObservation.CHANNEL
        ) {
                SendProblem.WeChatUnreadable
            } else {
                verdict
            }
        }
        // M08c: the words to this conversation may already have gone under another action id, an automatic
        // continuation or a resume. The question is asked of the content, not of the ticket that asks it.
        return if (ledger?.conflicts(draft, draft.ledgerKey) == true) SendProblem.AlreadyPending else null
    }

    /**
     * Called at card time, with the screen the approval was built from (M08c).
     *
     * Binds the conversation before anything is shown, so a same-named chat reached during the approval cannot
     * become the bound one later; records the card in the ledger; and refuses a send whose screen shows no
     * provable conversation when this guard requires one.
     */
    override fun onApprovalSnapshot(request: ActionRequest, observation: Observation, approval: Approval?): SendProblem? {
        if (approval == null || !isSend(request, observation)) return null
        val read = conversations.of(observation)
        var ref: ConversationRef? = null
        when (read) {
            ConversationRead.Ambiguous -> if (requireProvenConversation) return SendProblem.AmbiguousConversation
            ConversationRead.Unreadable -> if (requireProvenConversation) {
                return if (request.target.pkg == WeChatConversation.PACKAGE &&
                    observation.channel == dev.pocketagent.agent.mika.OcrObservation.CHANNEL
                ) {
                    SendProblem.WeChatUnreadable
                } else {
                    SendProblem.Unreadable
                }
            }
            is ConversationRead.Found -> ref = read.ref
        }
        // VD-1124 a15: a send stage's pre-check confirmed one conversation; the card must be for that one. A
        // different one reached while the card was being prepared is not a rebind — the owner is looking at a chat
        // the check never covered, and its words have not been verified as the composed ones for that person.
        if (conversationMatches?.invoke(ref) == false) {
            return SendProblem.WrongConversation
        }
        // SMS has no inbox-style route marker either. Bind the number/contact chip's fixed ref and refuse a page
        // whose visible recipient is not the one the effect digest names. A title-only page has no chip and is
        // already Unreadable above.
        var recipientRef: String? = null
        if (approval.action.target.pkg == WeChatConversation.PACKAGE) {
            val isOcr = observation.channel == dev.pocketagent.agent.mika.OcrObservation.CHANNEL
            val isWeChatRoute = ref != null &&
                (WeChatConversation.isWeakRoute(ref) || WeChatConversation.isStrongRoute(ref))
            val title = WeChatConversation.titleElement(observation)
            if (isOcr || isWeChatRoute || title != null) {
                if (title == null || !WeChatConversation.sendable(observation)) {
                    return if (isOcr) SendProblem.WeChatUnreadable else SendProblem.Unreadable
                }
                val titleText = WeChatConversation.titleText(title.label)
                val digestRecipient = WeChatConversation.titleText(approval.effectDigest.recipient)
                if (WeChatConversation.fold(titleText) != WeChatConversation.fold(digestRecipient)) {
                    return SendProblem.WrongConversation
                }
                recipientRef = title.ref
            }
        }
        if (SmsEvidence.isSms(observation)) {
            val shown = SmsEvidence.recipient(observation) ?: return SendProblem.Unreadable
            if (WeChatConversation.fold(shown) != WeChatConversation.fold(approval.effectDigest.recipient)) {
                return SendProblem.WrongConversation
            }
            recipientRef = SmsEvidence.RECIPIENT_REF
        }
        val ticket = ApprovedSend(
            runId = approval.taskId,
            approvalId = approval.approvalId,
            epoch = approval.epoch,
            pkg = approval.action.target.pkg,
            recipientRef = recipientRef,
            recipient = approval.effectDigest.recipient,
            body = approval.effectDigest.body,
            screenSourced = approval.requiresHumanConfirmation,
            conversation = ref,
        )
        // Synchronously, before the asynchronous card event can arrive: the run's draft *is* this ticket.
        if (ledger?.conflicts(ticket, ticket.ledgerKey) == true) return SendProblem.AlreadyPending
        record(ticket)
        ledger?.approvalSnapshot(ticket, ownerAuth.origin(approval))
        return null
    }

    /**
     * The gate's last barrier: make the write-ahead record, or refuse.
     *
     * [SendLedger.beginDispatch] checks for an unresolved identical send and writes "may have executed" in one
     * durable transaction. A refusal here is executed by the gate — nothing reaches the screen without a record.
     */
    override fun onDispatchAuthorized(request: ActionRequest, approval: Approval?): SendProblem? {
        return reserve(approval, null)
    }

    override fun onDispatchAuthorized(request: ActionRequest, approval: Approval?, fresh: Observation): SendProblem? =
        reserve(approval, fresh)

    override fun onDispatchNotPerformed(approval: Approval?) {
        approval?.let { ledger?.recordNoInput(it) }
    }

    private fun reserve(approval: Approval?, fresh: Observation?): SendProblem? {
        val ledger = ledger ?: return null
        val draft = approved() ?: return SendProblem.StaleApproval
        val origin = approval?.let(ownerAuth::origin) ?: ApprovalOrigin.Unknown
        return when (val begin = ledger.beginDispatch(draft, origin, fresh, conversations, bubbles)) {
            is SendLedger.DispatchBegin.Recorded -> null
            is SendLedger.DispatchBegin.Refused -> begin.problem
        }
    }
}

/**
 * The sends whose outcome is unknown, on disk.
 *
 * A record is what makes "never replay an unconfirmed send" survive a reconnect: the process that tapped send may
 * be gone before anything readable came back, and the next one must not treat its own retry as a first attempt.
 *
 * Two identities, deliberately different:
 *  - [ApprovedSend.ledgerKey] names *this ticket* (run + approval id) — the write-ahead and the settle use it;
 *  - the **body key** (`pkg` + conversation route + SHA-256 of the folded body) names *the message* — it is what
 *    blocks a resend across a restart, where the run id is new.
 *
 * Every record and the index are written in **one** `putAll`, and the answer is checked: a record that is not
 * durable was not made, and the send it would have covered is refused rather than left unrecorded.
 */
class SendLedger(
    private val store: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val recoveryCodec: SendRecoveryCodec? = null,
) {

    constructor(store: KeyValueStore, clock: () -> Long) : this(store, clock, null)

    enum class ResolutionSource { ObservedScreen, OwnerReview, InputRefusal }

    /** A send's persisted state. */
    sealed interface State {
        /** A card was answered against the approved screen; nothing has reached the input layer yet. */
        data object Approving : State

        /** Written before the physical input: the message may have gone, and nothing here can prove it did not. */
        data object Dispatching : State

        data class Settled(val result: DeliveryResult) : State
    }

    /** The answer to [beginDispatch]: either the write-ahead record is durable, or the send must not happen. */
    sealed interface DispatchBegin {
        data class Recorded(val key: String) : DispatchBegin
        data class Refused(val problem: SendProblem) : DispatchBegin
    }

    private val lock = Any()

    /**
     * Records the answered card before the token is spent, and binds the conversation it was read from.
     *
     * [draft] may be a ticket built from the approval (the session's book records its own draft later); its body
     * key comes from the same effect digest the card showed, so the two agree.
     */
    fun approvalSnapshot(draft: ApprovedSend, origin: ApprovalOrigin = ApprovalOrigin.Unknown): Boolean =
        synchronized(lock) {
            val key = draft.ledgerKey
            if (read(key) != null) return true
            put(key, encode("approving", bodyKeyOf(draft), draft.runId, origin.name, clock()))
        }

    /**
     * Atomically: no conflicting send of these exact words may be unresolved, and this ticket is recorded as
     * "about to reach the screen".
     *
     * The duplicate check and the placeholder happen under one lock and land in one `putAll`: a second tap, a
     * restart's replay or an automatic continuation sees the other's record or the placeholder, never a gap.
     * A store that cannot write durably answers [DispatchBegin.Refused] with [SendProblem.LedgerUnavailable] —
     * the send then does not happen, because an unrecorded send could be repeated as a first attempt.
     */
    fun beginDispatch(
        draft: ApprovedSend,
        origin: ApprovalOrigin = ApprovalOrigin.Unknown,
        before: Observation? = null,
        conversations: ConversationReader = ConversationReader.ByRef,
        bubbles: BubbleReader = BubbleReader.ByRef,
    ): DispatchBegin =
        synchronized(lock) {
            pruneExpiredSettledLocked()
            val key = draft.ledgerKey
            val existing = read(key)
            val draftBodyKey = bodyKeyOf(draft)
            val conflicting = records().any { it.key != key && it.conflictsWith(draft, draftBodyKey) }
            if (conflicting || existing?.state?.isBlocking == true || existing?.state is State.Settled) {
                return DispatchBegin.Refused(SendProblem.AlreadyPending)
            }
            val codec = recoveryCodec
            val proof = if (before != null && codec != null) {
                val snapshot = SendRecoverySnapshot.capture(draft, before, conversations, bubbles)
                    ?: return DispatchBegin.Refused(SendProblem.Unreadable)
                runCatching { codec.encode(snapshot) }.getOrNull()
                    ?: return DispatchBegin.Refused(SendProblem.LedgerUnavailable)
            } else null
            when {
                put(key, encode("dispatching", draftBodyKey, draft.runId, origin.name, clock()), proof) -> DispatchBegin.Recorded(key)
                else -> DispatchBegin.Refused(SendProblem.LedgerUnavailable)
            }
        }

    /** The persisted state, or null when this send has no record at all. */
    fun state(key: String): State? = read(key)?.state

    /** Only the reserved ticket loses its duplicate lock. Its spent approval still cannot be replayed. */
    internal fun recordNoInput(approval: Approval): Boolean = synchronized(lock) {
        if (!approval.isSend) return false
        val key = approval.taskId + ":" + approval.approvalId
        val current = read(key) ?: return false
        if (current.state != State.Dispatching || current.runId != approval.taskId) return false
        val extra = current.extra.substringBefore('|') + "|" + ResolutionSource.InputRefusal.name
        val saved = put(key, encode(stateWire(DeliveryResult.NotSent), current.bodyKey, current.runId, extra, clock()))
        if (saved) store.remove("send.recovery.$key")
        saved
    }

    /**
     * Records an outcome for [key] (an [ApprovedSend.ledgerKey]), preserving the identity fields it carried.
     *
     * The answer is whether the record is durable: a caller that has to promise "this is written down" must
     * check it.
     */
    fun record(key: String, result: DeliveryResult, draft: ApprovedSend? = null): Boolean = synchronized(lock) {
        pruneExpiredSettledLocked()
        val existing = read(key)
        val settled = existing?.state as? State.Settled
        if (settled != null && settled.result != DeliveryResult.Unknown && settled.result != result) return false
        val body = existing?.bodyKey?.takeIf { it.isNotEmpty() } ?: draft?.let(::bodyKeyOf).orEmpty()
        val run = existing?.runId?.takeIf { it.isNotEmpty() } ?: draft?.runId.orEmpty()
        val origin = existing?.extra.orEmpty().substringBefore('|')
        val source = if (result == DeliveryResult.Unknown) "" else ResolutionSource.ObservedScreen.name
        val saved = put(key, encode(stateWire(result), body, run, "$origin|$source", clock()))
        if (saved && result != DeliveryResult.Unknown) store.remove("send.recovery.$key")
        saved
    }

    /** The explicit settle API: the key is the draft's, never an action id the caller invented. */
    fun settle(
        draft: ApprovedSend,
        before: Observation,
        after: Observation,
        bubbles: BubbleReader = BubbleReader.ByRef,
        conversations: ConversationReader = ConversationReader.ByRef,
    ): SendSettlement {
        val key = draft.ledgerKey
        val result = SendEvidence.classifyPostSend(before, after, draft, bubbles, conversations)
        val durable = if (record(key, result, draft)) result else DeliveryResult.Unknown
        return SendSettlement(durable, SendEvidence.outcomeKey(durable), durable != DeliveryResult.Unknown && mayRetry(key))
    }

    /** The recorded outcome, or null when this send was never recorded. */
    fun outcome(key: String): DeliveryResult? =
        (read(key)?.state as? State.Settled)?.result

    /**
     * Whether this exact send may be attempted again.
     *
     * Only a recorded [DeliveryResult.NotSent] may: it is the one outcome that says the message did not go.
     */
    fun mayRetry(key: String): Boolean = outcome(key) == DeliveryResult.NotSent

    /**
     * Whether the same message may already have gone, or was delivered earlier in this same run.
     *
     * The question is asked of the *content* — app, route, body hash — and not of the run or the action id, because
     * a restart mints a new run id and a retry mints a new action id, and neither is a reason to send it twice.
     * [exceptKey] keeps a record from blocking itself.
     */
    fun conflicts(draft: ApprovedSend, exceptKey: String? = null): Boolean =
        synchronized(lock) {
            val draftBodyKey = bodyKeyOf(draft)
            records().any { it.key != exceptKey && it.conflictsWith(draft, draftBodyKey) }
        }

    private fun Record.conflictsWith(draft: ApprovedSend, draftBodyKey: String): Boolean =
        bodyKey.isNotEmpty() && bodyKey == draftBodyKey &&
            (blocks || runId == draft.runId && state == State.Settled(DeliveryResult.Delivered))

    /** Which way the card was answered, when a record kept that fact. */
    fun originOf(key: String): ApprovalOrigin? = read(key)?.extra?.let { extra ->
        ApprovalOrigin.entries.firstOrNull { it.name == extra.substringBefore('|') }
    }

    fun resolutionSourceOf(key: String): ResolutionSource? = read(key)?.extra?.substringAfter('|', "")?.let { value ->
        ResolutionSource.entries.firstOrNull { it.name == value }
    }

    /** Sends still waiting for evidence, for the card's "I tapped send and could not confirm" line. */
    fun unconfirmed(): List<String> = synchronized(lock) {
        records().filter { it.state == State.Dispatching || it.state == State.Settled(DeliveryResult.Unknown) }
            .map { it.key }
    }

    data class UnrecoverablePending(
        val key: String,
        val state: State,
        val runId: String,
        val recordedAtMs: Long,
    )

    /** Blocking records whose recovery snapshot is missing or undecryptable and thus require owner review. */
    fun unrecoverablePending(): List<UnrecoverablePending> = synchronized(lock) {
        records()
            .filter { it.blocks && recoverySnapshot(it.key) == null }
            .map { UnrecoverablePending(it.key, it.state, it.runId, it.timestampMillis) }
    }

    /** Missing, legacy or undecryptable evidence never removes an unresolved reservation. */
    fun recoverySnapshot(key: String): SendRecoverySnapshot? = synchronized(lock) {
        if (key !in unconfirmed()) return null
        val encoded = store.get("send.recovery.$key") ?: return null
        recoveryCodec?.decode(key, encoded)?.takeIf { proof ->
            val current = read(key)
            current?.bodyKey == bodyKeyOf(proof.draft) && current.runId == proof.draft.runId
        }
    }

    /** Read-only post-restart reconciliation; a durable write is required before reporting delivery. */
    fun reconcilePersisted(key: String, after: Observation, conversations: ConversationReader, bubbles: BubbleReader): DeliveryResult? = synchronized(lock) {
        val proof = recoverySnapshot(key) ?: return null
        val result = proof.classify(after, conversations, bubbles)
        if (result == DeliveryResult.Unknown) return result
        if (record(key, result, proof.draft)) result else DeliveryResult.Unknown
    }

    /** A local owner's explicit review updates bookkeeping only; the next send still needs a fresh approval. */
    internal fun resolveFromOwner(reviewed: SendRecoverySnapshot, result: DeliveryResult): Boolean = synchronized(lock) {
        if (result == DeliveryResult.Unknown) return false
        val draft = reviewed.draft
        val current = read(draft.ledgerKey) ?: return false
        if (!current.blocks || current.bodyKey != bodyKeyOf(draft) || recoverySnapshot(draft.ledgerKey)?.draft != draft) return false
        val extra = current.extra.substringBefore('|') + "|" + ResolutionSource.OwnerReview.name
        val saved = put(draft.ledgerKey, encode(stateWire(result), current.bodyKey, current.runId, extra, clock()))
        if (saved) store.remove("send.recovery.${draft.ledgerKey}")
        saved
    }

    /**
     * Explicit owner-authenticated resolution for a blocking record whose recovery snapshot is missing or
     * undecryptable (e.g., Android Keystore invalidated after lock-screen reset).
     */
    fun resolveUnrecoverableFromOwner(key: String, result: DeliveryResult): Boolean =
        resolveUnrecoverableFromOwner(key, result, ownerConfirmed = true)

    fun resolveUnrecoverableFromOwner(key: String, result: DeliveryResult, ownerConfirmed: Boolean): Boolean = synchronized(lock) {
        if (!ownerConfirmed) return@synchronized false
        if (result == DeliveryResult.Unknown) return@synchronized false
        val current = read(key) ?: return@synchronized false
        if (!current.blocks) return@synchronized false
        if (recoverySnapshot(key) != null) return@synchronized false
        val extra = current.extra.substringBefore('|') + "|" + ResolutionSource.OwnerReview.name
        val saved = put(key, encode(stateWire(result), current.bodyKey, current.runId, extra, clock()))
        if (saved) store.remove("send.recovery.$key")
        saved
    }

    /** Removes settled (`Delivered` / `NotSent`) or orphaned `Approving` records older than [maxAgeMillis]; never drops unresolved blocks. */
    fun pruneExpiredSettled(maxAgeMillis: Long = DEFAULT_SETTLED_RETENTION_MS): Int = synchronized(lock) {
        pruneExpiredSettledLocked(maxAgeMillis)
    }

    private fun pruneExpiredSettledLocked(maxAgeMillis: Long = DEFAULT_SETTLED_RETENTION_MS): Int {
        val rawIndex = store.get(KEY_INDEX) ?: return 0
        val index = rawIndex.split('\n').filter { it.isNotBlank() }.toMutableSet()
        if (index.isEmpty()) return 0
        val nowMs = clock()
        val expiredKeys = index.filter { key ->
            val rec = read(key) ?: return@filter false
            val isSettledTerminal = rec.state == State.Settled(DeliveryResult.Delivered) ||
                rec.state == State.Settled(DeliveryResult.NotSent)
            val isOrphanedApproving = rec.state == State.Approving
            (isSettledTerminal || isOrphanedApproving) &&
                rec.timestampMillis > 0L &&
                (nowMs - rec.timestampMillis) > maxAgeMillis
        }
        if (expiredKeys.isEmpty()) return 0
        index.removeAll(expiredKeys.toSet())
        if (!store.putAll(mapOf(KEY_INDEX to index.joinToString("\n")))) return 0
        expiredKeys.forEach { k ->
            store.remove(prefix + k)
            store.remove("send.recovery.$k")
        }
        return expiredKeys.size
    }

    /**
     * Settles a send from read-only evidence after a crash or a reconnect.
     *
     * This never sends anything: it reads the two screens and the bubble directions, and either settles the record
     * (the outgoing bubble proves it went; the box still holding the words proves it did not) or leaves it
     * `Dispatching`/`Unknown` — which is also the answer that forbids a replay. A settled record is not rewritten:
     * post-crash evidence cannot undo a delivery the app already showed.
     */
    fun reconcile(
        key: String,
        before: Observation,
        after: Observation,
        approved: ApprovedSend? = null,
        bubbles: BubbleReader = BubbleReader.ByRef,
        conversations: ConversationReader = ConversationReader.ByRef,
    ): DeliveryResult? = synchronized(lock) {
        val current = state(key)
        if (current !is State.Dispatching && current != State.Settled(DeliveryResult.Unknown)) return null
        val result = SendEvidence.classifyPostSend(before, after, approved, bubbles, conversations)
        if (record(key, result, approved)) result else DeliveryResult.Unknown
    }

    internal data class Record(
        val key: String,
        val state: State,
        val bodyKey: String,
        val runId: String,
        val extra: String,
        val timestampMillis: Long = 0L,
    ) {
        /** A record that blocks an identical send even across different runs. */
        val blocks: Boolean
            get() = state == State.Dispatching || state == State.Settled(DeliveryResult.Unknown)
    }

    private val State.isBlocking: Boolean
        get() = this == State.Dispatching || this == State.Settled(DeliveryResult.Unknown)

    /** One durable write: the record and the index together, or nothing. */
    private fun put(key: String, value: String, proof: String? = null): Boolean {
        val index = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
        index.add(key)
        val values = buildMap {
            put(prefix + key, value)
            put(KEY_INDEX, index.joinToString("\n"))
            if (proof != null) put("send.recovery.$key", proof)
        }
        val previous = values.keys.associateWith(store::get)
        if (store.putAll(values)) return true
        // SharedPreferences may update memory even when commit() fails. Restore the previous visible state,
        // so the caller's Unknown cannot be followed by an in-memory Delivered on the next read.
        store.putAll(previous.mapNotNull { (k, v) -> v?.let { k to it } }.toMap())
        previous.filterValues { it == null }.keys.forEach(store::remove)
        return false
    }

    internal fun read(key: String): Record? {
        val raw = store.get(prefix + key) ?: return null
        val parts = raw.split('@')
        val state = when (parts[0]) {
            "approving" -> State.Approving
            "dispatching" -> State.Dispatching
            "delivered" -> State.Settled(DeliveryResult.Delivered)
            "not_sent" -> State.Settled(DeliveryResult.NotSent)
            "unknown" -> State.Settled(DeliveryResult.Unknown)
            else -> return null
        }
        return Record(
            key = key,
            state = state,
            bodyKey = parts.getOrNull(1).orEmpty().let { body ->
                if (body.startsWith("b64:")) runCatching {
                    String(java.util.Base64.getDecoder().decode(body.removePrefix("b64:")), Charsets.UTF_8)
                }.getOrDefault("") else body
            },
            runId = parts.getOrNull(2).orEmpty(),
            extra = if (parts.size >= 5) parts.getOrNull(3).orEmpty() else "",
            timestampMillis = parts.getOrNull(4)?.toLongOrNull() ?: 0L,
        )
    }

    private fun records(): List<Record> = store.get(KEY_INDEX)?.split('\n')?.filter { it.isNotBlank() }
        ?.map { it to read(it) }?.mapNotNull { (_, record) -> record }.orEmpty()

    private companion object {
        const val prefix = "send."

        /** [prefix] holds the other end of the key: an index, because the store cannot list its own keys. */
        const val KEY_INDEX = "send.index"
        const val DEFAULT_SETTLED_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

        fun stateWire(result: DeliveryResult): String = when (result) {
            DeliveryResult.Delivered -> "delivered"
            DeliveryResult.NotSent -> "not_sent"
            DeliveryResult.Unknown -> "unknown"
        }

        /** Keep ordinary records readable by an older APK; only ambiguous routes need new framing. */
        fun encode(
            state: String,
            bodyKey: String,
            runId: String,
            extra: String,
            timestampMillis: Long = System.currentTimeMillis(),
        ): String {
            val framed = if ('@' in bodyKey) {
                "b64:" + java.util.Base64.getEncoder().encodeToString(bodyKey.toByteArray(Charsets.UTF_8))
            } else bodyKey
            return "$state@$framed@$runId@$extra@$timestampMillis"
        }

        /**
         * The message's identity across runs: app, conversation route, SHA-256 of the folded body.
         *
         * A hash rather than the body itself so the ledger does not persist message text: the outcome is what has
         * to survive a restart, and the words are already on the owner's screen.
         */
        fun bodyKeyOf(draft: ApprovedSend): String {
            val folded = draft.body.trim().replace(Regex("\\s+"), " ")
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(folded.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return draft.pkg + "\u0001" + (draft.conversation?.route ?: "") + "\u0001" + digest
        }
    }
}

/**
 * Fallback conversation & bubble reader for third-party chat apps that expose standard Android View trees without
 * signed `conv:`/`out:` extras (e.g. `dev.pocketagent.benchchat` and standard IM chat activities).
 *
 * Fail-closed: requires a visible `EDIT_TEXT` composer and a single unambiguous header `TEXT` in the top band;
 * bubble direction requires clear right-margin vs. left-margin asymmetry below the header band.
 */
object GenericChatEvidence {
    const val ROUTE_PREFIX = "chat-title:"
    private val UNREAD = Regex("^[(（\\[]\\s*\\d+\\s*[)）\\]]\\s*")

    fun conversation(observation: Observation, excludedPackages: Set<String> = emptySet()): ConversationRead {
        val pkg = ObservationFacts.foregroundPackage(observation) ?: return ConversationRead.Unreadable
        if (pkg in excludedPackages || pkg == "dev.pocketagent.m0target" || pkg.startsWith("dev.pocketagent.appui")) {
            return ConversationRead.Unreadable
        }
        val candidates = ObservationFacts.topBandTitleCandidates(observation, pkg)
        return when (candidates.size) {
            0 -> ConversationRead.Unreadable
            1 -> {
                val title = candidates.single().label.orEmpty().replace(UNREAD, "").trim()
                if (title.isEmpty()) ConversationRead.Unreadable
                else ConversationRead.Found(
                    ConversationRef(
                        pkg = pkg,
                        activity = ObservationFacts.foregroundWindow(observation)?.activity,
                        route = ROUTE_PREFIX + title,
                    ),
                )
            }
            else -> ConversationRead.Ambiguous
        }
    }

    fun bubbleDirection(
        element: Element,
        screenWidth: Int,
        screenHeight: Int = 0,
        excludedPackages: Set<String> = emptySet(),
    ): BubbleDirection {
        BubbleReader.byEvidence { it.chatEvidence }.of(element).takeIf { it != BubbleDirection.Unknown }?.let { return it }
        if (element.pkg in excludedPackages ||
            element.pkg == "dev.pocketagent.m0target" ||
            element.pkg.startsWith("dev.pocketagent.appui") ||
            element.role != dev.pocketagent.contracts.ElementRole.TEXT ||
            screenWidth <= 0
        ) {
            return BubbleDirection.Unknown
        }
        if (screenHeight > 0 && element.bounds.top <= (screenHeight * 14) / 100) {
            return BubbleDirection.Unknown
        }
        val boxWidth = element.bounds.right - element.bounds.left
        if (boxWidth <= 0 || boxWidth >= (screenWidth * 82) / 100) {
            return BubbleDirection.Unknown
        }
        val leftMargin = element.bounds.left.coerceAtLeast(0)
        val rightMargin = (screenWidth - element.bounds.right).coerceAtLeast(0)
        val minAsymmetry = (screenWidth / 12).coerceAtLeast(24)
        return when {
            leftMargin > rightMargin + minAsymmetry -> BubbleDirection.Outgoing
            rightMargin > leftMargin + minAsymmetry -> BubbleDirection.Inbound
            else -> BubbleDirection.Unknown
        }
    }
}
