package dev.pocketagent.agent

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
        val send = session.substringAfter("private fun sendInternal(").take(600)
        assertTrue("the mode is resolved once per send", "activeRunMode = options.resolveMode(preferredRunMode())" in send)
        assertTrue(
            "and the loop uses that frozen value, not a fresh read",
            "val mode = activeRunMode" in session,
        )
        assertTrue("the loop never re-reads the preference", "preferredRunMode()" !in loopBody)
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
    fun virtualOnlyRefusesToRunWithoutADisplayAndAutoSaysWhyItFellBack() {
        assertTrue("VirtualOnly cannot quietly take the owner's screen", "TextKey.VirtualUnavailable" in session)
        assertTrue("Auto says one line when it falls back", "TextKey.VirtualFellBack" in session)
        // Foreground must not even try: the device layer decides that, and this is the mode it is given.
        assertTrue(
            "the mode reaches the device layer unchanged",
            "mode.toDisplayMode()" in session,
        )
    }

    @Test
    fun theFallbackLineIsSaidBeforeTheTargetIsOpenedAndOnlyAfterAnAnswer() {
        // AUTO-STALL: the shipped path said the line from `scope.launch` and opened the target on the next
        // line, so the sentence was queued behind the switch it was meant to announce — and on the reported
        // run it never appeared at all while Settings covered the chat.
        assertTrue(
            "the fallback line must not be queued asynchronously",
            "scope.launch { if (activeRunId == runId) say(texts.text(TextKey.VirtualFellBack)) }" !in session,
        )
        val fallback = session.substringAfter("private suspend fun fellBackToOwnerScreen(")
            .substringBefore("    private suspend fun sayNow(")
        val say = fallback.indexOf("sayNow(runId, texts.text(TextKey.VirtualFellBack))")
        assertTrue("Auto says the line on the run's own thread", say >= 0)
        assertTrue(
            "and only reaches the owner's screen through the decision",
            "fallbackDecision(mode, chatVisible())" in fallback,
        )
        // The question comes before the launch in the loop: an ask after the launch would announce a switch
        // that had already happened.
        val loop = session.substringAfter("val screen = startTaskDisplay(mode, runId)")
        val ask = loop.indexOf("confirmOpenOnOwnerScreen(")
        val launch = loop.indexOf("launchTargetFromForeground(")
        assertTrue("the loop must be able to ask first", ask >= 0)
        assertTrue("the question comes before the launch", ask < launch)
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
}
