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
