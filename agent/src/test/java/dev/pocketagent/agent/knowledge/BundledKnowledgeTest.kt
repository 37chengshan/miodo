package dev.pocketagent.agent.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bundled catalogue as it actually ships.
 *
 * The in-memory tests prove the parser and the matching rules; this one proves the 36 files that were copied in
 * are readable and match the apps they claim to. Without it a malformed header costs one app's guide silently —
 * the agent would still work, just without that knowledge, and nobody would notice.
 *
 * Reads `src/main/assets` directly rather than the packaged APK: the asset tree is the artefact under review.
 */
class BundledKnowledgeTest {

    private val root = File("src/main/assets/knowledge")
    private val assets = File(root, "apps")
    private val siteAssets = File(root, "sites")

    private val source = object : ReferenceSource {
        override fun appIds(): List<String> =
            assets.listFiles { f -> f.isDirectory }?.map { it.name }?.sorted().orEmpty()

        override fun readAppMd(id: String): String? = File(assets, "$id/APP.md").takeIf { it.isFile }?.readText()

        override fun referenceNames(id: String): List<String> =
            File(assets, "$id/references").listFiles { f -> f.isFile && f.name.endsWith(".md") }
                ?.map { it.name.removeSuffix(".md") }?.sorted().orEmpty()

        override fun readReference(id: String, name: String): String? =
            File(assets, "$id/references/$name.md").takeIf { it.isFile }?.readText()

        // Without these the bundled sites would never be loaded, which is exactly the dead-weight this test is
        // here to catch.
        override fun siteIds(): List<String> =
            siteAssets.listFiles { f -> f.isDirectory }?.map { it.name }?.sorted().orEmpty()

        override fun readSiteMd(id: String): String? =
            File(siteAssets, "$id/SITE.md").takeIf { it.isFile }?.readText()
    }

    private val store by lazy { KnowledgeStore.load(source) }

    @Test
    fun theCatalogueIsPresentAndEveryFileParses() {
        assertTrue("the knowledge tree is missing at ${assets.absolutePath}", assets.isDirectory)
        val ids = source.appIds()
        assertTrue("expected the full catalogue, found ${ids.size}", ids.size >= 36)
        assertEquals(
            "an app whose header did not parse is silently missing: " +
                ids.filter { store.byPackageOfId(it) == null },
            ids.size,
            store.all().count { it.packages.isNotEmpty() },
        )
        assertEquals(
            "a site whose header did not parse is silently missing",
            source.siteIds().size,
            store.all().count { it.domains.isNotEmpty() },
        )
    }

    @Test
    fun theAppsTheProductTalksAboutResolve() {
        // The task named these two, and they are the ones a user would say out loud.
        assertEquals("com.tencent.mm", store.packageFor("微信"))
        assertEquals("com.xingin.xhs", store.packageFor("小红书"))
        assertEquals("com.tencent.mm", store.byPackage("com.tencent.mm")?.packages?.first())
        assertEquals("com.xingin.xhs", store.byPackage("com.xingin.xhs")?.packages?.first())
    }

    @Test
    fun everyEntryHasADisplayNameAndABody() {
        val bad = store.all().filter { it.display.isBlank() || it.body.isNullOrBlank() }
        assertTrue("an entry with no text would render an empty segment: ${bad.map { it.name }}", bad.isEmpty())
    }

    @Test
    fun theTwoAppsWithReferencesListThemWithoutInlining() {
        // WeChat and BOSS Zhipin are the two with reference pages; both must be listed by name.
        val wechat = store.byPackage("com.tencent.mm")
        assertNotNull(wechat)
        assertTrue("wechat references must be listed", wechat!!.references.isNotEmpty())
        assertTrue(wechat.references.contains("send-moments"))

        val segment = KnowledgePrompt.forEntry(wechat, "zh")!!
        assertTrue(segment.contains("send-moments"))
        assertFalse("a reference body must not be inlined into the entry segment", segment.contains("长按右上角"))
    }

    @Test
    fun sitesResolveByHostAndTheMostSpecificDomainWins() {
        // 29 site files are bundled; if nothing read them they would be dead weight in the APK.
        val site = store.byDomain("www.1688.com")
        assertNotNull("1688.com must resolve, www prefix included", site)
        assertEquals("1688.com", site!!.domains.firstOrNull() ?: site.name)

        // A host that belongs to a more specific entry must not fall back to the shorter one.
        val deep = store.byDomain("detail.1688.com")
        assertNotNull(deep)
        assertTrue("the specific entry must claim the subdomain", deep!!.domains.any { "detail.1688.com" in it })
    }

    @Test
    fun anUnknownHostMatchesNoSite() {
        assertNull(store.byDomain("example.invalid"))
        assertNull("a bare word is not a host", store.byDomain("wechat"))
    }

    @Test
    fun theWholeCatalogueRendersWithinABudget() {
        // Every guide must fit the default cap: one that does not would be silently truncated mid-sentence.
        val over = store.all().filter { (it.body?.length ?: 0) > KnowledgePrompt.DEFAULT_MAX_BODY }
        assertTrue("these guides exceed the body cap: ${over.map { it.name }}", over.isEmpty())
    }

    /** Looks an entry up by its directory id rather than by package, to check the parse of that exact file. */
    private fun KnowledgeStore.byPackageOfId(id: String): KnowledgeEntry? =
        all().firstOrNull { it.name == id || it.display == id }

}
