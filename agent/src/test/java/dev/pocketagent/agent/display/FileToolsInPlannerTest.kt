package dev.pocketagent.agent.display

import dev.pocketagent.agent.files.FileSandbox
import dev.pocketagent.agent.files.FileTools
import dev.pocketagent.agent.files.FileWriteApproval
import dev.pocketagent.agent.files.FolderEntry
import dev.pocketagent.agent.files.FolderFiles
import dev.pocketagent.agent.files.FolderGrant
import dev.pocketagent.agent.files.FolderGrants
import dev.pocketagent.agent.files.FolderPage
import dev.pocketagent.agent.files.FolderTrees
import dev.pocketagent.agent.files.FolderTree
import dev.pocketagent.agent.files.FolderError
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F8-FILE: the file tools inside the screen loop's turn.
 *
 * A file call is a question about something other than the screen, so it is answered *inside* the step and the model
 * is asked again (the same shape `list_apps` uses). What this file proves is the wiring: the tools are offered only
 * when the owner has a folder, their answers reach the next request, and a call the sandbox refuses does not become a
 * tool the loop acted on.
 */
class FileToolsInPlannerTest {

    private class Scripted(private vararg val turns: Turn) : ChatClient {
        val requests = mutableListOf<ChatRequest>()
        private var index = 0
        override fun start(request: ChatRequest): PendingTurn {
            requests += request
            val turn = turns.getOrElse(index++) { turns.last() }
            return object : PendingTurn {
                override fun await() = turn
                override fun cancel() {}
            }
        }
    }

    private class Folders : FolderGrants, FolderTrees, FolderFiles {
        var granted = true
        val files = mutableMapOf("/folders/notes/a.md" to "# 笔记".toByteArray())
        override fun grants(): List<FolderGrant> =
            if (granted) listOf(FolderGrant("/folders/notes", "Notes", writable = true, available = true, uri = "u")) else emptyList()

        override fun authorize(uri: String) {}
        override fun revoke(uri: String) {}
        override fun tree(path: String): FolderTree? = if (granted) FolderTree(path, writable = true) else null
        override fun list(path: String?): FolderPage =
            if (path != null) FolderPage(listOf(FolderEntry("$path/a.md", "a.md", directory = false, writable = true))) else FolderPage(emptyList())

        override fun read(path: String): ByteArray = files[path] ?: throw FolderError("file_not_found", "no")
        override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray =
            content.also { files[path] = it }
    }

    private fun called(name: String, args: String) =
        Turn(null, null, listOf(ToolCall("c1", name, args)), StopReason.ToolUse, Usage(1, 1, 0, 0), 1)

    private fun answered() = called("wait", "{}")

    private val nodes = listOf(PlanningNode("n0-1", dev.pocketagent.contracts.ElementRole.BUTTON, "Search"))

    private fun planner(client: ChatClient, folders: Folders?, approval: FileWriteApproval = FileWriteApproval { true }) =
        ModelDisplayPlanner(
            client = client, model = "m", language = "en",
            files = folders?.let { FileTools(FileSandbox(it, it), approval) },
        )

    private fun offeredNames(client: Scripted, folders: Folders?): List<String> {
        val planner = planner(client, folders)
        runBlocking { planner.next("read my notes", nodes, emptyList()) }
        return client.requests.first().tools.map { it.name }
    }

    @Test
    fun withNoFolderTheFileToolsAreNotAnnounced() {
        val names = offeredNames(Scripted(answered()), Folders().apply { granted = false })
        assertTrue("nothing to read, so nothing offered: $names", names.none { it in FileTools.NAMES })
    }

    @Test
    fun withAGrantedFolderAllFourAreAnnounced() {
        val names = offeredNames(Scripted(answered()), Folders())
        assertTrue("all four are offered: $names", FileTools.NAMES.all { it in names })
        // And the screen vocabulary is still whole: offering files must not replace a tool the loop needs.
        assertTrue("tap" in names)
        assertTrue("done" in names)
    }

    @Test
    fun aReadIsAnsweredInsideTheTurnAndTheModelIsAskedAgain() = runBlocking {
        val folders = Folders()
        val client = Scripted(called("read_file", """{"path":"/folders/notes/a.md"}"""), answered())

        val tool = planner(client, folders).next("read my notes", nodes, emptyList())

        assertEquals("the question cost a second call, not a step", 2, client.requests.size)
        assertEquals("and the loop sees one tool", DisplayTool.Wait, tool)
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the file was read: $second", second.contains("# 笔记"))
        assertTrue("with the revision: $second", second.contains(FolderFiles.hash("# 笔记".toByteArray())))
    }

    @Test
    fun aWriteAsksTheOwnerAndThenReports() = runBlocking {
        val folders = Folders()
        val asked = mutableListOf<String>()
        val approval = FileWriteApproval { request -> asked += request.path; true }
        val client = Scripted(
            called("write_file", """{"path":"/folders/notes/b.md","content":"新的一行"}"""),
            answered(),
        )

        planner(client, folders, approval).next("write a note", nodes, emptyList())

        assertEquals(listOf("/folders/notes/b.md"), asked)
        assertEquals("新的一行", folders.files["/folders/notes/b.md"]?.toString(Charsets.UTF_8))
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the model is told it was saved: $second", second.contains("saved"))
    }

    @Test
    fun aRefusedWriteIsReportedAndNothingIsWritten() = runBlocking {
        val folders = Folders()
        val client = Scripted(
            called("write_file", """{"path":"/folders/notes/b.md","content":"x"}"""),
            answered(),
        )
        planner(client, folders, FileWriteApproval { false }).next("write it", nodes, emptyList())
        assertFalse("nothing was created", folders.files.containsKey("/folders/notes/b.md"))
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the model is told why: $second", second.contains("write_not_approved"))
    }

    @Test
    fun aFileCallIsCappedLikeEveryOtherInTurnQuestion() = runBlocking {
        val folders = Folders()
        // A model that keeps asking: the fourth call is refused with a sentence, and no further request is made.
        val asks = called("read_file", """{"path":"/folders/notes/a.md"}""")
        val client = Scripted(asks, asks, asks, asks, answered())

        planner(client, folders).next("read it forever", nodes, emptyList())

        assertEquals("three answers, then the loop goes on", 4, client.requests.size)
    }

    @Test
    fun aPathOutsideTheGrantIsAnsweredAsARefusalNotAsAnAction() = runBlocking {
        val folders = Folders()
        val client = Scripted(called("read_file", """{"path":"/sdcard/x.md"}"""), answered())
        planner(client, folders).next("read the sdcard", nodes, emptyList())
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the code names what was refused: $second", second.contains("invalid_folder_path"))
        assertEquals(
            "a refused read leaves the one file exactly as it was",
            "# 笔记",
            folders.files.getValue("/folders/notes/a.md").toString(Charsets.UTF_8),
        )
    }

    @Test
    fun theFileToolsAreAnnouncedOnlyWhileTheGrantIsLive() = runBlocking {
        val folders = Folders()
        val client = Scripted(answered())
        val planner = planner(client, folders)
        planner.next("read", nodes, emptyList())
        assertTrue(FileTools.NAMES.all { name -> client.requests.first().tools.any { it.name == name } })

        // Revoked between two requests: the next request does not announce them, so a model cannot name them again.
        folders.granted = false
        val second = Scripted(answered())
        planner(second, folders).next("read", nodes, emptyList())
        assertTrue(second.requests.first().tools.none { it.name in FileTools.NAMES })
    }
}
