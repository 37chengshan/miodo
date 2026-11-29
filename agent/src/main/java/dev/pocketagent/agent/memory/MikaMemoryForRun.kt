package dev.pocketagent.agent.memory

import com.wangzan101.mika.core.model.Message
import dev.pocketagent.agent.mika.MikaMemoryForPlanner
import dev.pocketagent.agent.mika.MikaMemoryPinning
import dev.pocketagent.memory.MemoryBlock
import dev.pocketagent.memory.MemoryItem

/**
 * D3: the one seam a Mika run's memory comes through.
 *
 * The loop's memory is [com.wangzan101.mika.core.agent.ContextKind.Memory] — the kind upstream declares pinned and
 * never clips — and [MikaMemoryPinning] already knows how to render it. What was missing was the host: no run built
 * the block, so a memory the owner saved never reached the screen loop. This type is what a run holds and what the
 * `MikaRun.Options` carries (one field, one call site — see the D3 report for the exact wiring):
 *
 *  - [build] takes a **reader**, never a list, so every call re-renders from the live store: the owner saying
 *    "forget that" is visible to the next build, not to a string captured ten seconds ago. It is called once at the
 *    run's start; the next run is the next boundary (the plan's "the next turn sees it").
 *  - [stillFresh] is the guard for a block already held: every id it used must still be in the store, or the block is
 *    dropped rather than sent. A caller that froze a block at planning time and runs later must not send a forgotten
 *    fact.
 *  - [traceLine] keeps the device trace honest without reproducing the owner's sentence: ids and length only.
 *
 * The planner's path (`PlanContext.memory`) and this block render from the same [dev.pocketagent.memory.MemoryContext],
 * so the same fact is the same sentence in both prompts by construction.
 */
data class RunMemory(
    val block: MemoryBlock,
    val message: Message?,
) {
    /** True when there is nothing to send: a `memory` shell with no body teaches the model the section is noise. */
    val isEmpty: Boolean get() = message == null
}

object MikaMemoryForRun {
    /**
     * The block and its envelope for one run, from the live store and the resolved goal.
     *
     * [goalText] is [MikaMemoryPinning.goalText]'s resolved goal (title + steps + answers + the owner's words), not
     * the owner's last sentence alone: the device run showed a bare noun finding no memory while the sentence about
     * the task did.
     */
    fun build(read: () -> List<MemoryItem>, goalText: String?, appPackage: String? = null): RunMemory {
        val block = MikaMemoryPinning.block(read, goalText, appPackage)
        return RunMemory(block, MikaMemoryPinning.message(block))
    }

    /** Whether a held block may still be sent against the store as it is now. */
    fun stillFresh(memory: RunMemory, read: () -> List<MemoryItem>): Boolean =
        memory.block.isEmpty || MikaMemoryPinning.fresh(memory.block, read())

    /** `memory ids=N chars=M`, or null when nothing was sent. Never the memory's text. */
    fun traceLine(memory: RunMemory): String? = MikaMemoryForPlanner.traceLine(memory.block)
}
