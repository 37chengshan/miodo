package dev.pocketagent.agent

/**
 * C5 "ask again from this message" (Mika's `ChatScreen.kt:690-770` / `ChatBranch.kt:47-52`).
 *
 * The feature is one sentence: **send this message again, as a new send, without touching the history before it.**
 * Mika's version branches the conversation first (a copy, in another file); here a conversation is one row list, so
 * there is nothing to copy — the sentence simply goes out again at the end of the same list, which is what "the
 * history is kept" means and what keeps the earlier answer readable.
 *
 * Deliberately a pure decision, because it is the whole safety of the feature: asking again re-sends words that may
 * reach a person. A wrong yes is a duplicate message, so the question "may this row be asked again right now" is
 * answered in one testable place rather than inside a 60-line session method.
 *
 * What is **not** here: how the send happens. That is [AgentSession.send]'s one path, with its queue rule, its
 * approval guard and its memory/settings interception — re-sending must not grow a second way to reach a model.
 */
sealed interface RetryFromPlan {
    /**
     * Send [row]'s sentence again, with the attachments it was sent with.
     *
     * [row] is the stored row itself, not a copy of its text, so the caller cannot lose the `photos` (an image the
     * owner attached is part of the sentence they asked again) and a later feature that reads the row sees the same
     * one. [dropRows] and [clearNotices] are always the keep-everything answers; they exist so a reader of the plan
     * does not have to guess that "kept" was intended.
     */
    data class Ask(val row: Row.User, val dropRows: Nothing? = null, val clearNotices: Boolean = false) : RetryFromPlan

    /** Not now (or not this row), and the reason the owner reads. */
    data class Refused(val reason: RetryRefusal) : RetryFromPlan
}

/** Why a message could not be asked again. One per sentence the owner is shown, so the UI never invents copy. */
enum class RetryRefusal {
    /** A task is running or the run is frozen on a question. */
    Running,

    /** The row is not one of the owner's sentences (a reply, a thought, a card), or no longer in this conversation. */
    NotAnOwnerMessage,

    /** The sentence has no words to send (an attachment-only line already carries its prompt elsewhere). */
    Blank,
}

object RetryFromRules {

    /**
     * Whether the message [id] may be asked again in the conversation [state] describes.
     *
     * The order of the checks is the order of what the owner can act on: an empty row is refused for being empty even
     * while a task runs (told "a task is running" they would wait and be refused again).
     */
    fun plan(id: Long, state: AgentUiState): RetryFromPlan {
        val row = state.rows.lastOrNull { it.id == id }
        if (row !is Row.User) return RetryFromPlan.Refused(RetryRefusal.NotAnOwnerMessage)
        if (row.text.isBlank()) return RetryFromPlan.Refused(RetryRefusal.Blank)
        // `busy` is the session's own rule, not a second one: a run in flight, a wait on the owner, or a cross-app card
        // awaiting an answer all mean the field belongs to something else right now.
        if (state.busy) return RetryFromPlan.Refused(RetryRefusal.Running)
        return RetryFromPlan.Ask(row)
    }
}
