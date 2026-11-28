/*
 * The classification is this app's — `dev.pocketagent.model.Failover` and its `ModelFailure` table — and the error
 * shapes are wangzan101/Mika's (`core/model/ModelError.kt`, Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763). Mika ships its own `core/agent/Failover.kt`; it is deliberately not used
 * for the decision, because it switches on a wrong key and this app reports one. See NOTICE.
 */
package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.ModelError
import dev.pocketagent.model.FailoverDecision
import dev.pocketagent.model.FailureKind

/**
 * The same retryable-or-not split, for the errors Mika's own model layer throws.
 *
 * A model built through [MikaChatModel] wraps every transport failure in a [ModelError], so the planner's
 * `ProviderFailover.decideForFailure` — which reads [dev.pocketagent.llm.LlmError] — correctly answers `null` for
 * them. Without a bridge, failover on this path would therefore never fire, and "Mika 引擎写同一份角色和备用模型
 * 配置" would be a configuration nobody reads.
 *
 * Mika's own `core/agent/Failover` is a second table with a different opinion (it switches on `Auth`, because its
 * chains are subscription models where a per-model key can be invalid while another is fine). This app's rule is
 * **one** rule — a wrong key is the same wherever it is sent — so [decide] defers to it, and the mapping below says
 * only what each Mika error *is* in this app's terms. The tests pin both the mapping and the "no key is not an
 * outage" split.
 */
object MikaFailover {

    /** Whether another model in the chain is worth trying, or the owner must be told. */
    fun decide(error: Throwable): FailoverDecision? = when (error) {
        // A model that is gone, refused this app's tools, or cannot use this account's plan is a configuration
        // question: another model in the chain *would* differ, but the owner still has to see it, so it is reported
        // rather than walked past. (The chain is the owner's own list of models for one role; silently substituting
        // a different model than the one they chose for the role is not failover.)
        is ModelError.TaskBudgetExceeded -> FailoverDecision.REPORT
        is ModelError.QuotaExceeded,
        is ModelError.Auth,
        is ModelError.IllegalHeader,
        is ModelError.ModelNotFound,
        is ModelError.ModelNotAvailable,
        is ModelError.ToolsUnsupported,
        is ModelError.SignInExpired,
        is ModelError.AccountPlanNotAllowed,
        is ModelError.ChatGptLimitReached,
        is ModelError.ChatGptNotEligible,
        is ModelError.ContextTooLong,
        is ModelError.ContentRefused,
        is ModelError.ReasoningEffortRejected,
        -> FailoverDecision.REPORT

        // Nothing usable was produced: another model in the chain may answer.
        is ModelError.RateLimited,
        is ModelError.Network,
        is ModelError.StreamCut,
        is ModelError.Server,
        is ModelError.Proxy,
        -> FailoverDecision.NEXT_PROVIDER

        /** A provider's daily budget only blocks *that* provider; the chain's cross-provider case is the switch. */
        is ModelError.DailyBudgetExceeded -> FailoverDecision.NEXT_PROVIDER

        /** The whole chain already failed: the first error's own decision is what applies, and [ModelError.ChainFailed] holds it. */
        is ModelError.ChainFailed -> decide(error.primary)

        /** Anything else Mika's layer invents: treat it as "answered, but not usefully", which is retryable. */
        is ModelError -> FailoverDecision.NEXT_PROVIDER
        else -> null
    }

    /** The reason word a switch log records; null when the error is not a model failure at all. */
    fun kind(error: Throwable): FailureKind? = when (error) {
        is ModelError.Auth, is ModelError.SignInExpired, is ModelError.IllegalHeader -> FailureKind.AUTH
        is ModelError.QuotaExceeded, is ModelError.ChatGptLimitReached -> FailureKind.BAD_REQUEST
        is ModelError.RateLimited -> FailureKind.RATE_LIMITED
        is ModelError.Server -> FailureKind.SERVER_ERROR
        is ModelError.Network, is ModelError.Proxy, is ModelError.StreamCut -> FailureKind.UNREACHABLE
        is ModelError.ChainFailed -> kind(error.primary)
        is ModelError -> FailureKind.BAD_REQUEST
        else -> null
    }
}
