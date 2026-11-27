package dev.pocketagent.agent.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6b / SKILL01: every piece of app knowledge carries a source, a version and an on/off, and a change takes effect on
 * the next load.
 *
 * The acceptance sentence has three halves and each has a test here:
 *  - **a source and a version** — [everyEntrySaysWhereItCameFromAndWhichVersionItIs], including the "bundled with this
 *    build" fallback and the refusal to invent one for an owner's note;
 *  - **an on/off that works** — [switchingAnEntryOffRemovesItFromTheNextLoad] and
 *    [theOwnersSwitchBeatsTheFilesOwnDefault], which is what makes turning one off survive the next process start;
 *  - **the bundled knowledge keeps working** — [theBundledCatalogueStillLoadsWithProvenance] runs over the real asset
 *    tree, because a loader change that silently emptied it would look like a clean run.
 */
class KnowledgeMetaTest {

    private class FakeSource(
        private val apps: Map<String, String>,
        private val sites: Map<String, String> = emptyMap(),
    ) : ReferenceSource {
        override fun appIds() = apps.keys.toList()
        override fun readAppMd(id: String) = apps[id]
        override fun referenceNames(id: String) = emptyList<String>()
        override fun readReference(id: String, name: String): String? = null
        override fun siteIds() = sites.keys.toList()
        override fun readSiteMd(id: String) = sites[id]
    }

    /**
     * A fixture entry, built line by line rather than with `trimIndent`.
     *
     * `trimIndent` measures the common prefix across **all** lines, and [extra] carries its own newline whose second
     * line has no indentation — which zeroed the common prefix and left the closing `---` indented, so the header
     * never parsed and the entry silently vanished. Building the lines explicitly is the version that cannot do that.
     */
    private fun app(name: String, extra: String = "", packages: String = "[\"com.example.$name\"]"): String =
        (listOf("---", "name: $name", "display: $name") +
            extra.lines().filter { it.isNotBlank() } +
            listOf("packages: $packages", "---", "## 是什么", "$name 是一个 App。")).joinToString("\n")

    // --- source and version ------------------------------------------------------------------------------------

    @Test
    fun everyEntrySaysWhereItCameFromAndWhichVersionItIs() {
        val store = KnowledgeStore.load(
            FakeSource(mapOf(
                "shipped" to app("shipped", extra = "version: 2026-11-27"),
                "silent" to app("silent"),
                "mine" to app("mine", extra = "source: personal\nversion: 3"),
            )),
            bundledVersion = "0.0.1-t10",
        )
        val shipped = store.all().first { it.name == "shipped" }
        assertEquals(KnowledgeSourceKind.Bundled, shipped.meta.source)
        assertEquals("a header version is used as written", "2026-11-27", shipped.meta.version)

        val silent = store.all().first { it.name == "silent" }
        assertEquals("a bundled entry with no version takes the build's", "0.0.1-t10", silent.meta.version)

        val mine = store.all().first { it.name == "mine" }
        assertEquals(KnowledgeSourceKind.Personal, mine.meta.source)
        assertEquals("3", mine.meta.version)
    }

    /** An owner's note that never claimed a version must not appear to have one. */
    @Test
    fun aPersonalEntryWithNoVersionStaysEmpty() {
        val store = KnowledgeStore.load(
            FakeSource(mapOf("mine" to app("mine", extra = "source: personal"))),
            bundledVersion = "0.0.1-t10",
        )
        assertEquals("", store.all().first().meta.version)
    }

    /** An unknown `source` spelling is treated as shipped, never as "unknown": the safe direction is reviewed. */
    @Test
    fun anUnknownSourceFallsBackToBundled() {
        val store = KnowledgeStore.load(FakeSource(mapOf("x" to app("x", extra = "source: telepathy"))))
        assertEquals(KnowledgeSourceKind.Bundled, store.all().first().meta.source)
    }

    // --- on / off ----------------------------------------------------------------------------------------------

