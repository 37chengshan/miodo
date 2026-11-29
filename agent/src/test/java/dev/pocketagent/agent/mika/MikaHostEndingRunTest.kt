package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.mikaEndingOf
import dev.pocketagent.contracts.Observation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b16 + H8/H18 on the Mika path: the host ends the run on its first honest evidence, not on the time budget.
 *
 * The guard tests pin the rules; this drives the real port and loop, so a guard that is never installed is still a
 * live defect the test catches (the exact failure mode the Mika path had: no `displayExists`, no empty-screen check).
 */
class MikaHostEndingRunTest {

    private val display = 8
    private val pkg = "com.android.settings"

    private fun screen() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = listOf(dev.pocketagent.contracts.Window(pkg, dev.pocketagent.contracts.WindowType.APPLICATION, windowId = 3, displayId = display)),
        elements = listOf(
            dev.pocketagent.contracts.Element(
                ref = "n1", role = dev.pocketagent.contracts.ElementRole.TEXT, label = "设置", pkg = pkg, windowId = 3,
                bounds = dev.pocketagent.contracts.Bounds(0, 0, 900, 100), displayId = display,
            ),
        ),
    )

    private fun gone() = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 1, displayId = display,
        windows = emptyList(), elements = emptyList(),
    )

    /** Opens the phone group, then reads it forever until the host ends the run. */
    private class Reading(private val world: MikaCardLedgerTest.World, private val stepMs: Long) : ChatModel {
        override val capabilities = Capabilities(toolCalls = true, vision = false, contextTokens = 8_000, reasoning = false)
        private var turn = 0

        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply {
            world.wall += stepMs
            turn++
            val call = if (turn == 1) {
                Part.ToolCall("call-open", "phone_launch_app", """{"package":"com.android.settings"}""")
            } else {
                Part.ToolCall("call-read-$turn", "phone_observe", "{}")
            }
            return ModelReply(listOf(call), StopReason.ToolUse, null)
        }
    }

    private fun options(world: MikaCardLedgerTest.World, model: ChatModel) = MikaRun.Options(
        runId = "run-host", goal = "看设置", app = "设置", pkg = pkg,
        mode = "Auto", displayId = display, approvals = "ask", taskRowId = 2,
        model = model, capabilities = model.capabilities,
        observe = { world.current!! },
        bindsTo = { it.displayId == display },
        clock = { world.wall },
        engine = world.engine,
    )

    @Test
    fun aDisplayThatIsGoneEndsOnTheFirstReadWithDisplayLost() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val run = MikaRun(
            options(world, Reading(world, stepMs = 0)).copy(
                displayExists = { false },
            ),
            TaskRunLedger(),
        )
        val ending = run.runInline()

        assertEquals(MikaHostEnding.DisplayLost, ending.hostEnding)
        assertEquals("display_lost", ending.hostDetail)
        val handback = mikaEndingOf(ending) as dev.pocketagent.agent.display.LoopResult.HandedBack
        assertEquals("the session's own display-lost path", LoopHandback.DISPLAY_LOST, handback.reason)
    }

    @Test
    fun anAppWhoseWindowIsGoneEndsAsAppClosedNotAsAnUnreadableScreen() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = gone() }
        val ending = MikaRun(options(world, Reading(world, stepMs = 4_000)), TaskRunLedger()).runInline()

        assertEquals(MikaHostEnding.AppClosed, ending.hostEnding)
        assertEquals("app_closed_by_system", ending.hostDetail)
        val handback = mikaEndingOf(ending) as dev.pocketagent.agent.display.LoopResult.HandedBack
        assertEquals(LoopHandback.APP_CLOSED, handback.reason)
    }

    @Test
    fun theCardEndsWithTheHostReasonRatherThanARunningTask() = runBlocking {
        val world = MikaCardLedgerTest().world().apply { current = screen() }
        val ledger = TaskRunLedger(clock = { world.wall })
        val ending = MikaRun(
            options(world, Reading(world, stepMs = 0)).copy(displayExists = { false }),
            ledger,
        ).runInline()

        val card = ledger.card(2)!!
        assertTrue("the card is no longer working: ${card.phase}", card.phase == dev.pocketagent.agent.runui.TaskRunPhase.Result)
        assertEquals(dev.pocketagent.agent.runui.RunResult.Failed, card.result)
        assertEquals("display_lost", card.reason)
        assertEquals(MikaHostEnding.DisplayLost, ending.hostEnding)
    }
}
