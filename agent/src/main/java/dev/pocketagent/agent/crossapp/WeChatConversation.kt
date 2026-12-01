package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts

/**
 * The conversation proof for WeChat's own chat page.
 *
 * WeChat's list and chat pages are self-drawn, and on a phone where its own accessibility mode is off the tree is
 * empty. When it is on, the page exposes the contact/group title at the top and the message box at the bottom.
 *
 * Two read paths are deliberately separate:
 *  - [readWeakTitle] reads a visible title. It is display evidence only, keeps the old `wechat-title:` route, and
 *    can never become a strong identity.
 *  - [read] accepts a [WeChatIdentityProof] from a trusted producer. Only a proof with account scope, contact/group
 *    kind, an independent conversation key and the same frame/window/navigation binding yields a versioned
 *    `wechat-id:v1:` route. Missing or untrusted evidence falls back to the weak title path; collisions are
 *    ambiguous and binding mismatches are unreadable.
 *
 * The owner still answers the fingerprint card in W3. This adapter never guesses a route from a title string.
 */
object WeChatConversation {

    const val PACKAGE = "com.tencent.mm"
    const val ROUTE_PREFIX = "wechat-title:"

    /** Chrome that sits in the top band but is not the conversation's name. */
    private val CHROME = setOf(
        "\u5FAE\u4FE1", "\u901A\u8BAF\u5F55", "\u53D1\u73B0", "\u6211", "\u8FD4\u56DE",
        "\u66F4\u591A", "\u2026", "...", "\u804A\u5929\u4FE1\u606F", "+", "\u641C\u7D22",
    )

    /** A clock in the status/chat area, not a recipient. */
    private val CLOCK = Regex("^\\d{1,2}:\\d{2}$")

    /** The `(3)` unread badge WeChat sometimes puts before the title. */
    private val UNREAD = Regex("^[(（\\[]\\s*\\d+\\s*[)）\\]]\\s*")

    /** Which conversation this screen shows, or why it cannot say. */
    fun read(
        observation: Observation,
        requireInput: Boolean = false,
        proof: WeChatIdentityProof? = null,
        frame: WeChatIdentityFrame? = null,
    ): ConversationRead {
        if (ObservationFacts.foregroundPackage(observation) != PACKAGE) return ConversationRead.Unreadable
        val title = titleElement(observation) ?: return ConversationRead.Unreadable
        val candidates = titleCandidates(observation)
        if (candidates.size > 1) return ConversationRead.Ambiguous
        if (requireInput && inputElement(observation) == null) return ConversationRead.Unreadable
        if (proof != null) {
            val current = frame ?: WeChatIdentityFrame.of(observation)
            when (proof.assess(titlePresent = true, currentFrame = current)) {
                WeChatIdentityStrength.STRONG -> {
                    val route = proof.strongRoute(titlePresent = true, currentFrame = current)
                        ?: return ConversationRead.Unreadable
                    return ConversationRead.Found(
                        ConversationRef(
                            pkg = PACKAGE,
                            activity = ObservationFacts.foregroundWindow(observation)?.activity,
                            route = route,
                        ),
                    )
                }
                WeChatIdentityStrength.AMBIGUOUS -> return ConversationRead.Ambiguous
                WeChatIdentityStrength.REFUSE -> return ConversationRead.Unreadable
                WeChatIdentityStrength.WEAK -> Unit
            }
        }
        // The title path is deliberately separate and deliberately weak. It keeps the old `wechat-title:` route
        // for display/read compatibility; no caller may treat it as a strong identity or upgrade it in place.
        return readWeakTitle(observation, requireInput = requireInput)
    }

    /** The visible-title-only reader. This is the weak path; it never consults or produces a strong proof. */
    fun readWeakTitle(observation: Observation, requireInput: Boolean = false): ConversationRead {
        if (ObservationFacts.foregroundPackage(observation) != PACKAGE) return ConversationRead.Unreadable
        val title = titleElement(observation) ?: return ConversationRead.Unreadable
        val candidates = titleCandidates(observation)
        // Two plausible title rows are two possible people, even when the words are identical: a self-drawn page
        // gives no route, so the only safe answer is "cannot tell".
        if (candidates.size > 1) return ConversationRead.Ambiguous
        // The input is part of the *send* proof: a title on a page with no message box is a list/profile, not a
        // chat that can be sent into. The post-send read needs the title to prove the conversation stayed the same;
        // the box may legitimately be empty by then.
        if (requireInput && inputElement(observation) == null) return ConversationRead.Unreadable
        return ConversationRead.Found(
            ConversationRef(
                pkg = PACKAGE,
                activity = ObservationFacts.foregroundWindow(observation)?.activity,
                route = ROUTE_PREFIX + titleText(title.label),
            ),
        )
    }

    /** Whether this page can be sent into: a title and a visible message box, not just a title. */
    fun sendable(observation: Observation): Boolean =
        titleElement(observation) != null && inputElement(observation) != null

