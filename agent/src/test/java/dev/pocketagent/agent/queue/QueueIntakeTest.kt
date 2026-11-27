package dev.pocketagent.agent.queue

import dev.pocketagent.agent.WaitingForOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6c / QUEUE01: where a line the owner says lands, and when a queued one may start.
 *
 * The three sentences the acceptance names, one group each:
 *  1. **"a line during a task is queued, can be edited and cancelled, and starts at a defined moment"** —
 *     [theIntakeOrder] and [anEditAndACancelBothStopAtTheStartBoundary];
 *  2. **"a line said while the run asks a question is the answer, not a new queued task"** (device bug H9) —
 *     [aQuestionTakesTheNextLineAsItsAnswer] and [onlyAWaitThatTakesARepliesTakesALine];
 *  3. **"a task that already ended must not show as queued"** — [aFreeSessionStartsInsteadOfQueueing].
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

    // --- the intake order -------------------------------------------------------------------------------------

    /** A sentence said while the run is frozen on a question is the answer — checked before "busy" (H9). */
    @Test
    fun aQuestionTakesTheNextLineAsItsAnswer() {
        val intake = QueueIntake.decide(
            text = "用工作账号",
            hasAttachments = false,
            busy = true,
            waiting = askingQuestion(),
        )
        assertEquals(SendIntake.Answer, intake)
    }

    /** A captcha card is cleared on the card, not by typing: a line said then is a new task. */
    @Test
    fun onlyAWaitThatTakesARepliesTakesALine() {
        assertFalse(QueueIntake.acceptsAnswer(captcha()))
        assertTrue(QueueIntake.acceptsAnswer(askingQuestion()))
        assertFalse(QueueIntake.acceptsAnswer(null))
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            QueueIntake.decide("再试一次", hasAttachments = false, busy = true, waiting = captcha()),
        )
    }

    /** The order is the content: answer beats busy beats pending-ahead beats start. */
    @Test
    fun theIntakeOrder() {
        // An answer wins over a busy task and over lines already waiting.
        assertEquals(
            SendIntake.Answer,
            QueueIntake.decide("A", false, busy = true, waiting = askingQuestion(), pendingAhead = 3),
        )
        // Busy queues, and says which kind of waiting it is.
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.Busy),
            QueueIntake.decide("B", false, busy = true, pendingAhead = 2),
        )
        // Not busy, but lines are already waiting: this one does not overtake them.
        assertEquals(
            SendIntake.Queue(SendIntake.QueueReason.PendingAhead),
            QueueIntake.decide("C", false, busy = false, pendingAhead = 1),
        )
    }

    /** QUEUE01's own sentence: a task that already ended must not show as queued — a free session starts. */
    @Test
    fun aFreeSessionStartsInsteadOfQueueing() {
        assertEquals(SendIntake.Start, QueueIntake.decide("新任务", false, busy = false, pendingAhead = 0))
    }

    @Test
    fun anEmptyLineIsRefusedRatherThanQueued() {
        assertEquals(
            SendIntake.Refuse(SendIntake.RefuseReason.Empty),
            QueueIntake.decide("   ", hasAttachments = false, busy = false),
        )
        // An attachment with no words is a real send (an image to describe).
        assertEquals(
            SendIntake.Start,
            QueueIntake.decide("   ", hasAttachments = true, busy = false),
        )
    }

    @Test
    fun aClosedSessionQueuesNothing() {
        assertEquals(
            SendIntake.Refuse(SendIntake.RefuseReason.Closed),
            QueueIntake.decide("x", false, busy = false, closed = true),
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
        // `claimNext` returns the item as it was queued; the *queue* is what now says claimed, which is what the strip
        // reads and what the boundary below is about.
        assertEquals("开始了吗", claimed.text)
        assertTrue("the queue marks it claimed", queue.changes.value.single().claimed)
        assertTrue(QueueEdits.edit(queue, "q3", "改成别的") is QueueEdit.Started)
        assertTrue(QueueEdits.cancel(queue, "q3") is QueueEdit.Started)
        // And nothing changed on disk.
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
        // An ordinary line has no window: always startable.
        assertTrue(QueueDrainGate.mayStart(QueuedFollowUp("q6", "c1", "typed")) { _ -> true })
    }

    /** The two queue reasons read differently, which is the whole point of having two. */
    @Test
    fun theTwoQueueReasonsAreDistinct() {
        val busy = QueueIntake.decide("x", false, busy = true)
        val ahead = QueueIntake.decide("x", false, busy = false, pendingAhead = 1)
        assertEquals(SendIntake.Queue(SendIntake.QueueReason.Busy), busy)
        assertEquals(SendIntake.Queue(SendIntake.QueueReason.PendingAhead), ahead)
        assertTrue(busy != ahead)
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
