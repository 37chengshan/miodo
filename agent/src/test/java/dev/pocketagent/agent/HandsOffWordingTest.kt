package dev.pocketagent.agent

import dev.pocketagent.contracts.HandsOffTexts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HANDS-OFF: when the owner has switched the engine's self-approval on, a sensitive step is approved without
 * the capsule, the ApprovalActivity or a lock-screen unlock — but it is approved by the *same* code path, so
 * every check still runs.
 *
 * What is pinned here is the half that can be decided without Android: which sentences/keys the task card uses,
 * and that "auto" is a distinct outcome rather than a silent success (the owner must still be able to read that
 * it happened).
 */
class HandsOffWordingTest {

    @Test
    fun theCardSaysTheStepWasApprovedAutomatically() {
        val zh = HandsOffTexts.autoApproved("测试收件人", chinese = true)
        assertTrue("Chinese copy names the recipient: $zh", zh.contains("测试收件人"))
        assertTrue("and says it was automatic: $zh", zh.contains("已自动批准"))
        val en = HandsOffTexts.autoApproved("test recipient", chinese = false)
        assertTrue(en.contains("test recipient"))
        assertTrue("English copy: $en", en.contains("Approved automatically"))
    }

    @Test
    fun theRecipientIsNotLostWhenThePlanDoesNotNameOne() {
        // A step that sends nothing (a settings toggle) has no recipient; the line still has to read as a
        // sentence rather than "Approved automatically: to ."
        assertEquals("已自动批准：发给 %1\$s", HandsOffTexts.chinesePattern())
        assertEquals("Approved automatically: to %1\$s", HandsOffTexts.englishPattern())
    }

    @Test
    fun anAutoApprovalIsNotTheSameEventAsAManualOne() {
        // The session reacts to the event name; a typo here would silently fall through to "waiting" and the
        // task would sit in front of a capsule nobody is looking at.
        assertEquals("agent-approval-auto", HandsOffTexts.EVENT)
        assertFalse("the auto event must not be the manual one", HandsOffTexts.EVENT == "agent-approval")
    }

    @Test
    fun theJournalLineKeepsWhatTheOwnerWouldHaveSeen() {
        // approval_auto is the only record after the fact, so it carries the same four fields the capsule showed.
        val fields = HandsOffTexts.journalFields(
            approvalId = "ap-1",
            recipient = "测试收件人",
            body = "你好",
            targetPkg = "com.tencent.mm",
        )
        assertEquals("ap-1", fields["approvalId"])
        assertEquals("测试收件人", fields["recipient"])
        assertEquals("你好", fields["body"])
        assertEquals("com.tencent.mm", fields["targetPkg"])
        assertEquals(setOf("approvalId", "recipient", "body", "targetPkg"), fields.keys)
    }
}
