package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.Observation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        val delivered = LoopResult.Done("Sent to Alice", receipt = true)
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

    @Test
    fun aModelCannotOverrideAnUnknownReceiptOrHideItBehindALaterSend() {
        val s = SendSettled()
        val unknown = LoopResult.HandedBack(LoopHandback.UNCERTAIN, "send_unknown")
        s.wrap { _, _, _ -> unknown }("a", screen, screen)
        s.wrap { _, _, _ -> LoopResult.Done("another message sent", receipt = true) }("b", screen, screen)
        assertEquals(unknown, s.verdict(LoopResult.Done("all done"), sendsMessage = true))
        assertEquals(unknown, s.verdict(LoopResult.Done("all done"), sendsMessage = false))
    }

    @Test
    fun sendIntentDetectorDistinguishesSingleEntryOutboundSendFromReadOnlyAndDraftTasks() {
        // T5 benchmark prompt (single-entry Mika bypasses pre-planner so AgentPlan.to == "")
        assertTrue(
            SendIntentDetector.expectsMessageSend(
                "打开微聊，找到和「爸」的会话，结合他发来的消息，替我回复一条合适的关心他的话并发送",
                planSendsMessage = false,
            ),
        )
        assertTrue(SendIntentDetector.expectsMessageSend("给妈妈发条微信说明天回家"))
        assertTrue(SendIntentDetector.expectsMessageSend("Send a message to Dad saying I will be home for dinner"))

        // Draft-only / explicit do-not-send must NOT demand an outbound receipt
        assertFalse(SendIntentDetector.expectsMessageSend("在微聊里给爸把回复内容先输进去，只输入不要发送"))
        assertFalse(SendIntentDetector.expectsMessageSend("Draft a text to Alice, don't send it yet"))

        // Read-only message inspection must NOT be misclassified as outbound send
        assertFalse(SendIntentDetector.expectsMessageSend("帮我看看爸在微聊里发了什么消息"))
        assertFalse(SendIntentDetector.expectsMessageSend("查看微信里有没有未读消息"))

        // Combined read + explicit reply IS an outbound send
        assertTrue(SendIntentDetector.expectsMessageSend("看看爸发了什么消息并回复他说周末回家"))
    }

    @Test
    fun unsettledSendAttemptsAndHallucinatedSentClaimsNeverReportFalseDone() {
        // 1. Pre-dispatch refusal (`effect_unobservable`) -> FAILED, never Done
        val effectUnobs = SendSettled().apply { noteUnsettledAttempt("effect_unobservable") }
        assertEquals(
            LoopResult.HandedBack(LoopHandback.ENGINE, "effect_unobservable"),
            effectUnobs.verdict(LoopResult.Done("已经发好了"), sendsMessage = false),
        )

        // 2. Owner cancelled approval (`auth_cancel`) -> CANCELLED, never Done
        val cancelled = SendSettled().apply { noteUnsettledAttempt("auth_cancel") }
        assertEquals(
            LoopResult.HandedBack(LoopHandback.DECLINED, "auth_cancel"),
            cancelled.verdict(LoopResult.Done("好的，已完成"), sendsMessage = true),
        )

        // 3. Approval card expired (`approval_expired`) -> NEEDS_USER, never Done
        val expired = SendSettled().apply { noteUnsettledAttempt("approval_expired") }
        assertEquals(
            LoopResult.HandedBack(LoopHandback.OWNER_TIMEOUT, "approval_expired"),
            expired.verdict(LoopResult.Done("消息已发送"), sendsMessage = true),
        )

        // 4. Retry after approval_expired that subsequently settles a real receipt -> Done stands!
        val retriedAndDelivered = SendSettled()
        retriedAndDelivered.noteUnsettledAttempt("approval_expired")
        val settle = retriedAndDelivered.wrap { _, _, _ -> LoopResult.Done("已发送给爸", receipt = true) }
        settle("approval-2", screen, screen)
        assertEquals(
            LoopResult.Done("我已经替您回复爸爸了"),
            retriedAndDelivered.verdict(LoopResult.Done("我已经替您回复爸爸了"), sendsMessage = true),
        )

        // 5. Unprompted / hallucinated "message sent" reply with zero settled receipt -> downgraded even if sendsMessage == false
        assertEquals(
            unconfirmed,
            SendSettled().verdict(LoopResult.Done("我已经替您把关心的话发送给爸爸了。"), sendsMessage = false),
        )
        // Honest explanation that message was NOT sent is preserved on non-send runs
        val honestNotSent = LoopResult.Done("消息未能发送，请您在屏幕上手动点击发送确认。")
        assertEquals(honestNotSent, SendSettled().verdict(honestNotSent, sendsMessage = false))
    }

    @Test
    fun onlyAnExplicitReceiptProvesDeliveryAndKnownNotSentCanBeRetried() {
        val send = SendSettled()
        val done = LoopResult.Done("已发送")
        send.wrap { _, _, _ -> done }("first", screen, screen)
        assertEquals(unconfirmed, send.verdict(done, sendsMessage = true))
        val notSent = LoopResult.HandedBack(LoopHandback.ENGINE, "send_not_sent")
        send.wrap { _, _, _ -> notSent }("second", screen, screen)
        assertEquals(notSent, send.verdict(done, sendsMessage = true))
        send.wrap { _, _, _ -> done.copy(receipt = true) }("third", screen, screen)
        assertEquals(done, send.verdict(done, sendsMessage = true))
        send.noteUnsettledAttempt("send_not_approved")
        assertTrue(send.verdict(done, sendsMessage = true) is LoopResult.HandedBack)
    }

    @Test
    fun negationInsideMessageDoesNotHideSendAndNegationInGoalOverridesPlanHint() {
        assertTrue(SendIntentDetector.expectsMessageSend("帮我发消息给爸：“别发送草稿”"))
        assertTrue(SendIntentDetector.expectsMessageSend("把草稿发给爸，帮我发送消息"))
        assertFalse(SendIntentDetector.expectsMessageSend("先把消息写好，别点击发送", planSendsMessage = true))
        assertTrue(SendIntentDetector.claimsMessageSent("第一条没发送。消息已发送给爸。"))
        assertFalse(SendIntentDetector.claimsMessageSent("请确认后发送消息。"))
        assertFalse(SendIntentDetector.claimsMessageSent("已发给工作账户。"))
        assertFalse(SendIntentDetector.claimsMessageSent("已将文件发给工作账户。"))
        assertTrue(SendIntentDetector.claimsMessageSent("短信已发送给爸。"))
    }
}
