package dev.pocketagent.agent.display

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.Failover
import dev.pocketagent.model.FailoverDecision
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderFailover
import dev.pocketagent.model.RoleBinding

/**
 * One chain member a display step may call: a frozen binding, the settings resolved for it and the client built
 * after its credential was read.
 *
 * The binding can be null only for a hand-written/single-client caller (a test, a replay). Production always has one,
 * so a fallback's usage row and its verified mark can name the account that actually answered.
 */
internal data class BoundDisplayModel(
    val binding: RoleBinding.Ready?,
    val settings: ModelSettings?,
    val client: ChatClient,
    val role: String = "main",
) {
    /** The stable id a switch line and the resume state use. */
    val id: String get() = binding?.let { "${it.accountId}:${it.modelId}" } ?: "primary"
}

/**
 * W5c for the display loop's planner: try the next **frozen binding** when this one produced nothing.
 *
 * P0-1a: the chain is the snapshot's own (main plus fallbacks), resolved when the run started. A fallback's client
 * is built by [attach] at dispatch, and that function asks the account store for the binding's origin-verified
 * credential — so a fallback account moved A→B after the snapshot is skipped, never dialled at A with B's key.
 *
 * The retry/terminal split is not restated here: [ProviderFailover] reads the app's own `ModelFailure` table and
 * [Failover] owns the switch line, exactly as the initial planner does.
 */
internal class PlannerFailover(
    /** The fallback entries after main, in the owner's order. */
    private val rest: List<RoleBinding.Ready>,
    /** How to build one fallback's settings and client at dispatch; null skips the entry (no credential, bad address). */
    private val attach: (RoleBinding.Ready) -> BoundDisplayModel?,
    /** How to aim the request at a member's model and streaming shape. */
    private val retarget: (ChatRequest, ModelSettings) -> ChatRequest = { request, settings ->
        request.copy(
            model = settings.model,
            stream = ProviderClients.supportsStreaming(settings),
        )
    },
    /** The switch line for the run record, or nothing when this attempt did not switch. */
    private val onSwitch: (String) -> Unit = {},
) {

    /**
     * Runs [attempt] on [primary] and falls back down the chain.
     *
     * A failure that is not a model failure — an engine refusal, a cancellation — is rethrown untouched: those have
     * their own reporting and must never be read as "another provider might work".
     */
    fun send(
        request: ChatRequest,
        primary: BoundDisplayModel,
        attempt: (BoundDisplayModel, ChatRequest) -> Turn,
    ): Turn {
        try {
            return attempt(primary, request)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            if (ProviderFailover.decideForFailure(t) != FailoverDecision.NEXT_PROVIDER) throw t
            val attempted = mutableSetOf(primary.id)
            val firstFailure = dev.pocketagent.agent.ModelFailure.of(t)
            var next = rest.firstOrNull { it.fingerprint() !in attempted }
            if (next != null && firstFailure != null) {
                // The caller's own failure is the first switch's reason; the common case is one switch, and this is
                // the line the owner most needs in the record.
                onSwitch(Failover.record(primary.profile(), next.profile(), ProviderFailover.kindFor(firstFailure)))
            }
            while (next != null) {
                val binding = next
                attempted += binding.fingerprint()
                val bound = attach(binding)
                if (bound != null) {
                    val aimed = retarget(request, bound.settings!!)
                    try {
                        return attempt(bound, aimed)
                    } catch (inner: Throwable) {
                        if (inner is kotlinx.coroutines.CancellationException) throw inner
                        if (ProviderFailover.decideForFailure(inner) != FailoverDecision.NEXT_PROVIDER) throw inner
                        dev.pocketagent.agent.ModelFailure.of(inner)?.let { failure ->
                            val following = rest.firstOrNull { it.fingerprint() !in attempted }
                            onSwitch(
                                Failover.record(
                                    binding.profile(),
                                    following?.profile(),
                                    ProviderFailover.kindFor(failure),
                                ),
                            )
                        }
                    }
                }
                next = rest.firstOrNull { it.fingerprint() !in attempted }
            }
            // Every provider failed: the caller's own error is the reason the owner can act on, so it is what is
            // thrown — not a made-up "all providers failed".
            throw t
        }
    }
}

/** `accountId:modelId`, the same spelling the usage row and switch line use. */
private fun RoleBinding.Ready.fingerprint(): String = "$accountId:$modelId"

/** A descriptor for the switch line: ids and wire format only, never a key or a full URL in the message. */
private fun RoleBinding.Ready.profile() = dev.pocketagent.model.ProviderProfile(
    id = fingerprint(),
    name = accountId,
    flavor = dev.pocketagent.model.Providers.spec(providerId).flavor,
    baseUrl = baseUrl,
    model = modelId,
)

private fun BoundDisplayModel.profile() = binding?.profile()
    ?: dev.pocketagent.model.ProviderProfile(
        id = id,
        name = "primary",
        flavor = dev.pocketagent.model.Providers.default.flavor,
        baseUrl = "",
        model = settings?.model.orEmpty(),
    )
