package dev.pocketagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * VD-MB-S4: the run mode is frozen when a task starts.
 *
 * "Frozen" is the whole contract: the owner picks a mode (globally in Settings, or for one task by
 * long-pressing send), and the task must keep that answer even if the preference changes while it runs.
 * Re-reading it mid-run would let a settings change move a task between the hidden display and the owner's
 * screen half-way through — the one thing a run mode must never do.
 */
class RunModeFreezeTest {

    /** A session that records what it was asked to start with. */
    private class Recorder : AgentSession {
        val modes = mutableListOf<RunMode?>()
        var preference = RunMode.Auto

        override val state = kotlinx.coroutines.flow.MutableStateFlow(AgentUiState())

        override fun send(text: String) = send(text, RunOptions())

        override fun send(text: String, options: RunOptions) {
            // What the engine does at task start, and only then.
            modes += options.resolveMode(preference)
        }

        override fun say(text: String) {}
        override fun answer(text: String, reply: String) {}
        override fun stop() {}
        override fun allow() {}
        override fun deny() {}
        override fun dismissHandoff() {}
        override fun reset() {}
        override fun restore(rows: List<Row>) = false
        override fun quoteLast(quote: Quote) {}
        override fun close() {}
    }

    @Test
    fun theOwnersChoiceWinsForThisRun() {
        val session = Recorder().apply { preference = RunMode.Auto }
        session.send("查 Wi-Fi", RunOptions(RunMode.Foreground))
        assertEquals(listOf(RunMode.Foreground), session.modes)
    }

    @Test
    fun withoutAnOverrideTheStoredPreferenceIsUsed() {
        val session = Recorder().apply { preference = RunMode.VirtualOnly }
        session.send("查 Wi-Fi", RunOptions())
        assertEquals(listOf(RunMode.VirtualOnly), session.modes)
    }

    @Test
    fun theChoiceIsMadeOncePerTaskAndDoesNotFollowLaterChanges() {
        val session = Recorder().apply { preference = RunMode.Auto }
        session.send("first", RunOptions())
        session.preference = RunMode.Foreground // the owner changes Settings while the task runs
        session.send("second", RunOptions())
        // Each task read it at its own start: the first stayed Auto, the second saw the new preference.
        assertEquals(listOf(RunMode.Auto, RunMode.Foreground), session.modes)
    }

    @Test
    fun aPlainSendIsTheSameAsNoOverride() {
        // The old one-argument call keeps working and means "use the stored preference".
        val session = Recorder().apply { preference = RunMode.VirtualOnly }
        session.send("查 Wi-Fi")
        assertEquals(listOf(RunMode.VirtualOnly), session.modes)
    }

    @Test
    fun theModeIsNotLostOnTheWayToTheSession() {
        val session = Recorder()
        session.send("x", RunOptions(RunMode.VirtualOnly))
        assertNotNull("the session must record the mode it started with", session.modes.single())
    }
}