    @Test
    fun switchingAnEntryOffRemovesItFromTheNextLoad() {
        val source = FakeSource(mapOf("wechat" to app("wechat"), "xhs" to app("xhs")))
        val switches = MemoryKnowledgeSwitches()
        assertTrue(KnowledgeStore.load(source, switches).all().isNotEmpty())

        switches.set("wechat", false)
        val after = KnowledgeStore.load(source, switches)
        assertNull("a disabled entry is absent, not hidden", after.byPackage("com.example.wechat"))
        assertNotNull("the others are untouched", after.byPackage("com.example.xhs"))

        // "Absent" specifically: no selection path may reach it. `byPackage` hiding it while `all()` still lists it
        // would leave `matchPackage` (the planner's own lookup) able to choose the guide that was turned off.
        assertTrue("it must not be in the catalogue at all", after.all().none { it.name == "wechat" })
        assertNull(
            "and the planning-time lookup cannot resolve it either",
            KnowledgePrompt.matchPackage(after, "帮我打开微信"),
        )
        // And the prompt builder, which is the only way a guide reaches a model, cannot select it.
        assertNull(KnowledgePrompt.forTask(after, pkg = "com.example.wechat", nameOrAlias = "wechat", language = "zh"))
    }

    /** The owner's switch outlives the file: a shipped `enabled: true` does not undo a click. */
    @Test
    fun theOwnersSwitchBeatsTheFilesOwnDefault() {
        val source = FakeSource(mapOf("wechat" to app("wechat", extra = "enabled: true")))
        val off = MemoryKnowledgeSwitches(mapOf("wechat" to false))
        assertTrue(KnowledgeStore.load(source, off).all().isEmpty())

        val fileOff = FakeSource(mapOf("xhs" to app("xhs", extra = "enabled: false")))
        val on = MemoryKnowledgeSwitches(mapOf("xhs" to true))
        assertNotNull(
            "a file that shipped off can be turned on",
            KnowledgeStore.load(fileOff, on).byPackage("com.example.xhs"),
        )
        assertTrue("and it is off without the switch", KnowledgeStore.load(fileOff).all().isEmpty())
    }

    @Test
    fun aShippedEntryMayTurnItselfOff() {
        val store = KnowledgeStore.load(FakeSource(mapOf("wechat" to app("wechat", extra = "enabled: false"))))
        assertTrue("the header's own off removes it", store.all().isEmpty())
    }

    /** Turning one back on is one load away: there is no cache to invalidate by hand. */
    @Test
    fun turningItBackOnTakesEffectOnTheNextLoad() {
        val source = FakeSource(mapOf("wechat" to app("wechat")))
        val switches = MemoryKnowledgeSwitches()
        switches.set("wechat", false)
        assertNull(KnowledgeStore.load(source, switches).byPackage("com.example.wechat"))
        switches.set("wechat", true)
        assertNotNull(KnowledgeStore.load(source, switches).byPackage("com.example.wechat"))
    }

    /** A personal entry's version is whatever its writer recorded, not what the markdown happens to say. */
    @Test
    fun aStoredVersionBeatsTheHeader() {
        val source = FakeSource(mapOf("mine" to app("mine", extra = "source: personal\nversion: 1")))
        val switches = MemoryKnowledgeSwitches(versions = mapOf("mine" to "7"))
        assertEquals("7", KnowledgeStore.load(source, switches).all().first().meta.version)
    }

    // --- problems are reported, never thrown -------------------------------------------------------------------

    /** A mis-spelled key is reported rather than dropped in silence (Mika fails its build on this). */
    @Test
    fun anUnknownHeaderKeyIsReported() {
        val (store, problems) = KnowledgeStore.loadWithProblems(
            FakeSource(mapOf("wechat" to app("wechat", extra = "versoin: 3"))),
        )
        assertEquals(1, store.all().size)
        assertTrue("the typo is named: $problems", problems.any { it.what.contains("versoin") })
    }

    /** An entry nothing can select is reported as a problem and is not an entry. */
    @Test
    fun anEntryWithNoPackagesIsReported() {
        val (store, problems) = KnowledgeStore.loadWithProblems(
            FakeSource(mapOf("broken" to "---\nname: broken\n---\nbody")),
        )
        assertTrue(store.all().isEmpty())
        assertEquals("broken", problems.single().entry)
    }

