package dev.pocketagent.agent

import dev.pocketagent.llm.LlmError

/**
 * When the model itself is what failed, *why* — in terms the owner can act on.
 *
 * The bug this exists for: a 401 from the provider was reported as "the phone would not carry out the
 * step". That sentence is about the phone, and the owner has nothing to do with the phone; their key
 * is wrong. Every reason here names the thing they can change, and the ones with a settings page carry
 * a [suggestion] so the task card can offer one tap to it.
 *
 * **One table.** Both places that can lose to the provider use [of]: planning (`AgentLogic.
 * plannerFailureKind`, which is what a failed plan shows) and the display loop (which used to let the
 * exception escape and be reported as an execution failure). A second copy of this `when` is how the
 * two would start disagreeing about what a 402 means.
 */
enum class ModelFailure {
    /** 401/403: the provider rejected the key. The owner's fix is on the model page. */
    KEY,

    /** 402: the key is fine and the account is out of money. */
    CREDIT,

    /** 429: too many requests in a window. Waiting is the whole fix. */
    RATE,

    /** 5xx: the provider's own trouble. Nothing on this phone changes it. */
    SERVER,

    /** No answer at all: DNS/connect/TLS/timeouts, or the stream died before it finished. */
    UNREACHABLE,

    /** The provider answered, but not with anything this app could use (protocol violation, empty). */
    REPLY;

    /** Where the owner goes to fix it, when there is a page of ours for it. */
    val suggestion: ModelSuggestion? get() = when (this) {
        KEY, CREDIT -> ModelSuggestion.ModelAndKey
        else -> null
    }

    /** The handback this failure becomes, so the loop and the card speak one vocabulary. */
    val handback: dev.pocketagent.agent.display.LoopHandback get() = when (this) {
        KEY -> dev.pocketagent.agent.display.LoopHandback.MODEL_KEY
        CREDIT -> dev.pocketagent.agent.display.LoopHandback.MODEL_CREDIT
        RATE -> dev.pocketagent.agent.display.LoopHandback.MODEL_RATE
        SERVER -> dev.pocketagent.agent.display.LoopHandback.MODEL_SERVER
        UNREACHABLE -> dev.pocketagent.agent.display.LoopHandback.MODEL_UNREACHABLE
        REPLY -> dev.pocketagent.agent.display.LoopHandback.MODEL_REPLY
    }

    companion object {

        /**
         * The classification, or null when [t] is not a model failure at all.
         *
         * Null matters: a gesture the engine refused and a model that rejected our key are different
         * failures, and the phone-shaped sentence must stay available for the first.
         */
        fun of(t: Throwable): ModelFailure? = when (t) {
            is LlmError.Http -> when {
                t.code == 401 || t.code == 403 -> KEY
                t.code == 402 -> CREDIT
                t.code == 429 -> RATE
                t.code in 500..599 -> SERVER
                else -> REPLY
            }
            is LlmError.Timeout,
            is LlmError.Tls,
            is LlmError.Truncated,
            is java.io.IOException,
            is java.net.SocketTimeoutException,
            -> UNREACHABLE
            is LlmError.Malformed, is LlmError.Empty -> REPLY
            // A cancellation is the owner's own stop, never a model failure: it is reported as stopped.
            is LlmError.Cancelled -> null
            else -> null
        }
    }
}

/** A settings page the owner can open to fix a failure. Only pages this app already has. */
enum class ModelSuggestion { ModelAndKey }
