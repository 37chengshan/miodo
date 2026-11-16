package dev.pocketagent.contracts

import java.security.MessageDigest

/**
 * Digest of the effect an action is expected to observe: who receives it and
 * what text is sent. It is computed from an [Observation], never from the plan's
 * arguments, so it describes what the owner is actually approving.
 *
 * [sha256] is derived by [EffectDigests.compute]; it exists so the approval can
 * be compared without re-hashing.
 */
data class EffectDigest(
    val recipient: String,
    val body: String,
    val sha256: String,
)

/** Digest identifying the element an action targets. */
data class TargetDigest(
    val pkg: String,
    val windowId: Int,
    val ref: String,
    val role: ElementRole? = null,
    val sha256: String,
)

/**
 * Canonical, stable digest computation shared by the gate, journal and tests.
 * Length prefixes make the encoding unambiguous; no JSON or platform code here.
 */
object EffectDigests {
    fun compute(recipient: String, body: String): EffectDigest =
        EffectDigest(
            recipient = recipient,
            body = body,
            sha256 = sha256("recipient=${recipient.length}:$recipient;body=${body.length}:$body"),
        )

    internal fun sha256(canonical: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
}

/**
 * Digest helper. The approval digest MUST be built from an observed [Element]
 * (package, window id, ref, role), never from the plan's [ActionTarget].
 */
object TargetDigests {
    fun compute(element: Element): TargetDigest {
        val role = element.role.name
        return TargetDigest(
            pkg = element.pkg,
            windowId = element.windowId,
            ref = element.ref,
            role = element.role,
            sha256 = EffectDigests.sha256(
                "pkg=${element.pkg.length}:${element.pkg};window=${element.windowId};" +
                    "ref=${element.ref.length}:${element.ref};role=${role.length}:$role",
            ),
        )
    }

    /** Legacy helper for non-approval call sites; not a substitute for observation. */
    fun compute(target: ActionTarget): TargetDigest =
        TargetDigest(
            pkg = target.pkg,
            windowId = target.windowId,
            ref = target.ref,
            role = target.role,
            sha256 = EffectDigests.sha256(
                "pkg=${target.pkg.length}:${target.pkg};window=${target.windowId};" +
                    "ref=${target.ref.length}:${target.ref};role=${target.role?.name?.length ?: 0}:${target.role?.name.orEmpty()}",
            ),
        )
}
