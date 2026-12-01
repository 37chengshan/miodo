package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.SendProblem

/**
 * M08d: the last stage of a cross-app task that sends a message.
 *
 * The fill stage runs under a guard that refuses every send, so a body read from app A is only ever *typed* into
 * app B. Sending it is a stage of its own, in the same run, and it starts only when a fresh screen still shows what
 * was composed: the right app in front, the same words in the input. The send itself then goes through the normal
 * guard, which for a screen-sourced body means the owner's own confirmation — hands-off cannot send it.
 */
object CrossAppSendStage {

    sealed interface Decision {
        /**
         * [conversation] is the identity this check *confirmed*, not a note: the card and the dispatch must both be
         * built against it (VD-1124 a15).
         */
        data class Go(val pkg: String, val conversation: ConversationRef?) : Decision
        data class Refuse(val problem: CrossAppProblem, val why: String) : Decision
    }

    fun decide(
        plan: AgentPlan,
        composed: ComposedDraft?,
        screen: Observation?,
        conversations: ConversationReader = ConversationReader.byEvidence { it.chatEvidence },
    ): Decision {
        val pkg = plan.subtasks.lastOrNull()?.pkg
            ?: return Decision.Refuse(CrossAppProblem.SlotMissing, "no_stage")
        // A stop clears the run's drafts, so "nothing composed" is also what a cancelled run looks like here.
        if (composed == null) return Decision.Refuse(CrossAppProblem.SlotMissing, "not_composed")
        if (!composed.screenSourced) return Decision.Refuse(CrossAppProblem.SlotAltered, "not_screen_sourced")
        if (composed.recipient != plan.to) return Decision.Refuse(CrossAppProblem.DraftChanged, "recipient")
        if (screen == null || ObservationFacts.foregroundPackage(screen) != pkg) {
            return Decision.Refuse(CrossAppProblem.SlotMissing, "front")
        }
        val observed = SmsEvidence.withEvidence(screen)
        if (ObservationFacts.body(observed, pkg) != composed.body) {
            return Decision.Refuse(CrossAppProblem.DraftChanged, "body")
        }
        // 11-22 (OCR): the draft's recipient is the plan's own, so the check above never looks at the screen. Where
        // the app names the open conversation (a title carrying its route, `conv:<route>`), it must be the planned
        // person; where it does not, the approval card still shows whoever is on screen for the owner to confirm.
        // The route is published as chat evidence on a device (the synthetic fixtures carry it in the ref).
        val conversation = (conversations.of(observed) as? ConversationRead.Found)?.ref
        val open = observed.elements.firstOrNull { it.pkg == pkg && it.visible && isRoute(it) }?.label
        val recipientMatches = if (SmsEvidence.isSms(observed)) {
            val key = dev.pocketagent.engine.SmsObservationEvidence.recipientKey(plan.to)
            key != null && conversation?.route == SmsEvidence.ROUTE_PREFIX.removePrefix(ConversationReader.TITLE_ROUTE_PREFIX) + key
        } else open.isNullOrBlank() || open.trim() == plan.to.trim()
        if (!recipientMatches) {
            return Decision.Refuse(CrossAppProblem.DraftChanged, "recipient_on_screen")
        }
        // a15: what this check confirmed is fixed here, not re-read at card time. Between this decision and the
        // card the app can move to another conversation with the same typed words; the card would then bind the new
        // one and the dispatch would verify against it, so the owner's confirmation would belong to a different
        // recipient. The route is the app's own identity for the conversation (`ConversationReader`), so a reorder
        // inside the same conversation does not change it.
        // WeChat's title is the route we have; the planned recipient must be that title. A general reader's
        // synthetic `conv:` route names a conversation but does not carry WeChat's title-only risk.
        if (conversation?.pkg == WeChatConversation.PACKAGE) {
            val matchesRecipient = when {
                conversation.route.startsWith(WeChatIdentityProof.ROUTE_PREFIX) ->
                    WeChatConversation.titleMatches(observed, plan.to)
                conversation.route.startsWith(WeChatConversation.ROUTE_PREFIX) -> {
                    val title = conversation.route.removePrefix(WeChatConversation.ROUTE_PREFIX)
                    WeChatConversation.fold(title) == WeChatConversation.fold(plan.to)
                }
                else -> false
            }
            if (!matchesRecipient) {
                return Decision.Refuse(CrossAppProblem.DraftChanged, "recipient_on_screen")
            }
        }
        return Decision.Go(pkg, conversation)
    }

    private fun isRoute(element: dev.pocketagent.contracts.Element): Boolean =
        element.chatEvidence?.startsWith(ConversationReader.TITLE_ROUTE_PREFIX) == true ||
            element.ref?.startsWith(ConversationReader.TITLE_ROUTE_PREFIX) == true

    /**
     * What the send stage's card may show (11-22, OCR): the words the fill stage composed and [decide] checked.
     *
     * [decide] runs once, before the stage's loop. The loop can still edit the box, and the card would then be built
     * from the new words, which no stage verified came off the other app. Refused before the card exists. A screen
     * with no input box (a dialog over the chat) has no words to compare, and the card for it shows no message.
     */
    fun cardProblem(composed: ComposedDraft?, pkg: String, screen: Observation, isSend: Boolean): SendProblem? {
        // The stage's one job is the send itself; any other sensitive tap would be approved without a ledger record.
        if (!isSend) return SendProblem.UnrecognisedControl
        val draft = composed ?: return SendProblem.NotApproved
        val body = ObservationFacts.body(SmsEvidence.withEvidence(screen), pkg) ?: return null
        return if (body == draft.body) null else SendProblem.BodyChanged
    }

    /** What the send stage's loop is asked to do: one tap on send, no edits. */
    fun prompt(plan: AgentPlan): String =
        "The message to ${plan.to} is already typed in the input box. Tap the send button once to send it. " +
            "Do not change the text. If the text is not there, or this is not the conversation with ${plan.to}, stop."
}
