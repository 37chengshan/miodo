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
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Stage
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

    private class RecordingStore : JournalStore {
        val events = mutableListOf<JournalEvent>()
        override fun append(event: JournalEvent) { events += event }
        override fun readAll(): List<JournalEvent> = events.toList()
    }

    private val clock = object : Clock { override fun now(): Long = 1_000_000L }

    private fun approver(
        store: JournalStore? = RecordingStore(),
        event: (String, Map<String, String>) -> Unit = { _, _ -> },
        noted: () -> Unit = {},
    ) = HandsOffAutoApprover({ store }, clock, event, noted)

    @Test
    fun anAutoApprovalNotesThatAuthenticationReturned() {
        var noted = 0
        val approver = approver(noted = { noted++ })

        assertEquals("the auto path approves", AuthResult.SUCCESS, approver.approve(approval()))
        assertEquals("the pause hook is armed exactly once per approval", 1, noted)
    }

    @Test
    fun theJournalLineAndEventCarryWhatTheCapsuleWouldHaveShown() {
        val store = RecordingStore()
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val approver = approver(store = store, event = { t, f -> events += t to f })

        approver.approve(approval())

        // A real journal event, on the store the engine writes: reading the journal afterwards must answer
        // "was a person asked" without a second file.
        assertEquals("one line explains one action nobody was asked about", 1, store.events.size)
        val line = store.events[0]
        assertEquals(Stage.APPROVAL_AUTO, line.stage)
        assertEquals("approval_auto", line.stage.wire)
        assertEquals("ap-hands-off", line.detail["approvalId"])
        assertEquals("测试收件人", line.detail["recipient"])
        assertEquals("今晚晚点回家", line.detail["body"])
        assertEquals("com.tencent.mm", line.detail["targetPkg"])
        assertEquals("act-1", line.actionId)
        assertEquals("task-1", line.taskId)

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
        val approver = approver()
        repeat(3) { assertEquals("approved every time", AuthResult.SUCCESS, approver.approve(approval())) }
    }
}