    /** The title element the card should bind, or null when the tree has no readable top-band title. */
    fun titleElement(observation: Observation): Element? = titleCandidates(observation).firstOrNull()

    /** The title text without the unread badge, or empty when the element has none. */
    fun titleText(label: String?): String =
        label.orEmpty().replace(UNREAD, "").trim()

    internal fun isTitleText(label: String?): Boolean = !label.isNullOrBlank() &&
        titleText(label) !in CHROME && !CLOCK.matches(label.trim())

    /** The visible message box, when one is on screen (tree node, or the OCR adapter's bottom line). */
    fun inputElement(observation: Observation): Element? =
        ObservationFacts.inputElement(observation, PACKAGE)?.takeIf { !it.sensitive }

    /** Whether this screen has no WeChat elements at all: the tree is empty, not merely title-less. */
    fun isEmptyTree(observation: Observation): Boolean =
        ObservationFacts.foregroundPackage(observation) == PACKAGE &&
            observation.elements.none { it.pkg == PACKAGE && it.visible && !it.sensitive }

    /** The planned recipient is the title on this page. Folded, because a chat title is re-wrapped by the app. */
    fun titleMatches(observation: Observation, recipient: String): Boolean =
        titleElement(observation)?.label?.let(::titleText)?.let(::fold) == fold(recipient)

    /** Whether [ref] carries a versioned W1/W2 strong WeChat identity route rather than a weak display-title route. */
    fun isStrongRoute(ref: ConversationRef?): Boolean = isStrongRoute(ref?.route)

    fun isStrongRoute(route: String?): Boolean =
        route?.startsWith(WeChatIdentityProof.ROUTE_PREFIX) == true

    fun isWeakRoute(ref: ConversationRef?): Boolean = isWeakRoute(ref?.route)

    fun isWeakRoute(route: String?): Boolean =
        route?.startsWith(ROUTE_PREFIX) == true

    /** Checks WeChat conversation equivalence without ever letting strong and weak routes cross-match. */
    fun sameIdentity(expected: ConversationRef?, actual: ConversationRef?): Boolean {
        if (expected == null || actual == null) return false
        if (expected.pkg != actual.pkg) return false
        if (isStrongRoute(expected) != isStrongRoute(actual)) return false
        if (expected.route != actual.route) return false
        if (expected.activity != null && actual.activity != null && expected.activity != actual.activity) return false
        return true
    }

    /** Production-ready [ConversationReader] backed by a live W2 identity provider; refuses weak routes when [requireStrongProof] is set. */
    fun conversationReader(
        identityProvider: (Observation) -> WeChatBoundIdentity? = { null },
        requireStrongProof: Boolean = false,
        requireInput: Boolean = false,
    ): ConversationReader = ConversationReader { observation ->
        val bound = identityProvider(observation)
        if (requireStrongProof && bound == null) {
            return@ConversationReader ConversationRead.Unreadable
        }
        val readResult = read(
            observation = observation,
            requireInput = requireInput,
            proof = bound?.proof,
            frame = bound?.frame,
        )
        if (requireStrongProof && readResult is ConversationRead.Found && !isStrongRoute(readResult.ref)) {
            ConversationRead.Unreadable
        } else {
            readResult
        }
    }

    /** The same whitespace fold the send evidence uses: "same words" is about words, not layout. */
    fun fold(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    /**
     * Titles in the top band that are actually conversation names.
     *
     * The band is a fraction of the *visible content's* height, not the screen's: a chat page's elements span the
     * title to the input, so a fixed 2400 px would depend on the phone. Chrome (the back arrow, the menu, tab
     * labels) and the clock are removed by their labels; an element at the left edge is not centred like a title.
     */
    private fun titleCandidates(observation: Observation): List<Element> {
        val visible = observation.elements.filter { it.pkg == PACKAGE && it.visible && !it.sensitive }
        if (visible.isEmpty()) return emptyList()
        val top = visible.minOf { it.bounds.top }
        val bottom = visible.maxOf { it.bounds.bottom }
        val left = visible.minOf { it.bounds.left }
        val right = visible.maxOf { it.bounds.right }
        val height = (bottom - top).coerceAtLeast(1)
        val width = (right - left).coerceAtLeast(1)
        val band = top + (height * 0.10).toInt()
        return visible.filter { element ->
            element.role == ElementRole.TEXT &&
                element.bounds.top <= band &&
                ((observation.channel == "ocr" && element.ref == "ocr:title") ||
                    (element.bounds.left >= left + (width * 0.15).toInt() &&
                    element.bounds.right <= right - (width * 0.05).toInt())) &&
                !element.label.isNullOrBlank() &&
                titleText(element.label) !in CHROME &&
                !CLOCK.matches(element.label.orEmpty().trim())
        }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
    }
}
