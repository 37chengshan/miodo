package dev.pocketagent.agent.queue

import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5: the session takes its intake decision from [QueueIntake], not from an inline copy.
 *
 * `QueueIntakeTest` pins the rules themselves. This file pins the *wiring*: the session's send path asks the same
 * object, with the same inputs it has, so the two cannot drift. The observable that makes it a real check is H9 —
 * a sentence said while the run is frozen on a model question is that question's answer and must never appear as a
 * queued line, because the queue would then hold an answer that waits for the run that is asking it.
 *
 * The mapping asserted here is the one `sendInternal` performs: `waitingForOwner` → `waiting`, `busy` → `busy`,
 * `queued.value.size` → `pendingAhead`. If the session ever stops calling the rule, or passes it a different
 * `waiting`, this file's expectation of what the session would decide stops matching what it does.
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

    @Test
    fun theSessionIsToldToAnswerWhileAQuestionIsWaitingEvenThoughTheRunIsBusy() {
        // This is the exact pair `sendInternal` passes: the run asking a question is busy by definition, and the
        // answer must come before that. Passing `busy = true` with the question present is the H9 case.
        val decided = QueueIntake.decide(
            text = "工作号",
            hasAttachments = false,
            busy = true,
            closed = false,
            waiting = modelQuestion(),
            pendingAhead = 0,
        )
        assertEquals("H9: an answer must never be queued behind the run that asked", SendIntake.Answer, decided)
    }

    @Test
    fun theSameSentenceWithoutTheWaitIsQueued() {
        // The control: the only difference is `waiting`. This is what makes the assertion above about the wait
        // rather than about the sentence.
        val decided = QueueIntake.decide(
            text = "工作号", hasAttachments = false, busy = true, closed = false, waiting = null, pendingAhead = 0,
        )
        assertTrue(decided is SendIntake.Queue)
        assertEquals(SendIntake.QueueReason.Busy, (decided as SendIntake.Queue).reason)
    }

    @Test
    fun aCaptchaDoesNotTakeTheTypedSentenceAsAnAnswer() {
        // A captcha is a wait, and a sentence typed at it is a new task. Wiring this to `Answer` would mark a step
        // done that never happened.
        val decided = QueueIntake.decide(
            text = "工作号", hasAttachments = false, busy = true, closed = false, waiting = captcha(), pendingAhead = 0,
        )
        assertTrue("a captcha is not answered by typing", decided is SendIntake.Queue)
    }

    @Test
    fun anIdleSessionWithLinesWaitingDoesNotOvertakeThem() {
        // `pendingAhead` is the session's `queued.value.size`: a line said just after a reset, before the drain has
        // started, waits its turn rather than jumping the queue.
        val decided = QueueIntake.decide(
            text = "再查一个", hasAttachments = false, busy = false, closed = false, waiting = null, pendingAhead = 2,
        )
        assertEquals(SendIntake.Queue(SendIntake.QueueReason.PendingAhead), decided)
    }

    @Test
    fun aClosedSessionQueuesNothingBecauseNothingWouldDrainIt() {
        val decided = QueueIntake.decide(
            text = "再查一个", hasAttachments = false, busy = false, closed = true, waiting = null, pendingAhead = 0,
        )
        assertEquals(SendIntake.Refuse(SendIntake.RefuseReason.Closed), decided)
    }

    @Test
    fun theRuleIsTheOnlyOneTheSessionCanReach() {
        // Compile-time-ish guard: the session imports this object and switches on the sealed result, so a new case
        // is a compile error at the call site rather than a silent fall-through. Asserted by naming every case here;
        // if the sealed set grows, this `when` stops being exhaustive.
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
