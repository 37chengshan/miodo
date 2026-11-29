package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.action.ConfirmChoice
import com.wangzan101.mika.core.agent.TaskState as MikaTaskState
import com.wangzan101.mika.core.gate.ConfirmationRequest
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.LoopOutcome
import dev.pocketagent.agent.TextKey
import dev.pocketagent.agent.display.LoopHandback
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W2a: Mika's `ask_user` and `request_confirmation` are owner questions too, and use the session's one wait.
 *
 * The device failure this exists for is the one item 3 fixed for `hand_to_user`: a loop frozen on a person who
 * cannot see it. Mika has three waits — input, confirmation, takeover — and all three now go through
 * [WaitForOwner], the session's `WaitingForOwner` card, and the loop's own `RunInbox`.
 */
class MikaAskUserTest {

    private val display = 7
    private val pkg = "com.android.settings"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(
            Element(
                ref = "n1", role = ElementRole.TEXT, label = "账户", pkg = pkg, windowId = 9,
                bounds = Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    /** The question the model asks, then the answer it gives once the owner replied. */
    private class Asking(
        private val question: String,
        private val options: List<String>? = null,
        private val conclusion: String,
        private val confirmation: String? = null,
    ) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        var calls = 0
        /** Every message list the loop sent, so a tool result can be read back. */
        val sent = mutableListOf<List<Message>>()

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            sent += messages
            turn++
            calls = turn
            val call = when (turn) {
                1 -> if (confirmation != null) {
                    Part.ToolCall("call-confirm", "request_confirmation", confirmation)
                } else {
                    val args = org.json.JSONObject().put("prompt", question).apply {
                        options?.let { put("options", org.json.JSONArray(it)) }
                    }.toString()
                    Part.ToolCall("call-ask", "ask_user", args)
                }
                else -> null
            }
            return if (call == null) {
                ModelReply(listOf(Part.Text(conclusion)), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(call), StopReason.ToolUse, null)
            }
        }
    }

    private class RecordingWait(private val answer: OwnerAnswer?) : WaitForOwner {
        var question: String? = null
        var choices: List<String> = emptyList()
        var timeoutMs: Long = 0
        var takeovers = 0

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? =
            answer.also { this.question = question; this.timeoutMs = timeoutMs }

        override suspend fun ask(question: String, timeoutMs: Long, choices: List<String>): OwnerAnswer? {
            this.question = question
            this.timeoutMs = timeoutMs
            this.choices = choices
            return answer
        }

        override suspend fun takeOver(reason: HumanReason?, detail: String?, timeoutMs: Long): OwnerAnswer? {
            takeovers++
            this.question = detail
            this.timeoutMs = timeoutMs
            return answer
        }
    }

    private fun options(
        world: MikaCardLedgerTest.World,
        model: ChatModel,
        wait: WaitForOwner,
    ) = MikaRun.Options(
        runId = "run-ask", goal = "把文件发给账户", app = "设置", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 11,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
        waitForOwner = wait,
        confirmationQuestion = { request: ConfirmationRequest ->
            "确认要 ${request.target} ${request.content} ${request.amount}？" to listOf("同意", "不同意")
        },
    )

    /** The tool result the loop put in front of the model on its second turn. */
    private fun askResult(model: Asking, callId: String): String =
        model.sent.last().flatMap { it.parts.filterIsInstance<Part.ToolResult>() }
            .single { it.callId == callId }
            .content

    @Test
    fun aTappedOptionContinuesTheSameRun() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = RecordingWait(OwnerAnswer.Said("工作账户"))
        val model = Asking("发给哪个账户？", listOf("工作账户", "个人账户"), "已发给工作账户")
        val ending = MikaRun(options(world, model, wait), TaskRunLedger()).runInline()

