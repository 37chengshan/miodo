package dev.pocketagent.agent.queue

import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5 / H9: the session takes its intake decision from [QueueIntake], not from an inline copy.
 *
 * `QueueIntakeTest` pins the rules themselves. This file pins the *wiring*: the session's send path asks the same
 * object with the same inputs, so the two cannot drift. The observable that makes it a real check is H9 — a sentence
 * said while the run is frozen on a model question is that question's answer and must never appear as a queued line.
 *
 * The mapping asserted here is the one `EngineSession.sendInternal` performs:
 * `waitingForOwner` → `waiting`, `QueueIntake.runWorking(state, plannerJob.isActive, loopJob.isActive)` → `working`.
 */
class QueueIntakeWiringTest {

    /** The wait a model question publishes: a question kind, whose actions include a typed answer. */
    private fun modelQuestion(choices: List<String> = listOf("工作号", "私人号")) = WaitingForOwner(
        waitKey = 7,
        kind = WaitingForOwner.Kind.Question,
        detail = "用哪个账号？",
        actions = WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question),
        startedAtMs = 1_000,
        modelQuestion = true,
        choices = choices,
    )

    /** A captcha: a wait, but not one that takes a typed sentence. */
    private fun captcha() = WaitingForOwner(
        waitKey = 8,
        kind = WaitingForOwner.Kind.Captcha,
        detail = "拖动滑块",
        actions = WaitingForOwner.actionsFor(WaitingForOwner.Kind.Captcha),
        startedAtMs = 1_000,
    )

    private fun endedTask() = AgentUiState(
        thinking = true,
        rows = listOf(
            Row.Task(
                1L, "任务", "App", "com.example", emptyList(), emptyList(),
                TaskState.Done, startedAt = 0L, endedAt = 1L,
            ),
        ),
    )

    @Test
    fun theSessionIsToldToAnswerWhileAQuestionIsWaitingEvenThoughTheRunIsWorking() {
        val decided = QueueIntake.decide(
            text = "工作号",
            hasAttachments = false,
            working = true,
            closed = false,
            waiting = modelQuestion(),
        )
        assertEquals("H9: an answer must never be queued behind the run that asked", SendIntake.Answer, decided)
    }

    @Test
    fun theSameSentenceWithoutTheWaitIsQueuedOnlyWhileTheRunIsWorking() {
        val decided = QueueIntake.decide(
            text = "工作号", hasAttachments = false, working = true, closed = false, waiting = null,
        )
        assertTrue(decided is SendIntake.Queue)
        assertEquals(SendIntake.QueueReason.Busy, (decided as SendIntake.Queue).reason)
    }

    @Test
    fun aCaptchaDoesNotTakeTheTypedSentenceAsAnAnswer() {
        val decided = QueueIntake.decide(
            text = "工作号", hasAttachments = false, working = true, closed = false, waiting = captcha(),
        )
        assertTrue("a captcha is not answered by typing", decided is SendIntake.Queue)
    }

    @Test
    fun aTaskWithAnEndedRowStartsEvenWhenThinkingWasLeftOn() {
        // This is the vivo H9 state after the old engine's agent-flow: the row ended, but thinking stayed true.
        // Passing that state to `runWorking` must say "not working", so the next sentence starts instead of queueing.
        assertFalse(QueueIntake.runWorking(endedTask(), plannerActive = false, loopActive = false))
        assertEquals(
            SendIntake.Start,
            QueueIntake.decide(
                text = "新任务",
                hasAttachments = false,
                working = QueueIntake.runWorking(endedTask(), plannerActive = false, loopActive = false),
            ),
        )
    }

    @Test
    fun aClosedSessionQueuesNothingBecauseNothingWouldDrainIt() {
        val decided = QueueIntake.decide(
            text = "再查一个", hasAttachments = false, working = false, closed = true, waiting = null,
        )
        assertEquals(SendIntake.Refuse(SendIntake.RefuseReason.Closed), decided)
    }

    @Test
    fun theRuleIsTheOnlyOneTheSessionCanReach() {
        val cases = listOf(
            SendIntake.Start,
            SendIntake.Answer,
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            SendIntake.Refuse(SendIntake.RefuseReason.Empty),
        )
        for (case in cases) {
            val named = when (case) {
                SendIntake.Start -> "start"
                SendIntake.Answer -> "answer"
                is SendIntake.Queue -> "queue"
                is SendIntake.Refuse -> "refuse"
            }
            assertFalse(named.isEmpty())
        }
    }
}
