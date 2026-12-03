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
    const val VIVO_PACKAGE = "com.android.mms"
    val KNOWN_PACKAGES: Set<String> = setOf(PACKAGE, VIVO_PACKAGE, "com.vivo.message")

    /** The synthetic recipient ref shared with `EngineConfig.recipientRef`. */
    const val RECIPIENT_REF = "sms:recipient"

    /** A route uses the existing `conv:` prefix so [ConversationReader] and the cross-app check read one language. */
    const val ROUTE_PREFIX = "conv:sms:"

    private val DATE_LIKE = Regex("^\\d{1,4}[-/.]\\d{1,2}[-/.]\\d{1,4}$")
    private val PHONE = Regex("^\\+?\\d[\\d\\s()\\-]{5,}\\d$")
    private val RECIPIENT_CHOICE_PREFIXES = listOf("Send to ", "发送给 ", "发送到 ", "发给 ")
    private val RECIPIENT_EXCLUDED_IDS = listOf(
        "conversation_title",
        "conversation_name",
        "contact_name",
        "message_text",
        "message_body",
        "message_content",
        "snippet",
        "msg_text",
        "tv_content",
        "subject",
        "date_view",
        "tv_notice",
        "tv_date",
        "tv_time",
        "tv_msg",
        "tv_bubble",
        "msg_bubble_text",
        "notice",
        "timestamp",
        "date",
        "time",
        "status",
        "title",
        "header",
        "outgoing",
        "sent_message",
        "message_out",
        "msg_out",
        "right_msg",
        "tv_send_content",
        "text_view_out",
        "incoming",
        "received_message",
        "message_in",
        "msg_in",
        "left_msg",
        "tv_receive_content",
        "text_view_in",
        "compose_message_text",
        "embedded_text_editor",
        "sms_body",
        "msg_content",
    )
    private val RECIPIENT_IDS = listOf(
        "recipient_text_view",
        "recipient_edit_text",
        "recipients_editor",
        "recipient_editor",
        "to_edit_text",
        "add_recipient",
        "recipient_number",
        "contact_number",
        "phone_number",
        "recipient",
    )
    private val COMPOSER_IDS = listOf(
        "compose_message_text",
        "message_input",
        "embedded_text_editor",
        "edit_text_message",
        "sms_edit_text",
        "message_editor",
        "et_content",
    )
    private val NON_BUBBLE_IDS = listOf(
        "timestamp",
        "date",
        "time",
        "status",
        "title",
        "recipient",
        "header",
        "notice",
        "system_hint",
        "divider",
        "send_button",
        "send_message_button",
        "send_btn",
        "btn_send",
    )
    private val CLOCK_OR_TIME_TEXT = Regex("^\\d{1,2}:\\d{2}$")
    private val NON_MESSAGE_STATUS_TEXT = setOf(
        "发送", "正在发送", "已发送", "发送失败", "send", "sending", "sent", "failed", "send sms",
    )
    private val OUTGOING_BUBBLE_IDS = listOf(
        "outgoing",
        "sent_message",
        "message_out",
        "msg_out",
        "right_msg",
        "tv_send_content",
        "text_view_out",
    )
    private val INBOUND_BUBBLE_IDS = listOf(
        "incoming",
        "received_message",
        "message_in",
        "msg_in",
        "left_msg",
        "tv_receive_content",
        "text_view_in",
    )

    fun isKnownSmsPackage(pkg: String?): Boolean =
        !pkg.isNullOrBlank() && pkg.trim() in KNOWN_PACKAGES

    fun isSmsPackage(pkg: String?, defaultSmsPkg: String? = null): Boolean =
        forPackage(defaultSmsPkg).matchesPackage(pkg)

    /** Pure JVM parameterized adapter for any default SMS app package (e.g. `com.android.mms`, Google Messages). */
    fun forPackage(defaultSmsPkg: String?): PackageEvidence =
        PackageEvidence(defaultSmsPkg?.trim()?.takeIf { it.isNotEmpty() })

    fun isSms(observation: Observation): Boolean =
        isKnownSmsPackage(ObservationFacts.foregroundPackage(observation))

    fun isSms(observation: Observation, defaultSmsPkg: String?): Boolean =
        forPackage(defaultSmsPkg).isSms(observation)

    /** Messages' recipient result opens a conversation; it does not submit a composed message. */
    fun isRecipientChoice(element: Element, observation: Observation): Boolean =
        isRecipientChoice(element, observation, defaultSmsPkg = null)

    fun isRecipientChoice(element: Element, observation: Observation, defaultSmsPkg: String?): Boolean =
        forPackage(defaultSmsPkg).isRecipientChoice(element, observation)

    /**
     * Add the recipient route and bubble direction as `chatEvidence`, and put the composer first.
     *
     * The order matters: `ObservationFacts.inputElement` takes the first visible `EDIT_TEXT`, and Messages' To
     * field is one too. Putting the composer first is what makes the card's body the message, not the phone number.
     */
    fun withEvidence(observation: Observation): Observation =
        withEvidence(observation, defaultSmsPkg = null)

    fun withEvidence(observation: Observation, defaultSmsPkg: String?): Observation =
        forPackage(defaultSmsPkg).withEvidence(observation)

    /** The message composer field's text, or null when this page has no composer (for example after a send). */
    fun body(observation: Observation): String? =
        body(observation, defaultSmsPkg = null)

    fun body(observation: Observation, defaultSmsPkg: String?): String? =
        forPackage(defaultSmsPkg).body(observation)

    /** The recipient the page names, or null when it is only a title with no number/contact field. */
    fun recipient(observation: Observation): String? =
        recipient(observation, defaultSmsPkg = null)

    fun recipient(observation: Observation, defaultSmsPkg: String?): String? =
        forPackage(defaultSmsPkg).recipient(observation)

    /** True when [element] is a recognized SMS message composer node (across Google Messages and OEM `com.android.mms`). */
    fun isComposerElement(element: Element): Boolean {
        val id = element.ref.substringAfter(':')
        return COMPOSER_IDS.any { id.contains(it) }
    }

    /** Recipient editors are not message bodies, even when they share the composer's bounds. */
    fun isRecipientElement(element: Element): Boolean = RECIPIENT_IDS.any {
        element.ref.substringAfter(':').lowercase().contains(it)
    }

    private fun isPhoneNumber(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || DATE_LIKE.matches(trimmed)) return false
        if (!PHONE.matches(trimmed)) return false
        val digits = trimmed.count(Char::isDigit)
        return digits in 7..15
    }

    /** The adapter's canonical comparison token; text alone is not observed conversation evidence. */
    fun recipientKey(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (isPhoneNumber(trimmed)) {
            val digits = trimmed.filter(Char::isDigit)
            if (digits.length >= 7) return digits
        }
        val folded = trimmed.replace(Regex("\\s+"), " ")
        return "name:$folded"
    }

    class PackageEvidence internal constructor(val defaultPackage: String?) {

        val packageName: String get() = defaultPackage ?: PACKAGE

        fun matchesPackage(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            val trimmed = pkg.trim()
            return if (defaultPackage != null) trimmed == defaultPackage else trimmed in KNOWN_PACKAGES
        }

        fun isSms(observation: Observation): Boolean =
            matchesPackage(ObservationFacts.foregroundPackage(observation))

        fun isRecipientChoice(element: Element, observation: Observation): Boolean {
            if (!isSms(observation) || !matchesPackage(element.pkg) || !element.visible || element.sensitive) {
                return false
            }
            val text = element.label.orEmpty().trim()
            if (RECIPIENT_CHOICE_PREFIXES.none { prefix -> text.startsWith(prefix, ignoreCase = true) }) {
                return false
            }
            return observation.elements.none {
                it.visible && matchesPackage(it.pkg) && isComposerElement(it)
            }
        }

        fun withEvidence(observation: Observation): Observation {
            if (!isSms(observation)) return observation
            val elements = observation.elements
            if (elements.any { it.ref == RECIPIENT_REF }) return observation
            val fgPkg = ObservationFacts.foregroundPackage(observation) ?: packageName
            val body = elements.firstOrNull { matchesPackage(it.pkg) && isBody(it) }
            val recipient = elements.firstOrNull { matchesPackage(it.pkg) && isRecipient(it, elements) }
            if (body == null && recipient == null) return observation
            val recipientRoute = recipient?.let(::recipientRoute)
            val recipientText = recipient?.let { e -> e.value?.takeIf { it.isNotBlank() } ?: e.label?.takeIf { it.isNotBlank() } }
            val synthetic = recipientText?.let { text ->
                Element(
                    ref = RECIPIENT_REF,
                    role = ElementRole.TEXT,
                    label = text,
                    value = null,
                    pkg = recipient.pkg.ifBlank { fgPkg },
                    windowId = recipient.windowId,
                    bounds = recipient.bounds,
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
                    matchesPackage(element.pkg) && element.role == ElementRole.TEXT && element.label?.isNotBlank() == true ->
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

        fun body(observation: Observation): String? =
            observation.elements.firstOrNull { matchesPackage(it.pkg) && isBody(it) }?.let {
                it.value?.takeIf { v -> v.isNotBlank() } ?: it.label?.takeIf { l -> l.isNotBlank() }
            }

        fun recipient(observation: Observation): String? =
            recipientElement(observation)?.let { e ->
                e.value?.takeIf { it.isNotBlank() } ?: e.label?.takeIf { it.isNotBlank() }
            }

        fun isBodyElement(element: Element): Boolean = isBody(element)

        private fun recipientElement(observation: Observation): Element? =
            observation.elements.firstOrNull { it.ref == RECIPIENT_REF && matchesPackage(it.pkg) }
                ?: observation.elements.firstOrNull { matchesPackage(it.pkg) && isRecipient(it, observation.elements) }

        private fun isRecipient(element: Element, all: List<Element>): Boolean {
            if (!element.visible || element.sensitive) return false
            val id = element.ref.substringAfter(':').lowercase() // resource ids contain `:id/...`, never a colon prefix
            if (id.endsWith("title") || id.endsWith(":id/title")) return false
            if (RECIPIENT_EXCLUDED_IDS.any { id.contains(it) }) return false
            if (RECIPIENT_IDS.any { id.contains(it) }) return true
            if (element.role == ElementRole.EDIT_TEXT && !isComposerElement(element)) {
                val hintOrLabel = (element.hint ?: element.label).orEmpty().trim().lowercase()
                if (hintOrLabel in setOf("收件人", "to", "输入号码", "输入姓名或号码", "添加收件人")) {
                    return true
                }
            }
            if (element.role == ElementRole.EDIT_TEXT) return false
            if (!isPhoneNumber(element.label.orEmpty())) return false
            if (all.isEmpty()) return true
            val minTop = all.minOf { it.bounds.top }
            val maxBottom = all.maxOf { it.bounds.bottom }
            val height = (maxBottom - minTop).coerceAtLeast(1)
            val headerCeiling = minTop + maxOf((height * 18 / 100), 120)
            return element.bounds.top <= headerCeiling
        }

        private fun isBody(element: Element): Boolean {
            if (!element.visible || element.sensitive) return false
            if (element.searchField) return false
            val id = element.ref.substringAfter(':').lowercase()
            if (id.contains("search")) return false
            return isComposerElement(element) || (element.role == ElementRole.EDIT_TEXT && !isRecipient(element, emptyList()))
        }

        private fun recipientRoute(element: Element): String? {
            val text = element.value?.takeIf { it.isNotBlank() } ?: element.label?.takeIf { it.isNotBlank() } ?: return null
            return recipientKey(text)
        }

        private fun bubbleDirection(element: Element, all: List<Element>): String? {
            val id = element.ref.substringAfter(':').lowercase()
            if (NON_BUBBLE_IDS.any { id.contains(it) }) return null
            val text = element.label.orEmpty().trim()
            if (CLOCK_OR_TIME_TEXT.matches(text) || text.lowercase() in NON_MESSAGE_STATUS_TEXT) return null
            if (OUTGOING_BUBBLE_IDS.any { id.contains(it) }) return "out:${element.ref}"
            if (INBOUND_BUBBLE_IDS.any { id.contains(it) }) return "in:${element.ref}"
            val left = all.minOfOrNull { it.bounds.left } ?: return null
            val right = all.maxOfOrNull { it.bounds.right } ?: return null
            val width = (right - left).coerceAtLeast(1)
            val elemLeft = element.bounds.left - left
            val elemRight = element.bounds.right - left
            val centre = (element.bounds.left + element.bounds.right) / 2 - left
            val leftMargin = elemLeft
            val rightMargin = width - elemRight
            val isCenteredBanner = kotlin.math.abs(leftMargin - rightMargin) <= width * 12 / 100 &&
                elemLeft < width * 30 / 100
            if (isCenteredBanner) return null
            val isRightAlignedOutgoing = elemLeft >= width * 20 / 100 &&
                centre > width / 2 &&
                rightMargin < leftMargin &&
                (elemRight >= width * 78 / 100 || centre >= width * 3 / 5)
            return when {
                isRightAlignedOutgoing -> "out:${element.ref}"
                centre <= width * 2 / 5 -> "in:${element.ref}"
                else -> null
            }
        }
    }
}
