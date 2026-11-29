package dev.pocketagent.agent.queue

import dev.pocketagent.agent.AgentUiState
import dev.pocketagent.agent.Row
import dev.pocketagent.agent.TaskState
import dev.pocketagent.agent.Waiting
import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6c / QUEUE01 / H9: where a line the owner says lands, and when a queued one may start.
 *
 * The rules:
 *  1. a line said while the run asks a question is the answer, not a queued task;
 *  2. a line said after a task ended starts — never "queued", even if its terminal `thinking` flag was left on;
 *  3. only a run that is actually working queues a new line; an older queue entry is not a reason to queue one more.
 */
class QueueIntakeTest {

    private fun askingQuestion(key: Int = 1) = WaitingForOwner(
        waitKey = key,
        kind = WaitingForOwner.Kind.Question,
        detail = "用哪个账号？",
        actions = WaitingForOwner.actionsFor(WaitingForOwner.Kind.Question),
        startedAtMs = 0L,
    )

    private fun captcha(key: Int = 2) = WaitingForOwner(
        waitKey = key,
        kind = WaitingForOwner.Kind.Captcha,
        detail = null,
        actions = WaitingForOwner.actionsFor(WaitingForOwner.Kind.Captcha),
        startedAtMs = 0L,
    )

    private fun taskRow(state: TaskState, endedAt: Long?) = Row.Task(
        id = 1L,
        title = "任务",
        app = "App",
        pkg = "com.example",
        steps = emptyList(),
        upcoming = emptyList(),
        state = state,
        startedAt = 0L,
        endedAt = endedAt,
    )

    // --- the intake order -------------------------------------------------------------------------------------

    /** A sentence said while the run is frozen on a question is the answer — checked before "working" (H9). */
    @Test
    fun aQuestionTakesTheNextLineAsItsAnswer() {
        val intake = QueueIntake.decide(
            text = "用工作账号",
            hasAttachments = false,
            working = true,
            waiting = askingQuestion(),
        )
        assertEquals(SendIntake.Answer, intake)
    }

