/*
 * F6b / SKILL01: the loading contract for app knowledge and skills — where each one came from, which version it is, and
 * whether it is on.
 *
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/knowledge/KnowledgeIndex.kt (the header keys, the three
 *             trees and the "a mis-spelled key fails the build" rule), KnowledgeStore.kt (bundled + personal notes)
 *   Licence: Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * What is kept, and why each one is load-bearing for SKILL01's acceptance ("every skill or piece of app knowledge has
 * a source, a version, and an on/off, and a change is in effect on the next run"):
 *
 *  - **the header is the contract.** `name`, `display`, `packages`, `aliases`, `description` are what
 *    `KnowledgePrompt` already reads; `version`, `source` and `enabled` are added here. An unknown key is *reported*
 *    rather than silently dropped, because a mis-spelled `version` would otherwise be a guide with no version that
 *    nobody can tell apart from one written before versions existed;
 *  - **on/off is data, not a rebuild.** Mika's knowledge is compiled in; the switch here has to survive the process, so
 *    it is a small store of its own (`KnowledgeSwitches`), read on every load;
 *  - **a disabled entry is absent, not hidden.** The prompt builders take a `KnowledgeStore`; a disabled entry is not
 *    in it, so no later code path can select it by accident. That is what makes "off means off on the next run"
 *    true without touching the chat page, the planner, or the loop.
 *
 * Deliberately not here: Mika's `learnedNotes`/`trial` (this app has no self-learning), `links`, `commands` (no
 * browser), and the `assistant` keys (no assistant channel). A skill (`SKILL.md`) is only *declared* by this file —
 * its body is a procedure the loop does not execute yet, and pretending otherwise would be a loader with no runner.
 */
package dev.pocketagent.agent.knowledge

/** Where an entry came from. Closed, because the prompt's "trust" sentence is chosen per value. */
enum class KnowledgeSourceKind(val wire: String) {
    /** Shipped in `assets/knowledge`; the version is the app's own and the content is reviewed with it. */
    Bundled("bundled"),

    /** Written by the owner or imported from someone else, under the app's data directory. */
    Personal("personal"),
    ;

    companion object {
        /** Unknown spellings fall back to [Bundled]: the safe direction is "reviewed with the app". */
        fun of(wire: String?): KnowledgeSourceKind = entries.firstOrNull { it.wire == wire?.trim()?.lowercase() } ?: Bundled
    }
}

/**
 * What a header may say about an entry's provenance and state.
 *
 * [version] is free-form (`2026-11-27`, `3`, a commit prefix): this app has no registry to compare against, and a
 * format that has to be validated would refuse the owner's own note for having the wrong shaped date.
 */
data class KnowledgeMeta(
    val source: KnowledgeSourceKind = KnowledgeSourceKind.Bundled,
    /** Empty when the header said nothing; the loader then leaves it empty rather than inventing one. */
    val version: String = "",
    /** False removes the entry from the store entirely (see the file header). */
    val enabled: Boolean = true,
) {
    /** The one-line provenance the report and a trace carry. */
    fun line(): String = buildString {
        append(source.wire)
        if (version.isNotBlank()) append(' ').append(version)
        if (!enabled) append(" (off)")
    }
}

/** One problem found while loading, in the owner's terms. Never thrown: one bad file must not stop the app. */
data class KnowledgeProblem(val entry: String, val what: String)

/**
 * The on/off switches, and the versions an entry is at when its own header does not say.
 *
 * A stored switch beats the header: the header is the *shipped default*, and an owner who turned a guide off means it
 * even though the file says `enabled: true`. That precedence is the whole reason this is a separate store — otherwise
 * re-loading the assets (every process start) would undo the switch.
 *
 * [versions] is keyed by entry name and is written by whoever publishes a personal entry; a bundled entry that says
 * nothing falls back to [bundledVersion], the app's own version, which is what "reviewed with this build" means.
 */
