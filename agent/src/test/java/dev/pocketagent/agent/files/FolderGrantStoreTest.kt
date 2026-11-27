package dev.pocketagent.agent.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8-FILE: the grant store — what "authorized" means and when it stops meaning it.
 *
 * The platform is behind [GrantPersistence] here, so every ordering question is testable: a grant is kept only when
 * the folder really takes writes, a revoke releases before it forgets, and a folder that stopped resolving is kept as
 * unavailable rather than vanishing.
 */
class FolderGrantStoreTest {

    private class TestPlatform : GrantPersistence {
        val kept = linkedMapOf<String, PersistedGrant>()
        val described = mutableMapOf<String, FolderDescription>()
        var takeFails = false
        var releaseCalls = 0

        override fun persisted(): List<PersistedGrant> = kept.values.toList()

        override fun take(uri: String): Boolean {
            if (takeFails) return false
            kept[uri] = PersistedGrant(uri, readable = true, writable = true)
            return true
        }

        override fun release(uri: String): Boolean {
            releaseCalls++
            kept.remove(uri)
            return true
        }

        override fun describe(uri: String): FolderDescription? = described[uri]

        override fun isTree(uri: String): Boolean = uri.startsWith("content://com.android.externalstorage.documents/tree/")
    }

    private val notes = "content://com.android.externalstorage.documents/tree/primary%3ANotes"
    private val recipes = "content://com.android.externalstorage.documents/tree/primary%3ARecipes"

    private fun platform() = TestPlatform().apply {
        described[notes] = FolderDescription("Notes", directory = true, writable = true)
        described[recipes] = FolderDescription("Recipes", directory = true, writable = true)
    }

    @Test
    fun aGrantIsNamedByAHashOfItsUriSoItSurvivesARestart() {
        val platform = platform()
        FolderGrantStore(platform).authorize(notes)
        val first = FolderGrantStore(platform).grants().single().path
        // A second store over the same platform (the process restarted) names it the same way.
        assertEquals(first, FolderGrantStore(platform).grants().single().path)
        assertTrue("the key is opaque to the model", first.matches(Regex("/folders/[0-9a-f]{24}")))
        assertFalse("and it is not the URI", first.contains("content://"))
    }

    @Test
    fun twoGrantsOfOneFolderCollapseOntoOneEntry() {
        val platform = platform()
        val store = FolderGrantStore(platform)
        store.authorize(notes)
        store.authorize(notes)
        assertEquals(1, store.grants().size)
    }

    @Test
    fun authorizeRefusesAFolderThatCannotBeWritten() {
        val platform = platform()
        platform.described[notes] = FolderDescription("Notes", directory = true, writable = false)
        val refused = runCatching { FolderGrantStore(platform).authorize(notes) }.exceptionOrNull()
        assertTrue("$refused", refused is FolderError)
        assertEquals("folder_access_denied", (refused as FolderError).code)
        assertTrue("a refused grant is not kept", platform.kept.isEmpty())
    }

    @Test
    fun authorizeRefusesANonTree() {
        val refused = runCatching { FolderGrantStore(platform()).authorize("content://x/document/1") }.exceptionOrNull()
        assertEquals("invalid_folder", (refused as FolderError).code)
    }

    @Test
    fun authorizeRefusesWhenThePlatformWouldNotKeepIt() {
        val platform = platform().apply { takeFails = true }
        val refused = runCatching { FolderGrantStore(platform).authorize(notes) }.exceptionOrNull()
        assertEquals("folder_access_denied", (refused as FolderError).code)
    }

    @Test
    fun aFolderThatStoppedResolvingIsKeptAndSaysSo() {
        val platform = platform()
        val store = FolderGrantStore(platform)
        store.authorize(notes)
        // The folder was deleted from the phone: the platform still holds the grant, but nothing describes it.
        platform.described.remove(notes)
        val grant = store.grants().single()
        assertFalse("the page can say why it stopped working", grant.available)
        assertFalse("and it is not offered as writable", grant.writable)
    }

    @Test
    fun revokingReleasesTheGrantBeforeForgettingIt() {
        val platform = platform()
        val store = FolderGrantStore(platform)
        store.authorize(notes)
        val path = store.grants().single().path
        store.revoke(notes)
        assertEquals("the platform's grant is released", 1, platform.releaseCalls)
        assertTrue(store.grants().isEmpty())
        assertNull("and its key names no tree any more", store.tree(path))
    }

    @Test
    fun theTreeForAPathCarriesTheGrantsOwnWriteFlag() {
        val platform = platform()
        val store = FolderGrantStore(platform)
        store.authorize(notes)
        val path = store.grants().single().path
        assertEquals(FolderTree(notes, writable = true), store.tree(path))
    }

    @Test
    fun aReadOnlyGrantIsNotWritable() {
        val platform = platform().apply {
            // A provider can hand back read-write flags while the folder is read-only for it; the description is the
            // second opinion, and it wins.
            described[notes] = FolderDescription("Notes", directory = true, writable = false)
        }
        runCatching { FolderGrantStore(platform).authorize(notes) }
        assertTrue("a read-only folder is not accepted at all", platform.kept.isEmpty())
    }
}
