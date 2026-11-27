package dev.pocketagent.agent.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8-FILE: the sandbox's own rules, with no provider anywhere.
 *
 * What is tested here is the boundary between "the model named a path" and "a provider was touched". The counters on
 * [FileSandbox] are the assertion vehicle: `reads == 0` / `writes == 0` after a refusal is the whole claim that a
 * refused operation did not happen, and every backend in [TestFolders] counts what reached it.
 */
class FileSandboxTest {

    /** A grant store, a tree, and a document tree in memory — exactly the three seams production also uses. */
    private class TestFolders : FolderGrants, FolderTrees, FolderFiles {
        var grants = mutableListOf<FolderGrant>()
        val trees = mutableMapOf<String, FolderTree>()
        /** path -> contents, for every file the backend really holds. */
        val files = mutableMapOf<String, ByteArray>()
        val directories = mutableSetOf<String>()
        var listCalls = 0
        var readCalls = 0
        var writeCalls = 0

        override fun grants(): List<FolderGrant> = grants.toList()

        override fun authorize(uri: String) {
            grants += FolderGrant(path = "/folders/$uri", name = uri, writable = true, available = true, uri = uri)
            trees["/folders/$uri"] = FolderTree(uri, writable = true)
            directories += "/folders/$uri"
        }

        override fun revoke(uri: String) {
            grants = grants.filterNot { it.uri == uri }.toMutableList()
            trees.keys.filter { it.contains(uri) }.forEach(trees::remove)
        }

        override fun tree(path: String): FolderTree? = trees[path]

        override fun list(path: String?): FolderPage {
            listCalls++
            val target = path ?: return FolderPage(emptyList())
            val prefix = if (target.endsWith("/")) target else "$target/"
            val rows = (directories + files.keys).filter { it.startsWith(prefix) && it.removePrefix(prefix).isNotEmpty() }
                .map {
                    val name = it.removePrefix(prefix).substringBefore('/')
                    FolderEntry("$prefix$name", name, directory = it in directories, writable = true)
                }
                .distinctBy { it.path }
            return FolderPage(rows)
        }

        override fun read(path: String): ByteArray {
            readCalls++
            return files[path] ?: throw FolderError("file_not_found", "no such file")
        }

        override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray {
            writeCalls++
            val old = files[path]
            if (old != null && expectedHash == null) throw FolderError("file_changed", "read it first")
            return (if (append && old != null) old + content else content).also { files[path] = it }
        }
    }

    private fun sandbox(folders: TestFolders) = FileSandbox(folders, folders)

    private fun TestFolders.withGrant(name: String = "notes"): String {
        authorize(name)
        return "/folders/$name"
    }

    private val allowAll = FileWriteApproval { true }
    private val denyAll = FileWriteApproval { false }

    // ---- 1. paths outside the grants ----

    @Test
    fun everyPathOutsideTheGrantedFoldersIsRefusedBeforeAnyProviderIsTouched() {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        val attempts = listOf(
            // Traversal in the model's own identifier space.
            "/folders/notes/../other/x.md",
            "/folders/notes/a/../../x.md",
            "/folders/../etc/passwd",
            // Host paths: the model cannot leave the identifier space for the filesystem.
            "/sdcard/Download/x.md",
            "/data/data/com.other.app/files/x.db",
            "/storage/emulated/0/x.md",
            // Another app's document tree, named as if it were one of ours.
            "content://com.other.provider/document/42",
            // Not absolute at all.
            "notes/x.md",
            "..",
            "",
        )
        for (path in attempts) {
            val outcome = sandbox.read(path)
            assertTrue("$path must be refused, got $outcome", outcome is FileOutcome.Refused)
            assertEquals("$path must not reach a provider", 0, folders.readCalls)
        }
        assertEquals("no listing may happen for any of those either", 0, folders.listCalls)
    }

