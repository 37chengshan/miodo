package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.sandbox.FolderEntry as MikaFolderEntry
import com.wangzan101.mika.core.cap.sandbox.FolderFiles as MikaFolderFilesPort
import com.wangzan101.mika.core.cap.sandbox.FolderPage as MikaFolderPage
import com.wangzan101.mika.core.cap.sandbox.CommandResult
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.workspace.NioFdSys
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import dev.pocketagent.agent.files.FileOutcome
import dev.pocketagent.agent.files.FileSandbox
import dev.pocketagent.agent.files.FileWriteApproval
import dev.pocketagent.agent.files.FolderEntry
import dev.pocketagent.agent.files.FolderError
import dev.pocketagent.agent.files.FolderFiles
import dev.pocketagent.agent.files.FolderGrant
import dev.pocketagent.agent.files.FolderGrants
import dev.pocketagent.agent.files.FolderPage
import dev.pocketagent.agent.mika.capabilities.MikaFolderFiles
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Lane C2: the old granted-folder `FileSandbox` must back Mika's `FolderFiles` tools, without a second path rule
 * and without a second approval card.
 *
 * The defect: `SandboxPort.folderFiles` is null on the product path, so `list_folder_files` / `read_file` /
 * `write_file` have no backend in Mika; the old `FileTools` lives only in the old planner. This test drives the
 * real Mika dispatcher and loop against the adapter, and asserts on the result the model receives and on the
 * backend calls that did or did not happen.
 */
class MikaFolderFilesTest {

    internal class MockFolders : FolderGrants, FolderFiles {
        val grants = mutableListOf<FolderGrant>()
        val files = mutableMapOf<String, ByteArray>()
        var readCalls = 0
        var writeCalls = 0

        fun grant(name: String = "notes"): String {
            grants += FolderGrant(path = "/folders/$name", name = name, writable = true, available = true, uri = name)
            files["/folders/$name/study.md"] = "日语学习：每天十分钟。".toByteArray()
            return "/folders/$name"
        }

        override fun grants(): List<FolderGrant> = grants.toList()

        override fun authorize(uri: String) {
            grants += FolderGrant("/folders/$uri", uri, writable = true, available = true, uri = uri)
        }

        override fun revoke(uri: String) {
            grants.removeAll { it.uri == uri }
        }

