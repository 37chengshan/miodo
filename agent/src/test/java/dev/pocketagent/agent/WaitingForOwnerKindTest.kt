package dev.pocketagent.agent

import dev.pocketagent.obstacle.HumanReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 11-22 (OCR): need_verification sends a reason *and* the model's description; the reason picks the card. */
class WaitingForOwnerKindTest {

    @Test
    fun aVerificationHandOverOpensTheTakeOverCardEvenWithADescription() {
        val kind = WaitingForOwner.kindFor(HumanReason.CAPTCHA, "drag the slider")
        assertEquals(WaitingForOwner.Kind.Captcha, kind)
        assertTrue(WaitingForOwner.Action.TakeOver in WaitingForOwner.actionsFor(kind))
        assertEquals(WaitingForOwner.Kind.Captcha, WaitingForOwner.kindFor(HumanReason.CAPTCHA, ""))
    }

    @Test
    fun aQuestionWithNoReasonIsStillAReplyBox() {
        assertEquals(WaitingForOwner.Kind.Question, WaitingForOwner.kindFor(null, "which account?"))
        assertEquals(WaitingForOwner.Kind.Blocked, WaitingForOwner.kindFor(null, null))
        assertEquals(WaitingForOwner.Kind.Login, WaitingForOwner.kindFor(HumanReason.VERIFICATION_CODE, "code?"))
        assertEquals(WaitingForOwner.Kind.Payment, WaitingForOwner.kindFor(HumanReason.PAYMENT, null))
    }
}
