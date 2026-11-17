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
