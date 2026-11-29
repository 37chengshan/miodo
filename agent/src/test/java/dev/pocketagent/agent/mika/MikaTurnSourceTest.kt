package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.runui.TaskRunLedger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5C item 5: a trace row names the loop's real step.
 *
 * The defect was a constant: `EngineSession.mikaRunFactory` built `MikaRunContext(turn = 0, attempt = 1)` and every
 * row of a nineteen-call run said turn 0 (F7 attempt 4). Nothing downstream could place a slow call, and JD01's
 * "which observation belonged to which step" could not be read off the file at all.
 *
 * This drives the real `AgentLoop` through [MikaRun] with a model that records what [MikaTurnSource.context] said,
 * so the assertion is on the same seam the trace writer reads.
 */
class MikaTurnSourceTest {

    private val display = 7

    @Test fun laterSegmentsKeepTaskWideTraceTurns() = runBlocking {
        val fixture = MikaCardLedgerTest()
        val turns = MikaTurnSource(runId = "staged-task", turnOffset = 7)
        val model = Recording(turns)
        MikaRun(fixture.options(fixture.world(), model).copy(turnSource = turns), TaskRunLedger()).runInline()
        assertTrue(model.seen.isNotEmpty())
        assertEquals((8 until 8 + model.seen.size).toList(), model.seen.map { it.turn })
        assertEquals(List(model.seen.size) { 1 }, model.seen.map { it.attempt })
    }

    /** A model that records its own coordinates and takes three steps: launch, observe, answer. */
    private class Recording(private val turns: MikaTurnSource) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        val seen = mutableListOf<MikaRunContext>()
        private var call = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            seen += turns.context()
            call++
            val part = when (call) {
                1 -> Part.ToolCall("c1", "phone_launch_app", """{"package":"com.android.settings"}""")
                2 -> Part.ToolCall("c2", "phone_launch_app", """{"package":"com.android.settings"}""")
                else -> null
            }
            return if (part == null) {
                ModelReply(listOf(Part.Text("做完了")), StopReason.EndTurn, null)
            } else {
                ModelReply(listOf(part), StopReason.ToolUse, null)
            }
        }
    }

    @Test
    fun everyRowNamesTheStepItRanIn() = runBlocking {
        val w = MikaCardLedgerTest().world()
        val ledger = TaskRunLedger(clock = { 1_000L })
        val turns = MikaTurnSource(runId = "run-turn")
        val model = Recording(turns)
        val base = MikaCardLedgerTest().options(w, model)
        MikaRun(base.copy(turnSource = turns), ledger).runInline()

        val seen = model.seen
        assertTrue("the model must have been asked at least twice, seen=${seen.size}", seen.size >= 2)
        assertEquals("the run id travels with every row", setOf("run-turn"), seen.map { it.runId }.toSet())
        assertEquals("the phase is the screen loop's", setOf("screen"), seen.map { it.phase }.toSet())
        assertEquals(
            "the turns are the loop's own steps, in order — not a constant",
            (1..seen.size).toList(),
            seen.map { it.turn },
        )
        assertEquals(
            "one call per step means attempt 1 each time",
            List(seen.size) { 1 },
            seen.map { it.attempt },
        )
    }
}
