package dev.pocketagent.agent.display

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.Failover
import dev.pocketagent.model.FailoverDecision
import dev.pocketagent.model.ProviderFailover
import dev.pocketagent.model.ProviderList
import dev.pocketagent.model.ProviderProfile

/**
 * W5c for the display loop's planner: try the next provider when this one produced nothing.
 *
 * Deliberately a thin wrapper rather than a second implementation of the policy. It asks
 * [ProviderFailover] — which reads the app's own `ModelFailure` table — and [Failover] — which owns the
 * "retryable or not" rule and the switch line. Everything here is the part that needs a client: building one for
 * the next profile and running the same request against it.
 *
 * The planner passed to the loop already knows its own provider, so [first] is the attempt the caller made
 * itself; this only takes over once that attempt throws.
 */
class PlannerFailover(
    private val list: ProviderList,
    /** How to build a client for a profile; null when that profile has no key. */
    private val clientFor: (ProviderProfile) -> ChatClient?,
    /** How to aim the request at a profile (its model name, and whether it streams). */
    private val retarget: (ChatRequest, ProviderProfile) -> ChatRequest,
    /** The switch line for the run record, or nothing when this attempt did not switch. */
    private val onSwitch: (String) -> Unit = {},
    /** Where the run's provider preference starts, so a task does not re-fail every step. */
    private val resumeFrom: () -> String? = { null },
    private val remember: (ProviderProfile) -> Unit = {},
) {
    /** The profile the caller already tried, for the first switch line; the list's first entry by contract. */
    private fun profileOf(attempted: Set<String>, list: ProviderList): ProviderProfile =
        list.profiles.firstOrNull { it.id in attempted } ?: list.profiles.first()

    /**
     * Runs [attempt] (the caller's own first try) and falls back down the list.
     *
     * A failure that is not a model failure — an engine refusal, a cancellation — is rethrown untouched: those have
     * their own reporting and must never be read as "another provider might work".
     */
    fun send(request: ChatRequest, attempt: () -> Turn): Turn {
        try {
            return attempt()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            if (ProviderFailover.decideForFailure(t) != FailoverDecision.NEXT_PROVIDER) throw t
            val attempted = mutableSetOf<String>()
            // The provider the caller already tried is the one we resume from, so it is never re-tried here.
            resumeFrom()?.let { attempted += it }
            // The caller's own failure is the first switch's reason. Recording it here rather than in the inner
            // catch matters: the common case is "first provider failed, second answered", and that switch left no
            // trace — which is the one switch the owner most needs to see in the record.
            val firstFailure = dev.pocketagent.agent.ModelFailure.of(t)
            var next = Failover.next(list.profiles, attempted)
            if (next != null && firstFailure != null) {
                onSwitch(Failover.record(profileOf(attempted, list), next, ProviderFailover.kindFor(firstFailure)))
            }
            while (next != null) {
                val profile = next
                attempted += profile.id
                val client = clientFor(profile)
                if (client != null) {
                    val aimed = retarget(request, profile)
                    try {
                        val turn = if (aimed.stream) client.start(aimed).await() else client.start(aimed).await()
                        remember(profile)
                        return turn
                    } catch (inner: Throwable) {
                        if (inner is kotlinx.coroutines.CancellationException) throw inner
                        if (ProviderFailover.decideForFailure(inner) != FailoverDecision.NEXT_PROVIDER) throw inner
                        dev.pocketagent.agent.ModelFailure.of(inner)?.let { failure ->
                            onSwitch(
                                Failover.record(
                                    profile,
                                    Failover.next(list.profiles, attempted),
                                    ProviderFailover.kindFor(failure),
                                ),
                            )
                        }
                    }
                }
                next = Failover.next(list.profiles, attempted)
            }
            // Every provider failed: the caller's own error is the reason the owner can act on, so it is what is
            // thrown — not a made-up "all providers failed".
            throw t
        }
    }
}
