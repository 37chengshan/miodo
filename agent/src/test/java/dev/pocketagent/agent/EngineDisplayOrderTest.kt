package dev.pocketagent.agent

import dev.pocketagent.agent.display.RunPhase
import dev.pocketagent.agent.display.RunProgress
import dev.pocketagent.agent.display.WaitReason
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VD-PROD-A item 4, the part that can be read off the source: the order of a run.
 *
 * The device behaviour is [dev.pocketagent.agent.display.TaskDisplayTest]'s job; what this pins is that
 * the session *uses* it in the right place. Two mistakes are cheap to write and expensive on a phone:
 * launching the target before its display exists (the app opens on the owner's screen, and the
 * observation then reports a screen the task is not on), and leaving the display alive after the run
 * (a shell process and a hidden window stay up with nobody driving them). Both were shippable bugs in
 * this repo, so both are asserted against the actual source rather than described in a comment.
 */
class EngineDisplayOrderTest {

    private val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()

    /** The loop body of [EngineSession.startEngine], from the coroutine that runs a task to its end. */
    private val loopBody: String =
        session.substringAfter("loopJob = scope.launch(LoopDispatcher.single) {", "")
            .substringBefore("    /**\n     * Whether this task runs at all")

    @Test
    fun theDisplayIsMadeBeforeTheTargetIsLaunched() {
        val display = loopBody.indexOf("startTaskDisplay(")
        val launch = loopBody.indexOf("launchTargetFromForeground(")
        assertTrue("the loop must make the task's display", display >= 0)
        assertTrue("and it must launch the target", launch >= 0)
        assertTrue("the display comes first: a launch before it lands on the owner's screen", display < launch)
    }

    @Test
    fun theRunModeIsReadOnceBeforeTheLoopStarts() {
        // activeRunMode is frozen at send(); the loop must not re-read the preference, or a settings
        // change mid-run would move a task between screens.
        //
        // Port/queue-triggers moved the body into sendInternal (the queue drains a line through the same path
        // without adding a second user row), so the anchor is that function — the rule it pins is unchanged: one
        // resolution per send, and the loop then uses the frozen value.
        val send = session.substringAfter("private fun sendInternal(").substringBefore("val thoughtId")
        assertTrue("the mode is resolved once per send", "activeRunMode = options.resolveMode(preferredRunMode())" in send)
        assertTrue(
            "and the loop uses that frozen value, not a fresh read",
            "val mode = activeRunMode" in session,
        )
        assertTrue("the loop never re-reads the preference", "preferredRunMode()" !in loopBody)
    }

    /**
     * M12b: the owner's own line is on screen before the knowledge/memory read starts.
     *
     * The read is real file work — 65 bundled guides plus the encrypted memory file — and it moved off the main
     * thread (M10a). The row that says what the owner asked for must already be published when it runs, or a slow
     * disk is an empty chat with no sentence. The ordering is the claim, so it is read off the source: the row
     * publish inside [EngineSession.sendInternal] precedes the first `withContext(Dispatchers.IO)` in that method.
     */
    @Test
    fun userRowIsPublishedBeforeKnowledgeIo() {
        val send = session.substringAfter("private fun sendInternal(")
            .substringBefore("\n    private fun ")
        val row = send.indexOf("rows = if (addUserRow) it.rows + Row.User(++seq, text) else it.rows")
        val io = send.indexOf("withContext(Dispatchers.IO)")
        assertTrue("the owner's row is published in sendInternal", row >= 0)
        assertTrue("the knowledge/memory read runs in sendInternal", io >= 0)
        assertTrue("the row is published before the IO read: row=$row io=$io", row < io)
    }

    @Test
    fun everyWayOutOfARunReleasesTheDisplay() {
        // The release lives in a finally, which is the only shape that covers done, ask, handback,
        // stop and an exception without each path having to remember it — and it goes through the
        // non-cancellable helper, because stop() cancels this very job (see DisplayReleaseOnStopTest).
        val finallyAt = loopBody.indexOf("} finally {")
        assertTrue("the loop ends in a finally", finallyAt >= 0)
        val tail = loopBody.substring(finallyAt)
        assertTrue(
            "the finally releases the display through the non-cancellable helper",
            "releaseDisplayRegardlessOfCancellation(release)" in tail,
        )
        assertTrue("and never calls the release directly", "release?.invoke()" !in tail)
    }

