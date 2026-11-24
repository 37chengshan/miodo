package dev.pocketagent.agent.display

import dev.pocketagent.agent.knowledge.AppNameResolver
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
 * TOOLS-1124 §2: `list_apps` and `open_app`, answered where they can be answered.
 *
 * Neither is an action on the screen: one reads the phone's package list, the other starts an app on the task's own
 * display. Both need the *planner* to tell the model the result before it decides what to do next, so they are
 * answered inside the planner and the model is asked again — the loop keeps its one-tool-call shape, and a turn that
 * only asked a question does not cost the run a step on a screen nothing changed.
 *
 * `open_app` is the one the loop long refused on purpose. tt's decision (2026-11-24) is that a task may open another
 * app mid-run; the limits that made it safe stay: the package must be installed and not blocklisted, the launch goes
 * to the *task's* display (never the owner's), and a refusal is reported to the model instead of being retried.
 */
class AppToolsInPlannerTest {

    private val apps = listOf(
        AppNameResolver.InstalledApp("com.tencent.mm", "微信"),
        AppNameResolver.InstalledApp("notion.id", "Notion"),
        AppNameResolver.InstalledApp("com.taobao.taobao", "淘宝"),
    )

    /** Answers a scripted list of turns and records every request. */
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

    private fun called(name: String, args: String) = Turn(
        null, null, listOf(ToolCall("c1", name, args)), StopReason.ToolUse, Usage(1, 1, 0, 0), 1,
    )

    private fun answered() = called("tap", """{"ref":"n0-1"}""")

    private val nodes = listOf(PlanningNode("n0-1", dev.pocketagent.contracts.ElementRole.BUTTON, "Search"))

    private fun planner(
        client: ChatClient,
        apps: List<AppNameResolver.InstalledApp>? = this.apps,
        open: ((String) -> Boolean)? = { true },
    ) = ModelDisplayPlanner(
        client = client, model = "m", language = "zh",
        installedApps = apps?.let { list -> { list } },
        openApp = open,
    )

    @Test
    fun `list_apps answers with the installed apps and the model is asked again`() = runBlocking {
        val client = Scripted(called("list_apps", "{}"), answered())

        val tool = planner(client).next("find the notes app", nodes, emptyList())

        // Two calls: the question, then the action. The loop sees one tool.
        assertEquals(2, client.requests.size)
        assertTrue(tool is DisplayTool.Tap)
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the answer must name the app: $second", second.contains("微信 = com.tencent.mm"))
        assertTrue("and say what it is: $second", second.contains("list_apps"))
    }

    @Test
    fun `list_apps takes a query and caps the answer`() = runBlocking {
        val client = Scripted(called("list_apps", """{"query":"淘"}"""), answered())

        planner(client).next("find taobao", nodes, emptyList())

        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue(second.contains("淘宝 = com.taobao.taobao"))
        assertFalse("a query for 淘 must not also answer with WeChat", second.contains("com.tencent.mm"))
    }

    @Test
    fun `open_app launches the named package and reports it`() = runBlocking {
        val launched = mutableListOf<String>()
        val client = Scripted(called("open_app", """{"package":"notion.id"}"""), answered())

        val tool = planner(client, open = { launched += it; true }).next("sort the notes", nodes, emptyList())

        assertEquals(listOf("notion.id"), launched)
        assertTrue(tool is DisplayTool.Tap)
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the model must be told it opened: $second", second.contains("notion.id"))
    }

    @Test
    fun `open_app refuses a package that is not installed`() = runBlocking {
        val launched = mutableListOf<String>()
        val client = Scripted(called("open_app", """{"package":"com.not.installed"}"""), answered())

        planner(client, open = { launched += it; true }).next("sort the notes", nodes, emptyList())

        // Not launched, and the model is told why, so it can ask or pick another app instead of retrying the same id.
        assertTrue("nothing may be launched for a package that is not on the phone", launched.isEmpty())
        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the refusal must be explained: $second", second.contains("com.not.installed"))
    }

    @Test
    fun `open_app reports a failed launch instead of pretending`() = runBlocking {
        val client = Scripted(called("open_app", """{"package":"notion.id"}"""), answered())

        planner(client, open = { false }).next("sort the notes", nodes, emptyList())

        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("a launch that did not happen must say so: $second", second.contains("notion.id"))
        assertTrue(second.contains("not", ignoreCase = true))
    }

    @Test
    fun `a host with no app list answers unavailable rather than empty`() = runBlocking {
        val client = Scripted(called("list_apps", "{}"), answered())

        planner(client, apps = null).next("what is installed", nodes, emptyList())

        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        // "no apps" and "this host cannot see apps" are different answers; saying the first when it is the second is
        // the C4 failure all over again.
        assertTrue(second.contains("list_apps"))
        assertTrue("must not claim the phone has none: $second", !second.contains("no apps installed"))
    }

    @Test
    fun `a host that cannot open apps says so and does not invent a launch`() = runBlocking {
        val client = Scripted(called("open_app", """{"package":"notion.id"}"""), answered())

        planner(client, open = null).next("sort the notes", nodes, emptyList())

        val second = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue(second.contains("open_app"))
    }

    @Test
    fun `the model is asked at most twice per turn`() = runBlocking {
        // A model that keeps asking for the app list must not be able to spend the run's budget in one step.
        val client = Scripted(called("list_apps", "{}"), called("list_apps", "{}"), called("list_apps", "{}"))

        val tool = planner(client).next("what is installed", nodes, emptyList())

        assertEquals("one answer, not an endless loop", 2, client.requests.size)
        assertEquals("the loop gets a wait, which costs a step and is visible", DisplayTool.Wait, tool)
    }

    @Test
    fun `the app tools are in the loop vocabulary`() {
        // Unlike the first version of this loop, where open_app was deliberately absent, both are part of the
        // vocabulary now (tt, 2026-11-24). The safety moved to the gate and the launch path, not to absence.
        val names = ModelDisplayPlanner.TOOLS.map { it.name }

        assertTrue(names.contains("list_apps"))
        assertTrue(names.contains("open_app"))
    }

    @Test
    fun `open_app launches an app the phone list knows`() {
        // The control case for the not-installed guard: a package that IS in the list reaches the seam. (The
        // blocklist itself is the device layer's rule and is tested there; the planner must not duplicate it, or the
        // two would drift.)
        val launched = mutableListOf<String>()
        val client = Scripted(called("open_app", """{"package":"com.tencent.mm"}"""), answered())

        runBlocking {
            planner(client, open = { launched += it; true }).next("send it", nodes, emptyList())
        }

        assertEquals(listOf("com.tencent.mm"), launched)
    }
}
