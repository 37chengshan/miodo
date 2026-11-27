/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/knowledge/Knowledge.kt, KnowledgeStore.kt,
 *             SiteMatch.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.knowledge
 *  - the loader reads `assets/knowledge/` directly instead of a build-time `knowledge/index.json`. Mika indexes
 *    at build time because resources in a JAR cannot be listed at runtime; assets can, so the generator, the
 *    index format and GuideCatalog's 327 lines are not needed here at all
 *  - user notes, learned notes and site commands are dropped: this app has no equivalent of Mika's self-learning
 *    or its site scripts, and carrying them would be code with no caller
 */
package dev.pocketagent.agent.knowledge

/**
 * One app's knowledge: its `APP.md` and the reference files beside it.
 *
 * [body] is the text after the header — that is what goes into a prompt. [references] is names only: a reference
 * is a whole page about one activity ("post to Moments"), and sending all of them for every task would cost more
 * context than the task itself.
 */
data class KnowledgeEntry(
    val name: String,
    val display: String,
    /** Empty for a web site: only an app runs on the phone. */
    val packages: List<String>,
    /** Empty for an app: only a site has a host. */
    val domains: List<String> = emptyList(),
    val aliases: List<String>,
    val description: String,
    val body: String?,
    val references: List<String> = emptyList(),
    /**
     * F6b/SKILL01: where this came from, which version it is, and whether it is on.
     *
     * Carried on the entry rather than in a side table so a prompt, a report and a test all read the same value. A
     * disabled entry never reaches this type at all (the loader drops it), which is what makes "off on the next run"
     * true without any caller having to check.
     */
    val meta: KnowledgeMeta = KnowledgeMeta(),
)

/** Where entries come from. An interface so a test supplies three files instead of the real asset tree. */
interface KnowledgeSource {
    /** Directory names under `knowledge/apps`, or empty when nothing is bundled. */
    fun appIds(): List<String>

    /** `apps/<id>/APP.md`, or null when it is missing. */
    fun readAppMd(id: String): String?

    /** The reference files beside an APP.md, as bare names like `send-moments`. */
    fun referenceNames(id: String): List<String>

    /** Directory names under `knowledge/sites`, or empty when none are bundled. */
    fun siteIds(): List<String> = emptyList()

    /** `sites/<id>/SITE.md`, or null when it is missing. */
    fun readSiteMd(id: String): String? = null
}

/**
 * The bundled app knowledge, matched by package name and by the names a person actually says.
 *
 * Matching is deterministic string work: no model call decides whether a task is about WeChat. That matters for
 * more than cost — a mis-match would put another app's instructions in front of the model while it is looking at
 * a screen they do not describe, which is worse than sending none.
 *
 * Ported from Mika's `KnowledgeStore` (matching rules, [byPackage], [packageFor]) with the parts this app has no
 * use for removed. See the file header.
 */
class KnowledgeStore(private val entries: List<KnowledgeEntry>) {

    /** The entry for a package, or null when this app is not one we have knowledge for. */
    fun byPackage(pkg: String): KnowledgeEntry? {
        val wanted = pkg.trim()
        if (wanted.isEmpty()) return null
        return entries.firstOrNull { wanted in it.packages }
    }

    /**
     * Package for a name the owner typed or the model produced: `小红书` → `com.xingin.xhs`.
     *
     * Exact match on name, display or alias, case-insensitive. Deliberately not a fuzzy match: a near-miss would
     * resolve to a different app entirely (an instant messenger naming a work one, say) and the loop would then
     * drive the wrong app.
     */
    fun packageFor(nameOrAlias: String): String? {
        val q = nameOrAlias.trim().lowercase()
        if (q.isEmpty()) return null
        return entries.firstOrNull { e ->
            (listOf(e.name, e.display) + e.aliases).any { it.lowercase() == q }
        }?.packages?.firstOrNull()
    }

    /**
     * The site entry for a host, or null.
     *
     * Only meaningful for a task that opens a web page; the app path uses [byPackage]. Kept because the bundled
     * sites exist and a dead copy of 29 files is worse than not copying them at all.
     */
    fun byDomain(host: String): KnowledgeEntry? =
        SiteMatch.best(host, entries.filter { it.domains.isNotEmpty() }) { it.domains }.firstOrNull()

    /** Every entry, for diagnostics and for tests that want to assert the whole catalogue parsed. */
    fun all(): List<KnowledgeEntry> = entries

    /**
     * The entries that are on, with their provenance — the report a setup page or a trace can print.
     *
     * Sorted by name so two runs of the same build produce the same lines; a version that changed between them is
     * then the only difference a person sees.
     */
    fun inventory(): List<String> = entries
        .sortedBy { it.name }
        .map { "${it.name}: ${it.meta.line()}${if (it.body == null) " (no body)" else ""}" }

