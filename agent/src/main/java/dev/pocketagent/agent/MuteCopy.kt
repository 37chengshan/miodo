package dev.pocketagent.agent

import dev.pocketagent.m0c.care.MuteOutcome

/**
 * What the owner is told about one attempt to silence the task's app.
 *
 * The device layer decides what happened (a [MuteOutcome]); this decides whether it needs a sentence. Two
 * outcomes are deliberately silent, for different reasons: [MuteOutcome.Muted] is what was asked for, and
 * [MuteOutcome.SkippedOwnerUsing] would be telling the owner about the app already in their own hands — they can
 * hear it for themselves.
 *
 * The four failures share one sentence. There is nothing different the owner can do about a channel that is gone,
 * a platform refusal or a read-back that disagrees, and four sentences would read as four different problems
 * needing four different fixes. Which one it was is not lost: the muter writes one `mute outcome=… exit=…`
 * line per attempt, and that is where a report or a bug file gets the detail from.
 */
object MuteCopy {

    /** The sentence for [outcome], or null when the owner needs no line. */
    fun key(outcome: MuteOutcome): TextKey? = when (outcome) {
        MuteOutcome.Muted, MuteOutcome.SkippedOwnerUsing -> null
        // One key on purpose: see the class comment. The wording is "暂时没法把「{app}」静音，它可能会出声".
        MuteOutcome.NoTransport,
        MuteOutcome.Refused,
        MuteOutcome.Unverified,
        MuteOutcome.OriginalUnknown,
        -> TextKey.MuteFailed
    }
}
