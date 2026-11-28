/*
 * The retryable/terminal split and the key-prefix table follow Poki's custom-provider handling (INV-POKI) and
 * PhoneGo's presets (INV-PHONEGO). Logic and the mapping only, re-typed for this app's provider list.
 */
package dev.pocketagent.model

/**
 * When a failed request should be tried on the next provider, and when it must not be.
 *
 * The distinction is the whole point of the feature, and getting it backwards makes things worse than not having
 * failover at all:
 *
 *  - **Retryable** — the request never produced an answer: connection refused, DNS, timeout, 429, 5xx. Nothing was
 *    generated, so trying the next provider cannot double a side effect. This is what failover is for.
 *  - **Terminal** — a 401/403 means the key is wrong, and a 400 means the request itself is wrong. Sending the same
 *    bad request with another key spends the owner's quota on nine providers to arrive at the same error, and
 *    hides the one thing they need to see. These are reported, not retried.
 *
 * A **cancelled** call is its own case: the owner stopped it, so no provider should be tried.
 */
enum class FailoverDecision {
    /** Nothing was generated; try the next provider in the list. */
    NEXT_PROVIDER,

    /** Do not retry anywhere: report this to the owner. */
    REPORT,

    /** The owner stopped it; do not try anything, and do not report it as a failure. */
    CANCELLED,
}

/**
 * Why a request failed, in the terms the decision needs.
 *
 * Deliberately not an HTTP code: the caller classifies once (an adapter knows an `UnknownHostException` from a
 * `SocketTimeoutException`), and everything downstream reasons in these terms.
 */
enum class FailureKind {
    /** Could not reach the host at all: refused, unknown host, TLS failure before anything was sent. */
    UNREACHABLE,

    /** The connection was made and no answer arrived in time. */
    TIMEOUT,

    /** 429: the provider is rate-limiting. Nothing was generated. */
    RATE_LIMITED,

    /** 5xx: the provider failed. Nothing usable was generated. */
    SERVER_ERROR,

    /** 401/403: the credential is wrong or lacks access. */
    AUTH,

    /** Other 4xx: the request itself is unacceptable (bad model name, bad body). */
    BAD_REQUEST,

    /** The user stopped the call. */
    CANCELLED,
}

object Failover {

    /** The decision for one failure. */
    fun decide(kind: FailureKind): FailoverDecision = when (kind) {
        FailureKind.UNREACHABLE, FailureKind.TIMEOUT, FailureKind.RATE_LIMITED, FailureKind.SERVER_ERROR ->
            FailoverDecision.NEXT_PROVIDER
        // A wrong key and a malformed request are the same wherever they are sent. Nine providers would produce
        // nine identical errors and one very confusing screen.
        FailureKind.AUTH, FailureKind.BAD_REQUEST -> FailoverDecision.REPORT
        FailureKind.CANCELLED -> FailoverDecision.CANCELLED
    }

    /**
     * Classifies an HTTP status.
     *
     * Null for 2xx: a success is not a failure, and a caller passing one has a bug that should not be silently
     * turned into "unreachable".
     */
    fun kindOf(status: Int): FailureKind? = when {
        status in 200..299 -> null
        status == 401 || status == 403 -> FailureKind.AUTH
        status == 429 -> FailureKind.RATE_LIMITED
        status in 500..599 -> FailureKind.SERVER_ERROR
        status in 400..499 -> FailureKind.BAD_REQUEST
        else -> FailureKind.SERVER_ERROR
    }

    /**
     * Which profile to try after [from] failed, or null when the list is exhausted.
     *
     * [attempted] is every profile already tried in this request. Using a set rather than a position means a
     * duplicated entry in the owner's list cannot make the loop revisit a provider that already failed.
     */
    fun next(profiles: List<ProviderProfile>, attempted: Set<String>): ProviderProfile? =
        profiles.firstOrNull { it.id !in attempted }

    /**
     * One line per switch, for the run record: which profile failed, which is next, and why.
     *
     * Never includes a key, and never includes a full URL: the URL can carry a query parameter with a token in it,
     * and a switch log that leaks one is worse than no switch log.
     */
    fun record(failed: ProviderProfile, next: ProviderProfile?, kind: FailureKind): String =
        "provider failover: ${failed.id} -> ${next?.id ?: "(none)"} reason=${kind.name.lowercase()}"
}

/**
 * What a pasted key's shape implies about where it belongs.
 *
 * A **suggestion**, never an action: the owner may be pasting a key for a proxy that accepts the same prefix, and
 * silently rewriting their provider would send a request to a host they did not choose. So this only ever returns
 * text the settings page can show next to the field.
 *
 * The prefix table is the catalogue's ([ProviderEntry.keyPrefixes]) rather than a second list here — the two
 * diverging is how a provider gains an account form and loses its hint.
 */
object KeyHints {

    /** One suggestion: what the prefix looks like it is, and where that usually goes. */
    data class Hint(
        val providerId: String,
        /** The catalogue's English name: a hint is a diagnostic, the page draws its own localized one. */
        val label: String,
        val baseUrl: String?,
        val confident: Boolean,
    )

    /**
     * Prefixes that are unambiguous enough to suggest a provider for, longest first.
     *
     * Order matters: the longest prefix wins, so an `sk-ant-` key is never mistaken for an `sk-proj-` or `sk-` one.
     * `sk-` alone is shared by OpenAI, DeepSeek, OpenRouter and most proxies, so a match on it is reported as a
     * guess — telling someone their proxy key is an OpenAI key would send them to the wrong host.
     */
    private val PREFIXES: List<Pair<String, String>> by lazy {
        ProviderCatalog.all
            .flatMap { entry -> entry.keyPrefixes.map { prefix -> Triple(prefix, entry.id, prefix) } }
            .sortedByDescending { it.first.length }
            .map { it.first to it.second }
    }

    /**
     * Prefixes several providers share, and who to name when one matches anyway.
     *
     * `sk-` alone belongs to OpenAI, DeepSeek, OpenRouter and every proxy in between, so the suggestion is a guess
     * rather than a shape — and it names the one it named before the catalogue existed, because an owner who sees a
     * *different* guess each release has been given less information, not more.
     */
    private val SHARED_PREFIXES = mapOf("sk-" to "openai")

    /**
     * The suggestion for [key], or null when the shape says nothing useful.
     *
     * Never returns anything for a blank or very short string: a two-character paste is not a key, and guessing on
     * it would put a wrong hint in front of the owner at the exact moment they are least sure.
     */
    fun suggest(key: String?): Hint? {
        val k = key?.trim().orEmpty()
        if (k.length < 8) return null
        val match = PREFIXES.firstOrNull { k.startsWith(it.first) } ?: return null
        val shared = SHARED_PREFIXES[match.first]
        val entry = ProviderCatalog.byId(shared ?: match.second) ?: return null
        return Hint(
            providerId = entry.id,
            label = entry.nameEn,
            baseUrl = entry.baseUrl.takeIf { it.isNotEmpty() },
            confident = shared == null,
        )
    }
}
