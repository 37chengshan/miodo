package dev.pocketagent.agent.crossapp

import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ObservationFacts
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * W1: the identity evidence WeChat's own page never gave us.
 *
 * WeChat has no inbox-style route marker. A title alone is a display name, and two contacts or two groups with
 * the same title are indistinguishable. A strong proof therefore needs four facts that the title path does not
 * have: the account scope, the contact/group kind, an independent conversation key from a trusted producer, and
 * a binding to the frame/window/navigation that produced it.
 *
 * This file deliberately knows no WeChat internal ID format. The fields are opaque strings and the synthetic
 * fixtures exercise the policy. W0's real evidence fills them later; W2 is the only producer allowed to decide
 * that an observed field is strong. The route is versioned and redacted, so logs and durable records never carry
 * an account or a conversation key verbatim.
 */
enum class WeChatConversationKind(val wire: String) {
    CONTACT("contact"),
    GROUP("group"),
}

/** Who produced the identity facts. Only host/navigation/tree evidence can make them strong. */
enum class WeChatIdentitySource {
    HOST_NAVIGATION,
    HOST_TREE,
    OCR,
    MODEL_TEXT,
    TITLE_ONLY;

    internal val canProveStrong: Boolean
        get() = this == HOST_NAVIGATION || this == HOST_TREE
}

enum class WeChatIdentityStrength {
    /** Account, kind, independent key, trusted source and matching frame/window/navigation. */
    STRONG,

    /** At most a title or an incomplete/untrusted fact. Readable for display, never for a send identity. */
    WEAK,

    /** More than one independent candidate fits; the page cannot choose. */
    AMBIGUOUS,

    /** The page, binding or fact set cannot be used at all. */
    REFUSE,
}

/** The account scope of the observation. [accountRef] is opaque, never a display name. */
data class WeChatAccountScope(
    val accountRef: String,
    val source: WeChatIdentitySource = WeChatIdentitySource.HOST_NAVIGATION,
)

/** The independent conversation key and its contact/group kind. The key is opaque. */
data class WeChatConversationKey(
    val kind: WeChatConversationKind,
    val keyRef: String,
)

/**
 * The frame/window/navigation binding a proof was observed on.
 *
 * A proof is not transferable between displays, leases, windows, frames, or a different navigation result. The
 * composite has no defaults: a caller that does not know a field must refuse rather than guess.
 */
data class WeChatIdentityFrame(
    val displayId: Int,
    val leaseId: String?,
    val windowId: Int,
    val pkg: String,
    val frameId: String?,
    val navigationId: String?,
) {
    fun hasRequiredIds(): Boolean =
        !frameId.isNullOrBlank() &&
            !navigationId.isNullOrBlank() &&
            (displayId == dev.pocketagent.contracts.MAIN_DISPLAY_ID || !leaseId.isNullOrBlank())

    fun matches(other: WeChatIdentityFrame): Boolean =
        displayId == other.displayId &&
            leaseId == other.leaseId &&
            windowId == other.windowId &&
            pkg == other.pkg &&
            frameId == other.frameId &&
            navigationId == other.navigationId

    companion object {
        const val PACKAGE = "com.tencent.mm"

        /** The current observation's frame; the producer supplies the three IDs it actually knows. */
        fun of(
            observation: Observation,
            leaseId: String? = null,
            frameId: String? = null,
            navigationId: String? = null,
        ): WeChatIdentityFrame {
            val window = ObservationFacts.foregroundWindow(observation)
            return WeChatIdentityFrame(
                displayId = observation.displayId,
                leaseId = leaseId,
                windowId = window?.windowId ?: -1,
                pkg = window?.pkg ?: "",
                frameId = frameId,
                navigationId = navigationId,
            )
        }
    }
}

/**
 * One candidate identity. [candidates] lets a producer report that more than one independent key was visible
 * on the same page; differing candidates are ambiguous, never a vote.
 */
