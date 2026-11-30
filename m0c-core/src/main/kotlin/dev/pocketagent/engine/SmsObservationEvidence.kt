package dev.pocketagent.engine

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation

/**
 * The device-independent half of the SMS evidence adapter: what Google Messages' real tree means, added to an
 * [Observation] before any gate or send guard reads it.
 *
 * It lives in the engine core, not in the agent module, because `M0cService`'s observation backend must produce the
 * same evidence the app layer's conversation readers use — and the library may not depend on the app module. The
 * agent's `SmsEvidence` delegates here and adds the agent-side [ConversationReader]/[BubbleReader] facades.
 *
 * SMS has no `conv:<route>` marker and a conversation title is not an identity: two contacts can share a display
 * name. The recipient is the **number in the To field** (compose) or the **number/contact on the header** (chat);
 * the route is that normalized number, or a folded contact name only when no number is readable. The body is the
 * composer field (`compose_message_text`), never the To field.
 *
 * It only enriches an observation. It does not send and never invents a route from the app name or a title alone.
 */
object SmsObservationEvidence {

    const val PACKAGE = "com.google.android.apps.messaging"

    /** The synthetic recipient ref shared with `EngineConfig.recipientRef`. */
    const val RECIPIENT_REF = "sms:recipient"

    /** A route uses the existing `conv:` prefix so [ConversationReader] and the cross-app check read one language. */
    const val ROUTE_PREFIX = "conv:sms:"

    private val PHONE = Regex("\\d[\\d\\s()+-]{4,}\\d")

    fun isSms(observation: Observation): Boolean =
        ObservationFacts.foregroundPackage(observation) == PACKAGE

    /** Messages' recipient result opens a conversation; it does not submit a composed message. */
    fun isRecipientChoice(element: Element, observation: Observation): Boolean =
        isSms(observation) && element.pkg == PACKAGE && element.visible && !element.sensitive &&
            element.label.orEmpty().trim().startsWith("Send to ", ignoreCase = true) &&
            observation.elements.none { it.visible && it.pkg == PACKAGE &&
                (it.ref.contains("compose_message_text") || it.ref.contains("message_input")) }

    /**
     * Add the recipient route and bubble direction as `chatEvidence`, and put the composer first.
     *
     * The order matters: `ObservationFacts.inputElement` takes the first visible `EDIT_TEXT`, and Messages' To
     * field is one too. Putting the composer first is what makes the card's body the message, not the phone number.
     */
    fun withEvidence(observation: Observation): Observation {
        if (!isSms(observation)) return observation
        val elements = observation.elements
        if (elements.any { it.ref == RECIPIENT_REF }) return observation
        val body = elements.firstOrNull(::isBody)
        val recipient = elements.firstOrNull(::isRecipient)
        if (body == null && recipient == null) return observation
        val recipientRoute = recipient?.let(::recipientRoute)
        val recipientText = recipient?.let { e -> e.value?.takeIf { it.isNotBlank() } ?: e.label?.takeIf { it.isNotBlank() } }
        val synthetic = recipientText?.let { text ->
            Element(
                ref = RECIPIENT_REF,
                role = ElementRole.TEXT,
                label = text,
                value = null,
                pkg = observation.elements.firstOrNull()?.pkg ?: PACKAGE,
                windowId = recipient?.windowId ?: 0,
                bounds = recipient?.bounds ?: body?.bounds ?: return@let null,
                visible = true,
                actionable = false,
                displayId = observation.displayId,
                chatEvidence = recipientRoute?.let { ROUTE_PREFIX + it },
            )
        }
        val enriched = elements.map { element ->
            when {
                element === body -> element
                element === recipient && body == null && element.role == ElementRole.EDIT_TEXT ->
                    // After a send the composer is gone; a To field would otherwise become `inputElement` and the
                    // recipient number would be read as the "empty" message body.
                    element.copy(role = ElementRole.TEXT)
                element.role == ElementRole.TEXT && element.label?.isNotBlank() == true ->
                    element.copy(chatEvidence = bubbleDirection(element, elements))
                else -> element
            }
        }
        // Composer first, then the synthetic recipient, then the original rows. `ObservationFacts.inputElement`
        // takes the first visible editor, so this ordering is the body proof.
        val ordered = buildList {
            body?.let(::add)
            synthetic?.let(::add)
            enriched.forEach { e -> if (e !== body) add(e) }
        }
        return observation.copy(elements = ordered)
    }

