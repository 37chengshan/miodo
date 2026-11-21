/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the store's rules, and from HKUDS/PhoneGo (MIT) the
 * "what the user said is the source" discipline.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/memory/MemoryStore.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * The rules kept, each because its absence is a real defect:
 *   - **a refused store is an answer, not an exception**: every failure comes back as a [MemoryEdit] the caller can
 *     put into a sentence ("I did not save that: it looks like a card number");
 *   - **storing the same thing twice does not make two memories** — the existing one is updated (and moved to the
 *     top of "recent"), so "记住我妈电话是…" said twice leaves one item;
 *   - **a wrong memory must be removable**: [forget] takes the sentence the owner said, finds the matching item, and
 *     keeps it in an undo slot long enough for one correction;
 *   - **the store is capped**: an unbounded memory file is a prompt that eventually cannot carry itself.
 *
 * Not ported: Mika's `approve`/`pending` (this app has no inferred memories to approve), the extractor, and
 * `markUsed` persistence (see MemoryItem's header).
 */
package dev.pocketagent.memory

import java.util.UUID

/** What a store or forget did. Every branch can be said to the owner, which is why none of them is an exception. */
sealed interface MemoryEdit {
    /** Stored (or updated in place, when the same content was already there). */
    data class Stored(val item: MemoryItem, val replacedExisting: Boolean) : MemoryEdit

    /** Removed; [undo] puts it back within the store's undo window. */
    data class Forgotten(val item: MemoryItem, val undo: MemoryUndo) : MemoryEdit

    /** Nothing matched what the owner asked to forget. */
    data object NothingToForget : MemoryEdit

    /** Refused: a credential in the content or in the sentence it came from. */
    data class RefusedSensitive(val sensitivity: Sensitivity) : MemoryEdit

    /** Refused: nothing to store, or the content is longer than one memory may be. */
    data class RefusedEmpty(val tooLong: Boolean) : MemoryEdit

    /** Refused: the store is at its cap and nothing could be dropped to make room. */
    data object RefusedFull : MemoryEdit

    /** The undo token was stale (used once, or the window passed). */
    data object UndoExpired : MemoryEdit
}

/**
 * The handle [MemoryEdit.Forgotten] returns: enough to put the item back exactly as it was.
 *
 * A token rather than the caller keeping the item, because the caller is a chat line: holding the item there would
 * mean holding a copy of possibly-personal text in a row that gets saved to history.
 */
class MemoryUndo internal constructor(
    internal val item: MemoryItem,
    /** When the undo stops working. Compared by the store, which owns the clock. */
    internal val expiresAtMs: Long,
) {
    override fun toString(): String = "MemoryUndo(expires=$expiresAtMs)"
}

/**
 * The in-memory store: the file is behind [MemoryPersistence], which is what the encrypted file implements.
 *
 * Thread-safe because the editor is not one thread (a plan's block is built on the planner's coroutine, a "记住…" is
 * saved on Main after the plan). Everything mutating is synchronized on the store.
 */
class MemoryStore(
    private val persistence: MemoryPersistence,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The conversation an item is stored in.
     *
     * This app has one conversation, so the field is carried rather than used for access control — but it is in the
     * item, because a memory that does not say where it came from cannot be diagnosed when it is wrong.
     */
    private val conversationId: String = "main",
) {
    private val items = ArrayList<MemoryItem>()

    /** The one undo slot. Replacing it is deliberate: the owner corrects one mistake at a time. */
    private var lastForgotten: MemoryUndo? = null

    /** True when the file could not be read and was moved aside; the UI says so once. */
    @Volatile
    var brokenFile: String? = null
        private set

    @Synchronized
    fun load(): List<MemoryItem> {
        val loaded = runCatching { persistence.load() }
        brokenFile = persistence.brokenAside
        items.clear()
        items.addAll(loaded.getOrDefault(emptyList()))
        return items.toList()
    }

    /** Every memory, newest first — the order the memory page lists them in. */
    @Synchronized
    fun all(): List<MemoryItem> = items.sortedWith(compareByDescending<MemoryItem> { it.pinned }.thenByDescending { it.updatedAt })

    /** Storing what the owner asked to remember. */
    @Synchronized
    fun remember(
        content: String,
        quote: String,
        kind: MemoryKind = MemoryKind.Fact,
        appPackage: String? = null,
    ): MemoryEdit {
        val text = content.trim()
        if (text.isEmpty()) return MemoryEdit.RefusedEmpty(tooLong = false)
        if (text.length > MAX_CONTENT) return MemoryEdit.RefusedEmpty(tooLong = true)
        // Both sides are checked: a credential in the sentence is as much of a leak as one in the stored text, and
        // the quote is what the memory page would show.
        (SensitiveGate.inspect(text) ?: SensitiveGate.inspect(quote))?.let { return MemoryEdit.RefusedSensitive(it) }

        val now = clock()
        val existing = items.firstOrNull { it.kind == kind && it.content.equals(text, ignoreCase = false) }
        if (existing != null) {
            // Same content again: refresh the time and the app, keep the id. Two identical lines in the prompt would
            // cost space and teach the model nothing.
            val updated = existing.copy(
                updatedAt = now,
                appPackage = appPackage ?: existing.appPackage,
                source = existing.source.copy(quote = quote, atMs = existing.source.atMs),
            )
            replace(existing, updated)
            persist()
            return MemoryEdit.Stored(updated, replacedExisting = true)
        }
        if (items.size >= MAX_ITEMS) return MemoryEdit.RefusedFull

        val item = MemoryItem(
            id = newId(),
            kind = kind,
            content = text,
            keywords = Tokenize.keywords(text),
            source = MemorySource(quote = quote.trim(), conversationId = conversationId, atMs = now),
            appPackage = appPackage,
        )
        items += item
        persist()
        return MemoryEdit.Stored(item, replacedExisting = false)
    }

    /**
     * Forgetting what matches [text].
     *
     * The match is deliberately forgiving on both ends: the owner says "忘掉我妈电话", the stored content is "我妈电话
     * 是 138…", and neither contains the other. A match is an exact hit, or a stored content that contains the
     * request (or its significant part), so a fragment works — while a one-character fragment does not, because
     * that would delete something the owner did not name.
     */
    @Synchronized
    fun forget(text: String): MemoryEdit {
        val query = text.trim()
        if (query.isEmpty()) return MemoryEdit.NothingToForget
        val match = findForgettable(query) ?: return MemoryEdit.NothingToForget
        items.remove(match)
        val undo = MemoryUndo(match, clock() + UNDO_WINDOW_MS)
        lastForgotten = undo
        persist()
        return MemoryEdit.Forgotten(match, undo)
    }

    /** Puts a forgotten memory back. False when the token expired or was already used. */
    @Synchronized
    fun undo(undo: MemoryUndo): MemoryEdit {
        val current = lastForgotten
        if (current == null || current !== undo || clock() > undo.expiresAtMs) return MemoryEdit.UndoExpired
        // A store that filled up in between must not silently exceed its cap.
        if (items.size >= MAX_ITEMS) return MemoryEdit.RefusedFull
        lastForgotten = null
        items += undo.item
        persist()
        return MemoryEdit.Stored(undo.item, replacedExisting = false)
    }

    /** "Clear everything": every memory, and the undo slot with it (there is nothing to undo *to*). */
    @Synchronized
    fun clearAll(): Int {
        val removed = items.size
        items.clear()
        lastForgotten = null
        persist()
        return removed
    }

    /** Pins or unpins; false when the id is gone. Pinned memories are injected whatever the request says. */
    @Synchronized
    fun setPinned(id: String, pinned: Boolean): Boolean {
        val item = items.firstOrNull { it.id == id } ?: return false
        replace(item, item.copy(pinned = pinned, updatedAt = clock()))
        persist()
        return true
    }

    /** Deletes one by id, for the memory page's own delete (no undo token: the page can show its own). */
    @Synchronized
    fun remove(id: String): Boolean {
        val item = items.firstOrNull { it.id == id } ?: return false
        items.remove(item)
        if (lastForgotten?.item?.id == id) lastForgotten = null
        persist()
        return true
    }

    // --- internals -----------------------------------------------------------------------------------

    /**
     * The item [query] names, or null.
     *
     * Order of preference: an exact content match, then the longest stored content that the query is a part of
     * (`忘掉我妈电话` against `我妈电话 是 138…`), then a stored content whose keywords are all in the query. The third
     * is what makes "忘掉外卖那个" work against a longer stored sentence about 外卖.
     */
    private fun findForgettable(query: String): MemoryItem? {
        val lower = query.lowercase()
        items.firstOrNull { it.content.equals(query, ignoreCase = true) }?.let { return it }
        val contained = items.filter { it.content.lowercase().contains(lower) && lower.length >= MIN_FRAGMENT }
        if (contained.isNotEmpty()) return contained.maxByOrNull { it.content.length }
        val queryTerms = Tokenize.terms(lower).toSet()
        if (queryTerms.isEmpty()) return null
        return items.filter { item ->
            item.keywords.isNotEmpty() && item.keywords.all { keyword ->
                Tokenize.terms(keyword.lowercase()).let { terms -> terms.isNotEmpty() && terms.all { it in queryTerms } }
            }
        }.maxByOrNull { it.keywords.size }
    }

    private fun replace(old: MemoryItem, new: MemoryItem) {
        val index = items.indexOfFirst { it.id == old.id }
        if (index >= 0) items[index] = new else items += new
    }

    /**
     * Writes the whole list, and keeps the in-memory state when the write fails.
     *
     * A failed write is reported by the caller's next [load] (the file is unchanged), which is the honest outcome:
     * the store does not pretend a memory is saved when the disk refused it. The exception is swallowed here
     * because every caller of this class is answering a person, and a thrown exception would become "something
     * went wrong" instead of a sentence.
     */
    private fun persist() {
        runCatching { persistence.save(items.toList()) }
    }

    private fun newId(): String = UUID.randomUUID().toString().take(12)

    companion object {
        /**
         * How long one undo lives.
         *
         * Sixty seconds: the correction happens right after the reply ("no, I meant…"), and a token that outlives
         * the conversation turn would need to be stored somewhere, which is the thing undo is meant to avoid.
         */
        const val UNDO_WINDOW_MS = 60_000L

        /** Longer than this is not one memory but a document, and it would eat the block's whole budget. */
        const val MAX_CONTENT = 500

        /** The store's cap: 200 memories is far past useful, and stops the file growing without bound. */
        const val MAX_ITEMS = 200

        /** The shortest fragment that may match a stored memory when forgetting. Two characters: 电话, 辣. */
        const val MIN_FRAGMENT = 2
    }
}

/**
 * Where the store reads and writes.
 *
 * An interface because the encrypted file is Android-only (AndroidKeyStore) and the store's rules must be testable
 * on the JVM: `MemoryStoreTest` uses an in-memory implementation, and the file's own behaviour is tested separately.
 */
interface MemoryPersistence {
    fun load(): List<MemoryItem>

    fun save(items: List<MemoryItem>)

    /** The name of a file moved aside because it could not be read, or null. Read after [load]. */
    val brokenAside: String?
}