data class WeChatIdentityProof(
    val account: WeChatAccountScope?,
    val conversation: WeChatConversationKey?,
    val source: WeChatIdentitySource,
    val binding: WeChatIdentityFrame,
    val candidates: Set<String> = emptySet(),
) {
    /**
     * Strength for the current title/frame. A title must exist for a proof to be usable; an empty page is
     * REFUSE even when the producer handed over a key.
     */
    fun assess(titlePresent: Boolean, currentFrame: WeChatIdentityFrame): WeChatIdentityStrength {
        if (!titlePresent) return WeChatIdentityStrength.REFUSE
        if (candidates.size > 1) return WeChatIdentityStrength.AMBIGUOUS
        if (account == null || conversation == null) return WeChatIdentityStrength.WEAK
        if (account.accountRef.isBlank() || conversation.keyRef.isBlank()) return WeChatIdentityStrength.WEAK
        if (!account.source.canProveStrong || !source.canProveStrong) return WeChatIdentityStrength.WEAK
        // A missing foreground window is unknown, not a default WeChat window. Two unknown frames must not match.
        if (binding.windowId < 0 || currentFrame.windowId < 0 ||
            binding.pkg.isBlank() || currentFrame.pkg.isBlank()
        ) {
            return WeChatIdentityStrength.REFUSE
        }
        if (binding.pkg != WeChatIdentityFrame.PACKAGE || currentFrame.pkg != WeChatIdentityFrame.PACKAGE) {
            return WeChatIdentityStrength.REFUSE
        }
        if (!binding.hasRequiredIds() || !currentFrame.hasRequiredIds()) {
            return WeChatIdentityStrength.REFUSE
        }
        if (!binding.matches(currentFrame)) return WeChatIdentityStrength.REFUSE
        return WeChatIdentityStrength.STRONG
    }

    /** The versioned route, only when the proof is strong on this exact frame. */
    fun strongRoute(titlePresent: Boolean, currentFrame: WeChatIdentityFrame): String? {
        if (assess(titlePresent, currentFrame) != WeChatIdentityStrength.STRONG) return null
        val account = account ?: return null
        val conversation = conversation ?: return null
        return ROUTE_PREFIX + "v1:" + redact(account.accountRef) + ":" + conversation.kind.wire + ":" +
            redact(conversation.keyRef)
    }

    /**
     * The loggable identity: source, kind, strength and redacted account/key. Never the raw values and never a
     * title, because a title is not identity.
     */
    fun redactedLog(titlePresent: Boolean, currentFrame: WeChatIdentityFrame): String =
        "wechat-id source=${source.name.lowercase(Locale.ROOT)} kind=${conversation?.kind?.wire ?: "unknown"} " +
            "account=${redact(account?.accountRef)} conversation=${redact(conversation?.keyRef)} " +
            "strength=${assess(titlePresent, currentFrame).name.lowercase(Locale.ROOT)}"

    companion object {
        const val PACKAGE = "com.tencent.mm"
        const val ROUTE_PREFIX = "wechat-id:"

        /** A short, stable digest. It is not a reversible encoding and is suitable for a route/log. */
        internal fun redact(value: String?): String {
            if (value.isNullOrBlank()) return "missing"
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
            return bytes.take(6).joinToString("") { String.format(Locale.ROOT, "%02x", it) }
        }
    }
}

data class WeChatBoundIdentity(
    val proof: WeChatIdentityProof,
    val frame: WeChatIdentityFrame,
)

/**
 * W2 controlled profile navigation / host tree probe result.
 *
 * Constructed exclusively by the host layer after controlled navigation or host accessibility tree
 * inspection, never from OCR text, chat bubbles, or model output.
 */
