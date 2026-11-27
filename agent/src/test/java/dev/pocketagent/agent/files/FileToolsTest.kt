package dev.pocketagent.agent.files

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8-FILE: the four tools as the model reads them.
 *
 * What the model gets back is what it acts on, so the answers are asserted as text: a refusal that does not say what
 * was refused makes a model retry the same call, and a success that does not carry the revision makes the next write
 * impossible.
 */
class FileToolsTest {

    /** A filesystem-shaped backend, so a path in a test is a path the sandbox walks. */
    private inner class Folders : FolderGrants, FolderTrees, FolderFiles {
        val roots = mutableMapOf<String, String>()  // /folders/key -> name
        val files = mutableMapOf<String, ByteArray>()
        val dirs = mutableSetOf<String>()
        var listCalls = 0
        var readCalls = 0
        var writeCalls = 0

        override fun grants(): List<FolderGrant> =
            roots.map { (path, name) -> FolderGrant(path, name, writable = true, available = true, uri = path) }

        override fun authorize(uri: String) {}

        override fun revoke(uri: String) {
            roots.remove(uri)
        }

        override fun tree(path: String): FolderTree? =
            roots[path]?.let { FolderTree(path, writable = true) }

        override fun list(path: String?): FolderPage {
            listCalls++
            val target = path ?: return FolderPage(emptyList())
            val prefix = "$target/"
            val rows = (dirs + files.keys).filter { it.startsWith(prefix) && it.removePrefix(prefix).none { c -> c == '/' } }
                .map {
                    val name = it.removePrefix(prefix)
                    FolderEntry(it, name, directory = it in dirs, writable = true)
                }
            return FolderPage(rows)
        }

        override fun read(path: String): ByteArray {
            readCalls++
            return files[path] ?: throw FolderError("file_not_found", "The file or folder does not exist.")
        }

        override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray {
            writeCalls++
            val old = files[path]
            if (old != null && expectedHash == null) throw FolderError("file_changed", "Read it first.")
            return (if (append && old != null) old + content else content).also { files[path] = it }
        }
    }

    private val folders = Folders().apply {
        roots["/folders/notes"] = "Notes"
        dirs += "/folders/notes"
        files["/folders/notes/a.md"] = "# 笔记\n".toByteArray()
    }

    private fun tools(approval: FileWriteApproval = FileWriteApproval { true }) =
        FileTools(FileSandbox(folders, folders), approval)

    private fun answer(tools: FileTools, name: String, json: String): String = runBlocking {
        tools.answer(name, json) ?: error("$name is not a file tool")
    }

    private fun json(vararg pairs: Pair<String, Any>) = JSONObject().apply {
        pairs.forEach { (k, v) -> put(k, v) }
    }.toString()

    @Test
    fun theFourToolNamesAreTheWholeSurface() {
        assertEquals(
            setOf("list_folder_files", "read_file", "write_file", "save_to_folder"),
            FileTools.NAMES,
        )
        assertEquals(FileTools.NAMES, FileTools.SPECS.map { it.name }.toSet())
        assertNull("a name outside the surface is not a file tool", runBlocking { tools().answer("read_dir", "{}") })
    }

    @Test
    fun listingWithNoPathNamesTheGrantedFolders() {
        val said = answer(tools(), "list_folder_files", "{}")
        assertTrue(said, said.contains("/folders/notes"))
        assertTrue("the model is told what to do next", said.contains("read_file"))
    }

    @Test
    fun listingAFolderNamesItsEntries() {
        folders.files["/folders/notes/study.md"] = "x".toByteArray()
        val said = answer(tools(), "list_folder_files", json("path" to "/folders/notes"))
        assertTrue(said, said.contains("/folders/notes/a.md"))
        assertTrue(said, said.contains("/folders/notes/study.md"))
    }

    @Test
    fun aRefusalToReadSaysWhatWasRefused() {
        val said = answer(tools(), "read_file", json("path" to "/sdcard/Download/x.md"))
        assertTrue(said, said.contains("read_file"))
        assertTrue("the code is in the sentence", said.contains("invalid_folder_path"))
        assertEquals(0, folders.readCalls)
    }

    @Test
    fun aReadCarriesTheRevisionTheNextWriteNeeds() {
        val said = answer(tools(), "read_file", json("path" to "/folders/notes/a.md"))
        val revision = FolderFiles.hash("# 笔记\n".toByteArray())
        assertTrue(said, said.contains(revision))
        assertTrue("and says what to do with it", said.contains("expectedSha256"))
    }

    @Test
    fun aReadLongerThanOneAnswerIsTruncatedAndSaysHowMuch() {
        val long = "字".repeat(FileTools.MAX_PROMPT_CHARS + 100)
        folders.files["/folders/notes/long.md"] = long.toByteArray()
        val said = answer(tools(), "read_file", json("path" to "/folders/notes/long.md"))
        assertTrue("the answer says how much is missing", said.contains("100 more characters"))
    }

    @Test
    fun aWriteWithoutAnApprovalSaysWhatHappened() {
        val said = answer(tools(FileWriteApproval { false }), "write_file",
            json("path" to "/folders/notes/b.md", "content" to "hello"))
        assertTrue(said, said.contains("write_not_approved"))
        assertEquals(0, folders.writeCalls)
    }

    @Test
    fun aWriteTheOwnerAllowedIsSaidToHaveHappened() {
        val said = answer(tools(), "write_file", json("path" to "/folders/notes/b.md", "content" to "hello"))
        assertTrue(said, said.contains("write_file"))
        assertTrue(said, said.contains("saved"))
        assertEquals("hello", folders.files["/folders/notes/b.md"]?.toString(Charsets.UTF_8))
    }

    @Test
    fun anEmptyWriteIsRefusedWithoutAsking() {
        var asked = false
        val said = answer(tools(FileWriteApproval { asked = true; true }), "write_file",
            json("path" to "/folders/notes/b.md", "content" to ""))
        assertTrue(said, said.contains("content is empty"))
        assertFalse("an empty call does not put a card in front of the owner", asked)
    }

    @Test
    fun aSaveCarryingAKeySaysWhy() {
        val said = answer(tools(), "save_to_folder",
            json("path" to "/folders/notes/key.md", "content" to "sk-ant-api03-abcdefghijklmnopqrstuvwxyz012345"))
        assertTrue(said, said.contains("export_contains_secret"))
        assertEquals(0, folders.writeCalls)
    }

    @Test
    fun theSpecsSayWhoIsAskedAndWhatIsRefused() {
        val write = FileTools.SPECS.single { it.name == "write_file" }.description
        assertTrue("the owner is named", write.contains("owner", ignoreCase = true))
        assertTrue("the revision rule is stated", write.contains("expectedSha256"))
        val save = FileTools.SPECS.single { it.name == "save_to_folder" }.description
        assertTrue("secrets are named", save.contains("password") && save.contains("key"))
        val list = FileTools.SPECS.single { it.name == "list_folder_files" }.description
        assertTrue("the boundary is stated", list.contains("Only paths returned"))
    }
}
