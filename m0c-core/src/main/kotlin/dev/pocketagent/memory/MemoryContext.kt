/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the memory block and its budgets.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/memory/MemoryContext.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Also informed by HKUDS/PhoneGo (MIT) phoneagent/core/memory.py — the four choices in its header, of which the
 * first is the one that matters here:
 *
 *   **Fixed prefix over retrieval.** Everything is injected when it fits, in a stable order, so the prompt prefix
 *   is identical between runs and a provider's context cache can hit. Retrieval is the fallback for a store that
 *   has outgrown the budget, not the default.
 *
 * Changes from Mika's version, each stated because it changes behaviour:
 *   - the budget is **characters**, not tokens: this app has no tokeniser, and a character cap is the honest bound
 *     rather than a guess dressed as a measurement. [MAX_CHARS] is generous for a memory block and small next to
 *     any context window;
 *   - there is no procedure/fact split with a separate header: W4a stores what the owner said, in two kinds that
 *     read identically to a model. Splitting them costs a heading and buys nothing until there are procedures with
 *     their own approval flow (Mika's `pending`), which this port deliberately does not have;
 *   - `Mode.Full` is not offered: with one store and one owner there is no "all of it, however long" caller;
 *   - the block is a plain string for `PlanContext.memory`, not a message list, because this app's planner sends
 *     one system prompt and one user text.
 */
package dev.pocketagent.memory

/**
 * The memories to put in one plan's prompt, and which ones they were.
 *
 * [text] is null when nothing should be injected — which is different from an empty string: an empty string would
 * still be a byte in the prompt that changes when the store happens to be empty.
 */
data class MemoryBlock(val text: String?, val usedIds: List<String>) {
    val isEmpty: Boolean get() = text == null

    companion object {
        val NONE = MemoryBlock(null, emptyList())
    }
}

/**
 * Renders the block for one task.
 *
 * The order, and why each part is where it is:
 *  1. **pinned** memories, newest first — the owner asked for these to always be there;
 *  2. memories about the task's own app (when the caller knows it), by recency;
 *  3. whatever the relevance score says, best first.
 *
 * A stable order inside each group is what makes the prefix cacheable across a conversation's turns: the same
 * request against the same store must produce the same bytes.
 */
object MemoryContext {

    /**
     * How many memories one plan may carry.
     *
     * Ten: enough that a dozen facts about the owner are all there, small enough that a store of hundreds cannot
     * crowd out the screen, the knowledge guide and the request itself.
     */
    const val MAX_ITEMS = 10

    /**
     * The block's character budget.
     *
     * 1,200 characters: about a page of text, which is what ten short memories come to. A memory longer than this
     * on its own is a memory the owner did not really mean to store as one item (the store caps content at
     * [MemoryStore.MAX_CONTENT] so this cannot happen by accident).
     */
    const val MAX_CHARS = 1_200

    /** How many runs of the renderer to try before giving up: one per dropped item, plus the empty case. */
    private const val MAX_RENDERS = MAX_ITEMS + 1

    /** The header, in one fixed wording: the model is told these may be stale and that the owner wins. */
    private const val HEADER =
        "Things the user asked you to remember (may be out of date; when they conflict with what the user " +
            "says now, follow what they say now):"

    /**
     * The block for [goal], optionally scoped to [appPackage], as of this request.
     *
     * [goal] is the owner's sentence and whatever the caller knows about the task; a null or blank goal still
     * injects pinned memories, because "always remember this" is not conditional on the request.
     *
     * Returns [MemoryBlock.NONE] when there is nothing to say, so a caller can pass the null straight into the
     * prompt without a second check.
     */
    fun build(
        items: List<MemoryItem>,
        goal: String?,
        appPackage: String? = null,
    ): MemoryBlock {
        if (items.isEmpty()) return MemoryBlock.NONE

        val pinned = items.filter { it.pinned }
            .sortedWith(compareByDescending<MemoryItem> { it.updatedAt }.thenBy { it.id })
        val pinnedIds = pinned.mapTo(HashSet()) { it.id }

        // The task's own app first: a fact about the app being driven is more likely to be the one that matters
        // than a fact about some other app, even when the words overlap equally.
        val forApp = if (appPackage == null) emptyList() else items
            .filter { it.appPackage == appPackage && it.id !in pinnedIds }
            .sortedWith(compareByDescending<MemoryItem> { it.updatedAt }.thenBy { it.id })
        val forAppIds = forApp.mapTo(HashSet()) { it.id }

        val scored = if (goal.isNullOrBlank()) {
            emptyList()
        } else {
            MemoryIndex(items.filter { it.id !in pinnedIds && it.id !in forAppIds })
                .search(goal, limit = MAX_ITEMS)
                .map { it.first }
        }

        // Priority order: dropping from the end removes the least relevant memory first.
        val keep = (pinned + forApp + scored).distinctBy { it.id }.toMutableList()
        var renders = 0
        while (keep.isNotEmpty() && renders < MAX_RENDERS) {
            renders++
            val text = render(keep)
            if (text.length <= MAX_CHARS) return MemoryBlock(text, keep.map { it.id })
            keep.removeAt(keep.lastIndex)
        }
        return MemoryBlock.NONE
    }

    /**
     * The block as the model reads it.
     *
     * One numbered line per memory, no per-item quoting of the original sentence: the quote is for the owner's
     * memory page, and repeating it here would double the block for no retrieval gain.
     */
    private fun render(items: List<MemoryItem>): String = buildString {
        append(HEADER)
        items.forEachIndexed { index, item ->
            append('\n').append(index + 1).append(". ").append(item.line())
        }
    }
}
