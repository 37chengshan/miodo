package dev.pocketagent.agent

/**
 * C5: the answer to "ask again from this message" — what happened, and what the owner is told.
 *
 * A sealed result rather than a boolean because the refusal is the interesting half: it carries the one reason a
 * sentence *can* be shown ("a task is running"), so the UI never invents its own copy and the two engines cannot
 * disagree about why nothing was sent.
 */
sealed interface RetryFrom {
    /** The sentence was handed to the ordinary send path. It may still queue there if the task started in between. */
    data object Asked : RetryFrom

    /** Nothing was sent; [reason] says why, in the one enum whose sentences live in `TextKey`. */
    data class Refused(val reason: RetryRefusal) : RetryFrom
}
