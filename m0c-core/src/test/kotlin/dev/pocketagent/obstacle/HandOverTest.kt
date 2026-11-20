package dev.pocketagent.obstacle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * The rules ported from wangzan101/Mika (Apache-2.0, app/takeover/Takeover.kt). Each test names the rule it pins,
 * because these are the ones that cost a run (or the owner's screen) when they are wrong.
 */
class HandOverStateTest {

    private fun state() = HandOverState()

    @Test
    fun aRequestWaitsAndTheKeyIdentifiesIt() {
        val s = state()
        val request = s.request(HumanReason.CAPTCHA, "请完成验证", nowMs = 1_000)
        assertEquals(HandOverStage.Waiting, s.stage)
        assertEquals(1, request.waitKey)
        assertEquals(HumanReason.CAPTCHA, request.reason)
        assertEquals("请完成验证", request.detail)
        assertTrue(s.waiting)
        assertFalse(s.handedOver)
    }

    @Test
    fun anAnswerForAnOlderRequestIsRefused() {
        // A button on a stale card must never resume a newer run: every answer carries the key of the request it
        // was shown for.
        val s = state()
        s.request(HumanReason.CAPTCHA, "first", nowMs = 1_000)
        s.end()
        s.request(HumanReason.PAYMENT, "second", nowMs = 2_000)
        assertNull(s.answer(1, HandOverAnswer.Handled), "the first request's key is not the current one")
        assertEquals(HandOverAnswer.Handled, s.answer(2, HandOverAnswer.Handled)?.answer)
        assertEquals(
            HandOverAnswer.Handled,
            s.answer(null, HandOverAnswer.Handled)?.answer,
            "a keyless press is the in-app button and always applies",
        )
    }

    @Test
    fun takingItMovesToHandedOverBeforeAnythingIsMoved() {
        // The stage flips first: a watcher that reads it while the app is on its way to the owner must not see
        // "still waiting" and conclude the owner took the app by accident.
        val s = state()
        s.request(HumanReason.LOGIN, "sign in", nowMs = 1_000)
        val taken = s.take(null, nowMs = 2_000)!!
        assertEquals(HandOverStage.HandedOver, s.stage)
        assertEquals(2_000L, taken.handOverAtMs)
        assertEquals(Long.MAX_VALUE, taken.remindAtMs, "no reminder while the owner has it")
        assertNull(s.take(null, nowMs = 3_000), "a second take does nothing")
    }

    @Test
    fun aFailedMoveGoesBackToWaitingWithTheReason() {
        // `am display move-stack` is unverified on API 37/OEMs: when it is refused the task stays where it was and
        // the owner is told to use the live view, rather than the app vanishing from a screen nobody sees.
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000)
        s.take(null, nowMs = 2_000)
        val after = s.moveFailed(HandOverProblem.MoveToMainFailed)!!
        assertEquals(HandOverStage.Waiting, after.stage)
        assertEquals(HandOverProblem.MoveToMainFailed, after.problem)
        assertTrue(s.waiting)
    }

    @Test
    fun handlingItNeedsTheTaskMovedBackFirst() {
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000)
        s.take(null, nowMs = 2_000)
        val decision = s.answer(null, HandOverAnswer.Handled)!!
        assertTrue(decision.moveBack, "carrying on with the owner's screen would drive a screen they are using")
        assertFalse(decision.nothingToMove)
    }

    @Test
    fun skippingMovesNothingAndFinishedMyselfMovesBack() {
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000)
        s.take(null, nowMs = 2_000)
        assertFalse(s.answer(null, HandOverAnswer.Skipped)!!.moveBack, "Mika: a skip did not hand anything back")
        assertTrue(s.answer(null, HandOverAnswer.FinishedMyself)!!.moveBack)
        assertFalse(
            s.answer(null, HandOverAnswer.Cancelled)!!.moveBack,
            "a cancelled task stays where the owner can see it",
        )
    }

    @Test
    fun aTaskAlreadyOnTheOwnersScreenHasNothingToMove() {
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000, onOwnScreen = true)
        s.take(null, nowMs = 2_000)
        val decision = s.answer(null, HandOverAnswer.FinishedMyself)!!
        assertTrue(decision.nothingToMove)
    }

    @Test
    fun theRequestIsNotOverUntilTheAnswerIsCarriedOut() {
        // Confirming before the move back would report a hand-back while the app is still on the owner's screen.
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000)
        s.take(null, nowMs = 2_000)
        s.answer(null, HandOverAnswer.Handled)
        assertEquals(HandOverStage.HandedOver, s.stage)
        assertTrue(s.confirmed() != null)
        assertEquals(HandOverStage.None, s.stage)
        assertNull(s.answer(null, HandOverAnswer.Handled), "a late answer after the request ended applies to nothing")
    }

    @Test
    fun waitingIsNeverAFailureButItIsReminded() {
        // Mika: an unanswered hand-over keeps the task and the scene, and re-announces; it never becomes a failure.
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 0)
        assertFalse(s.reminderDue(HandOverState.REMIND_AFTER_MS - 1))
        assertTrue(s.reminderDue(HandOverState.REMIND_AFTER_MS))
        val after = s.reminded(HandOverState.REMIND_AFTER_MS)!!
        assertEquals(HandOverStage.Waiting, after.stage)
        assertFalse(s.reminderDue(HandOverState.REMIND_AFTER_MS + 1))
        assertTrue(s.reminderDue(2 * HandOverState.REMIND_AFTER_MS))
    }

    @Test
    fun aTakenOverRequestIsNotReminded() {
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 0)
        s.take(null, nowMs = 1)
        assertFalse(s.reminderDue(10 * HandOverState.REMIND_AFTER_MS), "the owner is holding it; nothing to remind")
        assertEquals(
            Long.MAX_VALUE,
            s.reminded(10 * HandOverState.REMIND_AFTER_MS)!!.remindAtMs,
            "a taken request keeps no reminder time",
        )
    }

    @Test
    fun endingReleasesIt() {
        val s = state()
        s.request(HumanReason.CAPTCHA, null, nowMs = 1_000)
        assertEquals(1, s.end()!!.waitKey)
        assertEquals(HandOverStage.None, s.stage)
        assertNull(s.answer(null, HandOverAnswer.Handled))
    }
}
