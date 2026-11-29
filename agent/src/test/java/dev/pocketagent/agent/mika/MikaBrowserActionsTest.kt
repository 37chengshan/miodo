package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.action.ApprovalSettings
import com.wangzan101.mika.core.agent.AgentLoop
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.knowledge.Link
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.uistate.ActionResult as MikaActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import dev.pocketagent.agent.files.FileSandbox
import dev.pocketagent.agent.mika.capabilities.BrowserPageSources
import dev.pocketagent.agent.mika.capabilities.BrowserScreenPort
import dev.pocketagent.agent.mika.capabilities.MikaBrowserActions
import dev.pocketagent.agent.mika.capabilities.MikaFolderFiles
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lane C3: the browser App route must be backed by the host's system-intent gate, and a multi-page answer must be
 * able to name the pages that actually opened.
 *
 * Red before: `GateScreenPort.openLink` is the `ScreenPort` default `unsupported`; `phone_open_link` is hidden
 * behind `deepLinks` and had no host mapping. Text sharing is the same shape and is hidden until Lane B's approved
 * commit exists. Downloads have no built-in browser in this build; the browser App writes them where the owner's
 * granted folder can read them, which is exercised through C2's adapter.
 */
class MikaBrowserActionsTest {

    /** The product port delegates everything; only the two browser hand-offs are replaced by the adapter. */
    private class FakeBrowserScreen : ScreenPort {
        var pkg: String? = "dev.pocketagent.appui.proto"
        var elements: List<UiElement> = emptyList()