        assertEquals("the question reaches the card with the model's words", "发给哪个账户？", wait.question)
        assertEquals("and with the model's options", listOf("工作账户", "个人账户"), wait.choices)
        assertTrue("the tapped option is the tool result the model reads", "工作账户" in askResult(model, "call-ask"))
        assertEquals("the same run concludes", "已发给工作账户", (ending.status as MikaTaskState.Succeeded).answer)
    }

    @Test
    fun aFreeTextAnswerContinuesTheSameRun() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = RecordingWait(OwnerAnswer.Said("第三个账户"))
        val model = Asking("发给哪个账户？", listOf("工作账户", "个人账户"), "已发给第三个账户")
        val ending = MikaRun(options(world, model, wait), TaskRunLedger()).runInline()

        assertTrue("free text reaches the model as the answer", "第三个账户" in askResult(model, "call-ask"))
        assertEquals("the same run concludes", "已发给第三个账户", (ending.status as MikaTaskState.Succeeded).answer)
    }

    @Test
    fun skipEndsTheRunCleanly() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val ending = MikaRun(
            options(world, Asking("发给哪个账户？", listOf("工作账户", "个人账户"), "never"), RecordingWait(OwnerAnswer.Skipped)),
            TaskRunLedger(),
        ).runInline()

        assertEquals(MikaHostEnding.OwnerSkipped, ending.hostEnding)
        assertEquals("owner_skipped", ending.hostDetail)
        assertEquals(
            LoopHandback.OWNER_SKIPPED,
            (mikaEndingOf(ending) as dev.pocketagent.agent.display.LoopResult.HandedBack).reason,
        )
    }

    @Test
    fun aTimeoutEndsWithItsOwnReason() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val ending = MikaRun(
            options(world, Asking("发给哪个账户？", listOf("工作账户", "个人账户"), "never"), RecordingWait(null)),
            TaskRunLedger(),
        ).runInline()

        assertEquals(MikaHostEnding.OwnerTimeout, ending.hostEnding)
        assertEquals("owner_timeout", ending.hostDetail)
        val handback = mikaEndingOf(ending) as dev.pocketagent.agent.display.LoopResult.HandedBack
        assertEquals(LoopHandback.OWNER_TIMEOUT, handback.reason)
        assertEquals(TextKey.ReasonOwnerTimeout, LoopOutcome.reasonKey(handback.reason))
    }

    @Test
    fun aConfirmationBecomesAQuestionWithTwoChoices() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = RecordingWait(OwnerAnswer.Said("同意"))
        val args = org.json.JSONObject()
            .put("action", "order")
            .put("target", "淘宝")
            .put("content", "m6mini")
            .put("amount", "¥4499")
            .put("app", pkg)
            .toString()
        val model = Asking("", conclusion = "已下单", confirmation = args)
        val ending = MikaRun(options(world, model, wait), TaskRunLedger()).runInline()

        assertEquals("the declared purchase is the card's question", "确认要 淘宝 m6mini ¥4499？", wait.question)
        assertEquals("two choices, allow and no", listOf("同意", "不同意"), wait.choices)
        assertEquals("an allow lets the run continue", "已下单", (ending.status as MikaTaskState.Succeeded).answer)
    }

    /** A question fake that stays pending until the test decides; cancellation must win over a late answer. */
    private class BlockingWait : WaitForOwner {
        val entered = CompletableDeferred<Unit>()
        val late = CompletableDeferred<OwnerAnswer?>()
        var asks = 0

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? =
            late.await()

        override suspend fun ask(question: String, timeoutMs: Long, choices: List<String>): OwnerAnswer? {
            asks++
            entered.complete(Unit)
            return late.await()
        }
    }

    @Test
    fun aStaleAnswerAfterStopIsIgnored() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val wait = BlockingWait()
        val model = Asking("发给哪个账户？", listOf("工作账户", "个人账户"), "never")
        val run = MikaRun(options(world, model, wait), TaskRunLedger())
        val handle = run.start(this)
        withTimeout(5_000) { wait.entered.await() }
        handle.stop()
        // The card's answer arrives after the owner stopped: nobody may consume it.
        wait.late.complete(OwnerAnswer.Said("工作账户"))

        assertFalse("the run is stopped", handle.isActive)
        assertEquals(MikaTaskState.Cancelled, run.finishedState()?.status)
        assertEquals("the stopped run never reached a second model turn", 1, model.calls)
    }
}