    @Test
    fun theWritePathIsHeldToTheSameRule() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        for (path in listOf("/folders/notes/../../x.md", "/sdcard/x.md", "/data/data/com.other/x")) {
            val outcome = sandbox.write(path, "hi".toByteArray(), null, false, allowAll)
            assertTrue("$path must be refused even with approval", outcome is FileOutcome.Refused)
        }
        assertEquals(0, folders.writeCalls)
        assertEquals("an approval is not even asked for a path that cannot be written", 0, sandbox.writes)
    }

    @Test
    fun aNameWithAHiddenCharacterIsRefused() {
        // A right-to-left override in a name is how "notes.md" displays as "exe.md" (and the reverse): the name the
        // owner sees and the name written would not be the same one.
        val folders = TestFolders().apply { withGrant() }
        val outcome = sandbox(folders).read("/folders/notes/\u202Enotes.md")
        assertTrue(outcome is FileOutcome.Refused)
        assertEquals(0, folders.readCalls)
    }

    // ---- 2. an unauthorized folder reads nothing ----

    @Test
    fun anUnauthorizedFolderReadsNothingAtAll() {
        val folders = TestFolders()  // no grant at all
        folders.files["/folders/notes/a.md"] = "secret".toByteArray()
        val sandbox = sandbox(folders)

        val listed = sandbox.list(null)
        assertTrue("the empty grant list is a listing, not a failure", listed is FileOutcome.Listed)
        assertEquals("nothing is granted", 0, (listed as FileOutcome.Listed).page.entries.size)

        val read = sandbox.read("/folders/notes/a.md")
        assertTrue(read is FileOutcome.Refused)
        assertEquals("folder_access_denied", (read as FileOutcome.Refused).code)
        assertEquals("an unauthorized folder is never read", 0, folders.readCalls)
        assertEquals("nor listed", 0, folders.listCalls)
    }

    @Test
    fun aFolderThatStoppedExistingIsRefusedWithoutBeingRead() {
        val folders = TestFolders()
        folders.authorize("gone")
        folders.grants = folders.grants.map { it.copy(available = false) }.toMutableList()
        val outcome = sandbox(folders).read("/folders/gone/a.md")
        assertTrue(outcome is FileOutcome.Refused)
        assertEquals("folder_unavailable", (outcome as FileOutcome.Refused).code)
        assertEquals(0, folders.readCalls)
    }

    // ---- 3. a write needs the owner ----

    @Test
    fun aWriteTheOwnerDidNotAllowWritesNothing() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        val outcome = sandbox.write("/folders/notes/a.md", "hello".toByteArray(), null, false, denyAll)
        assertEquals("write_not_approved", (outcome as FileOutcome.Refused).code)
        assertEquals("a refused write does not reach a provider", 0, folders.writeCalls)
        assertEquals(0, sandbox.writes)
        assertTrue("nothing was created", folders.files.isEmpty())
    }

    @Test
    fun aWriteTheOwnerAllowedHappensOnceAndWithTheTextAskedFor() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        var asked: FileWriteRequest? = null
        val approval = FileWriteApproval { request -> asked = request; true }
        val outcome = sandbox.write("/folders/notes/a.md", "hello".toByteArray(), null, false, approval)
        assertTrue(outcome is FileOutcome.Written)
        assertEquals(1, folders.writeCalls)
        assertEquals(1, sandbox.writes)
        assertEquals("the card names the path", "/folders/notes/a.md", asked?.path)
        assertEquals("and the mode it is asking about", FileWriteMode.Create, asked?.mode)
        assertEquals("and shows the text", "hello", asked?.preview)
        assertEquals("hello", folders.files["/folders/notes/a.md"]?.toString(Charsets.UTF_8))
    }

    @Test
    fun theApprovalCardNeverClaimsToShowMoreThanItDoes() = kotlinx.coroutines.runBlocking {
        // A card showing the first N characters as if they were the file would be the owner approving one text and
        // the model writing another.
        val folders = TestFolders().apply { withGrant() }
        val long = "x".repeat(FileWriteRequest.PREVIEW_CHARS + 500)
        val sandbox = sandbox(folders)
        var asked: FileWriteRequest? = null
        sandbox.write(
            "/folders/notes/big.md",
            long.toByteArray(),
            null,
            false,
            FileWriteApproval { request -> asked = request; false },
        )
        assertEquals(FileWriteRequest.PREVIEW_CHARS, asked?.preview?.length)
        assertEquals(long.length, asked?.chars)
    }

    @Test
    fun aHostWithNoCardCanReadAndCanNeverWrite() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders()
        val root = folders.withGrant()
        folders.files["$root/a.md"] = "readable".toByteArray()
        val sandbox = sandbox(folders)
        // FileWriteApproval.REFUSE is what FileSandbox's own default is; a run with no card must behave the same.
        val outcome = sandbox.write("$root/b.md", "x".toByteArray(), null, false, FileWriteApproval.REFUSE)
        assertTrue(outcome is FileOutcome.Refused)
        assertEquals(0, folders.writeCalls)
        assertTrue(sandbox.read("$root/a.md") is FileOutcome.Read)
    }

    @Test
    fun aGrantRevokedWhileTheCardWasUpCannotBeSpent() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        // The owner approves, but the grant is gone by the time the write resumes — the sequence a slow card and a
        // Settings change produce. The sandbox re-reads the grant after the wait precisely for this.
        val approval = FileWriteApproval { folders.revoke("notes"); true }
        val outcome = sandbox.write("/folders/notes/a.md", "x".toByteArray(), null, false, approval)
        assertEquals("folder_access_denied", (outcome as FileOutcome.Refused).code)
        assertEquals("nothing was written under a grant that had been revoked", 0, folders.writeCalls)
    }

    @Test
    fun aRevisionIsRequiredToReplaceAFileThatExists() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders()
        val root = folders.withGrant()
        folders.files["$root/a.md"] = "old".toByteArray()
        val sandbox = sandbox(folders)
        val blind = sandbox.write("$root/a.md", "new".toByteArray(), null, false, allowAll)
        assertEquals("file_changed", (blind as FileOutcome.Refused).code)
        assertEquals("a blind replace changes nothing", "old", folders.files["$root/a.md"]?.toString(Charsets.UTF_8))
        assertEquals("and the sandbox does not count it as a write", 0, sandbox.writes)
        val revision = FolderFiles.hash("old".toByteArray())
        val outcome = sandbox.write("$root/a.md", "new".toByteArray(), revision, false, allowAll)
        assertTrue(outcome is FileOutcome.Written)
        assertEquals("new", folders.files["$root/a.md"]?.toString(Charsets.UTF_8))
    }

    // ---- 4. an export carries no secrets ----

    @Test
    fun anExportCarryingAKeyIsRefusedAndNothingIsWritten() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        val secrets = listOf(
            "my key is sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123456789",
            "Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345",
            "https://example.com/x?api_key=abcdefghijklmnopqrstuvwxyz012345",
            "密码是 hunter2",
        )
        for (text in secrets) {
            val outcome = sandbox.export("/folders/notes/out.md", text.toByteArray(), allowAll)
            assertEquals("$text must be refused", "export_contains_secret", (outcome as FileOutcome.Refused).code)
        }
        assertEquals("nothing was written, and the owner was not even asked", 0, folders.writeCalls)
        assertTrue(folders.files.isEmpty())
    }

    @Test
    fun anExportTheOwnerAllowedWritesTheTextOnce() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        val outcome = sandbox.export("/folders/notes/sum.md", "# 学习计划\n先练发音。".toByteArray(), allowAll)
        assertTrue(outcome is FileOutcome.Written)
        assertEquals(1, folders.writeCalls)
        assertEquals("# 学习计划\n先练发音。", folders.files["/folders/notes/sum.md"]?.toString(Charsets.UTF_8))
    }

    @Test
    fun anExportTheOwnerRefusedWritesNothing() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val outcome = sandbox(folders).export("/folders/notes/sum.md", "clean text".toByteArray(), denyAll)
        assertEquals("export_not_approved", (outcome as FileOutcome.Refused).code)
        assertEquals(0, folders.writeCalls)
    }

    // ---- 5. revoking takes effect immediately ----

    @Test
    fun revokingAGrantStopsTheVeryNextCall() {
        val folders = TestFolders()
        val root = folders.withGrant()
        folders.files["$root/a.md"] = "hello".toByteArray()
        val sandbox = sandbox(folders)
        assertTrue(sandbox.read("$root/a.md") is FileOutcome.Read)
        assertEquals(1, folders.readCalls)

        folders.revoke("notes")

        val after = sandbox.read("$root/a.md")
        assertEquals("folder_access_denied", (after as FileOutcome.Refused).code)
        assertEquals("the revoked folder is not read again", 1, folders.readCalls)
        val listed = (sandbox.list(null) as FileOutcome.Listed).page
        assertEquals("and it is gone from the listing at once", 0, listed.entries.size)
    }

    @Test
    fun revokingOneGrantLeavesTheOtherUsable() {
        val folders = TestFolders()
        val notes = folders.withGrant("notes")
        val recipes = folders.withGrant("recipes")
        folders.files["$recipes/r.md"] = "soup".toByteArray()
        val sandbox = sandbox(folders)
        folders.revoke("notes")
        val outcome = sandbox.read("$recipes/r.md")
        assertTrue("the untouched grant still reads", outcome is FileOutcome.Read)
        assertTrue(sandbox.read("$notes/a.md") is FileOutcome.Refused)
    }

    // ---- the listing and the two gates around text ----

    @Test
    fun theGrantListIsReadFromTheAuthorityNotAProvider() {
        val folders = TestFolders().apply { withGrant("notes") }
        val sandbox = sandbox(folders)
        val page = (sandbox.list(null) as FileOutcome.Listed).page
        assertEquals(1, page.entries.size)
        assertEquals("/folders/notes", page.entries.single().path)
        assertEquals("'the folders' is not a provider call", 0, folders.listCalls)
    }

    @Test
    fun aBinaryOrOversizeWriteIsRefusedBeforeTheOwnerIsAsked() = kotlinx.coroutines.runBlocking {
        val folders = TestFolders().apply { withGrant() }
        val sandbox = sandbox(folders)
        var asked = false
        val approval = FileWriteApproval { asked = true; true }

        val binary = sandbox.write("/folders/notes/a.bin", byteArrayOf(0, 1, 2), null, false, approval)
        assertEquals("not_text", (binary as FileOutcome.Refused).code)
        val huge = sandbox.write("/folders/notes/big.md", ByteArray(FolderFiles.MAX_BYTES + 1) { 'a'.code.toByte() }, null, false, approval)
        assertEquals("file_too_large", (huge as FileOutcome.Refused).code)
        assertFalse("a call that cannot be written must not put a card in front of the owner", asked)
        assertEquals(0, folders.writeCalls)
    }

    @Test
    fun aRefusedReadIsNotCountedAsARead() {
        val folders = TestFolders()
        val root = folders.withGrant()
        val sandbox = sandbox(folders)
        assertTrue(sandbox.read("$root/missing.md") is FileOutcome.Refused)
        assertEquals("a read that did not happen is not a read", 0, sandbox.reads)
    }

    @Test
    fun aBackendFailureBecomesACode() {
        val folders = TestFolders()
        val root = folders.withGrant()
        val sandbox = sandbox(folders)
        val missing = sandbox.read("$root/nope.md")
        assertEquals("file_not_found", (missing as FileOutcome.Refused).code)
        assertNull(folders.files["$root/nope.md"])
    }
}
