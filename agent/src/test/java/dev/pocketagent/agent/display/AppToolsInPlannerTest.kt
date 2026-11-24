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

    /** A client that answers one action, for tests that only read the offered tool list. */
    private fun disabledClient(): Scripted = Scripted(answered())

    /**
     * The tool names a request actually offered.
     *
     * Read off the recorded [ChatRequest] rather than from `TOOLS`, because whether `open_app` is announced is a
     * decision the request makes (`ModelDisplayPlanner.offered`): asserting on the static list would test the wrong
     * thing and pass even when the request still announced it.
     */
    private fun offeredNames(client: Scripted, openApp: ((String) -> Boolean)?): List<String> {
        val planner = ModelDisplayPlanner(client = client, model = "m", language = "zh", openApp = openApp)
        runBlocking { planner.next("anything", nodes, emptyList()) }
        return client.requests.first().tools.map { it.name }
    }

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
    fun `open_app launches the named package and ends the turn`() = runBlocking {
        val launched = mutableListOf<String>()
        val client = Scripted(called("open_app", """{"package":"notion.id"}"""), answered())

        val tool = planner(client, open = { launched += it; true }).next("sort the notes", nodes, emptyList())

        assertEquals(listOf("notion.id"), launched)
        // The model is not told in words: it is told by the next observation, which is the opened app's own screen.
        assertEquals("no second question against the old screen", 1, client.requests.size)
        assertEquals("and no action from this turn", DisplayTool.AppOpened("Notion"), tool)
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
    fun `list_apps then open_app ends the turn at the open`() = runBlocking {
        // Find the package, open the app — and stop. The action that follows belongs to the *new* app's screen, which
        // this step has never read; asking again here would be answered against the old screen's nodes.
        val client = Scripted(
            called("list_apps", """{"query":"notion"}"""),
            called("open_app", """{"package":"notion.id"}"""),
            answered(),
        )

        val tool = planner(client).next("sort the notes", nodes, emptyList())

        assertEquals("ask, then open: no third call", 2, client.requests.size)
        assertEquals("the turn is the opening, not an action on a stale screen", DisplayTool.AppOpened("Notion"), tool)
        // The first answer still chains: a list_apps result is information about the phone, not about the screen.
        assertTrue(client.requests[1].messages.size > client.requests[0].messages.size)
    }

    @Test
    fun `four list_apps calls in a row stop after three and say why`() = runBlocking {
        // A model that keeps asking must not spend the run's budget in one step, and the last word has to be an
        // answer rather than silence: "you asked three times" is what makes the next turn different.
        val client = Scripted(
            called("list_apps", "{}"), called("list_apps", "{}"),
            called("list_apps", "{}"), called("list_apps", "{}"), called("list_apps", "{}"),
        )

        // One planner for both turns: the reminder lives on the instance, which is the one the loop keeps — a fresh
        // planner per call would be a different object with nothing to remember.
        val one = planner(client)
        val tool = one.next("what is installed", nodes, emptyList())

        assertEquals("one answer chain, not an endless loop", 4, client.requests.size)
        assertEquals("the loop gets a wait after the budget is spent", DisplayTool.Wait, tool)
        // The refusal travels with the *next* turn, the same channel the reply reminder uses: a request carrying only
        // a refusal would be the fourth call this cap exists to prevent.
        val beforeSecond = client.requests.size
        one.next("what is installed", nodes, emptyList())
        // The sentence rides in the *first* request of the next turn — the channel `takeReminder` uses — so it is in
        // that request's text rather than in the answer to whatever the model asks next.
        val firstOfNextTurn = (client.requests[beforeSecond].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue(
            "the model is told the budget is spent: $firstOfNextTurn",
            firstOfNextTurn.contains("the limit") && firstOfNextTurn.contains("Do not ask again"),
        )
    }

    @Test
    fun `the third ask still gets a real answer`() = runBlocking {
        // Three answers are the budget, and the cap must not be reached one call early. Three list_apps calls earn
        // three real lists; the fourth question is where the sentence about the limit appears.
        val client = Scripted(
            called("list_apps", "{}"), called("list_apps", "{}"), called("list_apps", "{}"),
            called("list_apps", "{}"), called("list_apps", "{}"), answered(),
        )

        planner(client).next("what is installed", nodes, emptyList())

        assertEquals("three answers, then the cap: 1 + 3", 4, client.requests.size)
        val third = (client.requests[3].messages.last() as dev.pocketagent.llm.Message.User).parts
            .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
        assertTrue("the third answer is a real list, not a refusal: $third", third.contains("apps"))
    }

    @Test
    fun `open_app is not offered when the host cannot launch`() {
        // A tool whose only answer is "unavailable here" costs a turn to learn. list_apps stays: reading the list is a
        // fact even when nothing here can open one.
        val names = offeredNames(disabledClient(), openApp = null)

        assertTrue("reading the list is still useful: $names", names.contains("list_apps"))
        assertTrue("announcing an unusable launch is not: $names", !names.contains("open_app"))
    }

    @Test
    fun `open_app is offered when the host can launch`() {
        val names = offeredNames(disabledClient(), openApp = { true })

        assertTrue(names.contains("open_app"))
    }

    @Test
    fun `a successful open stops the turn instead of planning against the old screen`() = runBlocking {
        // The review's finding: after open_app succeeds, the answer was appended to the request built from the OLD
        // observation, the model was asked again inside the same step, and it would pick a tap on the old screen's
        // nodes — whose refs, stamp and package all describe the app that is no longer in front. The turn must end
        // there; the loop's next read is the new app.
        val client = Scripted(called("open_app", """{"package":"notion.id"}"""), answered())
        val launched = mutableListOf<String>()

        val tool = planner(client, open = { launched += it; true }).next("sort the notes", nodes, emptyList())

        assertEquals(listOf("notion.id"), launched)
        assertEquals("one call only: no second question against the old screen", 1, client.requests.size)
        assertEquals("the turn is the opening, not the action the model had queued", DisplayTool.AppOpened("Notion"), tool)
    }

    @Test
    fun `a failed open still asks again with the refusal`() = runBlocking {
        // A refusal is information the model needs in the same step: it can pick another app or ask the owner, and
        // nothing on the screen has changed, so the request it is given is still accurate.
        val client = Scripted(called("open_app", """{"package":"com.not.installed"}"""), answered())

        val tool = planner(client).next("sort the notes", nodes, emptyList())

        assertEquals("the refusal earns one more question", 2, client.requests.size)
        assertTrue("and the second turn can act: $tool", tool is DisplayTool.Tap)
    }

    @Test
    fun `a blocked app is refused before the seam is asked`() = runBlocking {
        // bank / wallet / password manager. The seam must not even be called: whether it would refuse is another
        // layer's business, and a refusal that depends on that layer is one refactor away from being lost.
        listOf(
            "com.icbc" to "工商银行",
            "com.eg.android.AlipayGphone" to "支付宝",
            "com.onepassword.android" to "1Password",
        ).forEach { (pkg, label) ->
            val launched = mutableListOf<String>()
            val client = Scripted(called("open_app", """{"package":"$pkg"}"""), answered())
            val apps = listOf(AppNameResolver.InstalledApp(pkg, label))

            planner(client, apps = apps, open = { launched += it; true })
                .next("open it", nodes, emptyList())

            assertTrue("$label must never reach the launch seam", launched.isEmpty())
            val answer = (client.requests[1].messages.last() as dev.pocketagent.llm.Message.User).parts
                .filterIsInstance<dev.pocketagent.llm.Part.Text>().joinToString("") { it.text }
            assertTrue("the refusal is stated as final: $answer", answer.contains("cannot be opened"))
            assertTrue("and invites no retry: $answer", !answer.contains("try again"))
        }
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