    companion object {
        /**
         * Loads every entry a source offers, applying the on/off switches and the version fallback.
         *
         * The name a switch is keyed on is the entry's **header `name`** when it has one, else the directory id: that
         * is the stable identity a person sees in a header, and it is what a personal entry is filed under.
         *
         * The result carries the entries that are on; a disabled one is absent rather than hidden (see
         * [KnowledgeMeta]). A problem is recorded per entry and returned alongside, never thrown.
         */
        fun load(
            source: KnowledgeSource,
            switches: KnowledgeSwitches = KnowledgeSwitches.NONE,
            bundledVersion: String = "",
        ): KnowledgeStore = loadWithProblems(source, switches, bundledVersion).first

        /**
         * The same load, plus what it had to skip or read past.
         *
         * Separate entry point rather than an out-parameter: the common caller (`EngineSession`) has nowhere to put a
         * report, and a loader whose signature forces one would have every call site passing a throwaway list.
         */
        fun loadWithProblems(
            source: KnowledgeSource,
            switches: KnowledgeSwitches = KnowledgeSwitches.NONE,
            bundledVersion: String = "",
        ): Pair<KnowledgeStore, List<KnowledgeProblem>> {
            val problems = ArrayList<KnowledgeProblem>(0)
            val entries = source.appIds().sorted().mapNotNull { id ->
                val md = source.readAppMd(id) ?: return@mapNotNull null
                val (meta, body) = FrontMatter.parse(md)
                val packages = strings(meta, "packages")
                // An entry nothing can match is dead weight: it can never be selected, so it is not an entry.
                if (packages.isEmpty()) {
                    problems += KnowledgeProblem(id, "no packages; nothing could ever select it")
                    return@mapNotNull null
                }
                val name = (meta["name"] as? String)?.takeIf { it.isNotBlank() } ?: id
                KnowledgeMetaRules.unknownKeys(meta).takeIf { it.isNotEmpty() }?.let {
                    problems += KnowledgeProblem(name, "unknown header keys: ${it.joinToString(", ")}")
                }
                val provenance = KnowledgeMetaRules.of(name, meta, switches, bundledVersion)
                // Off means absent: see KnowledgeMeta's header. The identity is the header name, so a switch set
                // against a personal entry keeps working when the bundled file is renamed.
                if (!provenance.enabled) return@mapNotNull null
                KnowledgeEntry(
                    name = name,
                    display = (meta["display"] as? String)?.takeIf { it.isNotBlank() } ?: id,
                    packages = packages,
                    aliases = strings(meta, "aliases"),
                    description = (meta["description"] as? String).orEmpty(),
                    body = body.takeIf { it.isNotBlank() },
                    references = source.referenceNames(id).sorted(),
                    meta = provenance,
                )
            }
            // Sites are keyed by host rather than package; an entry with neither could never be selected.
            val sites = source.siteIds().sorted().mapNotNull { id ->
                val md = source.readSiteMd(id) ?: return@mapNotNull null
                val (meta, body) = FrontMatter.parse(md)
                val domains = strings(meta, "domains")
                if (domains.isEmpty()) {
                    problems += KnowledgeProblem(id, "no domains; nothing could ever select it")
                    return@mapNotNull null
                }
                val name = (meta["name"] as? String)?.takeIf { it.isNotBlank() } ?: id
                KnowledgeMetaRules.unknownKeys(meta).takeIf { it.isNotEmpty() }?.let {
                    problems += KnowledgeProblem(name, "unknown header keys: ${it.joinToString(", ")}")
                }
                val provenance = KnowledgeMetaRules.of(name, meta, switches, bundledVersion)
                if (!provenance.enabled) return@mapNotNull null
                KnowledgeEntry(
                    name = name,
                    display = (meta["display"] as? String)?.takeIf { it.isNotBlank() } ?: id,
                    packages = emptyList(),
                    domains = domains,
                    aliases = strings(meta, "aliases"),
                    description = (meta["description"] as? String).orEmpty(),
                    body = body.takeIf { it.isNotBlank() },
                    meta = provenance,
                )
            }
            return KnowledgeStore(entries + sites) to problems
        }

        @Suppress("UNCHECKED_CAST")
        private fun strings(meta: Map<String, Any>, key: String): List<String> = when (val v = meta[key]) {
            is List<*> -> v.filterIsInstance<String>().map { it.trim() }.filter { it.isNotEmpty() }
            is String -> listOf(v.trim()).filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }
}

/**
 * Which site a host belongs to.
 *
 * Ported from Mika's `SiteMatch.kt` (see the file header): the host equals a domain or is a subdomain of it, and
 * when several entries match, the longest domain wins — `shop.example.com` is more specific than `example.com`.
 * Both the knowledge lookup and any future per-site work must agree on one match, which is why it lives here.
 */
object SiteMatch {
    /** How specifically [host] matches [domains], or null when it does not. */
    fun score(host: String, domains: List<String>): Int? {
        val h = host.lowercase().removePrefix("www.")
        return domains.map { it.lowercase() }.filter { h == it || h.endsWith(".$it") }.maxOfOrNull { it.length }
    }

    /** The most specific matches in [items], or empty. Ties keep their original order. */
    fun <T> best(host: String, items: List<T>, domains: (T) -> List<String>): List<T> {
        val scored = items.mapNotNull { i -> score(host, domains(i))?.let { i to it } }
        val top = scored.maxOfOrNull { it.second } ?: return emptyList()
        return scored.filter { it.second == top }.map { it.first }
    }
}

/** A [KnowledgeSource] that can also return a reference page's text. */
interface ReferenceSource : KnowledgeSource {
    fun readReference(id: String, name: String): String?
}
