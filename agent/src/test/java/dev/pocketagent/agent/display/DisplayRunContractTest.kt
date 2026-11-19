package dev.pocketagent.agent.display

import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.RunOptions
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepEvent
import dev.pocketagent.agent.StepKind
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.VirtualFailure
import dev.pocketagent.agent.VirtualFailureDecision
import dev.pocketagent.agent.afterVirtualFailure
import dev.pocketagent.agent.applyTo
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayRunContractTest {
    @Test
    fun overrideChangesOnlyThisRunAndOnlyAutoOffersAutomaticForegroundFallback() {
        assertEquals(RunMode.Auto, RunOptions().resolveMode(RunMode.Auto))
        assertEquals(RunMode.VirtualOnly, RunOptions(RunMode.VirtualOnly).resolveMode(RunMode.Auto))
        assertEquals(
            VirtualFailureDecision.NotifyThenStartForeground,
            RunMode.Auto.afterVirtualFailure(VirtualFailure.ConfirmedSafeToLeave),
        )
        assertEquals(
            VirtualFailureDecision.HandOff,
            RunMode.VirtualOnly.afterVirtualFailure(VirtualFailure.ConfirmedSafeToLeave),
        )
        RunMode.entries.forEach { mode ->
            assertEquals(VirtualFailureDecision.Reconcile, mode.afterVirtualFailure(VirtualFailure.Uncertain))
        }
    }

    @Test
    fun insertsInterruptionBeforeTheActivePlannedStepAndKeepsCompletedSteps() {
        val planned = StepEvent.Planned("run-1", listOf("打开设置", "查看网络")).applyTo(emptyList())
        val done = StepEvent.Updated("run-1", 0, StepState.Done).applyTo(planned)
        val active = StepEvent.Updated("run-1", 1, StepState.Current).applyTo(done)

        val interrupted = StepEvent.Inserted("run-1", "关闭提示").applyTo(active)

        assertEquals(
            listOf(
                Step("打开设置", StepState.Done),
                Step("关闭提示", StepState.Current, StepKind.Inserted),
                Step("查看网络", StepState.Waiting),
            ),
            interrupted,
        )
        assertEquals(interrupted, StepEvent.Inserted("run-1", "关闭提示").applyTo(done))
    }

    @Test
    fun dynamicStepsStayInDispatchOrderAndCannotBeReplacedByALatePlan() {
        val first = StepEvent.Appended("run-1", "Find settings").applyTo(emptyList())
        val completed = StepEvent.Updated("run-1", 0, StepState.Done).applyTo(first)
        val second = StepEvent.Appended("run-1", "Check Wi-Fi").applyTo(completed)

        // A verified action is done the moment it is appended.
        assertEquals(listOf(Step("Find settings", StepState.Done), Step("Check Wi-Fi", StepState.Done)), second)
        assertEquals(second, StepEvent.Planned("run-1", listOf("Old plan")).applyTo(second))
    }
}