    @Test
    fun aCleanCatalogueHasNoProblems() {
        val (_, problems) = KnowledgeStore.loadWithProblems(FakeSource(mapOf("wechat" to app("wechat", extra = "version: 1"))))
        assertEquals(emptyList<KnowledgeProblem>(), problems)
    }

    // --- provenance reaches the prompt -------------------------------------------------------------------------

    /** The segment says where the guide came from, in one line that does not change per turn (prefix caching). */
    @Test
    fun thePromptSegmentCarriesTheProvenance() {
        val store = KnowledgeStore.load(
            FakeSource(mapOf("wechat" to app("wechat", extra = "version: 2026-11-27"))),
            bundledVersion = "0.0.1-t10",
        )
        val segment = KnowledgePrompt.forTask(store, pkg = "com.example.wechat", nameOrAlias = null, language = "zh")!!
        assertTrue("the source line is there: $segment", segment.contains("来源：bundled 2026-11-27"))
        // Two renders of the same entry are identical: no timestamps, no counter.
        assertEquals(segment, KnowledgePrompt.forTask(store, pkg = "com.example.wechat", nameOrAlias = null, language = "zh"))
    }

    @Test
    fun anOffEntryHasNoSegment() {
        val switches = MemoryKnowledgeSwitches(mapOf("wechat" to false))
        val store = KnowledgeStore.load(FakeSource(mapOf("wechat" to app("wechat"))), switches)
        assertNull(KnowledgePrompt.forTask(store, pkg = "com.example.wechat", nameOrAlias = null, language = "zh"))
    }

    // --- the inventory -----------------------------------------------------------------------------------------

    @Test
    fun theInventoryListsEveryOnEntryWithItsProvenance() {
        val store = KnowledgeStore.load(
            FakeSource(mapOf("b" to app("b", extra = "version: 2"), "a" to app("a", extra = "source: personal"))),
            bundledVersion = "9",
        )
        assertEquals(listOf("a: personal", "b: bundled 2"), store.inventory())
    }

    // --- the real catalogue ------------------------------------------------------------------------------------

    /**
     * The 36 bundled guides still load, and each now says where it came from.
     *
     * Reads `src/main/assets` directly: the asset tree is the artefact, and a loader change that emptied it would
     * otherwise look like a clean run.
     */
    @Test
    fun theBundledCatalogueStillLoadsWithProvenance() {
        val root = java.io.File("src/main/assets/knowledge")
        val apps = java.io.File(root, "apps")
        val sites = java.io.File(root, "sites")
        val source = object : ReferenceSource {
            override fun appIds(): List<String> =
                apps.listFiles { f -> f.isDirectory }?.map { it.name }?.sorted().orEmpty()
            override fun readAppMd(id: String): String? = java.io.File(apps, "$id/APP.md").takeIf { it.isFile }?.readText()
            override fun referenceNames(id: String): List<String> =
                java.io.File(apps, "$id/references").listFiles { f -> f.isFile && f.name.endsWith(".md") }
                    ?.map { it.name.removeSuffix(".md") }?.sorted().orEmpty()
            override fun readReference(id: String, name: String): String? =
                java.io.File(apps, "$id/references/$name.md").takeIf { it.isFile }?.readText()
            override fun siteIds(): List<String> =
                sites.listFiles { f -> f.isDirectory }?.map { it.name }?.sorted().orEmpty()
            override fun readSiteMd(id: String): String? = java.io.File(sites, "$id/SITE.md").takeIf { it.isFile }?.readText()
        }
        val (store, problems) = KnowledgeStore.loadWithProblems(source, bundledVersion = "test-build")
        assertTrue("the catalogue must not load empty", store.all().size >= 30)
        assertEquals("the shipped files are all well-formed: $problems", emptyList<KnowledgeProblem>(), problems)
        for (entry in store.all()) {
            assertEquals("${entry.name} says where it came from", KnowledgeSourceKind.Bundled, entry.meta.source)
            assertTrue("${entry.name} has a version", entry.meta.version.isNotBlank())
            assertTrue("${entry.name} is on", entry.meta.enabled)
        }
        // The inventory is the report a page would print, and it is one line per entry.
        assertEquals(store.all().size, store.inventory().size)
        assertFalse(store.inventory().any { it.contains("(off)") })
    }
}