data class WeChatHostIdentityFact(
    val accountRef: String,
    val kind: WeChatConversationKind,
    val keyRef: String,
    val source: WeChatIdentitySource,
    val binding: WeChatIdentityFrame,
    val candidates: Set<String> = emptySet(),
    val capturedAtMs: Long,
    val titleHint: String? = null,
) {
    /** Converts to [WeChatIdentityProof]; untrusted sources or collisions never yield STRONG. */
    fun toProof(): WeChatIdentityProof = WeChatIdentityProof(
        account = accountRef.takeIf { it.isNotBlank() }?.let { WeChatAccountScope(it, source) },
        conversation = keyRef.takeIf { it.isNotBlank() }?.let { WeChatConversationKey(kind, it) },
        source = source,
        binding = binding,
        candidates = candidates,
    )
}

/**
 * W2 sole trusted host producer for WeChat strong conversation identity.
 *
 * Must fail closed (`null`) on any failure, window/frame/display switch, or missing host signal.
 */
fun interface WeChatIdentityProducer {
    suspend fun produce(
        observation: Observation,
        frame: WeChatIdentityFrame,
    ): WeChatHostIdentityFact?
}

/**
 * Thread-safe session/frame-scoped binding cache for W2/W3 WeChat strong identity proofs.
 *
 * Rejects non-host sources (`OCR`, `MODEL_TEXT`, `TITLE_ONLY`), unknown windows (`windowId < 0`),
 * ambiguous candidates, expired leases, and cross-frame / cross-window / cross-lease / cross-display replays.
 */
class WeChatIdentityBinder {
    private data class Entry(
        val proof: WeChatIdentityProof,
        val expiresAtMs: Long,
        val foldedTitleHint: String? = null,
    )

    private val lock = Any()
    private var current: Entry? = null

    fun bind(
        fact: WeChatHostIdentityFact,
        ttlMs: Long = DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): WeChatIdentityProof? = synchronized(lock) {
        if (ttlMs <= 0L ||
            !fact.source.canProveStrong ||
            fact.binding.windowId < 0 ||
            fact.binding.pkg != WeChatIdentityFrame.PACKAGE ||
            !fact.binding.hasRequiredIds()
        ) {
            current = null
            return@synchronized null
        }
        val proof = fact.toProof()
        if (proof.assess(titlePresent = true, currentFrame = fact.binding) != WeChatIdentityStrength.STRONG) {
            current = null
            return@synchronized null
        }
        val normalizedTitle = fact.titleHint
            ?.let(WeChatConversation::titleText)
            ?.let(WeChatConversation::fold)
            ?.takeIf { it.isNotEmpty() }
        current = Entry(proof, nowMs + ttlMs, normalizedTitle)
        proof
    }

    fun proofFor(
        observation: Observation,
        frame: WeChatIdentityFrame,
        nowMs: Long = System.currentTimeMillis(),
    ): WeChatIdentityProof? = synchronized(lock) {
        val entry = current ?: return@synchronized null
        val fg = ObservationFacts.foregroundWindow(observation)
        if (observation.blockedApp ||
            fg == null ||
            fg.pkg != WeChatIdentityFrame.PACKAGE ||
            fg.windowId < 0 ||
            frame.windowId != fg.windowId ||
            frame.pkg != fg.pkg ||
            frame.displayId != observation.displayId ||
            !frame.hasRequiredIds() ||
            nowMs >= entry.expiresAtMs ||
            !entry.proof.binding.matches(frame) ||
            entry.proof.assess(titlePresent = true, currentFrame = frame) != WeChatIdentityStrength.STRONG
        ) {
            current = null
            return@synchronized null
        }
        val expectedTitle = entry.foldedTitleHint
        if (expectedTitle != null) {
            val observedTitle = WeChatConversation.titleElement(observation)
                ?.label
                ?.let(WeChatConversation::titleText)
                ?.let(WeChatConversation::fold)
                ?.takeIf { it.isNotEmpty() }
            if (observedTitle != null && observedTitle != expectedTitle) {
                current = null
                return@synchronized null
            }
        }
        entry.proof
    }