    /** A captcha card is cleared on the card, not by typing: a line said then is not an answer. */
    @Test
    fun onlyAWaitThatTakesARepliesTakesALine() {
        assertFalse(QueueIntake.acceptsAnswer(captcha()))
        assertTrue(QueueIntake.acceptsAnswer(askingQuestion()))
        assertFalse(QueueIntake.acceptsAnswer(null))
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            QueueIntake.decide("再试一次", hasAttachments = false, working = true, waiting = captcha()),
        )
    }

    /** The order is the content: answer beats working. */
    @Test
    fun theIntakeOrder() {
        assertEquals(
            SendIntake.Answer,
            QueueIntake.decide("A", false, working = true, waiting = askingQuestion()),
        )
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            QueueIntake.decide("B", false, working = true),
        )
    }

    /** H9: a task that already ended must start, even when its old terminal event left `thinking` on. */
    @Test
    fun anEndedTaskWithLeftoverThinkingStartsInsteadOfQueueing() {
        val ended = AgentUiState(thinking = true, rows = listOf(taskRow(TaskState.Done, endedAt = 1L)))
        assertFalse("the row's endedAt is the authoritative ending", QueueIntake.runWorking(ended, false, false))
        assertEquals(
            SendIntake.Start,
            QueueIntake.decide("新任务", false, working = QueueIntake.runWorking(ended, false, false)),
        )
    }

    /** A handoff card on an ended task is still an ended task: the next sentence starts a new one. */
    @Test
    fun anEndedHandoffCardDoesNotQueueTheNextSentence() {
        val ended = AgentUiState(
            waiting = Waiting.Handoff,
            rows = listOf(taskRow(TaskState.NeedsYou, endedAt = 1L)),
        )
        assertFalse(QueueIntake.runWorking(ended, false, false))
        assertEquals(SendIntake.Start, QueueIntake.decide("再做一件", false, working = false, waiting = null))
    }

    /** A new planning job after the previous task ended is real work: a second line waits behind it. */
    @Test
    fun aPlanningJobAfterAnEndedTaskIsStillWorking() {
        val ended = AgentUiState(thinking = true, rows = listOf(taskRow(TaskState.Done, endedAt = 1L)))
        assertTrue(QueueIntake.runWorking(ended, plannerActive = true, loopActive = false))
    }

    /** An approval card is an in-flight run, not an ended one: a new line queues behind it. */
    @Test
    fun anApprovalWaitIsStillWorking() {
        val approval = AgentUiState(
            waiting = Waiting.Approve("App", "to", "body"),
            rows = listOf(taskRow(TaskState.NeedsYou, endedAt = null)),
        )
        assertTrue(QueueIntake.runWorking(approval, plannerActive = false, loopActive = false))
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            QueueIntake.decide("新任务", false, working = true),
        )
    }

    @Test
    fun anEmptyLineIsRefusedRatherThanQueued() {
        assertEquals(
            SendIntake.Refuse(SendIntake.RefuseReason.Empty),
            QueueIntake.decide("   ", hasAttachments = false, working = false),
        )
        // An attachment with no words is a real send (an image to describe).
        assertEquals(
            SendIntake.Start,
            QueueIntake.decide("   ", hasAttachments = true, working = false),
        )
    }

    @Test
    fun aClosedSessionQueuesNothing() {
        assertEquals(
            SendIntake.Refuse(SendIntake.RefuseReason.Closed),
            QueueIntake.decide("x", false, working = false, closed = true),
        )
    }

    // --- edit and cancel --------------------------------------------------------------------------------------

    /** A waiting line can be reworded, and its plan identity survives the edit. */
    @Test
    fun anEditAndACancelBothStopAtTheStartBoundary() {
        val queue = FollowUpQueue()
        val plain = QueuedFollowUp("q1", "c1", "原话")
        queue.add(plain)
        assertEquals(QueueEdit.Edited(plain.copy(text = "改过的话")), QueueEdits.edit(queue, "q1", "改过的话"))
        assertEquals("改过的话", queue.changes.value.single().text)

        assertEquals(QueueEdit.Cancelled(plain.copy(text = "改过的话")), QueueEdits.cancel(queue, "q1"))
        assertTrue(queue.changes.value.isEmpty())
    }

    /** A scheduled line keeps its window and check when its words are edited: those are the plan's, not the words'. */
    @Test
    fun editingAScheduledLineKeepsItsWindow() {
        val queue = FollowUpQueue()
        queue.add(
            QueuedFollowUp(
                "q2", "c1", "check the price", source = QueuedSource.Scheduled,
                windowKey = "plan1:1700000000000", checkGoal = "read the price", targetPkg = "com.jingdong.app.mall",
            ),
        )
        QueueEdits.edit(queue, "q2", "check it again")
        val edited = queue.changes.value.single()
        assertEquals("check it again", edited.text)
        assertEquals("plan1:1700000000000", edited.windowKey)
        assertEquals("read the price", edited.checkGoal)
        assertEquals("com.jingdong.app.mall", edited.targetPkg)
    }

    /** Once claimed, its run is starting: editing or cancelling then would change words under a running task. */
    @Test
    fun aClaimedLineCannotBeEditedOrCancelled() {
        val queue = FollowUpQueue()
        queue.add(QueuedFollowUp("q3", "c1", "开始了吗"))
        val claimed = queue.claimNext(isFree = { true }, onlyConversation = "c1").single()
        assertEquals("开始了吗", claimed.text)
        assertTrue("the queue marks it claimed", queue.changes.value.single().claimed)
        assertTrue(QueueEdits.edit(queue, "q3", "改成别的") is QueueEdit.Started)
        assertTrue(QueueEdits.cancel(queue, "q3") is QueueEdit.Started)
        assertEquals("开始了吗", queue.changes.value.single().text)
    }

    @Test
    fun anUnknownIdIsGoneRatherThanStarted() {
        val queue = FollowUpQueue()
        assertEquals(QueueEdit.Gone, QueueEdits.edit(queue, "nope", "x"))
        assertEquals(QueueEdit.Gone, QueueEdits.cancel(queue, "nope"))
    }

    @Test
    fun anEditToNothingIsRefused() {
        val queue = FollowUpQueue()
        queue.add(QueuedFollowUp("q4", "c1", "有内容"))
        assertEquals(QueueEdit.Gone, QueueEdits.edit(queue, "q4", "   "))
        assertEquals("有内容", queue.changes.value.single().text)
    }

    // --- the drain --------------------------------------------------------------------------------------------

    /** A wait is not "free": draining during one would start the next line instead of hearing the answer. */
    @Test
    fun theDrainWaitsForAQuestionToBeAnswered() {
        assertFalse(QueueDrainGate.mayDrain(busy = false, waiting = askingQuestion()))
        assertFalse(QueueDrainGate.mayDrain(busy = false, waiting = captcha()))
        assertFalse(QueueDrainGate.mayDrain(busy = true, waiting = null))
        assertTrue(QueueDrainGate.mayDrain(busy = false, waiting = null))
        assertFalse(QueueDrainGate.mayDrain(busy = false, waiting = null, closed = true))
    }

    /** A scheduled line whose window was already resolved must not run: it would report a second outcome. */
    @Test
    fun aScheduledLineWhoseWindowIsSettledDoesNotStart() {
        val item = QueuedFollowUp("q5", "c1", "plan goal", source = QueuedSource.Scheduled, windowKey = "plan1:5")
        assertFalse(QueueDrainGate.mayStart(item) { key -> key == "plan1:5" })
        assertTrue(QueueDrainGate.mayStart(item) { key -> key != "plan1:5" })
        assertTrue(QueueDrainGate.mayStart(QueuedFollowUp("q6", "c1", "typed")) { _ -> true })
    }

    @Test
    fun aWaitWithoutAnAnswerActionIsNotAnAnswerTarget() {
        val handoff = WaitingForOwner(
            waitKey = 9, kind = WaitingForOwner.Kind.Payment, detail = null,
            actions = WaitingForOwner.actionsFor(WaitingForOwner.Kind.Payment), startedAtMs = 0L,
        )
        assertNull("a payment has no reply box", if (QueueIntake.acceptsAnswer(handoff)) "answer" else null)
    }
}
