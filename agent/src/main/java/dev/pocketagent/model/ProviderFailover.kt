package dev.pocketagent.model

import dev.pocketagent.agent.ModelFailure

/**
 * The bridge between the failure table the app already reports with and the one failover decides with.
 *
 * Two classifications of the same exceptions would drift — the reason `ModelFailure` exists at all is that a 401
 * must say "your key" rather than "the phone would not carry out the step". So this does not classify: it reads
 * [ModelFailure] and answers only the question failover needs, which is "would another provider plausibly do
 * better?".
 *
 * The split, and why each one falls where it does:
 *
 *  - **A key or a lack of credit is a configuration problem.** The same key is wrong on every provider, and the
 *    owner has to go and fix it; walking the whole list would spend their quota on eight more identical answers
 *    and hide the one sentence they need.
 *  - **A rate limit, a provider outage, or no answer at all** mean this provider is not usable *right now*, and the
 *    request produced nothing. Trying the next one cannot double a side effect and is the whole point of a list.
 *  - **A protocol violation** is not a configuration problem and not an outage — but retrying it elsewhere is cheap
 *    and can genuinely succeed (one provider's non-standard reply is not another's), so it counts as retryable.
 *  - **A refusal to reply at all** is the same battery of providers answering the same way; it is reported.
 */
object ProviderFailover {

    /** The failover verdict for one provider failure, or null when this is not a model failure at all. */
    fun decideFor(failure: ModelFailure?): FailoverDecision? = when (failure) {
        null -> null
        ModelFailure.KEY, ModelFailure.CREDIT -> FailoverDecision.REPORT
        ModelFailure.RATE, ModelFailure.SERVER, ModelFailure.UNREACHABLE, ModelFailure.REPLY ->
            FailoverDecision.NEXT_PROVIDER
    }

    /** The [FailureKind] failover records for a provider failure, so a switch log names the same thing the card does. */
    fun kindFor(failure: ModelFailure): FailureKind = when (failure) {
        ModelFailure.KEY -> FailureKind.AUTH
        ModelFailure.CREDIT -> FailureKind.BAD_REQUEST
        ModelFailure.RATE -> FailureKind.RATE_LIMITED
        ModelFailure.SERVER -> FailureKind.SERVER_ERROR
        ModelFailure.UNREACHABLE -> FailureKind.UNREACHABLE
        ModelFailure.REPLY -> FailureKind.BAD_REQUEST
    }

    /**
     * What to do with one failure, with the thrown exception rather than its classification.
     *
     * Returns null for a throwable that is not a model failure (an engine refusal, a cancellation): those must keep
     * their own reporting and must never be turned into "try another provider".
     */
    fun decideForFailure(t: Throwable): FailoverDecision? = decideFor(ModelFailure.of(t))
}
