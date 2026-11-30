package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 11-29 22:00 walk: the floating capsule stayed on 打开信息应用 while the run moved on.
 *
 * The capsule and the in-app strip both read the **task row's** steps (`lastOrNull { state != Done }`), while the
 * Mika loop only published its plan to the card ledger. These pin the row shape that makes the same expression name
 * the step under way: the row must stop at the current step, and an earlier `Done` announced after the advance must
 * not rewind it.
 */
class RunStepRowTest {

    private val plan = listOf("打开信息应用", "搜索聊天", "发送短信")

    /** The capsule's own rule, copied from LiveOverlay/Chat so the test is about their input, not about them. */
    private fun capsuleLine(steps: List<Step>) =
        (steps.lastOrNull { it.state != StepState.Done } ?: steps.lastOrNull())?.text

    @Test
    fun theCapsuleLineFollowsTheCurrentStep() {
        val created = AgentLogic.steps(plan, TaskState.Running, current = 0, waiting = false, doneCount = 0)
        assertEquals("打开信息应用", capsuleLine(created))

        val advanced = created.advanceTo(plan, 1, StepState.Current)
        assertEquals("搜索聊天", capsuleLine(advanced))
        assertEquals("the plan's later steps are not shown under the current one", 2, advanced.size)
        assertEquals(listOf(StepState.Done, StepState.Current), advanced.map { it.state })
    }

    @Test
    fun anEarlierDoneDoesNotRewindTheLine() {
        // The loop publishes the new current step first, then Done for the ones behind it.
        val advanced = AgentLogic.steps(plan, TaskState.Running, 0, false, 0)
            .advanceTo(plan, 2, StepState.Current)
            .advanceTo(plan, 0, StepState.Done)
            .advanceTo(plan, 1, StepState.Done)
        assertEquals("发送短信", capsuleLine(advanced))
        assertEquals(3, advanced.size)
        assertTrue("only the last one is under way", advanced.dropLast(1).all { it.state == StepState.Done })
    }

    @Test
    fun theLastStepCanBeClosedWithoutLosingItsLine() {
        val closed = AgentLogic.steps(plan, TaskState.Running, 0, false, 0)
            .advanceTo(plan, 2, StepState.Current)
            .advanceTo(plan, 2, StepState.Done)
        assertEquals("all done; the capsule falls back to the last line", "发送短信", capsuleLine(closed))
        assertTrue(closed.all { it.state == StepState.Done })
    }
}
