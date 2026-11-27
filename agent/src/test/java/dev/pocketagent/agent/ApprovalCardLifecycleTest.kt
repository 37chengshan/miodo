package dev.pocketagent.agent

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 11-22 acceptance blockers: the chat's approval card closes the moment the owner's answer (or its absence) is
 * known, an unanswered card is not reported as a refusal, the owner gets a person's amount of time, and the card
 * names the app rather than its package.
 */
class ApprovalCardLifecycleTest {
    private val root = File("..")
    private fun read(path: String) = File(root, path).readText()
    private val auth = read("m0c-lib/src/main/java/dev/pocketagent/m0c/AndroidAuthenticator.kt")
    private val session = read("agent/src/main/java/dev/pocketagent/agent/EngineSession.kt")

    @Test
    fun theAuthenticatorSaysWhenTheQuestionIsOver() {
        val awaitAt = auth.indexOf("val result = request.await()")
        val endAt = auth.indexOf("\"agent-approval-end\"")
        assertTrue("the end event follows the wait", awaitAt in 0 until endAt)
        assertTrue("a wait that ran out is told apart from a no", auth.contains("request.timedOut -> \"timeout\""))
    }

    @Test
    fun theOwnerHasLongerThanThirtySecondsButLessThanTheApprovalsLife() {
        val seconds = Regex("TIMEOUT_SECONDS = (\\d+)L").find(auth)!!.groupValues[1].toLong()
        val ttl = Regex("approvalTtlMillis = (\\d+)_000L").findAll(read("m0c-lib/src/main/java/dev/pocketagent/m0c/M0cService.kt"))
            .map { it.groupValues[1].toLong() }.toList()
        assertTrue("a person reads the card, then unlocks: $seconds s", seconds >= 60)
        // The stub engine (60 s) never asks a person; the two real engines live 120 s.
        assertTrue("an answer at the last second still finds a live approval", ttl.filter { it > 60 }.all { seconds < it })
    }

    @Test
    fun theCardClosesOnTheEndEventAndATimeoutIsNotARefusal() {
        val at = session.indexOf("\"agent-approval-end\" ->")
        assertTrue(at > 0)
        val handler = session.substring(at, session.indexOf("\"agent-flow\" ->", at))
        assertTrue("the card is cleared", handler.contains("waiting = null"))
        assertTrue("and the run is busy again until its end", handler.contains("task.copy(state = TaskState.Running)"))
        assertTrue(session.contains("TextKey.ApprovalTimedOut.takeIf"))
        assertTrue("both the chat line and the card use it", Regex("timedOutKey\\((result|back)\\)").findAll(session).count() == 2)
    }

    @Test
    fun theCardNamesTheStagesAppNotItsPackage() {
        val at = session.indexOf("\"agent-approval\" ->")
        val handler = session.substring(at, session.indexOf("\"agent-approval-end\" ->", at))
        assertTrue(handler.contains("appLabelFor(pkg, shown)"))
        val label = session.substring(session.indexOf("private fun appLabelFor("))
        assertTrue("a stage's own name before the launcher's", label.indexOf("p.subtasks") in 0 until label.indexOf("getApplicationLabel"))
    }

    @Test
    fun bothLanguagesHaveTheTimeoutLine() {
        for (dir in listOf("values", "values-en")) {
            assertTrue(dir, read("agent/src/main/res/$dir/strings.xml").contains("name=\"agent_approval_timed_out\""))
        }
    }
}