    @Test
    fun virtualOnlyRefusesToRunWithoutADisplayAndAutoAsksFirst() {
        assertTrue("VirtualOnly cannot quietly take the owner's screen", "TextKey.VirtualUnavailable" in session)
        // ENGINE-1124 §1: the fallback is a notice, not a sentence. `VirtualFellBack` was the copy that arrived
        // after the screen had already changed, and the contract removed it from the message stream entirely.
        assertFalse("no fallback line in the message stream", "TextKey.VirtualFellBack" in session)
        assertTrue("Auto asks through the degrade notice", "askDegrade(" in session)
        // Foreground must not even try: the device layer decides that, and this is the mode it is given.
        assertTrue(
            "the mode reaches the device layer unchanged",
            "mode.toDisplayMode()" in session,
        )
    }

    @Test
    fun aFallbackIsAQuestionBeforeTheTargetIsOpenedAndNeverASentence() {
        // AUTO-STALL had two halves: a sentence written from another coroutine (so it arrived after the switch it
        // announced, or never) and a launch that did not depend on any answer. ENGINE-1124 §1 removes both: the
        // degrade notice is the question, and a declined/unanswered notice ends the run before the launch.
        val fallback = session.substringAfter("private suspend fun fellBackToOwnerScreen(")
            .substringBefore("    private suspend fun sayNow(")
        assertFalse("no chat line in the fallback path", "sayNow(" in fallback)
        assertTrue("the owner is asked through the contract", "askDegrade(" in fallback)
        // Inside the asking branch: refuse first, and the runnable screen only after the answer.
        val asking = fallback.substringAfter("ForegroundFallback.AskFirst ->")
        val refused = asking.indexOf("refuseRun(")
        val taskScreen = asking.indexOf("TaskScreen(run = true, fellBackToMain = true)")
        assertTrue("a declined question ends the run", refused >= 0)
        assertTrue("and only a yes produces a runnable screen", refused < taskScreen)
    }

    @Test
    fun theRunModeIsMappedInExactlyOnePlace() {
        val mappings = Regex("RunMode\\.[A-Za-z]+ -> dev\\.pocketagent\\.m0c\\.display\\.DisplayMode")
            .findAll(session).count()
        assertTrue(
            "all three modes map in one place, so a fourth cannot be forgotten in a second when-block",
            mappings == 3,
        )
        assertTrue(
            "the mapping is a single when over the mode",
            "private fun RunMode.toDisplayMode()" in session,
        )
        // And it covers every mode: the `when` is exhaustive by construction (no else), so the only
        // thing worth asserting is that all three names appear inside it.
        val mapping = session.substringAfter("private fun RunMode.toDisplayMode()").take(400)
        listOf("RunMode.Auto", "RunMode.VirtualOnly", "RunMode.Foreground").forEach {
            assertTrue("the mapping must name $it", it in mapping)
        }
    }

    @Test
    fun cancelledRunProgressCannotReplaceNewTask() {
        // Behaviour: only the live run's progress is accepted, and after Stop there is no live run even though
        // `activeRunId` deliberately stays for a moment (the engine's terminal message still belongs to it).
        val old = RunProgress("run-old", RunPhase.ReadingScreen)
        val new = RunProgress("run-new", RunPhase.WaitingForContent, WaitReason.ElementsMissing)
        assertFalse("no run live: a stopped run's late timer is dropped", AgentLogic.acceptsProgress(null, old))
        assertFalse("the next task's card must not take the old run's line", AgentLogic.acceptsProgress("run-new", old))
        assertTrue("the live run's own progress is accepted", AgentLogic.acceptsProgress("run-new", new))

        // Source: the guard lives where the state is written, not on the emitting thread. A check before the
        // Main hop would leave a window in which a new task starts and the old event still lands.
        val publisher = session.substringAfter("private fun publishProgress(")
            .substringBefore("    /** M02: a run starts publishing")
        assertTrue("the session must publish progress", publisher.isNotEmpty())
        val launch = publisher.indexOf("scope.launch")
        val guard = publisher.indexOf("AgentLogic.acceptsProgress(progressRunId, progress)")
        val write = publisher.indexOf("mutable.update")
        assertTrue("progress is written on Main", launch >= 0)
        assertTrue("the run-id guard runs inside that Main coroutine", guard > launch)
        assertTrue("and before the state write", write > guard)
        assertTrue("a run claims the live-progress id when it starts", "beginProgress(runId)" in session)
        // Stop must end the live line immediately: `endProgress()`/the inline clear is what makes the guard
        // above meaningful for a cancelled run.
        // The whole stop() body, to its closing brace: a fixed window is a test that fails when a comment grows,
        // and the two lines it looks for are near the end.
        val stop = session.substringAfter("override fun stop()").substringBefore("\n    override fun restore(")
        assertTrue("Stop drops the live progress identity", "progressRunId = null" in stop)
        assertTrue("and clears the card's line", "progress = null" in stop)
    }
}
