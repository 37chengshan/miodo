package dev.pocketagent.agent.queue

import dev.pocketagent.agent.RunOptions

/**
 * What a queued line becomes when it starts (c17).
 *
 * Its own function rather than an expression at the call site so the rule has a name and a test: the mode the owner
 * chose **with the line** travels with it through the queue, and a line with no choice (the old format, or a plain
 * sentence) is run with the preference at drain time, which is what it always did.
 */
object QueueDrain {
    fun runOptions(item: QueuedFollowUp): RunOptions = RunOptions(item.modeOverride)
}
