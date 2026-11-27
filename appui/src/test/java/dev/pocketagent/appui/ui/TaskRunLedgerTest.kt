package dev.pocketagent.appui.ui

import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.RunRequestKey
import dev.pocketagent.agent.runui.TaskRunLedger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4 / ASK01: an answer goes to the run that asked, exactly once, and never after it stopped being asked.
 *
 * The device rules behind these: a question and an approval are answered by name (a request id), a late or repeated
 * tap must produce zero actions, and an answer that could not be handed over must not burn the question — otherwise a
 * transient failure silently swallows the owner's reply.
 */
class TaskRunLedgerTest {

    private val start = RunUiEvent.Started("run-1", 1, 1_000, "查价格", "京东", listOf("打开", "搜索"), taskRowId = 5)

    private fun question(reqId: Int = 10, expiresAtMs: Long? = null) = RunUiEvent.Question(
        "run-1", 2, 1_100, reqId, "用哪个账号？", listOf("工作号", "私人号"), 42, "用哪个账号？", expiresAtMs,
    )

    private fun approval(reqId: Int = 20, expiresAtMs: Long? = null) = RunUiEvent.Approval(
        "run-1", 2, 1_100, reqId, "支付", "京东", "Mac mini", "¥4499", expiresAtMs,
    )

    private class Recorder {
        val sent = mutableListOf<dev.pocketagent.agent.runui.TaskRunCommand>()
        var accept = true
        fun dispatch() = { c: dev.pocketagent.agent.runui.TaskRunCommand ->
            if (!accept) false else { sent += c; true }
        }
    }

    private fun ledger(now: Long = 1_500, rec: Recorder = Recorder()) =
        TaskRunLedger(clock = { now }, dispatch = rec.dispatch()) to rec

    @Test
    fun anAnswerReachesTheRunThatAskedAndCarriesTheRequestId() {
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(question(10))
        val key = RunRequestKey("run-1", 10)
        assertTrue(l.respond(TaskRunCommand.Answer(key, "工作号")))
        assertEquals(listOf(TaskRunCommand.Answer(key, "工作号")), rec.sent)
    }

    @Test
    fun aSecondAnswerForTheSameRequestDoesNothing() {
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(question(10))
        val key = RunRequestKey("run-1", 10)
        assertTrue(l.respond(TaskRunCommand.Answer(key, "工作号")))
        assertFalse("a double tap must not send twice", l.respond(TaskRunCommand.Answer(key, "私人号")))
        assertEquals(1, rec.sent.size)
    }

    @Test
    fun anAnswerForADifferentRequestIsRefused() {
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(question(10))
        assertFalse(l.respond(TaskRunCommand.Answer(RunRequestKey("run-1", 11), "工作号")))
        assertTrue("nothing was sent", rec.sent.isEmpty())
    }

    @Test
    fun anAnswerForAnotherRunIsRefused() {
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(question(10))
        assertFalse("a second run in the same conversation must not consume this question",
            l.respond(TaskRunCommand.Answer(RunRequestKey("run-2", 10), "工作号")))
        assertTrue(rec.sent.isEmpty())
    }

    @Test
    fun aLateAnswerAfterTheDeadlineDoesNothing() {
        val (l, rec) = ledger(now = 9_000)
        l.publish(start)
        l.publish(question(10, expiresAtMs = 5_000))
        assertFalse("a tap after the deadline must not act", l.respond(TaskRunCommand.Answer(RunRequestKey("run-1", 10), "工作号")))
        assertTrue(rec.sent.isEmpty())
    }

    @Test
    fun aFailedHandOffDoesNotBurnTheQuestion() {
        val rec = Recorder().apply { accept = false }
        val (l, _) = ledger(rec = rec)
        l.publish(start)
        l.publish(question(10))
        val key = RunRequestKey("run-1", 10)
        assertFalse("the dispatch refused it", l.respond(TaskRunCommand.Answer(key, "工作号")))
        rec.accept = true
        assertTrue("the owner may try again, since nothing was sent", l.respond(TaskRunCommand.Answer(key, "工作号")))
        assertEquals(1, rec.sent.size)
    }

    @Test
    fun anApprovalIsDecidedOnceAndANoIsCarriedAsANo() {
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(approval(20))
        val key = RunRequestKey("run-1", 20)
        assertTrue(l.respond(TaskRunCommand.Decide(key, allow = false)))
        assertFalse("the same decision twice must not reach the run twice", l.respond(TaskRunCommand.Decide(key, allow = true)))
        assertEquals(listOf(TaskRunCommand.Decide(key, false)), rec.sent)
    }

    @Test
    fun anExpiredApprovalIsNotSentEvenIfTapped() {
        val (l, rec) = ledger(now = 70_001)
        l.publish(start)
        l.publish(approval(20, expiresAtMs = 70_000))
        assertFalse(l.respond(TaskRunCommand.Decide(RunRequestKey("run-1", 20), allow = true)))
        assertTrue(rec.sent.isEmpty())
    }

    @Test
    fun aQuestionAndAnApprovalAreNotTheSameChannel() {
        // Deciding request 20 must not answer the question, and vice versa.
        val (l, rec) = ledger()
        l.publish(start)
        l.publish(question(10))
        assertFalse("there is no approval 10", l.respond(TaskRunCommand.Decide(RunRequestKey("run-1", 10), allow = true)))
        assertTrue(rec.sent.isEmpty())
    }

    @Test
    fun cardsAreKeyedByTheirTaskRowSoAListCanDrawThem() {
        val (l, _) = ledger()
        l.publish(start)
        assertEquals(5L, l.card(5)?.taskRowId)
        assertNull(l.card(6))
        l.forget("run-1")
        assertNull("a forgotten run leaves nothing to draw", l.card(5))
    }

    @Test
    fun anEventBeforeItsStartIsDropped() {
        val (l, _) = ledger()
        assertNull("a step with no run yet has nowhere to go", l.publish(RunUiEvent.Step("run-1", 2, 1_200, 0, StepUiState.Done)))
        assertTrue(l.cards().isEmpty())
    }

    @Test
    fun twoRunsInOneConversationKeepTheirOwnCards() {
        val (l, _) = ledger()
        l.publish(start)
        l.publish(RunUiEvent.Started("run-2", 1, 2_000, "看版本", "设置", listOf("打开设置"), taskRowId = 6))
        l.publish(RunUiEvent.Step("run-2", 2, 2_100, 0, StepUiState.Done))
        assertEquals("the first run's plan is untouched", List(2) { StepUiState.Pending }, l.card(5)!!.stepStates)
        assertEquals(listOf(StepUiState.Done), l.card(6)!!.stepStates)
    }
}