        override fun list(path: String?): FolderPage {
            if (path == null || path == "/folders") {
                return FolderPage(grants.map { FolderEntry(it.path, it.name, directory = true, writable = it.writable) })
            }
            val prefix = path.trimEnd('/') + "/"
            val children = files.keys.filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix).substringBefore('/') }
                .distinct()
                .map {
                    val child = prefix + it
                    FolderEntry(child, it, directory = child !in files, writable = true)
                }
            return FolderPage(children)
        }

        override fun read(path: String): ByteArray {
            readCalls++
            return files[path] ?: throw FolderError("file_not_found", "There is no file at $path.")
        }

        override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray {
            writeCalls++
            val old = files[path]
            if (old != null && expectedHash != null && expectedHash != FolderFiles.hash(old)) {
                throw FolderError("file_changed", "The file changed since it was read.")
            }
            return (if (append && old != null) old + content else content).also { files[path] = it }
        }
    }

    /**
     * The minimal sandbox port for the folder tools: a ready environment (so the group is offered), and the adapter
     * as the one `folderFiles` backend. Everything the folder tools never touch is deliberately unsupported.
     */
    internal class FolderSandbox(private val adapter: MikaFolderFilesPort) : SandboxPort {
        override val folderFiles: MikaFolderFilesPort get() = adapter
        override val tree = SandboxTree()
        override val files = WorkspaceFileGate(NioFdSys)

        override fun status(): SandboxStatus = SandboxStatus.Ready(network = false)
        override suspend fun run(
            workspace: String, argv: List<String>, cwd: String?, timeoutMs: Long, onProgress: (String) -> Unit,
        ): CommandResult = error("not used by the folder tools")
        override fun hostPath(workspace: String, sandboxPath: String, forWrite: Boolean): File? = null
        override fun hostRoot(workspace: String, normalized: String, forWrite: Boolean): Pair<File, String>? = null
        override suspend fun share(file: File, name: String): String = error("not used by the folder tools")
        override fun freeBytes(): Long = 0
        override fun workspaceBytes(workspace: String): Long = 0
        override fun saveOutput(workspace: String, text: String): String = error("not used by the folder tools")
        override fun scriptManifest(skillPath: String) = emptyList<com.wangzan101.mika.core.knowledge.ScriptEntry>()
    }

    /** The folder tools never touch the screen; the dispatcher still needs a port to declare the phone capability. */
    internal class SilentScreen : ScreenPort {
        override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
            snapshotId = "s0", packageName = null, elements = emptyList(), width = 1080, height = 2400,
        )
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun tapRef(ref: String, snapshotId: String): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun tapXY(x: Int, y: Int): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun clearText(ref: String?, snapshotId: String?): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun back(): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun pressKey(keyCode: Int): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun openApp(packageName: String, cold: Boolean): MikaActionResult = MikaActionResult.Failed("not_used")
        override suspend fun waitStable(timeoutMs: Long): Boolean = false
        override suspend fun listApps(): List<Pair<String, String>> = emptyList()
    }

    private class Script(private val turns: List<ModelReply>) : ChatModel {
        val requests = mutableListOf<List<Message>>()
        private var at = 0

        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            requests += messages
            return turns[at].also { at++ }
        }
    }

    private fun reply(vararg parts: Part) = ModelReply(parts = parts.toList(), stopReason = StopReason.ToolUse, usage = null)

    private fun text(value: String) = ModelReply(parts = listOf(Part.Text(value)), stopReason = StopReason.EndTurn, usage = null)

    private fun call(id: String, name: String, args: String) = Part.ToolCall(id = id, name = name, argsJson = args)

    private fun result(model: Script, callId: String): JsonObject =
        model.requests.flatMap { messages -> messages.flatMap { it.parts } }
            .filterIsInstance<Part.ToolResult>()
            .first { it.callId == callId }
            .content
            .let { Json.parseToJsonElement(it).jsonObject }

    private fun run(model: Script, sandbox: SandboxPort): Unit = runBlocking {
        AgentLoop(model, toolDispatcher(SilentScreen(), sandbox = sandbox), "BASE", maxSteps = 6, approvals = ApprovalSettings { true })
            .run("读一下我的文件")
        Unit
    }

    @Test
    fun theFolderToolsReadThroughTheAdapterAndTheGrantedFolder() {
        val folders = MockFolders().apply { grant() }
        val sandbox = FolderSandbox(MikaFolderFiles(FileSandbox(folders, folders)))
        val model = Script(
            listOf(
                reply(call("list", "list_folder_files", """{}""")),
                reply(call("read", "read_file", """{"path":"/folders/notes/study.md"}""")),
                text("读完了"),
            ),
        )
        run(model, sandbox)

        val listed = result(model, "list")
        assertEquals(true, listed["ok"]?.jsonPrimitive?.content?.toBoolean())
        val entry = listed["entries"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject
        assertEquals("the grant is the first row", "/folders/notes", entry["path"]?.jsonPrimitive?.content)
        assertEquals(true, entry["isDirectory"]?.jsonPrimitive?.content?.toBoolean())

        val read = result(model, "read")
        assertEquals(true, read["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("日语学习：每天十分钟。", read["content"]?.jsonPrimitive?.content)
        assertEquals("the adapter reached the one backend", 1, folders.readCalls)
    }

    @Test
    fun aRevokedGrantIsRefusedOnTheNextDispatcherCallBeforeTheProvider() {
        val folders = MockFolders().apply { grant() }
        val sandbox = FolderSandbox(MikaFolderFiles(FileSandbox(folders, folders)))
        folders.revoke("notes")
        val model = Script(
            listOf(
                reply(call("list", "list_folder_files", """{}""")),
                reply(call("read", "read_file", """{"path":"/folders/notes/study.md"}""")),
                text("读不到"),
            ),
        )
        run(model, sandbox)

        val read = result(model, "read")
        assertEquals(false, read["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("folder_access_denied", read["error"]?.jsonPrimitive?.content)
        assertEquals("nothing reached the provider after revocation", 0, folders.readCalls)
    }

    @Test
    fun aStaleRevisionDoesNotOverwriteTheFile() {
        val folders = MockFolders().apply { grant() }
        val sandbox = FolderSandbox(MikaFolderFiles(FileSandbox(folders, folders), FileWriteApproval { true }))
        val model = Script(
            listOf(
                reply(call("list", "list_folder_files", """{}""")),
                reply(
                    call(
                        "write", "write_file",
                        """{"path":"/folders/notes/study.md","content":"覆盖","expectedSha256":"0000"}""",
                    ),
                ),
                text("没写"),
            ),
        )
        run(model, sandbox)

        val write = result(model, "write")
        assertEquals(false, write["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("file_changed", write["error"]?.jsonPrimitive?.content)
        assertEquals("the provider was asked and refused", 1, folders.writeCalls)
        assertEquals("the old bytes are untouched", "日语学习：每天十分钟。", folders.files["/folders/notes/study.md"]!!.toString(Charsets.UTF_8))
    }

    @Test
    fun anAdapterWithoutTheRunsApprovalFailsClosed() {
        val folders = MockFolders().apply { grant() }
        val adapter = MikaFolderFiles(FileSandbox(folders, folders))
        val error = runCatching {
            adapter.write("/folders/notes/study.md", "新内容".toByteArray(), expectedHash = null, append = false)
        }.exceptionOrNull()
        assertTrue("an adapter with no owner card must refuse", error is SandboxError)
        assertEquals("write_not_approved", (error as SandboxError).code)
        assertEquals("nothing was written", 0, folders.writeCalls)
    }
}
