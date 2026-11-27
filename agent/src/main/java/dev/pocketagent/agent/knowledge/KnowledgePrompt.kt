package dev.pocketagent.agent.knowledge

/**
 * The knowledge segment that goes into a model prompt, and nothing else.
 *
 * Two properties decide the shape of this file:
 *
 *  1. **A stable prefix.** Providers cache on an unchanged lead-in, so the segment must be identical for the same
 *     app across turns — no timestamps, no turn numbers, no "current step", no ordering that depends on a map.
 *     A single byte that changes per turn invalidates the cache for everything after it, which is the whole
 *     system prompt.
 *  2. **Bounded size.** `APP.md` is a page, not a book; references are listed by name only. Sending every
 *     reference for every task would cost more context than the task, and most of it would be about activities
 *     the owner did not ask for.
 *
 * Where it goes is the caller's decision (see `ModelPrompts`), but it must be in the same place every time:
 * appended after the fixed instructions, before the screen or the request.
 */
object KnowledgePrompt {

    /** Marks the segment so a test, and a human reading a trace, can see where knowledge starts. */
    const val HEADER = "## What this app is (from a bundled guide)"

    /**
     * The segment for [entry], or null when there is nothing worth sending.
     *
     * Null rather than an empty section: a "what this app is" header followed by nothing teaches the model that
     * the section is noise.
     */
    fun forEntry(entry: KnowledgeEntry?, language: String, maxBodyChars: Int = DEFAULT_MAX_BODY): String? {
        val knowledge = entry?.body?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val chinese = language.startsWith("zh")
        val body = if (knowledge.length <= maxBodyChars) {
            knowledge
        } else {
            // Cut on a paragraph boundary where possible: half a sentence reads as a fact that stops mid-thought.
            knowledge.take(maxBodyChars).substringBeforeLast('\n').ifEmpty { knowledge.take(maxBodyChars) }
        }
        return buildString {
            appendLine(HEADER)
            // F6b/SKILL01: the provenance travels with the segment, so a model (and a trace reader) can tell a shipped
            // guide from an owner's note, and which version it is. One line, stable, so the prefix stays cacheable.
            appendLine(if (chinese) "来源：${entry.meta.line()}" else "Source: ${entry.meta.line()}")
            if (entry.description.isNotBlank()) appendLine(entry.description)
            appendLine()
            appendLine(body.trim())
            if (entry.references.isNotEmpty()) {
                appendLine()
                appendLine(
                    if (chinese) {
                        "还有这些分主题的说明（需要时再查）：" + entry.references.joinToString("、")
                    } else {
                        "More detailed guides are available for: " + entry.references.joinToString(", ")
                    },
                )
            }
            append(
                if (chinese) {
                    "以上是这份 App 的一般说明。屏幕上的实际情况优先；两者不一致时，以屏幕为准。"
                } else {
                    "That is the general guide for this app. The screen takes precedence: when the two disagree, " +
                        "follow the screen."
                },
            )
        }.trimEnd()
    }

    /**
     * The segment for whichever app this task is about, by package first and by the name the owner used second.
     *
     * Package first because it is exact: the name may be an alias, a translation or a guess, while a package the
     * plan already resolved is the app that will actually be opened.
     */
    fun forTask(
        store: KnowledgeStore,
        pkg: String?,
        nameOrAlias: String?,
        language: String,
    ): String? {
        val byPkg = pkg?.takeIf { it.isNotBlank() }?.let(store::byPackage)
        val entry = byPkg ?: nameOrAlias?.takeIf { it.isNotBlank() }?.let { store.byPackage(store.packageFor(it).orEmpty()) }
        return forEntry(entry, language)
    }

    /**
     * The package whose guide best matches what the owner typed, or null when nothing matches.
     *
     * This is the planning-time lookup: there is no package yet, only the owner's sentence, and the model has
     * not run. It is deliberately a plain name/alias scan (see [KnowledgeStore.packageFor]) — the rich matching
     * Mika does over whole sentences exists to pick between many entries, which is not the problem here.
     */
    fun matchPackage(store: KnowledgeStore, text: String): String? {
        val lowered = text.lowercase()
        return store.all()
            .filter { entry -> (listOf(entry.display, entry.name) + entry.aliases).any { term ->
                val t = term.trim().lowercase()
                t.length >= 2 && lowered.contains(t)
            } }
            // Longest matching name wins: "美团外卖" must beat "美团".
            .maxByOrNull { entry -> (listOf(entry.display, entry.name) + entry.aliases).maxOf { it.length } }
            ?.packages?.firstOrNull()
    }

    /**
     * A body cut at [DEFAULT_MAX_BODY] characters by default.
     *
     * The longest bundled APP.md is well under this; the limit exists so a future long file cannot quietly turn
     * every request into a large one.
     */
    const val DEFAULT_MAX_BODY = 4_000
}
