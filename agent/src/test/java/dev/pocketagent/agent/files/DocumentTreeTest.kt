package dev.pocketagent.agent.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8-FILE: the walk from a `/folders/…` path to a document.
 *
 * The rules tested here are what make a granted folder a boundary rather than a starting point: a path is looked up
 * name by name from the tree's own root, a document the provider serves from outside the tree is refused, a duplicate
 * name is refused instead of guessed between, and a write that cannot be read back is not reported as a success.
 */
class DocumentTreeTest {

    private val docs = FakeDocuments()
    private val tree = "content://provider/tree/notes"
    private val trees = object : FolderTrees {
        override fun tree(path: String): FolderTree? =
            if (path == "/folders/notes") FolderTree(tree, writable = true) else null
    }
    private val files = TreeFolderFiles(trees, docs)
    private lateinit var rootId: String

    private fun grant(): Unit {
        rootId = docs.tree(tree, "Notes")
    }

    private fun read(path: String): ByteArray = files.read(path)

    private fun refusal(block: () -> Unit): String {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("expected a FolderError, got $error", error is FolderError)
        return (error as FolderError).code
    }

    // ---- reading ----

    @Test
    fun readsAFileInsideTheGrant() {
        grant()
        docs.file(tree, rootId, "a.md", "hello")
        assertEquals("hello", String(read("/folders/notes/a.md"), Charsets.UTF_8))
        assertEquals("/folders/notes/a.md", files.list("/folders/notes").entries.single().path)
    }

    @Test
    fun readsThroughANestedFolder() {
        grant()
        val study = docs.directory(tree, rootId, "study")
        docs.file(tree, study, "japanese.md", "日语")
        assertEquals("日语", String(read("/folders/notes/study/japanese.md"), Charsets.UTF_8))
    }

    @Test
    fun aPathOutsideEveryGrantIsRefusedBeforeTheProviderIsAsked() {
        grant()
        for (path in listOf("/sdcard/x.md", "/folders/../etc/passwd", "/folders/notes/../x.md", "/folders/other/a.md")) {
            run {
                val code = refusal { read(path) }
                assertTrue("$path: $code", code == "invalid_folder_path" || code == "folder_access_denied")
            }
        }
        assertEquals("not one of those reached the provider", 0, docs.opens)
    }

    @Test
    fun aMissingFileIsItsOwnRefusal() {
        grant()
        assertEquals("file_not_found", refusal { read("/folders/notes/nope.md") })
    }

    @Test
    fun readingAFolderIsRefusedByName() {
        grant()
        docs.directory(tree, rootId, "study")
        assertEquals("not_a_file", refusal { read("/folders/notes/study") })
    }

    @Test
    fun aDocumentTheProviderServesFromOutsideTheGrantIsRefused() {
        grant()
        // The tree walk finds a child, then asks the provider about it, and the provider answers with a document that
        // is not in this tree. Following it would be the SAF version of a symlink out of the folder.
        val leaked = docs.foreignDoc("secret.md", "the owner's password")
        val provider = object : Documents by docs {
            override fun children(tree: String, parentId: String, limit: Int): List<Doc> = listOf(leaked)
            override fun document(tree: String, id: String): Doc? = leaked
        }
        val sandboxed = TreeFolderFiles(trees, provider)
        val error = runCatching { sandboxed.read("/folders/notes/secret.md") }.exceptionOrNull()
        assertTrue("$error", error is FolderError)
        assertEquals("path_escaped", (error as FolderError).code)
    }

    // ---- listing ----

    @Test
    fun listsOneFolderAndSaysWhetherItIsWritable() {
        grant()
        docs.file(tree, rootId, "a.md", "a")
        docs.directory(tree, rootId, "study")
        val page = files.list("/folders/notes")
        assertEquals(listOf("a.md", "study"), page.entries.map { it.name }.sorted())
        assertTrue(page.entries.all { it.writable })
        assertFalse(page.entries.single { it.name == "a.md" }.directory)
    }

    @Test
    fun aReadOnlyChildSaysSo() {
        grant()
        docs.file(tree, rootId, "locked.md", "x", writable = false)
        assertFalse(files.list("/folders/notes").entries.single().writable)
    }

    @Test
    fun aNameThatIsNotAPlainNameIsNeverOffered() {
        grant()
        // A provider can hold any name it likes. Offering ".." would let the model name a parent it was never
        // granted; offering a bidi override would let a file display as another file.
        docs.file(tree, rootId, "..", "x")
        docs.file(tree, rootId, "a\u202Eb.md", "x")
        docs.file(tree, rootId, "real.md", "x")
        assertEquals(listOf("real.md"), files.list("/folders/notes").entries.map { it.name })
    }

    // ---- writing ----