interface KnowledgeSwitches {
    fun enabled(name: String): Boolean?
    fun version(name: String): String?

    companion object {
        /** Used where no store exists (a test, a preview): the header's own answer decides everything. */
        val NONE: KnowledgeSwitches = object : KnowledgeSwitches {
            override fun enabled(name: String): Boolean? = null
            override fun version(name: String): String? = null
        }
    }
}

/**
 * In-memory switches, for a test and for the one caller that wants to try a change before persisting it.
 *
 * Deliberately not a `SharedPreferences` wrapper: `agent` must stay testable on a plain JVM without Robolectric, and
 * the app-side store is three lines (`appui`/`EngineSession` writes them).
 */
class MemoryKnowledgeSwitches(
    initial: Map<String, Boolean> = emptyMap(),
    private val versions: Map<String, String> = emptyMap(),
) : KnowledgeSwitches {
    private val state = initial.toMutableMap()

    override fun enabled(name: String): Boolean? = state[name]
    override fun version(name: String): String? = versions[name]

    /** Flips [name] and returns what the switch now says; the next load sees it. */
    fun set(name: String, on: Boolean): Boolean {
        state[name] = on
        return on
    }

    fun snapshot(): Map<String, Boolean> = state.toMap()
}

/**
 * Applies headers, switches and bundled versions to what a source read.
 *
 * Split out of [KnowledgeStore.load] so the rules are testable without files: which entry is dropped, which keeps its
 * header version, and which reports a problem.
 */
object KnowledgeMetaRules {

    /**
     * The metadata for one entry.
     *
     * Order, and each step is a decision:
     *  1. the header's `source`/`version`/`enabled`, as written;
     *  2. a stored switch overrides `enabled` (the owner's click outlives the file);
     *  3. a stored version overrides `version` (a personal entry's version is what its writer recorded, not what the
     *     markdown happens to say);
     *  4. an entry with no version at all takes [bundledVersion] when it is bundled, and stays empty when it is
     *     personal — an owner's note that never claimed a version must not appear to have one.
     */
    fun of(
        name: String,
        meta: Map<String, Any>,
        switches: KnowledgeSwitches,
        bundledVersion: String,
    ): KnowledgeMeta {
        val header = KnowledgeMeta(
            source = KnowledgeSourceKind.of(meta["source"] as? String),
            version = (meta["version"] as? String)?.trim().orEmpty(),
            enabled = (meta["enabled"] as? String)?.trim()?.lowercase() != "false",
        )
        val enabled = switches.enabled(name) ?: header.enabled
        val version = switches.version(name)
            ?: header.version.takeIf { it.isNotBlank() }
            ?: bundledVersion.takeIf { header.source == KnowledgeSourceKind.Bundled }
            ?: ""
        return header.copy(version = version, enabled = enabled)
    }

    /**
     * Keys a header may contain, and the ones this loader knows.
     *
     * The known set is what `FrontMatter.parse` puts in the map and `KnowledgePrompt` reads, plus the three this file
     * adds. A key outside it is reported by [problems] rather than dropped in silence — Mika fails its build on that,
     * and a report is the version of it that cannot break an app in the field.
     */
    val KEYS = setOf(
        "name", "display", "packages", "aliases", "description", "domains",
        // Keys the shipped catalogue already carries that this loader does not act on: they are part of the format
        // (`open` names the launch intent, `sites`/`apps` the counterpart entry, `pace` a browsing pace, `mode` a site's
        // layout), so reporting them as typos would bury the one key that really is misspelled under thirty that are
        // fine. Mika's index knows all of these; a key outside this set is a key *nobody* reads.
        "open", "sites", "apps", "pace", "mode",
        // F6b
        "source", "version", "enabled",
    )

    /** Every key in [meta] this loader does not know, sorted so the report is stable. */
    fun unknownKeys(meta: Map<String, Any>): List<String> = meta.keys.filterNot { it in KEYS }.sorted()
}
