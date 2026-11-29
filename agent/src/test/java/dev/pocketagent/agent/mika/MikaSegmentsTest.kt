package dev.pocketagent.agent.mika

import dev.pocketagent.agent.display.BudgetMeter
import dev.pocketagent.agent.display.LoopBudget
import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunLedger
import dev.pocketagent.agent.runui.TaskRunPhase
import dev.pocketagent.contracts.Clock
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MikaSegmentsTest {
    @Test fun twoRealLoopsKeepOneCardAndDoNotFinishTheTaskBetweenStages() = runBlocking {
        val fixture = MikaCardLedgerTest()
        val ledger = TaskRunLedger()
        val timeline = MikaTaskTimeline("run-card", "read then draft", "two apps", listOf("read", "draft"), 42, ledger)
        val meter = BudgetMeter()
        repeat(2) { index ->
            val world = fixture.world()
            val options = fixture.options(world, fixture.model(), listOf("stage"))
                .copy(publishEvent = timeline.segment(index), budgetMeter = meter)
            MikaRun(options, ledger).runInline()
            val card = ledger.card(42)!!
            assertEquals(TaskRunPhase.Working, card.phase)
            assertNull("a stage's Done is not the task's Done", card.result)
            assertEquals(StepUiState.Done, card.stepStates[index])
        }
        val card = ledger.card(42)!!
        assertEquals("read then draft", card.title)
        assertEquals(2, card.tools.size)
        assertEquals(2, card.tools.map { it.callId }.distinct().size)
        assertTrue("turns are charged across both loops", meter.turns() >= 4)
        timeline.finish(RunResult.Done, 2_000, answer = "whole answer")
        assertEquals(TaskRunPhase.Result, ledger.card(42)!!.phase)
        assertEquals("whole answer", ledger.card(42)!!.answer)
        val snapshot = ledger.card(42)
        timeline.segment()(RunUiEvent.Started("run-card", 1, 3_000, "late", "wrong", emptyList(), 42))
        assertEquals("late producers cannot resurrect a finished task", snapshot, ledger.card(42))
    }

    @Test fun anExpiredTaskCancelsAnInFlightModel() = runBlocking {
        var wall = 0L
        val meter = BudgetMeter(LoopBudget(maxDurationMs = 1), object : Clock { override fun now() = wall })
        meter.begin()
        try {
            withinMikaBudget(meter) { wall = 2; awaitCancellation() }
            fail("the task must time out")
        } catch (_: MikaBudgetTimeout) { }
    }

    @Test fun aCrossAppFillLeavesItsSmsDraftInTheComposerForTheSendStage() = runBlocking {
        val fixture = MikaCardLedgerTest()
        val world = fixture.world()
        val pkg = dev.pocketagent.engine.SmsObservationEvidence.PACKAGE
        world.current = world.current!!.copy(
            windows = world.current!!.windows.map { it.copy(pkg = pkg) },
            elements = world.current!!.elements.map { it.copy(pkg = pkg, role = dev.pocketagent.contracts.ElementRole.EDIT_TEXT, value = "read value") },
        )
        val model = object : com.wangzan101.mika.core.model.ChatModel {
            override val capabilities = fixture.model().capabilities
            override suspend fun complete(system: String, messages: List<com.wangzan101.mika.core.model.Message>, tools: List<com.wangzan101.mika.core.model.ToolSpec>) =
                com.wangzan101.mika.core.model.ModelReply(parts = listOf(com.wangzan101.mika.core.model.Part.Text("draft ready")), stopReason = com.wangzan101.mika.core.model.StopReason.EndTurn, usage = null)
        }
        val options = fixture.options(world, model).copy(
            pkg = pkg, goal = "Prepare the SMS draft and stop before Send", persistSmsDraft = false,
        )
        val ended = MikaRun(options, TaskRunLedger()).runInline()
        assertTrue(ended.status is com.wangzan101.mika.core.agent.TaskState.Succeeded)
        assertTrue("a fill stage must not press Back or Send", ended.actions.isEmpty())
        assertEquals("read value", world.current!!.elements.single().value)
    }

    @Test fun anOwnerWaitDoesNotSpendTheTaskClock() = runBlocking {
        var wall = 0L
        val meter = BudgetMeter(LoopBudget(maxDurationMs = 1), object : Clock { override fun now() = wall })
        meter.begin()
        meter.pause()
        val result = withinMikaBudget(meter) { wall = 100_000; "owner answered" }
        meter.resume()
        assertEquals("owner answered", result)
        assertEquals(0L, meter.elapsedMs())
    }
}