    @Test
    fun createsANewFileWhenTheOwnerAllowedIt() {
        grant()
        val written = files.write("/folders/notes/new.md", "hi".toByteArray(), expectedHash = null, append = false)
        assertEquals("hi", String(written, Charsets.UTF_8))
        assertEquals("the new file is listed straight away", listOf("new.md"), docs.names(tree, rootId))
        assertEquals("hi", String(read("/folders/notes/new.md"), Charsets.UTF_8))
    }

    @Test
    fun replacingAFileNeedsItsRevision() {
        grant()
        docs.file(tree, rootId, "a.md", "old")
        assertEquals("file_changed", refusal { files.write("/folders/notes/a.md", "new".toByteArray(), null, false) })
        val revision = FolderFiles.hash("old".toByteArray())
        files.write("/folders/notes/a.md", "new".toByteArray(), revision, false)
        assertEquals("new", String(read("/folders/notes/a.md"), Charsets.UTF_8))
    }

    @Test
    fun appendingKeepsTheOldText() {
        grant()
        docs.file(tree, rootId, "a.md", "old")
        val revision = FolderFiles.hash("old".toByteArray())
        files.write("/folders/notes/a.md", "-more".toByteArray(), revision, append = true)
        assertEquals("old-more", String(read("/folders/notes/a.md"), Charsets.UTF_8))
    }

    @Test
    fun twoFilesWithOneNameAreRefusedRatherThanGuessedBetween() {
        grant()
        docs.file(tree, rootId, "a.md", "one")
        docs.file(tree, rootId, "a.md", "two")
        assertEquals("ambiguous_file", refusal { read("/folders/notes/a.md") })
    }

    @Test
    fun aWriteThatCannotBeReadBackIsNotReportedAsSuccess() {
        grant()
        // A provider that accepts the bytes and keeps the old ones: the read-back is what catches it, and the answer
        // must be a refusal rather than the model believing the file changed.
        val lying = object : Documents by docs {
            override fun openOutput(doc: Doc): java.io.OutputStream = java.io.ByteArrayOutputStream()
        }
        val sandboxed = TreeFolderFiles(trees, lying)
        val error = runCatching {
            sandboxed.write("/folders/notes/a.md", "new".toByteArray(), expectedHash = null, append = false)
        }.exceptionOrNull()
        assertTrue("$error", error is FolderError)
        assertEquals("folder_write_failed", (error as FolderError).code)
    }

    @Test
    fun aFolderThatCannotCreateIsRefusedRatherThanFailingSilently() {
        grant()
        // A provider whose root reports no create flag. Its `create` would still work, which is what makes "the
        // folder cannot create" the reason nothing was written rather than the provider failing first.
        val readOnly = object : Documents by docs {
            override fun root(tree: String): Doc? = docs.root(tree)?.let {
                Doc(it.uri, it.id, it.name, it.mime, Documents.FLAG_SUPPORTS_WRITE, it.size)
            }
        }
        val sandboxed = TreeFolderFiles(trees, readOnly)
        assertEquals(
            "folder_access_denied",
            refusal { sandboxed.write("/folders/notes/x.md", "x".toByteArray(), null, false) },
        )
        assertEquals("nothing was created", 0, docs.creates)
    }

    @Test
    fun anOversizeWriteIsRefusedBeforeItIsPrepared() {
        grant()
        val huge = ByteArray(FolderFiles.MAX_BYTES + 1) { 'a'.code.toByte() }
        assertEquals("file_too_large", refusal { files.write("/folders/notes/big.md", huge, null, false) })
        assertEquals(0, docs.creates)
    }

    @Test
    fun aGrantThatIsGoneNamesNoTree() {
        // No grant: the tree lookup answers null, and nothing is asked of a provider.
        assertEquals("folder_access_denied", refusal { read("/folders/nowhere/a.md") })
        assertEquals(0, docs.queries)
    }

    @Test
    fun aTreeRootThatTheProviderForgotIsUnavailable() {
        // A grant whose folder was deleted on the phone: the tree id is still granted, the provider has no root.
        val empty = FakeDocuments()
        val sandboxed = TreeFolderFiles(trees, empty)
        assertEquals("folder_unavailable", refusal { sandboxed.read("/folders/notes/a.md") })
    }

    // ---- the truncation flag ----

    @Test
    fun aFolderWithMoreEntriesThanTheCapSaysSo() {
        grant()
        repeat(FolderFiles.LIST_LIMIT + 5) { docs.file(tree, rootId, "f$it.md", "x") }
        val page = files.list("/folders/notes")
        assertEquals(FolderFiles.LIST_LIMIT, page.entries.size)
        assertTrue("the model is told there are more", page.truncated)
    }

    @Test
    fun anEmptyFolderListsNothingAndIsNotTruncated() {
        grant()
        val page = files.list("/folders/notes")
        assertTrue(page.entries.isEmpty())
        assertFalse(page.truncated)
        assertNull(docs.names(tree, rootId).firstOrNull())
    }
}
