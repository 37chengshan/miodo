package dev.pocketagent.agent.mika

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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review #3 (c), end to end: after `phone_launch_app` switches, the run reads the *new* engine's screen.
 *
 * The port rebind alone would not be enough — `MikaRun` also had to stop using the session's captured
 * `options.observe` lambda for every later read. This model launches into a new app, then observes; the tool
 * result must describe the new app, not the one the run left.
 */
class MikaSwitchObservationTest {

    private val display = 7

    private fun screen(label: String, pkg: String) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = label, pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    private class LaunchThenRead(private val target: String) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        val sent = mutableListOf<List<Message>>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            sent += messages
            turn++
            val call = when (turn) {
                1 -> Part.ToolCall("call-open", "phone_launch_app", """{"package":"$target"}""")
                2 -> Part.ToolCall("call-read", "phone_observe", "{}")
                else -> null
            }
            return if (call == null) {
                ModelReply(listOf(Part.Text("完成")), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(call), StopReason.ToolUse, null)
            }
        }
    }

    @Test
    fun afterASwitchTheNextReadComesFromTheNewAppsEngine() = runBlocking {
        val old = MikaCardLedgerTest().world().apply { current = screen("旧屏", "com.jingdong.app.mall") }
        val next = MikaCardLedgerTest().world().apply { current = screen("新屏", "com.taobao.taobao") }
        val model = LaunchThenRead("com.taobao.taobao")
        val run = MikaRun(
            MikaRun.Options(
                runId = "run-switch", goal = "换到淘宝", app = "京东", pkg = "com.jingdong.app.mall",
                mode = "Auto", displayId = display, approvals = "ask", taskRowId = 21,
                model = model, capabilities = model.capabilities,
                observe = { old.current!! },
                bindsTo = { it.displayId == display },
                clock = { old.wall },
                engine = old.engine,
                launchApp = { _, _ -> true },
                rebuildEngineFor = { next.engine },
            ),
            TaskRunLedger(),
        ).runInline()

        val results = model.sent.last().flatMap { it.parts.filterIsInstance<Part.ToolResult>() }
        assertTrue(
            "the read after the switch must be the new app's screen, not the old one: ${results.map { it.content }}",
            results.any { "新屏" in it.content },
        )
        assertTrue("and not the screen the run left", results.none { "旧屏" in it.content })
    }
}
