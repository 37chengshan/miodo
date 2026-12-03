package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.display.OwnerAnswer
import dev.pocketagent.agent.display.WaitForOwner
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.obstacle.HumanReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2 (11-29 emulator walk): an owner who answers in Miodo has put Miodo in front of the app the run was on.
 *
 * The SMS run asked "要我现在再次发送吗?", the owner tapped 再次发送 in Miodo, and the next reads found no app
 * window: the guard ended the run as app_closed_by_system ("信息 被系统关掉了") while Messages sat untouched behind
 * Miodo. An answer that lets the run carry on must hand the front back to the app it was on.
 */
class MikaOwnerReturnTest {

    private val pkg = "com.jingdong.app.mall"

    private fun appScreen(display: Int) = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.BUTTON, label = "发送", pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /** Miodo in front: the capture has no app window that is not ours. */
    private fun miodoInFront(display: Int) = Observation(
        taskId = "t", epoch = 1, capturedAt = 2_000, generation = 2, displayId = display,
        windows = emptyList(), elements = emptyList(),
    )

    /** Opens the phone group on the app already in front, asks, then concludes. */
    private class OpenAskConclude(private val pkg: String) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            turn++
            val call = when (turn) {
                1 -> Part.ToolCall("call-open", "phone_launch_app", """{"package":"$pkg"}""")
                2 -> Part.ToolCall("call-ask", "ask_user", """{"prompt":"要我现在再次发送吗？","options":["再次发送","先不要发"]}""")
                else -> null
            }
            return if (call == null) ModelReply(listOf(Part.Text("好的")), StopReason.EndTurn, null)
            else ModelReply(listOf(call), StopReason.ToolUse, null)
        }
    }

    /** The owner answers in Miodo: while the card is up, Miodo is what the screen shows. */
    private class AnswerInMiodo(
        private val answer: OwnerAnswer?,
        private val miodoFront: () -> Unit,
    ) : WaitForOwner {
        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? =
            answer.also { miodoFront() }
        override suspend fun ask(question: String, timeoutMs: Long, choices: List<String>): OwnerAnswer? =
            answer.also { miodoFront() }
        override suspend fun takeOver(reason: HumanReason?, detail: String?, timeoutMs: Long): OwnerAnswer? =
            answer.also { miodoFront() }
    }

    private fun run(
        answer: OwnerAnswer?, returned: MutableList<String>, goal: String = "查看京东的商品价格",
    ): Pair<MikaTaskState, MikaCardLedgerTest.World> {
        val display = 0
        val world = MikaCardLedgerTest().world().apply { current = appScreen(display) }
        val wait = AnswerInMiodo(answer) { world.current = miodoInFront(display) }
        val options = MikaRun.Options(
            runId = "run-return", goal = goal, app = "京东", pkg = pkg,
            mode = "Foreground", displayId = display, approvals = "ask", taskRowId = 12,
            model = OpenAskConclude(pkg), capabilities = OpenAskConclude(pkg).capabilities,
            observe = { world.current!! },
            bindsTo = { it.displayId == display },
            clock = { world.wall },
            engine = world.engine,
            waitForOwner = wait,
            returnToApp = { p -> returned += p; world.current = appScreen(display); true },
        )
        val ending = runBlocking { MikaRun(options, TaskRunLedger()).runInline() }
        return ending.status to world
    }

    @Test
    fun anAnswerGivenInMiodoBringsBackTheAppTheRunWasOn() {
        val returned = mutableListOf<String>()
        val (status, _) = run(OwnerAnswer.Said("再次发送"), returned)
        assertEquals("the app the question was asked on comes back before the run goes on", listOf(pkg), returned)
        assertTrue("and the run concludes instead of ending as app closed: $status", status is MikaTaskState.Succeeded)
    }

    @Test
    fun returningFromAQuestionDoesNotCountAsSendingAnSms() {
        val returned = mutableListOf<String>()
        val (status, world) = run(OwnerAnswer.Said("再次发送"), returned, goal = "给 5551234 发短信")
        assertEquals(listOf(pkg), returned)
        assertEquals("send_unconfirmed", (status as MikaTaskState.Failed).reason)
        assertTrue(world.prepared.isEmpty())
    }

    @Test
    fun noAnswerMeansNothingToReturnTo() {
        val returned = mutableListOf<String>()
        run(null, returned)
        assertEquals("a timed-out question ends the run; nothing is brought back", emptyList<String>(), returned)
    }
}
