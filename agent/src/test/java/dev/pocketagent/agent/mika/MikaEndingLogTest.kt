package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.display.DisplayPlanningView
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
 * F12: every Mika ending leaves one logcat line naming the ending, the last action and the engine's reason.
 *
 * On vivo a task ended 4.5 s after its first step and the release build's journal was unreadable, so there was
 * nothing to learn from. The line is identity only — action id/kind, status, reason, rule — never screen text.
 */
class MikaEndingLogTest {

    private val display = 6
    private val pkg = "com.android.settings"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 4, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "关于手机", pkg = pkg, windowId = 4,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    private class Script(private val calls: List<Part.ToolCall?>, private val answer: String? = null) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            val call = calls.getOrNull(turn++)
            return if (call == null) {
                ModelReply(listOf(Part.Text(answer ?: "完成")), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(call), StopReason.ToolUse, null)
            }
        }
    }

    private fun options(world: MikaCardLedgerTest.World, model: ChatModel) = MikaRun.Options(
        runId = "run-log", goal = "查看版本", app = "设置", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 3,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
    )

    private suspend fun endingLines(block: suspend () -> Unit): List<String> {
        val lines = mutableListOf<String>()
        DisplayPlanningView.logger = { if (it.startsWith("mika-end")) lines += it }
        try {
            block()
        } finally {
            DisplayPlanningView.logger = {}
        }
        return lines
    }

    @Test
    fun aDoneRunLogsOneLineWithItsEnding() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val lines = endingLines {
            MikaRun(options(world, Script(emptyList())), TaskRunLedger()).runInline()
        }
        assertEquals("exactly one ending line", 1, lines.size)
        val line = lines.single()
        assertTrue(line, "ending=done" in line && "engineReason=none" in line && "rule=none" in line)
        assertTrue(line, "lastAction=none" in line)
    }

    @Test
    fun anEngineRefusalAndAFailedEndingBothNameTheActionAndTheReason() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val model = Script(
            listOf(
                Part.ToolCall("call-open", "phone_launch_app", """{"package":"com.android.settings"}"""),
                Part.ToolCall("call-stop", "end_not_done", """{"message":"打不开"}"""),
            ),
        )
        val lines = endingLines {
            MikaRun(options(world, model), TaskRunLedger()).runInline()
        }
        val line = lines.single()
        assertTrue(line, "ending=failed" in line)
        assertTrue("the last tool/action is named", "lastTool=call-stop/end_not_done" in line)
        assertTrue("the engine's own reason is named", "engineReason=打不开" in line)
        assertTrue("the rule is the loop's own kind", "rule=" in line)
        assertTrue("no screen words in the line", "关于手机" !in line)
    }
}