        override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(
            snapshotId = "s0", packageName = pkg, elements = elements, width = 1080, height = 2400,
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
        override suspend fun openApp(packageName: String, cold: Boolean): MikaActionResult {
            pkg = packageName
            return MikaActionResult.Ok(changed = null)
        }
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

    private fun run(model: Script, tools: ToolDispatcher): Unit = runBlocking {
        AgentLoop(model, tools, "BASE", maxSteps = 12, approvals = ApprovalSettings { true }).run("看两页")
        Unit
    }

    private fun launch(pkg: String) = reply(call("launch", "phone_launch_app", """{"package":"$pkg"}"""))

    private fun browserSnapshot(pkg: String, url: String?): ScreenSnapshot = ScreenSnapshot(
        snapshotId = "s-url",
        packageName = pkg,
        elements = listOfNotNull(
            url?.let {
                UiElement(
                    ref = "e1", role = "EditText", name = it, centerX = 540, centerY = 80,
                    bounds = listOf(0, 0, 1080, 160), resourceId = "com.android.chrome:id/url_bar",
                    clickable = true, editable = true, scrollable = false,
                )
            },
        ),
        width = 1080,
        height = 2400,
    )

    @Test
    fun browserPagesAreReadFromTheUrlBarAndConsecutiveDuplicatesCollapse() {
        val seen = BrowserPageSources(clock = { 1_000L })
        assertNull("a placeholder is not a page", seen.record(browserSnapshot("com.android.chrome", null)))
        assertNull(
            "a placeholder row is not a page",
            seen.record(browserSnapshot("com.android.chrome", "Search or type URL")),
        )
        assertEquals(
            "the first real address is recorded",
            "https://one.example/page",
            seen.record(browserSnapshot("com.android.chrome", "https://one.example/page"))?.url,
        )
        assertNull(
            "the same page looked at again adds nothing",
            seen.record(browserSnapshot("com.android.chrome", "https://one.example/page")),
        )
        assertEquals(
            "the second page is a new source",
            "https://two.example/page",
            seen.record(browserSnapshot("com.android.chrome", "https://two.example/page"))?.url,
        )
        assertEquals(
            "two pages, in the order they were shown",
            listOf("https://one.example/page", "https://two.example/page"),
            seen.sources.map { it.url },
        )
    }

    @Test
    fun aDecoratedSnapshotRecordsTheBrowsersUrlBarSource() = runBlocking {
        val screen = FakeBrowserScreen().apply {
            pkg = "com.android.chrome"
            elements = browserSnapshot("com.android.chrome", "https://one.example/page").elements
        }
        val actions = MikaBrowserActions(open = { _, _ -> MikaActionResult.Ok() })
        val port = BrowserScreenPort(screen, actions)
        port.snapshot()
        assertEquals(
            "the source is read from the same read the model gets",
            listOf("https://one.example/page"),
            port.sources.map { it.url },
        )
        assertTrue("the snapshot did not invent an open action", actions.sources.isEmpty())
        assertEquals("com.android.chrome", port.sources.single().packageName)
    }

    @Test
    fun twoPagesOpenThroughTheTaskDisplayHostAndTheirRealSourcesAreKept() {
        val screen = FakeBrowserScreen()
        val dispatched = mutableListOf<Pair<String, String>>()
        val actions = MikaBrowserActions(open = { url, pkg ->
            dispatched += url to pkg
            screen.pkg = "com.android.chrome"
            MikaActionResult.Ok(changed = null)
        })
        val decorated = BrowserScreenPort(screen, actions)
        val tools = toolDispatcher(decorated, deepLinks = true)
        tools.allowLinks(
            listOf(
                Link("one", "https://one.example/page", "com.android.chrome"),
                Link("two", "https://two.example/page", "com.android.chrome"),
            ),
        )
        val model = Script(
            listOf(
                launch("com.android.chrome"),
                reply(call("one", "phone_open_link", """{"uri":"https://one.example/page","package":"com.android.chrome"}""")),
                reply(call("two", "phone_open_link", """{"uri":"https://two.example/page","package":"com.android.chrome"}""")),
                text("两页都看完了"),
            ),
        )
        run(model, tools)

        assertEquals(
            "both URLs and their browsers are handed to the task-display host in order",
            listOf(
                "https://one.example/page" to "com.android.chrome",
                "https://two.example/page" to "com.android.chrome",
            ),
            dispatched,
        )
        assertEquals(
            "only pages that really opened are recorded as sources",
            listOf("https://one.example/page", "https://two.example/page"),
            actions.sources.map { it.url },
        )
        assertEquals("the first page is a real success", true, result(model, "one")["ok"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("the second page is a real success", true, result(model, "two")["ok"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun openLinkRefusesWhenTheNamedBrowserIsNotInFront() = runBlocking {
        val screen = FakeBrowserScreen()
        val actions = MikaBrowserActions(open = { _, _ ->
            screen.pkg = "com.other.browser"
            MikaActionResult.Ok(changed = null)
        })
        val decorated = BrowserScreenPort(screen, actions)
        val result = decorated.openLink(null, "https://one.example/page", "com.android.chrome")
        assertTrue("the mismatch is a failure, not a silent success", result is MikaActionResult.Failed)
        assertEquals("opened_elsewhere", (result as MikaActionResult.Failed).reason)
        assertTrue("a page that opened elsewhere is not a source", actions.sources.isEmpty())
    }

    @Test
    fun shareTextIsMappedOnlyWhenTheHostSuppliesTheApprovedPath() {
        val screen = FakeBrowserScreen()
        val noShare = BrowserScreenPort(screen, MikaBrowserActions(open = { _, _ -> MikaActionResult.Ok() }))
        assertFalse("without a host share callback the tool must stay hidden", noShare.supportsShareText)

        var shared: Pair<String, String>? = null
        val actions = MikaBrowserActions(
            open = { _, _ -> MikaActionResult.Ok() },
            share = { pkg, text ->
                shared = pkg to text
                screen.pkg = pkg
                MikaActionResult.Ok(changed = null)
            },
        )
        val decorated = BrowserScreenPort(screen, actions)
        assertTrue("with the callback the tool is backed", decorated.supportsShareText)
        val tools = toolDispatcher(decorated, deepLinks = false)
        val model = Script(
            listOf(
                launch("com.tencent.mm"),
                reply(call("share", "phone_share_text", """{"package":"com.tencent.mm","text":"给主人的摘要"}""")),
                text("分享页已打开"),
            ),
        )
        run(model, tools)

        assertEquals(
            "the text and recipient reach the host's task-display share path unchanged",
            "com.tencent.mm" to "给主人的摘要",
            shared,
        )
        assertEquals("the share tool reports only the hand-off", true, result(model, "share")["ok"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test
    fun aBrowserDownloadIsReadableThroughTheGrantedDownloadsFolder() {
        val folders = MikaFolderFilesTest.MockFolders().apply {
            grant("Downloads")
            files["/folders/Downloads/report.txt"] = "下载回来的报告正文".toByteArray()
        }
        val folderSandbox = MikaFolderFilesTest.FolderSandbox(
            MikaFolderFiles(FileSandbox(folders, folders)),
        )
        val screen = FakeBrowserScreen()
        val actions = MikaBrowserActions(open = { _, _ ->
            screen.pkg = "com.android.chrome"
            MikaActionResult.Ok(changed = null)
        })
        val decorated = BrowserScreenPort(screen, actions)
        val tools = toolDispatcher(decorated, deepLinks = true, sandbox = folderSandbox)
        tools.allowLinks(listOf(Link("report", "https://example.com/report", "com.android.chrome")))
        val model = Script(
            listOf(
                launch("com.android.chrome"),
                reply(call("open", "phone_open_link", """{"uri":"https://example.com/report","package":"com.android.chrome"}""")),
                reply(call("list", "list_folder_files", """{"path":"/folders/Downloads"}""")),
                reply(call("read", "read_file", """{"path":"/folders/Downloads/report.txt"}""")),
                text("报告读完了"),
            ),
        )
        run(model, tools)

        val listed = result(model, "list")
        assertEquals("the browser's download is visible in the granted folder", true, listed["ok"]?.jsonPrimitive?.content?.toBoolean())
        val entries = listed["entries"] as JsonArray
        assertTrue(
            "the downloaded file has a row: ${listed["entries"]}",
            entries.any { it.jsonObject["path"]?.jsonPrimitive?.content == "/folders/Downloads/report.txt" },
        )
        val read = result(model, "read")
        assertEquals("the downloaded bytes are readable through the same adapter", "下载回来的报告正文", read["content"]?.jsonPrimitive?.content)
        assertEquals("the opened page is still recorded as a source", "https://example.com/report", actions.sources.single().url)
    }
}
