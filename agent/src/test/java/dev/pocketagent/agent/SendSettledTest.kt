package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.Observation
import org.junit.Assert.assertEquals
import org.junit.Test

class SendSettledTest {
    private val screen = Observation(taskId = "t", epoch = 1L, capturedAt = 0L, generation = 1L, windows = emptyList(), elements = emptyList())
    private val unconfirmed = LoopResult.HandedBack(LoopHandback.UNCERTAIN, SendSettled.UNCONFIRMED)

    @Test
    fun aSendTaskThatSaysDoneWithoutASettledSendIsNotADelivery() {
        assertEquals(unconfirmed, SendSettled().verdict(LoopResult.Done("sent!"), sendsMessage = true))
    }

    @Test
    fun theSettlementsOwnAnswerStands() {
        val s = SendSettled()
        val delivered = LoopResult.Done("Sent to Alice")
        val settle = s.wrap { _, _, _ -> delivered }
        assertEquals(delivered, s.verdict(settle("k", screen, null), sendsMessage = true))
    }

    @Test
    fun theOwnersOwnFinishIsKeptAndADowngradeIsRecorded() {
        // 11-22 (OCR): "I finished it myself" is not the model's claim; the record follows a downgrade.
        val mine = LoopResult.Done("you finished it", ownerFinished = true)
        assertEquals(mine, SendSettled().verdict(mine, sendsMessage = true))
        val recorded = mutableListOf<String>()
        SendSettled().verdict(LoopResult.Done("sent!"), sendsMessage = true, onDowngrade = { recorded += it })
        assertEquals(listOf(SendSettled.UNCONFIRMED), recorded)
    }

    @Test
    fun aTaskThatSendsNothingIsUntouched() {
        assertEquals(LoopResult.Done("wifi is on"), SendSettled().verdict(LoopResult.Done("wifi is on"), sendsMessage = false))
    }

    @Test fun aModelCannotOverrideAnUnknownReceiptOrHideItBehindALaterSend() {
        val s = SendSettled()
        val unknown = LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
        s.wrap { _, _, _ -> unknown }("a", screen, screen)
        s.wrap { _, _, _ -> LoopResult.Done("another message sent") }("b", screen, screen)
        assertEquals(unknown, s.verdict(LoopResult.Done("all done"), sendsMessage = true))
        assertEquals(unknown, s.verdict(LoopResult.Done("all done"), sendsMessage = false))
    }
}
