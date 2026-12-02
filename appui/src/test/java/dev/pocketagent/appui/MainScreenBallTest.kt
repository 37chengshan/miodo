package dev.pocketagent.appui

import dev.pocketagent.agent.Row
import dev.pocketagent.agent.ScreenActual
import dev.pocketagent.agent.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MainScreenBallTest {
    private fun task(state: TaskState) = Row.Task(1, "查版本", "设置", "com.android.settings", emptyList(), listOf("打开设置", "看版本"), state, 0)
    private fun move(state: TaskState?, actual: ScreenActual = ScreenActual.Main, inApp: Boolean = false, up: Boolean = true) =
        ballMove(state?.let(::task), actual, inApp, up)

    @Test fun aTaskOnTheOwnersScreenShowsTheBallOnlyOutsideTheApp() {
        assertTrue(move(TaskState.Running, up = false) is BallMove.Show)
        assertEquals(BallMove.Hide, move(TaskState.Running, inApp = true))
        assertEquals(BallMove.Keep, move(TaskState.Running, inApp = true, up = false))
    }

    @Test fun onlyAnEndedBallLeavesWhenTheOwnerComesBack() {
        assertTrue(leavesWhenOwnerReturns(dev.pocketagent.m0c.ui.CapsulePhase.FAILED))
        assertTrue(leavesWhenOwnerReturns(dev.pocketagent.m0c.ui.CapsulePhase.COMPLETED))
        assertTrue(!leavesWhenOwnerReturns(dev.pocketagent.m0c.ui.CapsulePhase.RUNNING))
        assertTrue(!leavesWhenOwnerReturns(dev.pocketagent.m0c.ui.CapsulePhase.WAITING_OWNER))
    }

    @Test fun aTaskOnItsOwnScreenHasNoBall() {
        assertEquals(BallMove.Keep, move(TaskState.Running, ScreenActual.Virtual, up = false))
        assertEquals(BallMove.Hide, move(TaskState.Running, ScreenActual.Virtual))
    }

    @Test fun waitingForTheOwnerSaysSoInsteadOfAStep() {
        val m = move(TaskState.NeedsYou) as BallMove.Show
        assertTrue(m.needsYou && m.step == null)
        assertTrue((move(TaskState.YourTurn) as BallMove.Show).needsYou)
    }

    @Test fun aRunThatWaitsForTheOwnerSaysSoWhileItsTaskStillRuns() =
        assertTrue((ballMove(task(TaskState.Running), ScreenActual.Main, inApp = false, up = true, waiting = true) as BallMove.Show).needsYou)

    @Test fun withEveryStepDoneTheLastOneIsNamed() {
        val done = dev.pocketagent.agent.StepState.Done
        val steps = listOf("滑动了一下", "点了「设置」", "滑动了一下").map { dev.pocketagent.agent.Step(it, done) }
        val m = ballMove(task(TaskState.Running).copy(steps = steps, upcoming = emptyList()), ScreenActual.Main, inApp = false, up = true) as BallMove.Show
        assertEquals("滑动了一下", m.step)
    }

    @Test fun onlyADoneTaskGetsTheTick() {
        assertEquals(BallMove.Finish(true, R.string.ball_done), move(TaskState.Done, ScreenActual.None))
        assertEquals(BallMove.Finish(false, R.string.ball_failed), move(TaskState.Failed, ScreenActual.None))
        assertEquals(BallMove.Finish(false, R.string.ball_stopped), move(TaskState.Stopped, ScreenActual.None))
        assertEquals("never out, nothing to say", BallMove.Keep, move(TaskState.Done, ScreenActual.None, up = false))
        assertEquals(BallMove.Hide, move(TaskState.Done, ScreenActual.None, inApp = true))
    }

    @Test fun theScreenGivenBackBeforeTheLastStateKeepsTheBallForIt() = assertEquals(BallMove.Keep, move(TaskState.Running, ScreenActual.None))
}
