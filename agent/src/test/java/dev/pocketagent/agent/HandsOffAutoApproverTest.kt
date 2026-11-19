package dev.pocketagent.agent

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.HandsOff
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.HandsOffAutoApprover
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * HANDS-OFF: the self-approval must leave the traces the owner's unlock leaves.
 *
 * The note that matters is `authReturned`: the E2E's "pause between app and IME" hook arms on it, and the only
 * scenario that can catch a "button changed after approval → sent anyway" bug is that paused one. An
 * auto-approval that skipped the note would make that scenario skip itself and report success — a check that
 * passes for never having run.
 */
class HandsOffAutoApproverTest {

    private fun approval() = Approval(
        approvalId = "ap-hands-off",
        taskId = "task-1",
        epoch = 1L,
        ttl = 30_000L,
        action = ActionRequest(
            actionId = "act-1",
            toolCallId = "call-1",
            observationGeneration = 1L,
            target = ActionTarget("send", "com.tencent.mm", 10, WindowType.APPLICATION, ElementRole.BUTTON, "发送"),
            params = ActionParams.Tap,
            expectedEffect = EffectDigest(recipient = "测试收件人", body = "今晚晚点回家", sha256 = "e"),
            deadline = 1_000_000L,
        ),
        targetDigest = TargetDigest(
            pkg = "com.tencent.mm", windowId = 10, ref = "send",
            role = ElementRole.BUTTON, label = "发送", sha256 = "x", displayId = 0,
        ),
        effectDigest = EffectDigest(recipient = "测试收件人", body = "今晚晚点回家", sha256 = "e"),
    )

    @Test
    fun anAutoApprovalNotesThatAuthenticationReturned() {
        var noted = 0
        val approver = HandsOffAutoApprover({ _, _ -> }, { _, _ -> }, { noted++ })

        assertEquals("the auto path approves", AuthResult.SUCCESS, approver.approve(approval()))
        assertEquals("the pause hook is armed exactly once per approval", 1, noted)
    }

    @Test
    fun theJournalLineAndEventCarryWhatTheCapsuleWouldHaveShown() {
        val journal = mutableListOf<Pair<String, Map<String, Any?>>>()
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val approver = HandsOffAutoApprover({ s, f -> journal += s to f }, { t, f -> events += t to f }, {})

        approver.approve(approval())

        assertEquals("one line explains one action nobody was asked about", 1, journal.size)
        assertEquals(HandsOff.JOURNAL_STAGE, journal[0].first)
        assertEquals("ap-hands-off", journal[0].second["approvalId"])
        assertEquals("测试收件人", journal[0].second["recipient"])
        assertEquals("今晚晚点回家", journal[0].second["body"])
        assertEquals("com.tencent.mm", journal[0].second["targetPkg"])

        assertEquals(1, events.size)
        assertEquals(HandsOff.EVENT, events[0].first)
        assertEquals("com.tencent.mm", events[0].second["app"])
        assertEquals("测试收件人", events[0].second["to"])
        assertEquals("今晚晚点回家", events[0].second["body"])
    }

    @Test
    fun anApprovalIsNeverRefusedByTheAutoPathItself() {
        // Hands-off skips the person, not the checks: the decision here is always "approved". Everything that
        // can still stop the send happens downstream, against a fresh look at the screen.
        val approver = HandsOffAutoApprover({ _, _ -> }, { _, _ -> }, {})
        repeat(3) { assertEquals("approved every time", AuthResult.SUCCESS, approver.approve(approval())) }
    }
}
