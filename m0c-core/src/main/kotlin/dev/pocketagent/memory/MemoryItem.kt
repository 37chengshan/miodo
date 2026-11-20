/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — the shape of one memory.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/memory/MemoryItem.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Also informed by HKUDS/PhoneGo (MIT, c46fc0b) phoneagent/core/memory.py: every item keeps the sentence it
 * came from, and the item carries how often it has been used.
 *
 * Changes, each deliberate (see NOTICE):
 *   - no `pending` status. Mika's `procedure` is pending because a *model* inferred it; here the owner said it, so
 *     a preference is active when it is stored. A `pending` field that can only ever hold one value is a field
 *     nobody maintains;
 *   - no `inferred` source. Only explicit "记住…" stores anything, so the source is always the owner's sentence;
 *   - no `replaces` field: an update is an update in place, and the item keeps its id (which is what the memory
 *     page's "replaced the old text" line would need — not part of W4a's UI);
 *   - [appPackage] is ours: W4a stores which app a fact is about, so the memory page can group by app and the
 *     scorer can prefer a matching one. Mika groups by nothing.
 */
package dev.pocketagent.memory

/**
 * What a memory is about.
 *
 * [Fact] is something true about the owner or their world ("我妈电话是…"); [Preference] is how they want things
 * done ("以后点外卖默认不要辣"). The distinction is only for display and for the injection header — both are
 * injected, and neither is trusted over what the owner says now (see [MemoryContext]).
 */
enum class MemoryKind { Fact, Preference }

/**
 * Where a memory came from.
 *
 * Only one type exists today, and that is the point of W4a: the app never learns anything the owner did not
 * explicitly ask it to remember. [quote] is the sentence that stored it, which is how a wrong memory is
 * diagnosed later.
 */
data class MemorySource(
    val quote: String,
    /** The conversation it was said in. "main" in this app (one conversation), kept for a future split. */
    val conversationId: String,
    val atMs: Long,
)

/**
 * One memory.
 *
 * [keywords] are derived from [content] when it is stored and stored alongside it: recomputing them on every read
 * would make a plan's prompt depend on the tokeniser's current version rather than on what was saved.
 */
data class MemoryItem(
    val id: String,
    val kind: MemoryKind,
    val content: String,
    val keywords: List<String>,
    val source: MemorySource,
    /**
     * The app this is about, as a package name, or null when it is about the owner rather than an app.
     *
     * Stored rather than inferred at read time: "外卖" matching a delivery app is a guess this app should not make
     * silently, and the memory page groups by this field.
     */
    val appPackage: String? = null,
    val pinned: Boolean = false,
    /** Shown in the memory page as "pinned"/"added on …"; not part of retrieval. */
    val createdAt: Long = source.atMs,
    val updatedAt: Long = source.atMs,
) {
    /** The line the model reads, in the block's own format (the section header says what kind it is). */
    fun line(): String = content
}
