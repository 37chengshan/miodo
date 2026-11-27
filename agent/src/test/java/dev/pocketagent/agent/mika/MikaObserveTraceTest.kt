package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.m0c.ObserveTrace
import dev.pocketagent.m0c.TraceCapture
import dev.pocketagent.m0c.TraceNode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F5C item 6: one observe-trace row per Mika observation, all three stages under one stamp.
 *
 * The measured failure is the absence itself: attempt 4 of the F7 emulator run produced nineteen model calls and
 * **0** observation rows, because nothing on the Mika path ever called F2's `ObserveTraceWriter`. JD01 cannot be
 * read without those rows — "which stage lost the About row" is exactly the question the file answers.
 *
 * This drives the real loop over a real `ObserveTrace` file: the model calls `phone_observe`, the gate serves the
 * observation, and the row is written when that read's result reaches the bridge.
 */
class MikaObserveTraceTest {

    private val display = 7

    /**
     * A model that opens the phone group, reads the screen once, then answers.
     *
     * The first call has to be the group's entry tool: Mika's screen tools do not exist until the phone group is
     * open, which is the loop's own rule (see `MikaCardLedgerTest`).
     */
    private class ReadThenAnswer : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            turn++
            val part = when (turn) {
                1 -> Part.ToolCall("launch-1", "phone_launch_app", """{"package":"com.jingdong.app.mall"}""")
                2 -> Part.ToolCall("read-1", "phone_observe", "{}")
                else -> null
            }
            return if (part == null) ModelReply(listOf(Part.Text("看完了")), StopReason.EndTurn, null)
            else ModelReply(listOf(part), StopReason.ToolUse, null)
        }
    }

    @Test
    fun oneReadWritesOneRowWithRawFilteredAndPrompt() = runBlocking {
        val w = MikaCardLedgerTest().world()
        val ledger = TaskRunLedger(clock = { 1_000L })
        val file = File.createTempFile("observe-trace", ".jsonl").apply { deleteOnExit() }
        val trace = ObserveTrace(file)
        // One capture for the read the model makes: the raw stage. `takeCaptures` is one-shot, exactly as it is
        // against the real service, so a second write would find nothing and write nothing.
        var captures = listOf(
            TraceCapture(
                displayId = display, windowId = 9, pkg = "com.jingdong.app.mall", windowSource = "windows",
                captureNote = "ok", windowInventory = listOf("w9:com.jingdong.app.mall"),
                nodes = listOf(
                    TraceNode(
                        path = "0/0", depth = 1, childCount = 0, role = "button", pkg = "com.jingdong.app.mall",
                        viewId = "android:id/title", text = "搜索", description = null, hint = null,
                        visible = true, bounds = "[0,0][900,100]", clickable = true, scrollable = false,
                        outcome = "kept:n1:actionable",
                    ),
                ),
                elements = emptyList(), truncated = false,
            ),
        )
        val writer = dev.pocketagent.agent.display.ObserveTraceWriter(
            trace = trace,
            runId = "run-observe",
            takeCaptures = { captures.also { captures = emptyList() } },
        )
        val base = MikaCardLedgerTest().options(w, ReadThenAnswer())
        MikaRun(base.copy(observeTrace = writer), ledger).runInline()

        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals("one read is one row; lines=$lines", 1, lines.size)
        val row = lines.single()
        // The stamp: this observation's own identity, so a row can never belong to another screen.
        assertTrue("the run id is this run's: $row", "\"runId\":\"run-observe\"" in row)
        assertTrue("the observation's generation, not a later one: $row", "\"generation\":3" in row)
        // The three stages.
        assertTrue("raw: the capture's nodes are recorded: $row", "\"nodes\":[{" in row && "android:id/title" in row)
        assertTrue("filtered: one row per element of this observation: $row", "\"filtered\":[\"- [" in row)
        assertTrue("prompt: the exact clipped result JSON the model got: $row", "\"prompt\":\"{\\\"ok\\\"" in row)
    }

    @Test
    fun aNonReadToolResultWritesNothing() = runBlocking {
        // The card's other tools are not observations; writing a row for them would claim the screen was read.
        val w = MikaCardLedgerTest().world()
        val file = File.createTempFile("observe-trace", ".jsonl").apply { deleteOnExit() }
        val trace = ObserveTrace(file)
        var captures = listOf(
            TraceCapture(
                displayId = display, windowId = 9, pkg = "com.jingdong.app.mall", windowSource = "windows",
                captureNote = "ok", windowInventory = listOf("w9:com.jingdong.app.mall"),
                nodes = emptyList(), elements = emptyList(), truncated = false,
            ),
        )
        val writer = dev.pocketagent.agent.display.ObserveTraceWriter(
            trace = trace, runId = "run-observe", takeCaptures = { captures.also { captures = emptyList() } },
        )
        val model = object : ChatModel {
            override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
            private var turn = 0
            override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
                turn++
                return if (turn == 2) {
                    ModelReply(
                        listOf(Part.ToolCall("t1", "phone_launch_app", """{"package":"com.android.settings"}""")),
                        StopReason.ToolUse, null,
                    )
                } else {
                    ModelReply(listOf(Part.Text("好")), StopReason.EndTurn, null)
                }
            }
        }
        val base = MikaCardLedgerTest().options(w, model)
        MikaRun(base.copy(observeTrace = writer), ledger = TaskRunLedger(clock = { 1_000L })).runInline()
        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals("a launch is not a read; lines=$lines", 0, lines.size)
    }
}
