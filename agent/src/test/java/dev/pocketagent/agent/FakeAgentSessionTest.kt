package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeAgentSessionTest {
    @Test
    fun sendToApprovalToDone() {
        val s = FakeAgentSession(clock = { 42L })
        s.send("给测试收件人发消息")
        assertTrue(s.thinking)
        s.next() // plan + task
        assertTrue(s.rows.any { it is Row.Task })
        s.next(); s.next() // steps
        assertTrue(s.waiting is Waiting.Approve)
        val task = s.rows.last { it is Row.Task } as Row.Task
        assertEquals(TaskState.NeedsYou, task.state)
        s.allow()
        assertEquals(TaskState.Done, (s.rows.last { it is Row.Task } as Row.Task).state)
        assertNull(s.waiting)
        assertTrue(s.rows.last() is Row.Assistant)
    }

    @Test
    fun askAgainSendsTheSameWordsAndKeepsTheRows() {
        // C5 in the gallery: the preview must behave like the session, or a design review of the menu shows a button
        // that does nothing.
        val s = FakeAgentSession(clock = { 42L })
        s.send("给测试收件人发消息")
        s.next(); s.next(); s.next(); s.next()
        val owner = s.rows.filterIsInstance<Row.User>().single()
        val before = s.rows.size

        assertEquals(RetryFrom.Asked, s.retryFrom(owner.id))
        assertEquals("the same sentence twice", 2, s.rows.filterIsInstance<Row.User>().count { it.text == owner.text })
        assertTrue("nothing above it was dropped", s.rows.contains(owner))
        assertTrue("and nothing else was", s.rows.size >= before)

        val reply = s.rows.filterIsInstance<Row.Assistant>().first()
        assertEquals(RetryFrom.Refused(RetryRefusal.NotAnOwnerMessage), s.retryFrom(reply.id))
    }

    @Test
    fun denyStopsAndResetClears() {
        val s = FakeAgentSession()
        s.send("x"); s.next(); s.next(); s.next()
        s.deny()
        assertEquals(TaskState.Stopped, (s.rows.last { it is Row.Task } as Row.Task).state)
        s.reset()
        assertTrue(s.rows.isEmpty())
        assertEquals(Mood.Ready, s.mood)
    }
}
