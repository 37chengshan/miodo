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
import dev.pocketagent.agent.mikaEndingOf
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F2/F3 on the Mika path: the wait carries the concrete reason, and "handled it" on an unchanged screen is bounded.
 *
 * On vivo the card said only "this step needs you" (the engine's reason was lost), and pressing "handled it" on the
 * same popup brought the same card back. The old loop fixed both through its own [WaitForOwner] and
 * `MechanicalBudget`; this proves Mika's `hand_to_user` now goes through the same port and the same bound.
 */
class MikaOwnerHandoverTest {

    private val display = 7
    private val pkg = "com.android.settings"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "Wi-Fi", pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /** Records every wait the way EngineSession's own port does, including the gate's wire reason. */
    private class RecordingWait(private val answer: OwnerAnswer?) : WaitForOwner {
        data class Asked(val reason: HumanReason?, val question: String?, val timeoutMs: Long, val detail: String?)

        val asked = mutableListOf<Asked>()

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? {
            asked += Asked(reason, question, timeoutMs, null)
            return answer
        }

        override suspend fun await(
            reason: HumanReason?,
            question: String?,
            timeoutMs: Long,
            detail: String?,
        ): OwnerAnswer? {
            asked += Asked(reason, question, timeoutMs, detail)
            return answer
        }

        override suspend fun takeOver(reason: HumanReason?, detail: String?, timeoutMs: Long): OwnerAnswer? {
            asked += Asked(reason, null, timeoutMs, detail)
            return answer
        }
    }

    /**
     * Opens the phone group, reads one screen, then hands over on every following turn so the bound is reachable.
     */
    private class OpeningThenHandingOver(private val mode: Mode) : ChatModel {
        enum class Mode { Once, Forever }

        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        val calls = mutableListOf<List<Message>>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            calls += messages
            turn++
            val call = when {
                turn == 1 -> Part.ToolCall("call-open", "phone_launch_app", """{"package":"com.android.settings"}""")
                turn == 2 -> Part.ToolCall("call-read", "phone_observe", "{}")
                mode == Mode.Forever || turn == 3 ->
                    Part.ToolCall("call-hand-$turn", "hand_to_user", """{"reason":"login","message":"Please sign in"}""")
                else -> null
            }
            return if (call == null) {
                ModelReply(listOf(Part.Text("已登录")), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(call), StopReason.ToolUse, null)
            }
        }
    }

    private fun options(
        world: MikaCardLedgerTest.World,
        model: ChatModel,
        wait: WaitForOwner,
    ) = MikaRun.Options(
        runId = "run-owner", goal = "打开设置里的 Wi-Fi", app = "设置", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 5,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
        waitForOwner = wait,
    )

    @Test
    fun theWaitCarriesTheModelReasonAndQuestion() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = RecordingWait(OwnerAnswer.FinishedMyself)
        val run = MikaRun(options(world, OpeningThenHandingOver(OpeningThenHandingOver.Mode.Once), wait), TaskRunLedger())
        run.runInline()

        val asked = wait.asked.single()
        assertEquals("the concrete reason reaches the card as a kind", HumanReason.LOGIN, asked.reason)
        assertNull("a hand-over is not a question", asked.question)
        assertEquals("and the model's instruction is the card's detail", "Please sign in", asked.detail)
        assertTrue("never a one-hour-less wait", asked.timeoutMs > 0)
    }

    @Test
    fun pressingHandledOnAnUnchangedScreenIsBounded() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = RecordingWait(OwnerAnswer.Handled)
        val model = OpeningThenHandingOver(OpeningThenHandingOver.Mode.Forever)
        val run = MikaRun(options(world, model, wait), TaskRunLedger())

        val ending = run.runInline()

        assertEquals("three identical claims, then the old mechanical bound", 3, wait.asked.size)
        assertEquals(MikaHostEnding.OwnerHandledUnchanged, ending.hostEnding)
        assertEquals("owner_handled_unchanged", ending.hostDetail)
        // The model was told the screen did not move, so its retry could differ from the attempt that failed.
        assertTrue(
            "the unchanged notice reaches the model",
            model.calls.drop(2).any { messages ->
                messages.any { m ->
                    m.parts.filterIsInstance<Part.ToolResult>().any { "has not changed" in it.content }
                }
            },
        )
    }

    @Test
    fun aFinishedMyselfAnswerLetsTheModelConclude() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val run = MikaRun(
            options(world, OpeningThenHandingOver(OpeningThenHandingOver.Mode.Once), RecordingWait(OwnerAnswer.FinishedMyself)),
            TaskRunLedger(),
        )
        val ending = run.runInline()
        assertEquals(
            "the run ends on the owner-finished copy, not a host halt",
            "You finished this task yourself.",
            (ending.status as MikaTaskState.Succeeded).answer,
        )
        assertEquals(null, ending.hostEnding)
    }

    @Test
    fun explicitOwnerCompletionConcludesWithoutClaimingAnAgentSend() = runBlocking {
        val loginScreen = Observation(
            taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
            elements = listOf(
                Element(
                    ref = "n1", role = ElementRole.BUTTON, label = "请先登录", pkg = pkg, windowId = 9,
                    bounds = Bounds(0, 0, 900, 100), displayId = display,
                ),
            ),
        )
        val alreadySentScreen = Observation(
            taskId = "t", epoch = 1, capturedAt = 2_000, generation = 2, displayId = display,
            windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
            elements = listOf(
                Element(
                    ref = "n2", role = ElementRole.TEXT, label = "已发送：晚上七点见", pkg = pkg, windowId = 9,
                    bounds = Bounds(0, 0, 900, 100), displayId = display,
                ),
                Element(
                    ref = "n3", role = ElementRole.BUTTON, label = "发送", pkg = pkg, windowId = 9,
                    bounds = Bounds(700, 1800, 900, 1900), displayId = display,
                ),
            ),
        )
        val world = MikaCardLedgerTest().world().apply { current = loginScreen }
        val wait = object : WaitForOwner {
            override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer =
                OwnerAnswer.Handled

            override suspend fun takeOver(reason: HumanReason?, detail: String?, timeoutMs: Long): OwnerAnswer {
                // Simulate the owner signing in AND manually sending the message before tapping "I'm done".
                world.current = alreadySentScreen
                return OwnerAnswer.FinishedMyself
            }
        }
        val dispatchedTools = mutableListOf<String>()
        var handBackResultContent: String? = null
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0

            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                val toolResults = messages.flatMap { it.parts.filterIsInstance<Part.ToolResult>() }
                toolResults.lastOrNull { it.callId == "call-hand" }?.let { handBackResultContent = it.content }
                return when (turn) {
                    1 -> {
                        dispatchedTools += "phone_launch_app"
                        ModelReply(
                            listOf(Part.ToolCall("call-open", "phone_launch_app", """{"package":"$pkg"}""")),
                            StopReason.ToolUse,
                            null,
                        )
                    }
                    2 -> {
                        dispatchedTools += "phone_observe"
                        ModelReply(listOf(Part.ToolCall("call-read-1", "phone_observe", "{}")), StopReason.ToolUse, null)
                    }
                    3 -> {
                        dispatchedTools += "hand_to_user"
                        ModelReply(
                            listOf(Part.ToolCall("call-hand", "hand_to_user", """{"reason":"login","message":"请先登录"}""")),
                            StopReason.ToolUse,
                            null,
                        )
                    }
                    4 -> {
                        // Reads the returned screen without taking any action.
                        dispatchedTools += "phone_observe"
                        ModelReply(listOf(Part.ToolCall("call-read-2", "phone_observe", "{}")), StopReason.ToolUse, null)
                    }
                    else -> {
                        // Current screen already shows "已发送：晚上七点见", so conclude directly as done.
                        val latestObserve = toolResults.lastOrNull { it.callId == "call-read-2" }?.content.orEmpty()
                        assertTrue("the second observe reads the already-sent state", "已发送：晚上七点见" in latestObserve)
                        ModelReply(listOf(Part.Text("消息已发送完成，无需重复发送。")), StopReason.EndTurn, null)
                    }
                }
            }
        }

        val run = MikaRun(options(world, model, wait).copy(
            goal = "给朋友发消息说晚上七点见",
            ownerFinishedAnswer = "这项任务由你完成了。",
        ), TaskRunLedger())
        val ending = run.runInline()

        val handBackJson = handBackResultContent ?: error("hand_to_user tool result was not delivered to the model")
        assertTrue("hand_to_user records completion", """"outcome":"complete"""" in handBackJson)
        assertTrue("the owner explicitly finished the goal", """"userFinished":true""" in handBackJson)
        assertEquals(
            "run ends cleanly as Succeeded",
            "这项任务由你完成了。",
            (ending.status as MikaTaskState.Succeeded).answer,
        )
        assertEquals(null, ending.hostEnding)
        assertTrue((mikaEndingOf(ending) as dev.pocketagent.agent.display.LoopResult.Done).ownerFinished)
        val mutatingTools = dispatchedTools.filterNot { it in setOf("phone_launch_app", "phone_observe", "hand_to_user") }
        assertTrue("no send/tap/type tool is triggered after owner already finished: $mutatingTools", mutatingTools.isEmpty())
        assertTrue("no ActionRequest reaches the execution engine: ${world.prepared}", world.prepared.isEmpty())
        assertTrue(
            "FinishedMyself stays in agent code even though UI no longer shows it",
            dev.pocketagent.agent.WaitingForOwner.Action.FinishedMyself in
                dev.pocketagent.agent.WaitingForOwner.actionsFor(dev.pocketagent.agent.WaitingForOwner.Kind.Login),
        )
    }
}