    fun boundIdentityFor(
        observation: Observation,
        frame: WeChatIdentityFrame,
        nowMs: Long = System.currentTimeMillis(),
    ): WeChatBoundIdentity? = proofFor(observation, frame, nowMs)?.let { WeChatBoundIdentity(it, frame) }

    fun invalidate() {
        synchronized(lock) {
            current = null
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
    }
}

/**
 * Pure parser for host-read WeChat contact/group profile screens (W2 helper).
 *
 * Extracts explicit opaque identifiers from profile text without guessing routes from display titles alone,
 * and fails closed (`null`) when multiple conflicting identifiers appear.
 */
object WeChatProfileParser {
    data class ParsedProfile(
        val kind: WeChatConversationKind,
        val keyRef: String,
        val displayTitle: String? = null,
        val memberCount: Int? = null,
    )

    private val CONTACT_ID_REGEX = Regex(
        "(?:\\u5FAE\\u4FE1\\u53F7|WeChat\\s*ID)\\s*[:\\uFF1A]\\s*([A-Za-z0-9_.-]{4,})",
        RegexOption.IGNORE_CASE,
    )
    private val GROUP_NAME_REGEX = Regex(
        "(?:\\u7FA4\\u804A\\u540D\\u79F0|Group\\s*Name)\\s*[:\\uFF1A]\\s*(.+)",
        RegexOption.IGNORE_CASE,
    )
    private val GROUP_COUNT_REGEX = Regex("[(\\uFF08](\\d+)[)\\uFF09]")
    private val GROUP_CUE_REGEX = Regex(
        "(?:\\u7FA4\\u4E8C\\u7EF4\\u7801|\\u7FA4\\u516C\\u544A|\\u7FA4\\u804A\\u540D\\u79F0|Group\\s*QR|Group\\s*Notice|Group\\s*Name)",
        RegexOption.IGNORE_CASE,
    )

    fun parseContactProfile(lines: List<String>, titleHint: String? = null): ParsedProfile? {
        val ids = lines.mapNotNull { line ->
            CONTACT_ID_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
        if (ids.size != 1) return null
        val displayTitle = titleHint?.let(WeChatConversation::titleText)?.takeIf { it.isNotEmpty() }
        return ParsedProfile(
            kind = WeChatConversationKind.CONTACT,
            keyRef = ids.single(),
            displayTitle = displayTitle,
        )
    }

    fun parseGroupProfile(lines: List<String>, titleHint: String? = null): ParsedProfile? {
        val explicitNames = lines.mapNotNull { line ->
            GROUP_NAME_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        }.map { WeChatConversation.fold(it) }.distinct()
        if (explicitNames.size > 1) return null
        val countsFromLines = lines.mapNotNull { line ->
            GROUP_COUNT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.distinct()
        if (countsFromLines.size > 1) return null
        val titleHintCounts = titleHint?.let { hint ->
            GROUP_COUNT_REGEX.findAll(hint).mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }.toList()
        }.orEmpty().distinct()
        if (explicitNames.isEmpty() && titleHintCounts.size > 1) return null
        val hasGroupCue = explicitNames.isNotEmpty() ||
            countsFromLines.isNotEmpty() ||
            lines.any { GROUP_CUE_REGEX.containsMatchIn(it) }
        if (!hasGroupCue) return null
        val rawTitle = explicitNames.singleOrNull()
            ?: titleHint?.let(WeChatConversation::titleText)?.replace(GROUP_COUNT_REGEX, "")?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: return null
        val normalized = WeChatConversation.fold(rawTitle)
        if (normalized.isEmpty()) return null
        val memberCount = countsFromLines.singleOrNull()
            ?: if (explicitNames.isEmpty()) titleHintCounts.singleOrNull() else null
        val keyRef = if (memberCount != null) "group:$normalized#$memberCount" else "group:$normalized"
        return ParsedProfile(
            kind = WeChatConversationKind.GROUP,
            keyRef = keyRef,
            displayTitle = normalized,
            memberCount = memberCount,
        )
    }
}
