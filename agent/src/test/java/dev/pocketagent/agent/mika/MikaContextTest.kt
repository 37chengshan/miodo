package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1/C7 and C4/C6 on the Mika path: the conversation's earlier turns and the phone's app list reach the model.
 *
 * On vivo, "现在再试一下" got "which task?" because the Mika run started from one sentence, and "看看淘宝" was
 * answered with "Taobao is not installed" because the app list the old planner sends was never passed. Both are
 * AgentLoop inputs; these tests read the actual request the model receives.
 */
class MikaContextTest {

    private val display = 5
    private val pkg = "com.taobao.taobao"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 3, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "首页", pkg = pkg, windowId = 3,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    private class Capturing : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        var system: String? = null
        var messages: List<Message>? = null

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            this.system = system
            this.messages = messages
            return ModelReply(listOf(Part.Text("好的")), StopReason.EndTurn, null)
        }
    }

    private fun options(
        world: MikaCardLedgerTest.World,
        model: ChatModel,
        goal: String,
        priorTurns: List<Turn> = emptyList(),
        installed: List<Pair<String, String>> = emptyList(),
    ) = MikaRun.Options(
        runId = "run-context", goal = goal, app = "淘宝", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 8,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
        priorTurns = priorTurns,
        installedApps = installed,
    )

    private fun texts(messages: List<Message>) =
        messages.flatMap { m -> m.parts.filterIsInstance<Part.Text>().map { it.text } }

    @Test
    fun theEarlierExchangesAreInTheFirstRequestAndTheGoalIsExact() = runBlocking {
        val model = Capturing()
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val prior = listOf(
            Turn(userText = "打开 Notion", outcome = "已打开，并整理了笔记", status = "succeeded"),
        )
        val goal = "现在再试一下"
        MikaRun(options(world, model, goal, prior), TaskRunLedger()).runInline()

        val sent = texts(model.messages!!)
        assertTrue("the previous exchange is replayed: $sent", sent.any { "打开 Notion" in it })
        assertTrue("and its reply: $sent", sent.any { "整理了笔记" in it })
        assertEquals("the goal itself is one message, byte for byte", 1, sent.count { it == goal })
    }

    @Test
    fun aLongHistoryNeverCompressesTheCurrentGoalAway() = runBlocking {
        val model = Capturing()
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val prior = listOf(Turn(userText = "旧".repeat(20_000), outcome = "旧答".repeat(20_000), status = "succeeded"))
        val goal = "打开它"
        MikaRun(options(world, model, goal, prior), TaskRunLedger()).runInline()

        val sent = texts(model.messages!!)
        assertEquals("the current goal is pinned", 1, sent.count { it == goal })
    }

    @Test
    fun theInstalledAppListIsInTheSystemPromptWithEveryApp() = runBlocking {
        val model = Capturing()
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        // 60 Latin-labelled apps sort before 淘宝 in UTF-16; the old 40-line cap is what made the model deny it.
        val apps = (1..60).map { "com.latin.$it" to "App $it" } +
            listOf("com.taobao.taobao" to "淘宝", "com.tencent.mm" to "微信")
        MikaRun(options(world, model, "看看淘宝", installed = apps), TaskRunLedger()).runInline()

        val system = model.system!!
        assertTrue("the list is in the model's prompt: $system", "淘宝 = com.taobao.taobao" in system)
        assertTrue("and 微信 too", "微信 = com.tencent.mm" in system)
        assertTrue("no count cap is applied", "App 60 = com.latin.60" in system)
    }
}