    /** The message composer field's text, or null when this page has no composer (for example after a send). */
    fun body(observation: Observation): String? =
        observation.elements.firstOrNull(::isBody)?.value?.takeIf { it.isNotBlank() }
            ?: observation.elements.firstOrNull(::isBody)?.label?.takeIf { it.isNotBlank() }

    /** The recipient the page names, or null when it is only a title with no number/contact field. */
    fun recipient(observation: Observation): String? =
        recipientElement(observation)?.let { e -> e.value?.takeIf { it.isNotBlank() } ?: e.label?.takeIf { it.isNotBlank() } }

    private fun recipientElement(observation: Observation): Element? =
        observation.elements.firstOrNull { it.ref == RECIPIENT_REF }
            ?: observation.elements.firstOrNull(::isRecipient)

    private fun isRecipient(element: Element): Boolean {
        if (!element.visible || element.sensitive) return false
        val id = element.ref.substringAfter(':') // resource ids contain `:id/...`, never a colon prefix
        // Android Messages uses these ids for list rows and toolbar titles too; a title is not a recipient
        // identity even when the words look like a number. Only a To/recipient field or a number chip can bind.
        if (id.contains("conversation_title") || id.contains("conversation_name") || id.contains("contact_name")) {
            return false
        }
        if (id.contains("message_text") || id.contains("message_body") || id.contains("message_content") ||
            id.contains("snippet")) return false
        return id.contains("recipient_text_view") ||
            id.contains("recipient_edit_text") ||
            id.contains("recipient") ||
            // A chip whose own words are a number is a recipient, not a title.
            (PHONE.matches(element.label.orEmpty().trim()) && element.role != ElementRole.EDIT_TEXT)
    }

    private fun isBody(element: Element): Boolean {
        if (!element.visible || element.sensitive) return false
        val id = element.ref.substringAfter(':')
        return id.contains("compose_message_text") ||
            id.contains("message_input") ||
            (element.role == ElementRole.EDIT_TEXT && !isRecipient(element))
    }

    private fun recipientRoute(element: Element): String? {
        val text = element.value?.takeIf { it.isNotBlank() } ?: element.label?.takeIf { it.isNotBlank() } ?: return null
        return recipientKey(text)
    }

    /** The adapter's canonical comparison token; text alone is not observed conversation evidence. */
    fun recipientKey(text: String): String? {
        val digits = text.filter(Char::isDigit)
        if (digits.length >= 5) return digits
        val folded = text.trim().replace(Regex("\\s+"), " ")
        return folded.takeIf { it.isNotEmpty() }?.let { "name:$it" }
    }

    private fun bubbleDirection(element: Element, all: List<Element>): String? {
        val id = element.ref.substringAfter(':')
        if (id.contains("outgoing") || id.contains("sent_message") || id.contains("message_out")) {
            return "out:${element.ref}"
        }
        if (id.contains("incoming") || id.contains("received_message") || id.contains("message_in")) {
            return "in:${element.ref}"
        }
        val left = all.minOfOrNull { it.bounds.left } ?: return null
        val right = all.maxOfOrNull { it.bounds.right } ?: return null
        val width = (right - left).coerceAtLeast(1)
        val centre = (element.bounds.left + element.bounds.right) / 2 - left
        return when {
            centre >= width * 3 / 5 -> "out:${element.ref}"
            centre <= width * 2 / 5 -> "in:${element.ref}"
            else -> null
        }
    }
}
