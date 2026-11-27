package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.ContextKind
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import dev.pocketagent.memory.MemoryBlock
import dev.pocketagent.memory.MemoryContext
import dev.pocketagent.memory.MemoryItem

/**
 * F6b / MEM01: where a memory enters the Mika loop, and the rule that a forgotten one cannot come back.
 *
 * ## Why this file rather than a second injection path
 *
 * `EngineSession` already has one: `PlanContext.memory`, rendered by `MemoryContext` and read by the planner's prompt.
 * The screen loop F5 wires does **not** read that prompt — it is a different message list, built by `ContextBuilder`.
 * Giving it its own memory lookup would be exactly the "two facts that can disagree" the plan's §4 forbids, so memory
 * goes in as [ContextKind.Memory], the kind upstream declares pinned and never clips. One source
 * ([MemoryContext]), one layer, one place a screen turn reads it from.
 *
 * ## The property that matters
 *
 * "Forgotten means not recalled" cannot be a promise about the *next* build if anything caches a rendered string: the
 * owner says 忘掉我妈电话, the turn runs against a block rendered ten seconds ago, and the number is still in the
 * prompt. So [block] takes a **reader** (a function returning the live list), never a list, and every call re-renders;
 * [fresh] is the assertion a caller makes about a block it already holds — every id it used must still be in the
 * store, and a block that fails it is dropped rather than sent.
 *
 * ## The goal, not the last sentence
 *
 * [goalText] folds the *resolved* goal (F3's [MikaGoalPinning.Goal]) into the query, for the reason the JD01 device run
 * documented: the owner's last sentence is often a bare noun (`m6mini`), and a memory search over it finds nothing
 * while a search over "search m6mini's price in JD" finds the note about where prices are shown. Memory is material
 * about *this task*, so the task is what it is matched against.
 */
object MikaMemoryPinning {

    /**
     * The block for a task, read live from [read].
     *
     * [read] is a function on purpose (see the header): a caller that passes a captured list is the bug this signature
     * exists to prevent. It is called exactly once per build, so a store command between two builds is visible to the
     * second and not to the first — which is what "the next turn sees it" means.
     *
     * [appPackage] prefers memories about the app the task is driving; null is "the planner did not name one", which
     * is normal before a screen exists.
     */
    fun block(read: () -> List<MemoryItem>, goal: String?, appPackage: String? = null): MemoryBlock =
        MemoryContext.build(read(), goal, appPackage)

    /**
     * Whether a block is still true of [live].
     *
     * Every id the render used must still be in the store. A block with text but no ids is refused too: it cannot be
     * checked, and the only way to produce one is to hand-build around [block], which is the case this guards.
     */
    fun fresh(block: MemoryBlock, live: List<MemoryItem>): Boolean {
        if (block.text == null) return true
        if (block.usedIds.isEmpty()) return false
        val present = live.mapTo(HashSet()) { it.id }
        return block.usedIds.all { it in present }
    }

    /**
     * The text a memory is matched against: the resolved goal, then the owner's own words.
     *
     * Both, in this order, because they answer different questions — the goal says what the task is, the owner's
     * sentence says how they said it, and `MemoryContext`'s scorer is a term overlap over exactly this text.
     */
    fun goalText(goal: MikaGoalPinning.Goal): String = buildString {
        append(goal.title)
        if (goal.steps.isNotEmpty()) append(' ').append(goal.steps.joinToString(" "))
        for ((q, a) in goal.answered) append(' ').append(q).append(' ').append(a)
        if (goal.owner.isNotBlank()) append(' ').append(goal.owner)
    }.trim()

    /**
     * The block as one [ContextKind.Memory] message, or null when there is nothing to say.
     *
     * Null rather than an empty envelope: a `memory` shell with no body teaches the model that the section is noise,
     * and it costs bytes on every turn of every task that has no memories.
     */
    fun message(block: MemoryBlock): Message? {
        val text: String = block.text ?: return null
        return Message(
            Role.User,
            listOf(Part.Text(ContextBuilder.envelope(ContextKind.Memory, "memory", text))),
            Author.Mika,
        )
    }

    /**
     * The words that must not appear in the next request, from the item that was removed.
     *
     * Taken from the item rather than from a search term so a test (and a device trace) looks for the exact string
     * instead of re-deriving what "the same memory" means.
     */
    fun mustNotRecur(forgotten: MemoryItem): String = forgotten.content
}

/**
 * The same content on the planner path this repository already had.
 *
 * `PlanContext.memory` is a string, not a message, so the loop's envelope cannot be used there. What both paths must
 * agree on is the **content**: this renders with the same [MemoryContext] and the same live read, so a fact in the
 * planner's prompt and the same fact in the loop's `memory` envelope are the same sentence by construction.
 */
object MikaMemoryForPlanner {

    /** The string `PlanContext.memory` carries, or null when the store has nothing relevant. */
    fun forPlanner(read: () -> List<MemoryItem>, goal: String?, appPackage: String? = null): String? =
        MikaMemoryPinning.block(read, goal, appPackage).text

    /**
     * A one-line marker a run records once it has sent a block, so a device trace answers "did the model ever see the
     * note?" without reproducing the note.
     *
     * Ids and a length only: the memory's text is the owner's private sentence, and the trace is a file this app
     * writes.
     */
    fun traceLine(block: MemoryBlock): String? {
        val text: String = block.text ?: return null
        if (block.usedIds.isEmpty()) return null
        return "memory ids=${block.usedIds.size} chars=${text.length}"
    }
}
